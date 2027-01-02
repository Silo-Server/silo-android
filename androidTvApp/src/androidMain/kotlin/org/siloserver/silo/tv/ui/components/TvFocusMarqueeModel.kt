package org.siloserver.silo.tv.ui.components

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.res.stringResource
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.LocaleInteger
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.ExternalRatings
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.OverlaySummary
import org.siloserver.silo.model.catalog.seriesHeroBackdrop
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.settings.EpisodeSpoilerPrefs
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.tv.ui.util.tvArtworkAspectRatioForMediaType
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Display payload for the focus marquee — built from section-item models only
 * (no per-item detail fetch). Mirrors tvOS `TVMarqueeContent`: whatever
 * synopsis/badge/runtime fields the section payload already carries render, the
 * rest are omitted.
 *
 * @property id crossfade identity; includes the source row so the same item
 *  focused from a different row still reads as a swap.
 */
data class TvMarqueeContent(
    val id: String,
    val title: String,
    val logoUrl: String?,
    /** Optional uppercase content-classification badge before the editorial metadata. */
    val badges: List<String>,
    /**
     * Dot-separated editorial metadata after the badge. A title's one external
     * rating (IMDb, else TMDB) sits after its length, before the genre.
     */
    val metaParts: List<TvHeroFactToken>,
    val synopsis: String?,
    /** A quieter detail line: the cast when carried by the payload (the air date is [airDate]). */
    val detailLine: String?,
    /**
     * Playback format, `4K · Dolby Vision · EAC3 5.1`, from the section
     * payload's overlay summary. The view splits this stable representation
     * into the three tvOS-style badges beneath the detail line.
     */
    val specLine: String?,
    val backdropUrl: String?,
    val backdropThumbhash: String?,
    val posterUrl: String?,
    val posterThumbhash: String?,
    val isEpisode: Boolean,
    /** The source item, retained so the ambient tint extracts its palette from
     *  the same (debounced) card the marquee + backdrop show. */
    val source: SectionItem,
    /** Spoiler protection hides this unwatched episode's stills, including an
     *  enrichment backdrop that is (or may be) one. */
    val hidesStills: Boolean = false,
    /** Whether [backdropUrl], from the section item or enrichment, is an episode still; null when unknown. */
    val backdropIsEpisodeStill: Boolean? = null,
    /** The server's air date the detail line opens with as "Aired Mar 12, 2026"; null when unknown. */
    val airDate: String? = null,
    /**
     * Width over height of the poster standing in for a missing backdrop:
     * [TvSquareCoverAspect] for audiobooks, [TvPosterCoverAspect] for posters.
     * The hero frames that cover whole instead of cropping it across the
     * backdrop area. Null for a real backdrop, or an episode, whose poster can
     * be a landscape still.
     */
    val coverAspect: Float? = null,
    /** The card is in a Continue Watching row, so the line ends with the time left. */
    val isContinueWatching: Boolean = false,
) {
    /** Backdrop art for the root hero. Like tvOS, the section artwork is shown
     *  immediately; an episode can later upgrade to its higher-resolution series
     *  backdrop without holding the initial marquee on an empty wash. */
    val heroBackdropUrl: String? get() = if (isEpisode) backdropUrl else (backdropUrl ?: posterUrl)
    val heroBackdropThumbhash: String? get() =
        if (isEpisode) backdropThumbhash else (backdropThumbhash ?: posterThumbhash)

    /** Stable per-item key for the §9 enrichment cache + stale-fetch guard. */
    val contentId: String get() = source.contentId

    /**
     * This content under [prefs], so a layer still fading out of a crossfade
     * follows a protection change at once: the same instance when nothing
     * changes, without what [prefs] now hide, or rebuilt from its source item
     * when [prefs] reveal something.
     */
    fun underPrefs(prefs: EpisodeSpoilerPrefs): TvMarqueeContent {
        if (!isEpisode) return this
        val unwatched = EpisodeSpoilers.isUnwatched(source)
        val hideStills = prefs.hidesImage(unwatched)
        val hasOverview = !source.overview.isNullOrBlank()
        val hideSynopsis = prefs.hidesOverview(unwatched) && hasOverview
        val synopsisHidden = synopsis == null && hasOverview
        if (hideStills == hidesStills && hideSynopsis == synopsisHidden) return this
        // Revealing needs the source item's artwork and text back.
        if ((hidesStills && !hideStills) || (synopsisHidden && !hideSynopsis)) {
            return from(source, rowTitle = "", spoilers = prefs, isContinueWatching = isContinueWatching).copy(id = id)
        }
        // Hiding drops only what is now hidden, so explicit series artwork
        // (such as an enrichment backdrop) stays.
        val dropBackdrop = hideStills && backdropIsEpisodeStill != false
        val dropPoster = hideStills && source.posterIsEpisodeStill != false
        return copy(
            synopsis = if (hideSynopsis) null else synopsis,
            backdropUrl = if (dropBackdrop) null else backdropUrl,
            backdropThumbhash = if (dropBackdrop) null else backdropThumbhash,
            posterUrl = if (dropPoster) null else posterUrl,
            posterThumbhash = if (dropPoster) null else posterThumbhash,
            hidesStills = hideStills,
        )
    }

    /**
     * Fold a landed [TvMarqueeEnrichment] into this content (tvOS
     * `TVFocusMarqueeModel.backdropURL` + `detailLine`). The aired/cast line
     * applies to every item; detail can replace an episode still or a framed
     * poster with a real backdrop. An existing section backdrop wins. The crossfade [id] is
     * preserved, so the swap reads as an in-place refresh, not a new block.
     */
    fun withEnrichment(enrichment: TvMarqueeEnrichment): TvMarqueeContent {
        // A card that carries its series backdrop already shows the art the
        // detail would bring, so the hero never swaps a second time.
        val upgradeBackdrop = (coverAspect != null || (isEpisode && source.seriesHeroBackdrop() == null)) &&
            !enrichment.backdropUrl.isNullOrBlank() &&
            (!hidesStills || enrichment.backdropIsEpisodeStill == false)
        val enrichedLine = enrichment.detailLine != null || enrichment.airDate != null
        val withLine = copy(
            detailLine = if (enrichedLine) enrichment.detailLine else detailLine,
            airDate = if (enrichedLine) enrichment.airDate else airDate,
        )
        return when {
            upgradeBackdrop -> withLine.copy(
                coverAspect = null,
                backdropUrl = enrichment.backdropUrl,
                backdropThumbhash = enrichment.backdropThumbhash ?: backdropThumbhash,
                backdropIsEpisodeStill = enrichment.backdropIsEpisodeStill,
            )
            // A framed cover uses the detail's poster, which the server sizes
            // for the detail page and so comes back sharper than the card's.
            // Its ThumbHash is already the same item's poster's.
            coverAspect != null && !enrichment.posterUrl.isNullOrBlank() -> withLine.copy(
                backdropUrl = enrichment.posterUrl,
            )
            else -> withLine
        }
    }

    companion object {
        /**
         * [spoilers] applies spoiler protection to an episode the profile has
         * not started: no synopsis, and no still as the backdrop. The still's
         * ThumbHash stays as a colour field until enrichment swaps in the
         * series backdrop.
         */
        fun from(
            item: SectionItem,
            rowTitle: String,
            rowIdentity: String = rowTitle,
            spoilers: EpisodeSpoilerPrefs = EpisodeSpoilerPrefs.NONE,
            isContinueWatching: Boolean = false,
        ): TvMarqueeContent {
            val isEpisode = item.type.equals("episode", ignoreCase = true)
            val unwatchedEpisode = isEpisode && EpisodeSpoilers.isUnwatched(item)

            val meta = mutableListOf<TvHeroFactToken>()
            if (item.type == "live_tv") {
                item.networks.firstOrNull()?.let { meta += TvHeroFactToken.TextToken(it, truncates = true) }
                item.genres.firstOrNull { it.isNotBlank() }?.let { meta += TvHeroFactToken.TextToken(it) }
                if (item.year > 0) meta += TvHeroFactToken.NumberToken(LocaleInteger(item.year))
            } else if (isEpisode) {
                episodeToken(item.seasonNumber, item.episodeNumber, item.episodeLabels, item.airDate)?.let { meta += it }
                if (item.title.isNotBlank()) meta += TvHeroFactToken.TextToken(item.title, truncates = true)
                lengthText(item.runtime, item.durationSeconds)?.let { meta += it }
            } else {
                if (item.year > 0) meta += TvHeroFactToken.NumberToken(LocaleInteger(item.year))
                lengthText(item.runtime, item.durationSeconds)?.let { meta += it }
                ExternalRatings.primary(item.ratingImdb, item.ratingTmdb)?.let { meta += TvHeroFactToken.ExternalRating(it) }
                item.genres.firstOrNull { it.isNotBlank() }?.let { meta += TvHeroFactToken.TextToken(it) }
            }
            if (isContinueWatching) timeLeftText(item.positionSeconds, item.durationSeconds)?.let { meta += it }

            val badges = item.contentRating
                ?.takeIf { it.isNotBlank() }
                ?.uppercase(Locale.US)
                ?.let(::listOf)
                .orEmpty()

            // An episode's hero is its series backdrop when the card carries
            // one; it is never a still, so spoiler protection keeps it.
            val seriesBackdrop = item.seriesHeroBackdrop()
            val hidesBackdrop = seriesBackdrop == null &&
                spoilers.hidesImage(unwatchedEpisode, item.backdropIsEpisodeStill)
            val hidesPoster = spoilers.hidesImage(unwatchedEpisode, item.posterIsEpisodeStill)
            val sectionBackdropUrl = seriesBackdrop?.url ?: item.backdropUrl?.takeIf { it.isNotBlank() }
            val sectionPosterUrl = item.posterUrl?.takeIf { it.isNotBlank() }
            return TvMarqueeContent(
                id = "$rowIdentity#${item.contentId}",
                title = if (isEpisode) (item.seriesTitle ?: item.title) else item.title,
                logoUrl = item.logoUrl?.takeIf { it.isNotBlank() },
                badges = badges,
                metaParts = meta,
                synopsis = item.overview
                    ?.takeIf { it.isNotBlank() && !spoilers.hidesOverview(unwatchedEpisode) },
                detailLine = null,
                specLine = specLine(item.overlaySummary),
                // Match tvOS: a section backdrop (or poster fallback) is always
                // available for the first rested frame. An episode whose card
                // lacks series art may upgrade to it on enrichment. Hidden stills also drop
                // their ThumbHash so the placeholder cannot reveal them.
                backdropUrl = (if (hidesBackdrop) null else sectionBackdropUrl) ?: (if (hidesPoster) null else sectionPosterUrl),
                backdropThumbhash = if (seriesBackdrop != null) {
                    seriesBackdrop.thumbhash
                } else if (!hidesBackdrop && sectionBackdropUrl != null) {
                    item.backdropThumbhash
                } else if (!hidesPoster) {
                    item.posterThumbhash
                } else null,
                posterUrl = if (hidesPoster) null else sectionPosterUrl,
                posterThumbhash = if (hidesPoster) null else item.posterThumbhash,
                isEpisode = isEpisode,
                source = item,
                hidesStills = spoilers.hidesImage(unwatchedEpisode),
                backdropIsEpisodeStill = if (seriesBackdrop != null) {
                    false
                } else if (!hidesBackdrop && sectionBackdropUrl != null) {
                    item.backdropIsEpisodeStill
                } else {
                    item.posterIsEpisodeStill
                },
                coverAspect = item.heroCoverAspect(),
                isContinueWatching = isContinueWatching,
            )
        }

        private fun episodeToken(season: Int?, episode: Int?, episodeLabels: String?, airDate: String?): TvHeroFactToken? = when {
            season != null && episode != null -> tvEpisodeTagToken(season, episode, episodeLabels, airDate)
            season == 0 -> TvHeroFactToken.ResToken(CommonR.string.detail_specials)
            season != null -> TvHeroFactToken.ResToken(CommonR.string.home_seasonOnly, listOf(LocaleInteger(season)))
            episode != null -> TvHeroFactToken.ResToken(CommonR.string.home_episodeOnly, listOf(LocaleInteger(episode)))
            else -> null
        }

        /**
         * `4K · Dolby Vision · EAC3 5.1` from the payload's overlay summary —
         * a stable delimiter representation that the view turns into separate,
         * uppercased tvOS-style badges.
         */
        internal fun specLine(summary: OverlaySummary?): String? {
            if (summary == null) return null
            val parts = mutableListOf<String>()
            prettyResolution(summary.resolution)?.let(parts::add)
            summary.hdr?.trim()?.takeIf { it.isNotEmpty() }?.let { hdr ->
                parts.add(
                    if (hdr.contains("dv", ignoreCase = true) || hdr.contains("dolby", ignoreCase = true)) {
                        "Dolby Vision"
                    } else {
                        hdr.uppercase(Locale.US)
                    },
                )
            }
            summary.audio?.trim()?.takeIf { it.isNotEmpty() }?.let { audio ->
                val codec = if (audio.contains("atmos", ignoreCase = true)) "Atmos" else audio.uppercase(Locale.US)
                val channels = summary.audioChannels?.trim()?.takeIf { it.isNotEmpty() }
                parts.add(if (channels != null) "$codec $channels" else codec)
            }
            return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        }

        private fun prettyResolution(value: String?): String? {
            val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return when (v.lowercase(Locale.US)) {
                "2160p", "4k", "uhd" -> "4K"
                "4320p", "8k" -> "8K"
                else -> v.uppercase(Locale.US)
            }
        }

        /** Episode/movie length: the metadata runtime when present, else
         *  derived from the file duration the payload already carries. */
        private fun lengthText(runtimeMinutes: Int?, durationSeconds: Double?): TvHeroFactToken? {
            runtimeText(runtimeMinutes)?.let { return it }
            val duration = durationSeconds?.takeIf { it.isFinite() && it > 0.0 }
                ?: return null
            return runtimeText((duration / 60.0).roundToInt())
        }

        /** "23 min left" for a started title under 95% watched, by tvOS's rule. */
        private fun timeLeftText(positionSeconds: Double?, durationSeconds: Double?): TvHeroFactToken? {
            if (positionSeconds == null || durationSeconds == null) return null
            if (positionSeconds <= 0.0 || durationSeconds <= 0.0 || positionSeconds / durationSeconds >= 0.95) return null
            val minutes = ceil((durationSeconds - positionSeconds) / 60.0).toInt()
            return runtimeText(minutes)?.let { TvHeroFactToken.ResToken(CommonR.string.home_timeLeft, listOf(it)) }
        }

        private fun runtimeText(minutes: Int?): TvHeroFactToken? {
            if (minutes == null || minutes <= 0) return null
            return if (minutes >= 60) {
                val hours = minutes / 60
                val rest = minutes % 60
                if (rest == 0) {
                    TvHeroFactToken.ResToken(CommonR.string.catalog_runtimeHours, listOf(LocaleInteger(hours)))
                } else {
                    TvHeroFactToken.ResToken(CommonR.string.catalog_runtimeHoursMinutes, listOf(LocaleInteger(hours), LocaleInteger(rest)))
                }
            } else {
                TvHeroFactToken.ResToken(CommonR.string.catalog_runtimeMinutes, listOf(LocaleInteger(minutes)))
            }
        }
    }
}

