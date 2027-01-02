package org.siloserver.silo.common.startup

import android.content.Context
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.size.Precision
import coil3.size.Scale
import org.siloserver.silo.common.ui.components.avatarRef
import org.siloserver.silo.common.ui.components.resolveProfileAvatar
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.repository.port.HomeCachePort
import org.siloserver.silo.network.AuthScopeSnapshot
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.siloserver.silo.viewmodel.hydrateHomeSections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import okhttp3.OkHttpClient
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.prewarmMediaConnections
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.repository.PlaybackRepository
import kotlin.math.roundToInt

/**
 * How much home artwork a cold-start warmup pulls through the Coil caches, and
 * at what decode sizes. Mirrors StartupContentPrefetcher's per-platform artwork
 * budgets on Apple (28 URLs on tvOS vs 12 on iOS): the TV's first screen paints
 * a full-width first row plus the focus marquee's logo and backdrop, so it
 * needs a deeper warmup than the phone's poster grid.
 */
data class StartupArtworkPlan(
    val maxUrls: Int,
    val posterWidthPx: Int,
    val posterHeightPx: Int,
    /** Progress-row stills — and, when [warmFirstRowHeroArt], the marquee backdrops. */
    val backdropWidthPx: Int,
    val backdropHeightPx: Int,
    val logoWidthPx: Int = 0,
    val logoHeightPx: Int = 0,
    /**
     * TV only: the first content row also warms each card's backdrop (the
     * marquee previews whatever is focused) and the first item's logo, since
     * entry focus lands on that row's first card and the marquee shows it
     * immediately.
     */
    val warmFirstRowHeroArt: Boolean = false,
    /** With [warmFirstRowHeroArt]: also warm the first item's logo. */
    val warmFirstRowLogo: Boolean = warmFirstRowHeroArt,
) {
    companion object {
        /**
         * Hero sizes mirror TvSkylineSectionFeed's preload (the 614.4×378dp
         * hero art box and the 440×100dp logo slot); posters are
         * RowDimens.PosterWidth/Height (130×195dp). [density] is the display's.
         */
        fun tv(density: Float): StartupArtworkPlan {
            fun px(dp: Float) = (dp * density).roundToInt()
            return StartupArtworkPlan(
                maxUrls = 28,
                posterWidthPx = px(130f),
                posterHeightPx = px(195f),
                backdropWidthPx = px(614.4f),
                backdropHeightPx = px(378f),
                logoWidthPx = px(440f),
                logoHeightPx = px(100f),
                warmFirstRowHeroArt = true,
            )
        }

        /** Phone home renders posters and episode stills only — no hero art. */
        fun phone() = StartupArtworkPlan(
            maxUrls = 12,
            posterWidthPx = 360,
            posterHeightPx = 540,
            backdropWidthPx = 480,
            backdropHeightPx = 270,
        )
    }
}

/**
 * Best-effort authenticated cold-start warmup. This must never decide routing
 * or block splash dismissal; it just fills the same caches/screens read after
 * the navigation graph enters the authenticated app — including the Coil image
 * caches, so the first Home frame paints finished cards instead of thumbhashes.
 */
suspend fun warmAuthenticatedStartup(
    context: Context,
    authRepository: AuthRepository,
    profileRepository: ProfileRepository,
    personalDataRepository: PersonalDataRepository,
    sectionRepository: SectionRepository,
    homeCache: HomeCachePort,
    identityTransitions: IdentityTransitionBarrier,
    serverUrl: String?,
    artworkPlan: StartupArtworkPlan,
    /**
     * Whether Home will draw title logos (`ui.title_art`). Asked only when the
     * artwork is warmed, after Home has loaded; false skips the logo fetch.
     * Must not suspend on the network: it gates every first-row warm.
     */
    showTitleArt: () -> Boolean = { true },
    /**
     * Optional best-effort playback warmup (settings, playback capabilities,
     * native codec/subtitle probes) overlapped on IO so the first Play tap
     * starts immediately.
     */
    warmPlayback: (suspend () -> Unit)? = null,
) {
    val homeGeneration = identityTransitions.generation.value
    val homeOwner = sectionRepository.captureHomeAuthority()
    supervisorScope {
        listOf(
            async {
                runCatching { authRepository.getCurrentUser() }
                Unit
            },
            async {
                // The root top bar renders the active profile's avatar right
                // after launch — warm the bytes so it doesn't fill in late.
                runCatching {
                    val profile = profileRepository.getActiveProfile()
                    warmAvatarArtwork(context, listOfNotNull(profile), serverUrl)
                }
                Unit
            },
            async {
                runCatching { personalDataRepository.listUserLibraries() }
                Unit
            },
            async {
                runCatching {
                    if (homeOwner != null) warmStartupHomeSections(
                        sectionRepository, homeCache, homeOwner,
                        stillCurrent = { homeGeneration == identityTransitions.generation.value },
                    ) { sections, mayWarm ->
                        val plan = if (artworkPlan.warmFirstRowHeroArt && !showTitleArt()) {
                            artworkPlan.copy(warmFirstRowLogo = false)
                        } else {
                            artworkPlan
                        }
                        warmHomeArtwork(context, sections, plan, mayWarm)
                    }
                }
                Unit
            },
            async {
                runCatching { warmPlayback?.invoke() }
                Unit
            },
        ).awaitAll()
    }
}