/**
 * The marquee's quieter line: "Aired [airDate]" and [detailLine] (the cast)
 * joined by " · "; null when both are absent. [airDate] is the server's
 * date, formatted here so it follows a language change.
 */
@Composable
internal fun tvMarqueeDetailLine(airDate: String?, detailLine: String?): String? {
    val locale = currentFormatLocale()
    val aired = TvMarqueeEnrichment.airDateText(airDate, locale)?.let { stringResource(CommonR.string.shell_marquee_aired, it) }
    return listOfNotNull(aired, detailLine?.takeIf { it.isNotEmpty() }).joinToString(" · ").ifEmpty { null }
}

/**
 * §9 detail backfill for the marquee — the fields section payloads don't carry
 * (air date, cast) plus the detail-level backdrop. Faithful port of tvOS
 * `TVMarqueeEnrichment`: built from an item-detail fetch that never blocks the
 * marquee. For episodes the detail backdrop is the SERIES backdrop (far higher
 * res than the episode still the section payload carries), so the hero upgrades
 * to it once enrichment lands.
 *
 * @property detailLine `Pedro Pascal, Bella Ramsey, Anna Torv` — up to 3 cast
 *  names sorted by [org.siloserver.silo.model.catalog.CastMember.order].
 *  `null` when there are none.
 * @property airDate the server's air date (`2026-03-12`), shown as
 *  "Aired Mar 12, 2026" before the cast ([tvMarqueeDetailLine]); `null` if
 *  unparseable/absent.
 */