/**
 * The playback half of [warmAuthenticatedStartup] (its `warmPlayback`): stale
 * player settings, playback admission metadata, the device's codec and
 * subtitle probes, and idle media connections to [serverUrl], so the first
 * Play tap pays for none of them. Every step is best
 * effort and runs on its own; one failing never stops the others.
 */
suspend fun warmPlaybackStartup(
    playerSettingsStore: PlayerSettingsStore,
    playbackRepository: PlaybackRepository,
    capabilityDetector: PlaybackCapabilityDetector,
    mediaClient: OkHttpClient,
    serverUrl: String?,
    /** Phone only: opens the downloads database a first online Play would otherwise open. */
    warmOfflineMedia: (suspend () -> Unit)? = null,
) {
    supervisorScope {
        fun step(block: suspend () -> Unit) = launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Best effort: the first start does this work itself.
            }
        }
        step { playerSettingsStore.refreshFromServerIfStale() }
        step { playbackRepository.warmStartupMetadata() }
        step { capabilityDetector.warmStaticProbes() }
        if (warmOfflineMedia != null) step(warmOfflineMedia)
        val url = serverUrl?.takeIf { it.isNotBlank() }
        if (url != null) step { prewarmMediaConnections(client = mediaClient, originUrl = url, count = 2) }
    }
}

/**
 * Cold-start warmup for a launch that lands on profile selection: fetch the
 * profile list so the screen's own request rides a warm HTTP path, and pull
 * the avatar images through Coil so the grid paints finished on entry.
 * Mirrors prefetchForInitialRoute(.needsProfile) on Apple.
 */
suspend fun warmProfileSelectionStartup(
    context: Context,
    profileRepository: ProfileRepository,
    serverUrl: String?,
) {
    val profiles = when (val result = runCatching { profileRepository.listProfiles() }.getOrNull()) {
        is ApiResult.Success -> result.data
        else -> return
    }
    warmAvatarArtwork(context, profiles.take(maxProfileArtworkUrls), serverUrl)
}

/** Actual startup Home branch; image dispatch is injected for focused tests. */
internal suspend fun warmStartupHomeSections(
    sectionRepository: SectionRepository,
    homeCache: HomeCachePort,
    owner: AuthScopeSnapshot,
    stillCurrent: () -> Boolean,
    warmArtwork: suspend (List<ResolvedSection>, suspend () -> Boolean) -> Unit,
) {
    suspend fun mayWarm(): Boolean = sectionRepository.isHomeAuthorityCurrent(owner) &&
        currentCoroutineContext().isActive && stillCurrent()
    if (!mayWarm()) return
    val artworkFingerprint = homeCache.artworkFingerprint()
    val readAtMs = System.currentTimeMillis()
    val result = sectionRepository.getHomeSections(owner)
    if (!mayWarm() || result !is ApiResult.Success) return
    val hydration = hydrateHomeSections(result.data.sections) { id ->
        if (!mayWarm()) ApiResult.Error(0, "superseded", "Startup identity changed.")
        else sectionRepository.getHomeSectionItems(id, owner)
    }
    if (!mayWarm() || !hydration.fullyResolved || hydration.sections.isEmpty()) return
    homeCache.cacheHomeV2IfAbsent(hydration.sections, owner, artworkFingerprint, readAtMs, stillCurrent)
    if (!mayWarm()) return
    warmArtwork(hydration.sections, ::mayWarm)
}

/**
 * Warms the artwork the first Home screen paints, in paint order: the first
 * content row's art (plus its first item's logo and per-card backdrops on TV,
 * where the marquee previews the entry-focused card), then the remaining rows'
 * card art until the plan's URL budget runs out. Ports
 * StartupContentPrefetcher.prefetchHomeArtwork's ordering from Apple.
 */