data class TvMarqueeEnrichment(
    val detailLine: String?,
    val backdropUrl: String?,
    val backdropThumbhash: String?,
    /** The detail's provenance for [backdropUrl]; null when unknown. */
    val backdropIsEpisodeStill: Boolean? = null,
    val airDate: String? = null,
    /** The detail's poster, which a framed hero cover prefers. */
    val posterUrl: String? = null,
) {
    companion object {
        fun from(detail: ItemDetail): TvMarqueeEnrichment {
            val cast = detail.cast
                .sortedBy { it.order }
                .take(3)
                .map { it.name }
                .filter { it.isNotBlank() }
            return TvMarqueeEnrichment(
                detailLine = if (cast.isEmpty()) null else cast.joinToString(", "),
                backdropUrl = detail.backdropUrl?.takeIf { it.isNotBlank() },
                backdropThumbhash = detail.backdropThumbhash,
                backdropIsEpisodeStill = detail.backdropIsEpisodeStill,
                posterUrl = detail.posterUrl?.takeIf { it.isNotBlank() },
                // A date-labeled game's date already leads the meta row; a
                // series card's row has no date, so it keeps "Aired …".
                airDate = detail.airDate?.takeIf {
                    airDateText(it) != null &&
                        (!detail.type.equals("episode", ignoreCase = true) || EpisodeLabel.airDate(detail.episodeLabels, it) == null)
                },
            )
        }

        /**
         * Abbreviated date ("Jul 8, 2026" in US English) from the server's
         * `yyyy-MM-dd` (or full ISO timestamp). Mirrors tvOS `.abbreviated` date
         * formatting; returns `null` if the string is absent or unparseable, so
         * the "Aired" part is omitted.
         */
        internal fun airDateText(raw: String?, locale: Locale = LocaleFormat.locale()): String? {
            val value = raw?.takeIf { it.isNotBlank() } ?: return null
            // The payload is usually `yyyy-MM-dd`; full ISO timestamps carry the
            // date as their first 10 chars, so truncate to the date component.
            val datePart = value.take(10)
            val parsed = runCatching {
                SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
                    .parse(datePart)
            }.getOrNull() ?: return null
            val date = parsed.toInstant().atZone(ZoneId.systemDefault()).toLocalDate()
            return date.format(LocaleFormat.dateFormatter("yMMMd", "MMM d, yyyy", locale))
        }
    }
}

/**
 * Focused-card → marquee state for the Skyline Home. Row cards report focus
 * immediately via [preview]; the displayed [content] (and therefore the backdrop
 * + tint) swaps in the same focus transaction so the fade begins with the D-pad
 * move. Focus is reported only on gain — rows never report loss — so while focus
 * is in chrome the last previewed item is retained.
 */
class TvFocusMarqueeState internal constructor() {
    var content: TvMarqueeContent? by mutableStateOf(null)
        private set

    /** Late item-detail fields are deliberately separate from [content], just
     *  like tvOS. Landing enrichment must not make Compose crossfade and
     *  re-layout the entire hero as if focus moved to another card. */
    var enrichment: TvMarqueeEnrichment? by mutableStateOf(null)
        private set

    // A previous visit cannot guarantee the decode is still in Coil's cache.
    private var loadedCoverUrl by mutableStateOf<String?>(null)

    /** Keep the row cover visible until the preferred detail image is ready. */
    val backdropContent: TvMarqueeContent?
        get() = content?.let { backdrop(it, enrichment, loadedCoverUrl) }

    internal val pendingCover: TvPendingCover?
        get() = content?.let { pendingCover(it, enrichment, loadedCoverUrl) }

    private fun backdrop(base: TvMarqueeContent, detail: TvMarqueeEnrichment?, loadedCover: String?): TvMarqueeContent {
        if (detail == null) return base
        val coverPending = pendingCover(base, detail, loadedCover) != null
        return base.withEnrichment(if (coverPending) detail.copy(backdropUrl = null, posterUrl = null) else detail)
    }