private suspend fun warmHomeArtwork(
    context: Context,
    sections: List<ResolvedSection>,
    plan: StartupArtworkPlan,
    mayWarm: suspend () -> Boolean,
) {
    val seen = HashSet<String>()
    val requests = ArrayList<ImageRequest>(plan.maxUrls)

    fun append(urlString: String?, widthPx: Int, heightPx: Int, scale: Scale = Scale.FIT) {
        if (requests.size >= plan.maxUrls) return
        val url = urlString?.trim().orEmpty()
        if (url.isEmpty() || !seen.add(url)) return
        requests.add(
            ImageRequest.Builder(context)
                .data(url)
                .size(widthPx, heightPx)
                // The TV's marquee draws art smaller than its box as it is, too.
                .apply { if (plan.warmFirstRowHeroArt) precision(Precision.INEXACT) }
                .scale(scale)
                .build(),
        )
    }

    // The marquee crops its backdrop, and its memory-cache lookup rejects a FIT
    // decode as too small.
    val backdropScale = if (plan.warmFirstRowHeroArt) Scale.FILL else Scale.FIT
    val contentSections = sections.filter { it.items.isNotEmpty() }
    contentSections.firstOrNull()?.let { firstRow ->
        val episodeRow = firstRow.rendersEpisodeStills()
        if (plan.warmFirstRowHeroArt && plan.warmFirstRowLogo) {
            append(firstRow.items.firstOrNull()?.logoUrl, plan.logoWidthPx, plan.logoHeightPx)
        }
        for (item in firstRow.items) {
            if (episodeRow) {
                // Episode stills already render the backdrop, so the card art
                // and the marquee art are one fetch.
                append(item.backdropUrl ?: item.posterUrl, plan.backdropWidthPx, plan.backdropHeightPx, backdropScale)
            } else {
                append(item.posterUrl, plan.posterWidthPx, plan.posterHeightPx)
                if (plan.warmFirstRowHeroArt) {
                    append(item.backdropUrl, plan.backdropWidthPx, plan.backdropHeightPx, backdropScale)
                }
            }
            if (requests.size >= plan.maxUrls) break
        }
    }
    for (section in contentSections.drop(1)) {
        val episodeRow = section.rendersEpisodeStills()
        for (item in section.items) {
            if (episodeRow) {
                append(item.backdropUrl ?: item.posterUrl, plan.backdropWidthPx, plan.backdropHeightPx, backdropScale)
            } else {
                append(item.posterUrl, plan.posterWidthPx, plan.posterHeightPx)
            }
            if (requests.size >= plan.maxUrls) break
        }
        if (requests.size >= plan.maxUrls) break
    }

    warmImages(context, requests, mayWarm)
}

private suspend fun warmAvatarArtwork(
    context: Context,
    profiles: List<Profile>,
    serverUrl: String?,
) {
    val requests = profiles
        .mapNotNull { profile -> resolveProfileAvatar(serverUrl.orEmpty(), profile.avatarRef()) }
        .distinct()
        .map { resolved ->
            ImageRequest.Builder(context)
                .data(resolved.url)
                .size(profileAvatarWarmSizePx, profileAvatarWarmSizePx)
                // Warm the SAME cache entry the grid will later read. Without
                // the shared key an uploaded avatar would be filed under the
                // presigned URL warmup happened to get, and the screen's own
                // (re-signed) URL would miss it and download all over again.
                .apply {
                    resolved.cacheKey?.let {
                        memoryCacheKey(it)
                        diskCacheKey(it)
                    }
                }
                .build()
        }
    warmImages(context, requests)
}

private suspend fun warmImages(context: Context, requests: List<ImageRequest>, mayWarm: suspend () -> Boolean = { true }) {
    if (requests.isEmpty()) return
    val loader = SingletonImageLoader.get(context)
    supervisorScope {
        requests.map { request ->
            async { if (mayWarm()) runCatching { loader.execute(request) } }
        }.awaitAll()
    }
}

/** Rows whose cards render the episode still — mirrors TvSkylineSectionFeed.isTvProgressRow. */
private fun ResolvedSection.rendersEpisodeStills(): Boolean {
    val type = sectionType.lowercase()
    return type.contains("continue") ||
        type.contains("in_progress") ||
        type.contains("next_up") ||
        type.contains("up_next")
}

private const val maxProfileArtworkUrls = 8

/** Farm presets and uploaded avatar thumbnails are both 256px. */
private const val profileAvatarWarmSizePx = 256