    private fun pendingCover(base: TvMarqueeContent, detail: TvMarqueeEnrichment?, loadedCover: String?): TvPendingCover? {
        val aspect = base.coverAspect ?: return null
        if (detail == null) return null
        val url = detail.backdropUrl ?: detail.posterUrl ?: return null
        if (url == loadedCover) return null
        return TvPendingCover(url, aspect.takeIf { detail.backdropUrl == null })
    }

    /** What [content] becomes if focus stays where it is, for building it ahead. */
    internal val upNext: TvMarqueeContent?
        get() = candidate?.takeIf { it.id != content?.id }?.withCurrentSpoilers()

    /** What [enrichment] becomes with [upNext]. */
    internal val upNextEnrichment: TvMarqueeEnrichment?
        get() = upNext?.let { enrichmentCache[it.contentId] }

    /** What [backdropContent] becomes with [upNext]. */
    internal val upNextBackdrop: TvMarqueeContent?
        get() = upNext?.let { backdrop(it, enrichmentCache[it.contentId], loadedCover = null) }

    internal fun markCoverLoaded(url: String) {
        if (pendingCover?.url == url) loadedCoverUrl = url
    }

    internal var candidate: TvMarqueeContent? by mutableStateOf(null)

    internal var focusedMarqueeId: String? by mutableStateOf(null)
        private set

    internal val hasSettledRealFocus: Boolean
        get() = focusedMarqueeId != null && focusedMarqueeId == content?.id

    /** Per-contentId enrichment cache (tvOS `enrichmentCache`) so scrubbing
     *  back over a row never refetches item detail. Persists for the page. */
    private val enrichmentCache = ConcurrentHashMap<String, TvMarqueeEnrichment>()
    private val enrichmentRequests = ConcurrentHashMap<String, CompletableJob>()

    /** The profile's spoiler protection, kept current by [rememberTvFocusMarqueeState]. */
    internal var spoilerPrefs: EpisodeSpoilerPrefs = EpisodeSpoilerPrefs.NONE
        set(value) {
            if (field == value) return
            field = value
            content = content?.withCurrentSpoilers()
            candidate = candidate?.withCurrentSpoilers()
        }

    private fun TvMarqueeContent.withCurrentSpoilers(): TvMarqueeContent =
        TvMarqueeContent.from(source, rowTitle = "", spoilers = spoilerPrefs, isContinueWatching = isContinueWatching).copy(id = id)

    /** Refresh retained watch state without another focus event or a new detail fetch. */
    internal fun refreshSources(rows: List<ResolvedSection>) {
        fun TvMarqueeContent.refreshed(): TvMarqueeContent {
            val row = rows.firstOrNull { "${it.id}#$contentId" == id } ?: return this
            // A collection card previews its stand-in item (tvMarqueeItems).
            val item = row.tvMarqueeItems().firstOrNull { it.contentId == contentId } ?: return this
            if (item == source) return this
            return TvMarqueeContent.from(item, row.title, row.id, spoilerPrefs, isContinueWatching)
        }
        content = content?.refreshed()
        candidate = candidate?.refreshed()
    }

    /** Report card focus. The displayed content swaps on the next composition turn. */
    fun preview(
        item: SectionItem,
        rowTitle: String,
        rowIdentity: String = rowTitle,
        isContinueWatching: Boolean = false,
    ) {
        val next = TvMarqueeContent.from(item, rowTitle, rowIdentity, spoilerPrefs, isContinueWatching)
        focusedMarqueeId = next.id
        // Focus is back on the already-displayed card: cancel any pending swap
        // so a brief A→B→A scrub within the debounce window can't commit a
        // stale B after focus has returned to A.
        if (next == content) {
            candidate = null
            return
        }
        candidate = next
    }

    /**
     * Seed the same coordinated candidate transaction used by real focus. This
     * is only for page entry: once focus has produced displayed or pending
     * content, the seed is ignored so it never fights real navigation.
     */
    fun seedInitialPreview(
        item: SectionItem,
        rowTitle: String,
        rowIdentity: String = rowTitle,
        isContinueWatching: Boolean = false,
    ) {
        if (focusedMarqueeId != null) return
        val next = TvMarqueeContent.from(item, rowTitle, rowIdentity, spoilerPrefs, isContinueWatching)
        if (candidate?.id == next.id || content?.id == next.id) return
        candidate = next
    }

    internal fun commit(value: TvMarqueeContent?) {
        // Apply cached enrichment in the same snapshot as the base-content swap,
        // so revisiting an item presents one complete frame without a refetch.
        if (value?.id != content?.id) loadedCoverUrl = null
        enrichment = value?.contentId?.let(enrichmentCache::get)
        content = value?.withCurrentSpoilers()
    }

    /** True if detail for [contentId] is already cached (skip the fetch). */
    internal fun cachedEnrichment(contentId: String): TvMarqueeEnrichment? =
        enrichmentCache[contentId]

    /** Claim a detail request across both focus-driven loading and proactive
     *  row warming. Only one coroutine may fetch an item at a time; another
     *  waits, and takes over if that one was cancelled or failed. False once
     *  the detail is there. */
    internal suspend fun beginEnrichmentRequest(contentId: String): Boolean {
        while (!enrichmentCache.containsKey(contentId)) {
            val underWay = enrichmentRequests.putIfAbsent(contentId, Job()) ?: return true
            underWay.join()
        }
        return false
    }

    internal fun finishEnrichmentRequest(contentId: String) {
        enrichmentRequests.remove(contentId)?.complete()
    }

    /** Cache freshly-fetched enrichment and publish it only if the matching
     *  card still owns the hero. A stale response warms its cache without
     *  mutating the active card. Main thread only, like [commit]. */
    internal fun applyEnrichment(contentId: String, value: TvMarqueeEnrichment) {
        enrichmentCache[contentId] = value
        if (content?.contentId == contentId) enrichment = value
    }
}

/**
 * The shape the root hero frames this item's poster at when it has no
 * backdrop: square for audiobooks, 2:3 for other posters. Null when it has a
 * backdrop, and for an episode, whose poster can be a landscape still.
 */
internal fun SectionItem.heroCoverAspect(): Float? = when {
    type.equals("episode", ignoreCase = true) || posterIsEpisodeStill == true -> null
    !backdropUrl.isNullOrBlank() || posterUrl.isNullOrBlank() -> null
    // The shape the item's card draws the same artwork at.
    else -> tvArtworkAspectRatioForMediaType(type) ?: TvPosterCoverAspect
}

/**
 * Whether the root hero may show the backdrop from this item's detail: only
 * where the item brings no artwork of its own to fill the hero with. See
 * [TvMarqueeContent.withEnrichment].
 */
internal fun SectionItem.heroTakesDetailBackdrop(): Boolean =
    heroCoverAspect() != null || (type.equals("episode", ignoreCase = true) && seriesHeroBackdrop() == null)

/** Detail image replacing a framed cover. A null aspect requests a landscape backdrop. */
internal data class TvPendingCover(val url: String, val aspect: Float?)

/** [TvMarqueeContent.coverAspect] for a square audiobook cover. */
const val TvSquareCoverAspect = 1f

/** [TvMarqueeContent.coverAspect] for a 2:3 poster. */
const val TvPosterCoverAspect = 2f / 3f

/** Tuned Skyline timing: 0.5 s with the tvOS `.easeInOut` curve. */
const val TvMarqueeCrossfadeMs = 500
const val TvMarqueeFocusRestMillis = 150L

/** What waiting for a frame adds on average. */
private const val HalfFrameMillis = 8L

/** What passing a new hero on to all that shows it takes on a slow device. */
private const val PassOnMillis = 5L
val TvMarqueeEasing = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)

/**
 * @param fetchDetail item-detail fetcher for the §9 marquee enrichment (air
 *  date, cast, series backdrop). Cached detail joins the first rendered frame;
 *  uncached detail never postpones the active fade and publishes only while
 *  the fetched content still owns the hero. `null` disables enrichment.
 */
@Composable
fun rememberTvFocusMarqueeState(
    fetchDetail: (suspend (String) -> ItemDetail?)? = null,
): TvFocusMarqueeState {
    val state = remember { TvFocusMarqueeState() }
    val spoilerPrefs = LocalEpisodeSpoilerPrefs.current
    SideEffect { state.spoilerPrefs = spoilerPrefs }
    val spareTime = rememberTvSpareTime()
    // Both effects watch the state themselves instead of being keyed on it: a
    // key is read while composing, so the caller, a whole page of rows, would
    // recompose on every move.
    LaunchedEffect(state) {
        snapshotFlow { state.candidate }.collectLatest { candidate ->
            if (candidate == null) return@collectLatest
            // Page-entry seed stays immediate so the hero never opens blank. Only
            // subsequent D-pad focus moves wait for the focus-rest interval.
            if (state.content != null) {
                delay(TvMarqueeFocusRestMillis - HalfFrameMillis)
                // Right after a frame: passing the change on takes a while, and
                // begun just before one it would make that one late.
                spareTime.await(atLeastMillis = PassOnMillis)
            }
            if (state.candidate == candidate) state.commit(candidate)
        }
    }

    // Populate the cache and enrich the active hero when identity still
    // matches. Near-viewport proactive prefetch usually wins this request; the
    // shared claim prevents duplicates when it is already in flight.
    LaunchedEffect(state, fetchDetail) {
        val fetch = fetchDetail ?: return@LaunchedEffect
        snapshotFlow { state.content?.id to state.focusedMarqueeId }.collectLatest {
            if (!state.hasSettledRealFocus) return@collectLatest
            val contentId = state.content?.contentId ?: return@collectLatest
            if (!state.beginEnrichmentRequest(contentId)) return@collectLatest
            try {
                val detail = runCatching { fetch(contentId) }.getOrNull() ?: return@collectLatest
                state.applyEnrichment(contentId, TvMarqueeEnrichment.from(detail))
            } finally {
                state.finishEnrichmentRequest(contentId)
            }
        }
    }
    return state
}
