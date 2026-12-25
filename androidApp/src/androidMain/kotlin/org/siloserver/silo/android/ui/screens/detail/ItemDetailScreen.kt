package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.book.stateId
import org.siloserver.silo.model.book.otherFormat
import org.siloserver.silo.model.book.isBook
import org.siloserver.silo.model.book.hasSquareBookCover
import org.siloserver.silo.model.book.edition
import org.siloserver.silo.model.book.bookPage
import org.siloserver.silo.model.book.asEdition
import org.siloserver.silo.android.ui.navigation.rememberDetailListState
import org.siloserver.silo.android.ui.components.PosterArtworkAspectRatio
import org.siloserver.silo.android.ui.screens.book.EbookEditionContent
import org.siloserver.silo.android.ui.screens.book.BookPageEditions
import org.siloserver.silo.android.ui.components.SiloMenuDivider
import org.siloserver.silo.android.ui.components.TvRemoteIcon
import org.siloserver.silo.android.ui.components.TopBarGlassButton
import dev.chrisbanes.haze.rememberHazeState
import dev.chrisbanes.haze.hazeSource
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookPreview
import org.siloserver.silo.android.ui.screens.audiobook.LocalAudiobookSession
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.detailResumePosition
import org.siloserver.silo.common.ui.resumeFraction
import org.siloserver.silo.common.remote.names
import org.siloserver.silo.common.remote.activeRooms
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.cast.SiloCastTarget
import org.siloserver.silo.common.ui.savedPositionMatchesEdition
import org.siloserver.silo.common.ui.withSeasonDisplayTitle
import org.siloserver.silo.common.i18n.text
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.model.catalog.parentPoster
import org.siloserver.silo.android.ui.navigation.DetailLifecycleEffect
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import org.siloserver.silo.android.downloads.rememberLegacyPublicDownloadPermission
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.ui.screens.cast.SiloCastTargetPickerSheet
import org.siloserver.silo.android.ui.screens.downloads.openDownloadTargetInExternalApp
import org.siloserver.silo.android.ui.screens.watchparty.DetailPartyAction
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartySoloGuardDialog
import org.siloserver.silo.android.ui.screens.watchparty.rememberWatchPartyDetailActions
import org.siloserver.silo.android.ui.screens.watchparty.rememberWatchPartySoloGuard
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.viewmodel.WatchPartyItem
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.viewmodel.WatchPartySpoilers
import org.siloserver.silo.android.ui.util.playbackResumePosition
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.downloads.DownloadOpenTarget
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.downloads.DownloadWaitReason
import org.siloserver.silo.common.downloads.DownloadWaitReasons
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.RatingScore
import org.siloserver.silo.model.catalog.takesRating
import org.siloserver.silo.playback.detailPlaybackFileId
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.isBookLikeItemType
import org.siloserver.silo.model.ebook.chooseEbookVersion
import org.siloserver.silo.model.ebook.isInAppReadableEbookVersion
import org.siloserver.silo.model.ebook.isSupportedEbookVersion
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.effectiveDefault
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.network.ServerRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.networkPreferredQualityFlow
import org.siloserver.silo.common.ui.OnViewerAccessChanged
import org.siloserver.silo.network.AccessChangeSignals
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.metadata.DescriptionTranslationPhase
import org.siloserver.silo.metadata.descriptionTranslationOffer
import org.siloserver.silo.model.feature.MetadataAiFeatureStore
import org.siloserver.silo.model.metadata.MetadataAiOnView
import org.siloserver.silo.common.thememusic.DetailThemeMusic
import org.siloserver.silo.common.thememusic.ThemeMusicService
import org.siloserver.silo.model.catalog.ThemeSelection
import org.siloserver.silo.model.catalog.hasMachineTranslatedOverview
import org.siloserver.silo.model.catalog.pendingEpisodeTranslationLanguage
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.cast.engagedStatus
import org.siloserver.silo.android.ui.components.SiloMenuHeader
import org.siloserver.silo.android.ui.screens.player.PlaySource
import org.siloserver.silo.common.audiobook.AudiobookText
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.EpisodeCodeStyle

internal data class SeriesDetailRedirect(
    val seriesContentId: String,
    val seasonNumber: Int,
    val episodeContentId: String?,
)

internal fun seriesDetailRedirect(detail: ItemDetail): SeriesDetailRedirect? {
    val type = detail.type.trim().lowercase()
    if (type != "season" && type != "episode") return null
    val seriesId = detail.seriesId?.trim()
        ?.takeIf { it.isNotEmpty() && it != detail.contentId } ?: return null
    val seasonNumber = detail.seasonNumber ?: return null
    return SeriesDetailRedirect(seriesId, seasonNumber, detail.contentId.takeIf { type == "episode" })
}

/** The book whose page replaces an audiobook's or ebook's own, opened on that edition. */
internal data class BookRedirect(val bookId: String, val editionId: String)

internal fun bookRedirect(detail: ItemDetail): BookRedirect? {
    if (!isAudiobookItemType(detail.type) && !isBookLikeItemType(detail.type)) return null
    return detail.stateId.takeIf { it != detail.contentId }?.let { BookRedirect(it, detail.contentId) }
}

/**
 * The theme set this page plays. An episode open on its series page plays the
 * set it resolves to (its season's, else its series'), as the episode's own
 * page would. While another season's episodes or a newly selected episode
 * load, the set already playing stands, so switching seasons or episodes
 * never plays the series' set in between or fades the theme out and back in.
 */
@Composable
private fun rememberDetailThemes(state: ItemDetailUiState): ThemeSelection? {
    val last = remember { arrayOfNulls<ThemeSelection>(1) }
    val episode = state.selectedEpisodeDetail
    val loading = if (state.selectedEpisodeContentId == null) state.isLoadingEpisodes else episode == null
    val themes = when {
        episode != null -> episode.themes ?: state.detail?.themes
        loading -> last[0] ?: state.detail?.themes
        else -> state.detail?.themes
    }
    SideEffect { last[0] = themes }
    return themes
}

/**
 * Item detail dispatcher. Routes to [MovieDetailContent] or
 * [SeriesDetailContent] based on the item type, with the back button
 * floating over the hero so the artwork extends edge-to-edge.
 *
 * Mirrors `ItemDetailView.swift`'s phone path:
 *   - hero ignores top safe area
 *   - transparent back button overlay tinted onto the artwork
 *   - loading / error / content states
 */
@Composable
fun ItemDetailScreen(
    remoteVisible: Boolean = false,
    openingArtworkUrl: String? = null,
    openingArtworkThumbhash: String? = null,
    onBackClick: () -> Unit,
    /**
     * Content, file, whether the viewer picked that file's version, audio, subtitle, resume
     * position, and the viewer's choice between the saved copy and the stream when asked.
     */
    onPlayClick: (String, Int?, Boolean, Int?, Int?, Double?, PlaySource?) -> Unit,
    /** A title picked from the "More like this" rail. */
    onSimilarItemClick: (String) -> Unit,
    onEpisodeDetailClick: (String) -> Unit,
    onPersonClick: (String) -> Unit,
    onSeriesClick: (String) -> Unit,
    onSeriesDetailReplace: (String, Int, String?) -> Unit,
    /** The page of an audiobook or ebook gives way to its book's, on that edition. */
    onBookReplace: (bookId: String, editionId: String) -> Unit = { _, _ -> },
    /** A series opened for this episode cannot load; show the episode instead. */
    onEpisodeFallback: (String) -> Unit = {},
    /** False once this page fell back from its series, so it does not redirect there again. */
    allowSeriesRedirect: Boolean = true,
    onAudiobookPlayClick: (contentId: String, fileId: Int?, fromStart: Boolean, startPosition: Double?) -> Unit = { _, _, _, _ -> },
    onBookReadClick: (String, Int?) -> Unit = { _, _ -> },
    /** The route's library, staged with a Watch Party item. */
    libraryId: Int? = null,
    /** Host a Watch Party with this item (opens the hub). */
    onWatchParty: (WatchPartyItem) -> Unit = {},
    /** The host switched a playing party to an item from this page. */
    onPartySelected: (RoomSnapshot) -> Unit = {},
    // Auto-presents the cast remote after "Play on device" launches, mirroring
    // Apple's playOnTV: the connect/handoff handshake renders in the remote.
    onOpenCastRemote: () -> Unit = {},
    // Plays the first pick of a shuffle started from the series overflow menu.
    onShuffleStarted: (org.siloserver.silo.model.shuffle.Shuffle) -> Unit = {},
    /** Opens a box set's page from a movie's box set row. */
    onBoxSetClick: (boxSetId: String, libraryId: String) -> Unit = { _, _ -> },
    /** Opens a movie from a box set row, scoped to the box set's library. */
    onBoxSetMovieClick: (contentId: String, libraryId: String) -> Unit,
    /** Opens a collection from the collections row. */
    onCollectionClick: (org.siloserver.silo.model.section.SectionCollectionCard) -> Unit = {},
    /**
     * Opens a title from a collection's preview, with no library: a
     * collection's titles can live in other libraries, as on its own page.
     */
    onCollectionItemClick: (contentId: String) -> Unit = {},
    viewModel: ItemDetailViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsState()
    DetailThemeMusic(koinInject<ThemeMusicService>(), rememberDetailThemes(state).takeUnless { remoteVisible })
    val shuffleLauncher = org.siloserver.silo.android.ui.screens.shuffle.rememberShuffleLauncher(onShuffleStarted)
    val seriesRedirect = remember(state.detail, allowSeriesRedirect) {
        state.detail?.takeIf { allowSeriesRedirect }?.let(::seriesDetailRedirect)
    }
    var seriesRedirectFailed by rememberSaveable(state.detail?.contentId) { mutableStateOf(false) }
    LaunchedEffect(seriesRedirect) {
        val redirect = seriesRedirect ?: return@LaunchedEffect
        if (seriesRedirectFailed) return@LaunchedEffect
        if (viewModel.hasSeriesDetailForRedirect(redirect.seriesContentId)) {
            onSeriesDetailReplace(redirect.seriesContentId, redirect.seasonNumber, redirect.episodeContentId)
        } else {
            // Keep the original detail usable if its parent cannot be opened.
            seriesRedirectFailed = true
        }
    }
    val bookRedirect = remember(state.detail) { state.detail?.takeUnless { state.isProvisional }?.let(::bookRedirect) }
    // Asked once. Without its book the edition keeps its own page, as offline
    // for a download made before there were books.
    var bookRedirectFailed by rememberSaveable(state.detail?.contentId) { mutableStateOf(false) }
    LaunchedEffect(bookRedirect) {
        val redirect = bookRedirect ?: return@LaunchedEffect
        if (bookRedirectFailed) return@LaunchedEffect
        if (viewModel.hasBookForRedirect(redirect.bookId, redirect.editionId)) {
            onBookReplace(redirect.bookId, redirect.editionId)
        } else {
            bookRedirectFailed = true
        }
    }
    LaunchedEffect(state.episodeFallbackContentId) {
        state.episodeFallbackContentId?.let(onEpisodeFallback)
    }
    val siloCastController: SiloCastController = koinInject()
    val siloCastState by siloCastController.state.collectAsState()
    val accessSignals: AccessChangeSignals = koinInject()
    val identities: IdentityTransitionBarrier = koinInject()
    val accessRevision = accessSignals.revision.collectAsState().value
    val generation = identities.generation.collectAsState().value
    // Discard both an unfinished lookup and an open launch picker when their
    // title, viewer or access policy changes.
    var tvAction by remember(state.detail?.contentId, generation, accessRevision) {
        mutableStateOf<DetailTvAction?>(null)
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    // A lookup that a tap started may only play for the viewer and access it began with, on screen.
    fun mayStillPlay() = identities.generation.value == generation &&
        accessSignals.revision.value == accessRevision &&
        lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    val remoteStatus = siloCastState.engagedStatus()

    @Composable
    fun playingOn(tv: SiloCastTarget): String {
        val rooms = siloCastState.playbackState?.sessionId?.let { koinInject<RemoteDevices>().activeRooms(it).firstOrNull() }
        return stringResourceWithNames(CommonR.string.cast_playingOn, rooms?.names() ?: tv.pickerTitle)
    }

    LaunchedEffect(state.selectedEpisodeContentId) {
        if (state.selectedEpisodeContentId != null) viewModel.ensureSelectedEpisodeDetailLoaded()
    }
    val context = LocalContext.current
    val strings = LocalResources.current
    // D5: while this device is in a Watch Party, detail Play, extras, and
    // audiobook play ask to leave the party first (the player is shared).
    val soloGuard = rememberWatchPartySoloGuard()
    val reachability: ServerReachabilityMonitor = koinInject()
    val findDownload = rememberDownloadLookup()
    val playScope = rememberCoroutineScope()
    var downloadLookup by remember { mutableStateOf<Job?>(null) }
    // Dropped, like tvAction, when the title, viewer or access policy changes.
    var downloadedPlayChoice by remember(state.detail?.contentId, generation, accessRevision) {
        mutableStateOf<DownloadedPlayChoice?>(null)
    }
    fun guardedPlay(
        contentId: String,
        fileId: Int?,
        versionChosen: Boolean,
        audio: Int?,
        subtitle: Int?,
        resume: Double? = null,
        fromBeginning: Boolean = false,
    ) {
        val castAtTap = siloCastController.state.value
        soloGuard.run {
            val video = state.detail?.let { it.contentId == contentId && it.canPlayDirectlyOnTv } == true ||
                state.episodes.any { it.contentId == contentId } ||
                state.episodesBySeason.values.any { season -> season.any { it.contentId == contentId } }
            if (video && castAtTap.hasActiveSession) {
                // Zero can also mean the page's saved position was on another
                // cut. Only an explicit Start Over overrides a fresh TV resume.
                tvAction = DetailTvAction.Play(contentId, fromBeginning, castAtTap.connectedTarget?.deviceId)
            } else {
                tvAction = null
                val start = if (fromBeginning) 0.0 else resume
                fun play(source: PlaySource? = null) =
                    onPlayClick(contentId, fileId, versionChosen, audio, subtitle, start, source)
                // A connected TV can't read this device's download, and with the
                // server down the saved copy is the only choice.
                if (castAtTap.connectedTarget != null || !reachability.state.value.canUseServer) {
                    play()
                } else if (downloadLookup?.isActive != true) {
                    downloadLookup = playScope.launch {
                        val download = findDownload(contentId, fileId)
                        if (!mayStillPlay()) return@launch
                        if (download == null) {
                            play()
                        } else {
                            downloadedPlayChoice = DownloadedPlayChoice(
                                download = download,
                                onPlayDownload = {
                                    // The saved file, which need not be the version on the page.
                                    val sameFile = fileId == null || fileId == download.fileId
                                    onPlayClick(
                                        contentId, download.fileId, false,
                                        audio.takeIf { sameFile }, subtitle.takeIf { sameFile }, start,
                                        PlaySource.Download,
                                    )
                                },
                                onStream = { play(PlaySource.Stream) },
                            )
                        }
                    }
                }
            }
        }
    }
    val audiobookSession = LocalAudiobookSession.current
    /** What the page shows: on a book's, its open edition. */
    val shownDetail = remember(state.detail, state.selectedBookEditionId) {
        state.detail?.let { if (it.isBook) it.bookPage(state.selectedBookEditionId) else it }
    }
    val guardedAudiobookPlay: (String, Int?, Boolean, Double?) -> Unit = { contentId, fileId, fromStart, start ->
        shownDetail?.takeIf { it.contentId == contentId }?.let { book ->
            audiobookSession?.preview = AudiobookPreview(
                contentId = contentId,
                title = AudiobookText.title(book),
                author = book.audiobook?.authorNames,
                coverUrl = book.posterUrl,
                coverThumbhash = book.posterThumbhash,
            )
        }
        soloGuard.run { if (viewModel.stillThere(contentId)) onAudiobookPlayClick(contentId, fileId, fromStart, start) }
    }
    val (partyActions, partyDialogs) = rememberWatchPartyDetailActions(
        onHost = onWatchParty,
        onSelectedWhilePlaying = onPartySelected,
    )

    // Refresh on return (e.g. backing out of the player): the ViewModel loads
    // once in init, so without this the Play button keeps the resume label
    // computed before playback. Fires on every ON_RESUME; no first-entry
    // guard — the composable is recreated on back-stack pop, so any
    // effect-local "skip the first" flag would reset and swallow exactly the
    // resume we care about. refreshOnReturn() no-ops while detail is still
    // null, which covers the initial load.
    // The same quiet refresh when the server reports an access change, so
    // availability, versions, and quality limits follow the new policy; a
    // title the viewer can no longer see shows the unavailable state.
    OnViewerAccessChanged(accessSignals, viewModel.accessChanges) { viewModel.refreshAfterAccessChange() }
    DetailLifecycleEffect(
        onResume = viewModel::onRouteResumed,
        onPause = viewModel::onRoutePaused,
        onSmallVideoEnded = viewModel::onSmallVideoEnded,
    )

    // iOS parity haptic: success/error sensory feedback when a download
    // starts or fails to register (the only haptic iOS mobile has).
    val hapticView = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(Unit) {
        viewModel.downloadStartEvents.collect { started ->
            if (started) Toast.makeText(context, CommonR.string.downloads_action_started, Toast.LENGTH_SHORT).show()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                hapticView.performHapticFeedback(
                    if (started) {
                        android.view.HapticFeedbackConstants.CONFIRM
                    } else {
                        android.view.HapticFeedbackConstants.REJECT
                    },
                )
            } else {
                hapticView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.downloadFailureMessages.collect { failure ->
            Toast.makeText(context, failure.text(context), Toast.LENGTH_LONG).show()
        }
    }

    val downloadStorage: DownloadStorage = koinInject()
    val downloadWaits by koinInject<DownloadWaitReasons>().byId.collectAsStateWithLifecycle()
    val serverRegistry: ServerRegistry = koinInject()
    // The auto-version PREVIEW must name the version playback will actually
    // pick, which depends on the preferred quality for the current network
    // (the cellular one on mobile data or a metered network, as
    // MobileVideoPlaybackStarter picks it). Read it so the Video/Audio/Subtitle
    // rows describe the real file rather than defaulting to versions[0].
    val playerSettingsStore: PlayerSettingsStore = koinInject()
    val playbackNetwork: PlaybackNetworkEvidenceProvider = koinInject()
    val preferredQuality by remember(playerSettingsStore, playbackNetwork) {
        playerSettingsStore.networkPreferredQualityFlow(playbackNetwork.updates)
    }.collectAsState(initial = null)
    LaunchedEffect(preferredQuality) { viewModel.onPreferredQualityChanged(preferredQuality) }
    // The subtitle preferences the Subtitles row previews Auto from. A page
    // opened from a link has no header that already loaded the profile.
    val activeProfileStore: ActiveProfileStore = koinInject()
    val activeProfile by activeProfileStore.activeProfile.collectAsState()
    LaunchedEffect(activeProfileStore) { activeProfileStore.refresh() }
    (tvAction as? DetailTvAction.Play)?.let { play ->
        val catalog: CatalogRepository = koinInject()
        LaunchedEffect(play) {
            val request = catalog.detailTvLaunch(play, state, libraryId, preferredQuality)
            if (tvAction != play) return@LaunchedEffect
            tvAction = null
            if (!mayStillPlay()) return@LaunchedEffect
            when {
                request == null -> {
                    Toast.makeText(context, CommonR.string.player_error_playbackUnavailable, Toast.LENGTH_LONG).show()
                    viewModel.refreshAfterAccessChange()
                }
                // A connection made during the lookup does not authorize playback on that TV.
                play.targetDeviceId != null &&
                    siloCastController.launchOnConnectedTarget(request.playback, play.targetDeviceId) -> onOpenCastRemote()
                else -> tvAction = DetailTvAction.Pick(request)
            }
        }
    }
    // Server capability gates which quality presets the picker may offer
    // (issue #20 GAP 4). Until it loads (or if the fetch fails) we optimistically
    // offer every preset; the server still rejects a disallowed quality.
    val downloadCapability by viewModel.downloadCapability.collectAsState()
    val allowedVideoQualities = downloadCapability?.allowedQualities()
        ?: DownloadQuality.entries.toList()
    var pendingCancelDownloadAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingLargeDownload by remember { mutableStateOf<LargeDownload?>(null) }
    val savedDownloadQuality by playerSettingsStore.defaultDownloadQualityFlow
        .collectAsState(initial = DownloadQuality.Original.wire)
    /** The Download Options sheet on screen, if any. */
    var downloadOptions by remember(state.detail?.contentId) { mutableStateOf<DownloadOptionsRequest?>(null) }
    var pendingDownloadDelete by remember(state.detail?.contentId) { mutableStateOf<DownloadRecord?>(null) }
    val withDownloadPermission = rememberLegacyPublicDownloadPermission()

    fun runDownloadAction(requirePermission: Boolean = true, action: () -> Unit) {
        if (requirePermission) withDownloadPermission(action) else action()
    }

    fun runDownloadQualityAction(
        requirePermission: Boolean = true,
        version: FileVersion,
        options: DownloadOptionsRequest? = null,
        allowedQualities: List<DownloadQuality> = allowedVideoQualities,
        action: (DownloadQuality) -> Unit,
    ) {
        runDownloadAction(requirePermission = requirePermission) {
            // The right can be withdrawn while the storage prompt is up.
            if (!mayStartDownloads(viewModel.downloadCapability.value)) return@runDownloadAction
            val presets = allowedQualities.ifEmpty { listOf(DownloadQuality.Original) }
            if (presets.size <= 1 || options == null) {
                // A single choice (books, or a transcode-disabled account) needs
                // no sheet — download it directly at the only allowed quality,
                // after the size warning the sheet would have shown.
                val quality = presets.first()
                val large = LargeDownload.of(version, quality, downloadStorage.usableSpaceBytes()) { action(quality) }
                if (large != null) pendingLargeDownload = large else action(quality)
            } else {
                downloadOptions = options
            }
        }
    }

    fun runDownloadTap(
        downloadState: DetailDownloadState,
        version: FileVersion,
        directAction: () -> Unit,
        qualityAction: (DownloadQuality) -> Unit,
        options: DownloadOptionsRequest? = null,
        allowedQualities: List<DownloadQuality> = allowedVideoQualities,
    ) {
        when {
            !downloadState.isDownloaded && downloadState.progress == null -> {
                runDownloadQualityAction(
                    requirePermission = true,
                    version = version,
                    options = options,
                    allowedQualities = allowedQualities,
                    action = qualityAction,
                )
            }
            // In flight — the tap cancels, so confirm before discarding
            // the partial download (iOS parity).
            !downloadState.isDownloaded -> {
                pendingCancelDownloadAction = {
                    runDownloadAction(requirePermission = false, action = directAction)
                }
            }
            else -> runDownloadAction(requirePermission = false, action = directAction)
        }
    }

    /** The menu actions for a title's download. Retry With Options asks as [options] does, starting from [version], the one the page shows. */
    fun downloadActions(
        downloadState: DetailDownloadState,
        version: FileVersion,
        title: String,
        episode: ItemDetail? = null,
        allowedQualities: List<DownloadQuality> = allowedVideoQualities,
        options: DownloadOptionsRequest? = null,
    ): DetailDownloadActions? {
        val record = downloadState.record ?: return null
        // A file can hold two episodes. Its download can be saved for the other one, and then only be repeated.
        val savedForThisTitle = record.titleId == (episode ?: shownDetail)?.contentId
        val offersQualities = savedForThisTitle && allowedQualities.size > 1
        return DetailDownloadActions(
            onCancel = { pendingCancelDownloadAction = { viewModel.cancelDownload(record) } },
            onPause = { viewModel.pauseDownload(record) }.takeUnless { downloadWaits[record.id] == DownloadWaitReason.SeriesStorageLimit },
            onResume = { runDownloadAction { viewModel.resumeDownload(record) } },
            onDelete = { pendingDownloadDelete = record },
            onRetry = {
                if (offersQualities) {
                    runDownloadQualityAction(
                        version = version,
                        options = options?.let { asked ->
                            DownloadOptionsRequest(asked.title, asked.source) { picked, quality ->
                                viewModel.retryDownload(record, picked, title, quality, episode)
                            }
                        },
                        allowedQualities = allowedQualities,
                    ) { quality -> viewModel.retryDownload(record, version, title, quality, episode) }
                } else {
                    // Repeating a quality that is no longer allowed would fail every time.
                    val replacement = allowedQualities.singleOrNull()
                        ?.takeIf { savedForThisTitle && it != DownloadQuality.fromWire(record.quality) }
                    runDownloadAction {
                        if (mayStartDownloads(viewModel.downloadCapability.value)) {
                            viewModel.retryDownload(record, version, title, replacement, episode)
                        }
                    }
                }
            },
            retriesWithOptions = offersQualities,
            onRemove = { viewModel.deleteDownload(record) },
        )
    }

    fun localDownloadFor(fileId: Int) =
        downloadStorage.locateLocalMedia(
            serverId = serverRegistry.activeServerId.value ?: DownloadEnqueuer.DEFAULT_SERVER_ID,
            accountId = serverRegistry.activeAccountId.value.orEmpty(),
            profileId = serverRegistry.activeEntry.value?.profileId ?: DownloadEnqueuer.DEFAULT_PROFILE_ID,
            fileId = fileId,
        )

    fun openExternalDownload(version: FileVersion, displayTitle: String) {
        val local = localDownloadFor(version.fileId)
        val target = DownloadOpenTarget.from(
            isComplete = local != null,
            localUri = local?.uriString,
            displayName = local?.displayName ?: version.fileName ?: displayTitle,
            container = version.container,
        )
        if (target == null || !openDownloadTargetInExternalApp(context, target)) {
            Toast.makeText(context, strings.getString(CommonR.string.detail_noAppToOpenFile), Toast.LENGTH_LONG).show()
        }
    }

    val resources = localizedResources()
    val displayDetail = shownDetail?.withSeasonDisplayTitle(resources)
    val detailScroll = remember { DetailScrollState() }
    val ratingEditor = remember(viewModel) { TitleRatingEditor(owner = viewModel::ratingOwner, save = viewModel::rate) }
    // Leaving the page, for the player too, saves an open rating as Done does.
    DisposableEffect(ratingEditor) { onDispose(ratingEditor::commit) }
    val titleRating = displayDetail?.takeIf { it.takesRating }?.let {
        TitleRating(
            saved = RatingScore.of(state.userRating),
            isSaving = state.isSavingRating,
            isWatched = it.userData?.played == true,
            editor = ratingEditor,
        )
    }
    val chromeGlass = rememberHazeState()
    Box(modifier = modifier.fillMaxSize().savesRatingOnOutsideTap(ratingEditor)) {
        Box(
            Modifier
                .fillMaxSize()
                .hazeSource(chromeGlass)
                .background(MaterialTheme.colorScheme.background),
        ) {
        CompositionLocalProvider(
            LocalDetailScrollState provides detailScroll,
            LocalTitleRating provides titleRating,
            LocalDetailActionsReady provides !state.isProvisional,
        ) {
        // Only the initial branch change dissolves; metadata refreshes keep
        // the current detail mounted. Loading shares the loaded hero frame.
        val loadedBranch = when {
            // A pending series redirect is about to replace this page's content
            // with the parent series. Hold the skeleton rather than dissolving
            // into a season or episode detail that is on its way out.
            seriesRedirect != null && !seriesRedirectFailed -> "loading"
            bookRedirect != null && !bookRedirectFailed -> "loading"
            // Likewise while a series that cannot load hands over to its episode.
            state.episodeFallbackContentId != null -> "loading"
            state.detail != null -> "detail"
            state.error != null -> "error"
            else -> "loading"
        }
        Crossfade(
            targetState = loadedBranch,
            animationSpec = tween(durationMillis = 180),
            label = "detailBranch",
        ) { branch ->
        when {
            branch == "loading" -> {
                DetailLoadingSkeleton(
                    artworkUrl = openingArtworkUrl,
                    artworkThumbhash = openingArtworkThumbhash,
                    landscapeHero = true,
                )
            }

            branch == "error" -> {
                ErrorView(
                    message = state.error?.text() ?: stringResource(CommonR.string.status_errorGeneric),
                    onRetry = { viewModel.loadDetail() },
                )
            }

            else -> {
                val detail = displayDetail ?: return@Crossfade
                val metadataAiStore: MetadataAiFeatureStore = koinInject()
                val metadataAiStatus by metadataAiStore.status.collectAsState()
                val translationPhase by viewModel.translationPhase.collectAsState()
                val translatingSeasonContentId by viewModel.translatingSeasonContentId.collectAsState()
                // `auto` on-view mode fires once per (content, language); the
                // controller latches so recompositions can't re-queue jobs. Leaving
                // the page stops a translation, so coming back asks again.
                LaunchedEffect(detail.contentId, detail.pendingTranslationLanguage, metadataAiStatus.onView) {
                    if (metadataAiStatus.onView == MetadataAiOnView.Auto &&
                        detail.pendingTranslationLanguage != null
                    ) {
                        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                            viewModel.translateDescription(auto = true)
                        }
                    }
                }
                // The series page lists the selected season's episodes inline;
                // the season's job fills any episode description still missing.
                val pendingEpisodeLanguage = state.episodes
                    .filter { it.seasonNumber == state.selectedSeasonNumber }
                    .pendingEpisodeTranslationLanguage()
                LaunchedEffect(
                    detail.contentId,
                    state.selectedSeasonNumber,
                    state.seasons.isNotEmpty(),
                    pendingEpisodeLanguage,
                    metadataAiStatus.onView,
                ) {
                    if (metadataAiStatus.onView == MetadataAiOnView.Auto && pendingEpisodeLanguage != null) {
                        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                            viewModel.translateShownSeasonEpisodes()
                        }
                    }
                }
                val seasonTranslationPhase by viewModel.seasonTranslationPhase.collectAsState()
                val seasonTranslationContentId by viewModel.seasonTranslationContentId.collectAsState()
                val shownSeasonContentId = state.seasons
                    .firstOrNull { it.seasonNumber == state.selectedSeasonNumber }
                    ?.contentId
                val translationOffer = descriptionTranslationOffer(
                    mode = metadataAiStatus.onView,
                    item = translationPhase.takeIf { detail.pendingTranslationLanguage != null },
                    season = when {
                        detail.type != "series" || pendingEpisodeLanguage == null -> null
                        seasonTranslationContentId == shownSeasonContentId -> seasonTranslationPhase
                        else -> DescriptionTranslationPhase.Idle
                    },
                )
                val showsMachineTranslated = translationOffer != DescriptionTranslationPhase.Translating &&
                    hasMachineTranslatedOverview(detail.machineTranslatedFields) && !detail.overview.isNullOrBlank()
                val translationSlot: (@Composable () -> Unit)? = if (translationOffer != null || showsMachineTranslated) {
                    {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (showsMachineTranslated) DetailMachineTranslatedLabel()
                            translationOffer?.let {
                                DescriptionTranslationSection(phase = it, onTranslate = viewModel::translateDescriptions)
                            }
                        }
                    }
                } else {
                    null
                }
                val bookListState = rememberDetailListState()
                val bookEditions = remember(state.detail, detail.contentId) {
                    state.detail?.takeIf { it.isBook }?.let { book ->
                        val open = book.edition(detail.contentId)
                        BookPageEditions(
                            editions = book.book?.editions.orEmpty(),
                            selectedId = detail.contentId,
                            otherFormat = open?.let(book::otherFormat),
                            coverAspectRatio = if (book.hasSquareBookCover) 1f else PosterArtworkAspectRatio,
                            onSelect = viewModel::selectBookEdition,
                            onOpenOtherFormat = { other ->
                                if (other.isEbook) {
                                    // A file the reader can't open is saved and opened from its own page.
                                    val file = chooseEbookVersion(book.asEdition(other).versions, requestedFileId = null)
                                    if (file == null) viewModel.selectBookEdition(other.contentId)
                                    else if (viewModel.stillThere(other.contentId)) onBookReadClick(other.contentId, file.fileId)
                                } else {
                                    guardedAudiobookPlay(other.contentId, null, false, null)
                                }
                            },
                        )
                    }
                }
                /** What a download on this page saves: a book's open edition, else the page's own title. */
                val downloadItem = detail.takeIf { bookEditions != null }
                val toggleFinished = {
                    if (bookEditions?.editions.isNullOrEmpty()) viewModel.toggleWatched() else viewModel.toggleEditionFinished(detail.contentId)
                }
                val effectiveSelectedVersionIndex = if (state.hasExplicitVersionSelection) {
                    state.selectedVersionIndex
                } else {
                    detail.userData?.lastFileId
                        ?.let { lastFileId ->
                            detail.versions.indexOfFirst { it.fileId == lastFileId }
                                .takeIf { it >= 0 }
                        }
                        ?: state.selectedVersionIndex
                }
                val explicitAudioIndex = state.selectedAudioIndex
                    .takeIf { state.hasExplicitAudioSelection }
                val explicitSubtitleIndex = state.selectedSubtitleIndex
                    .takeIf { state.hasExplicitSubtitleSelection }
                val effectiveAudiobookFileId = detail.versions
                    .getOrNull(effectiveSelectedVersionIndex)
                    ?.fileId

                when {
                    isAudiobookItemType(detail.type) -> {
                        val downloadRecords by viewModel.downloads.collectAsState()
                        val audiobookVersion = effectiveAudiobookFileId
                            ?.let { fileId -> detail.versions.firstOrNull { it.fileId == fileId } }
                            ?: detail.versions.firstOrNull()
                        val audiobookLocalDownload = audiobookVersion?.let { version ->
                            localDownloadFor(version.fileId)
                        }
                        val downloadState = detailDownloadStateFor(
                            version = audiobookVersion,
                            records = downloadRecords,
                            hasLocalMedia = audiobookVersion?.let { audiobookLocalDownload != null },
                        )
                        val downloadOffer = detailDownloadOffer(downloadCapability, downloadState.hasDownload)

                        org.siloserver.silo.android.ui.screens.audiobook.AudiobookDetailContent(
                            detail = detail,
                            book = bookEditions,
                            listState = bookListState,
                            isFavorite = state.isFavorite,
                            isInWatchlist = state.isInWatchlist,
                            selectedFileId = effectiveAudiobookFileId,
                            downloadState = downloadState,
                            downloadActions = audiobookVersion?.let { version ->
                                downloadActions(
                                    downloadState, version, detail.title, episode = downloadItem,
                                    allowedQualities = listOf(DownloadQuality.Original),
                                )
                            },
                            // Resume/Play: no fileId — the player VM resolves
                            // the part from the stored whole-book position.
                            onPlayClick = {
                                guardedAudiobookPlay(detail.contentId, null, false, null)
                            },
                            // Inside the guard, so the book stays paused if the
                            // listener chooses to stay in their Watch Party.
                            onResumeActiveClick = { player ->
                                soloGuard.run {
                                    player.play()
                                    onAudiobookPlayClick(detail.contentId, null, false, null)
                                }
                            },
                            onPlayFromStartClick = {
                                guardedAudiobookPlay(detail.contentId, null, true, null)
                            },
                            // Parts play from a whole-book (global) offset.
                            onPlayFromPositionClick = { startPosition ->
                                guardedAudiobookPlay(detail.contentId, null, false, startPosition)
                            },
                            // Chapters jump to their global start offset.
                            onChapterClick = { chapter ->
                                guardedAudiobookPlay(detail.contentId, null, false, chapter.startSeconds)
                            },
                            onFavoriteClick = { viewModel.toggleFavorite() },
                            onWatchlistClick = { viewModel.toggleWatchlist() },
                            onToggleFinished = { toggleFinished() },
                            onPersonClick = onPersonClick,
                            onItemClick = onSimilarItemClick,
                            translation = translationSlot,
                            downloadOffer = downloadOffer,
                            onDownloadClick = audiobookVersion?.takeIf { downloadOffer != DetailDownloadOffer.Hidden }?.let { version ->
                                {
                                    runDownloadTap(
                                        downloadState = downloadState,
                                        version = version,
                                        directAction = {
                                            viewModel.onDownloadTapped(
                                                version,
                                                detail.title,
                                                forceRedownloadMissingLocal = downloadState.needsLocalRecovery,
                                                episode = downloadItem,
                                            )
                                        },
                                        qualityAction = { quality ->
                                            viewModel.onDownloadTapped(
                                                version,
                                                detail.title,
                                                forceRedownloadMissingLocal = downloadState.needsLocalRecovery,
                                                downloadQuality = quality,
                                                episode = downloadItem,
                                                startOnly = true,
                                            )
                                        },
                                        // Bitrate presets are video-only; audiobooks
                                        // download at Original (no picker). GAP 4.
                                        allowedQualities = listOf(DownloadQuality.Original),
                                    )
                                }
                            },
                        )
                    }

                    isBookLikeItemType(detail.type) -> {
                        val selectedBookVersion = if (state.hasExplicitVersionSelection) {
                            detail.versions.getOrNull(state.selectedVersionIndex)
                        } else {
                            chooseEbookVersion(detail.versions, requestedFileId = detail.userData?.lastFileId)
                                ?: detail.versions.firstOrNull { it.isSupportedEbookVersion() }
                                ?: detail.versions.firstOrNull()
                        }
                        val selectedBookVersionIndex = selectedBookVersion
                            ?.let { version -> detail.versions.indexOfFirst { it.fileId == version.fileId } }
                            ?.takeIf { it >= 0 }
                            ?: 0
                        val selectedBookLocalDownload = selectedBookVersion?.let { version ->
                            localDownloadFor(version.fileId)
                        }
                        val downloadRecords by viewModel.downloads.collectAsState()
                        val downloadState = detailDownloadStateFor(
                            version = selectedBookVersion,
                            records = downloadRecords,
                            hasLocalMedia = selectedBookVersion?.let { selectedBookLocalDownload != null },
                        )
                        val downloadOffer = detailDownloadOffer(downloadCapability, downloadState.hasDownload)

                        val canRead = selectedBookVersion?.isInAppReadableEbookVersion(state.kindleConversionAvailable) == true
                        val startDownload: (() -> Unit)? = selectedBookVersion?.takeIf {
                            downloadOffer == DetailDownloadOffer.Available && it.isSupportedEbookVersion()
                        }?.let { version ->
                            {
                                runDownloadTap(
                                    downloadState = downloadState,
                                    version = version,
                                    directAction = {
                                        viewModel.onDownloadTapped(
                                            version,
                                            detail.title,
                                            forceRedownloadMissingLocal = downloadState.needsLocalRecovery,
                                            episode = downloadItem,
                                        )
                                    },
                                    qualityAction = { quality ->
                                        viewModel.onDownloadTapped(
                                            version,
                                            detail.title,
                                            forceRedownloadMissingLocal = downloadState.needsLocalRecovery,
                                            downloadQuality = quality,
                                            episode = downloadItem,
                                            startOnly = true,
                                        )
                                    },
                                    // eBooks have no bitrate variants — download
                                    // at Original with no picker. GAP 4.
                                    allowedQualities = listOf(DownloadQuality.Original),
                                )
                            }
                        }
                        val openExternally: (() -> Unit)? = selectedBookVersion
                            ?.takeIf { !canRead && downloadState.isDownloaded && selectedBookLocalDownload != null }
                            ?.let { version -> { openExternalDownload(version, detail.title) } }
                        val read: (Int?) -> Unit = { fileId ->
                            if (viewModel.stillThere(detail.contentId)) onBookReadClick(detail.contentId, fileId)
                        }

                        if (bookEditions?.hasChoice == true) EbookEditionContent(
                            detail = detail,
                            book = bookEditions,
                            listState = bookListState,
                            isFavorite = state.isFavorite,
                            isInWatchlist = state.isInWatchlist,
                            selectedVersionIndex = selectedBookVersionIndex,
                            onVersionSelected = { viewModel.selectVersion(it) },
                            canReadSelectedVersion = canRead,
                            downloadState = downloadState,
                            downloadActions = selectedBookVersion?.let { version ->
                                downloadActions(
                                    downloadState, version, detail.title, episode = downloadItem,
                                    allowedQualities = listOf(DownloadQuality.Original),
                                )
                            },
                            downloadOffer = downloadOffer,
                            onDownloadClick = startDownload,
                            onReadClick = read,
                            onOpenExternalClick = openExternally,
                            onFavoriteClick = { viewModel.toggleFavorite() },
                            onWatchlistClick = { viewModel.toggleWatchlist() },
                            onToggleFinished = { toggleFinished() },
                            onPersonClick = onPersonClick,
                            onItemClick = onSimilarItemClick,
                            translation = translationSlot,
                        ) else org.siloserver.silo.android.ui.screens.book.BookDetailContent(
                            detail = detail,
                            isFavorite = state.isFavorite,
                            isInWatchlist = state.isInWatchlist,
                            selectedVersionIndex = selectedBookVersionIndex,
                            onVersionSelected = { viewModel.selectVersion(it) },
                            canReadSelectedVersion = canRead,
                            isDownloaded = downloadState.isDownloaded,
                            downloadProgress = downloadState.progress,
                            onReadClick = read,
                            onFavoriteClick = { viewModel.toggleFavorite() },
                            onWatchlistClick = { viewModel.toggleWatchlist() },
                            // Without an action the book page's own button reads "Download Unavailable".
                            isDownloadLoading = downloadOffer == DetailDownloadOffer.Loading,
                            onDownloadClick = startDownload,
                            onOpenExternalClick = openExternally,
                        )
                    }

                    detail.type == "series" -> {
                        val nextEpisode = state.episodes.firstOrNull { ep ->
                            ep.userData?.played != true
                        } ?: state.episodes.firstOrNull()
                        val nextEpisodeLabel = nextEpisode?.let { ep ->
                            episodeNumberText(resources, ep, detail.episodeLabels)
                        }
                        val episodeDownloadRecords by viewModel.downloads.collectAsState()
                        // Series-level roll-up across ALL seasons (state.allEpisodeFileIds
                        // is loaded in the background): ✓ only when every episode is
                        // downloaded; a partial fraction otherwise.
                        val seriesDownloadState = remember(
                            episodeDownloadRecords,
                            state.allEpisodeFileIds,
                            state.allEpisodeIdsComplete,
                        ) {
                            val ids = state.allEpisodeFileIds
                            if (ids.isEmpty()) {
                                DetailDownloadState()
                            } else {
                                val downloaded = ids.count {
                                    detailDownloadStateForFile(it, episodeDownloadRecords).isDownloaded
                                }
                                // ✓ only when every season loaded AND every episode is
                                // downloaded; otherwise show a partial fraction.
                                val allDone = state.allEpisodeIdsComplete && downloaded == ids.size
                                DetailDownloadState(
                                    isDownloaded = allDone,
                                    phase = if (allDone) DetailDownloadPhase.Downloaded else DetailDownloadPhase.None,
                                    progress = if (!allDone && downloaded > 0) {
                                        downloaded.toFloat() / ids.size
                                    } else {
                                        null
                                    },
                                )
                            }
                        }

                        // Looks up a file per episode, so it runs off the main thread
                        // and only when a download finishes, not on every progress step.
                        val completedFileIds = remember(episodeDownloadRecords) {
                            episodeDownloadRecords.filter { it.statusEnum() == DownloadStatus.Completed }
                                .mapTo(mutableSetOf()) { it.mediaFileId }
                        }
                        val seasonDownloaded by produceState(false, state.episodes, completedFileIds) {
                            value = withContext(Dispatchers.IO) {
                                isSeasonDownloaded(state.episodes, completedFileIds) { localDownloadFor(it) != null }
                            }
                        }

                        // Key the dialog off the SAME source the Resume action uses
                        // below: whenever nextEpisode exists, Resume launches it with
                        // its own progress. Don't fall back to series-level progress
                        // when nextEpisode has none, or the dialog would show a
                        // "stopped at" time that Resume won't honor (both buttons
                        // would start the episode at 0).
                        val seriesResume = nextEpisode?.let { playbackResumePosition(it) }
                        val selectedEpisode = EpisodeRange.rowFor(state.episodes, state.selectedEpisodeContentId)
                        val selectedEpisodeDetail = state.selectedEpisodeDetail?.takeIf { it.contentId == selectedEpisode?.contentId }
                        // Auto resolves like the movie page and playback, so
                        // the version shown is the one Play and Download use.
                        val selectedEpisodeVersions = selectedEpisodeDetail?.versions.orEmpty()
                        val selectedEpisodeVersionIndex = detailDisplayVersionIndex(
                            versions = selectedEpisodeVersions,
                            variants = selectedEpisodeDetail?.playbackVariants.orEmpty(),
                            explicitIndex = state.selectedVersionIndex
                                .coerceIn(0, selectedEpisodeVersions.lastIndex.coerceAtLeast(0))
                                .takeIf { state.hasExplicitVersionSelection },
                            editionId = state.selectedEditionId,
                            userData = selectedEpisode?.userData,
                            preferredQuality = preferredQuality,
                            fallbackIndex = 0,
                        )
                        val selectedEpisodeDisplayed = selectedEpisodeVersions.getOrNull(selectedEpisodeVersionIndex)
                        val selectedEpisodeFileId = detailPlaybackFileId(
                            displayed = selectedEpisodeDisplayed,
                            pinned = state.hasExplicitVersionSelection,
                            tracksPicked = state.hasExplicitAudioSelection || state.pickedSubtitleIndex != null,
                            lastFileId = selectedEpisode?.userData?.lastFileId,
                        )
                        val selectedEpisodeVersion = selectedEpisodeDetail?.versions
                            ?.getOrNull(selectedEpisodeVersionIndex)
                        val episodeDownloadState = selectedEpisodeDetail?.let { episode ->
                            detailDownloadStateForTitle(
                                contentId = episode.contentId,
                                shownFileId = selectedEpisodeVersion?.fileId,
                                records = episodeDownloadRecords,
                                hasLocalMedia = { localDownloadFor(it) != null },
                            )
                        } ?: DetailDownloadState()
                        val downloadOffer = detailDownloadOffer(downloadCapability, episodeDownloadState.hasDownload)
                        val episodeDownloadOptions = selectedEpisodeDetail?.let { episode ->
                            selectedEpisodeVersion?.let { version ->
                                DownloadOptionsRequest(
                                    title = episode.title,
                                    source = DownloadVersions(
                                        versions = selectedEpisodeVersions,
                                        variants = episode.playbackVariants,
                                        userData = selectedEpisode?.userData,
                                        preferredQuality = preferredQuality,
                                        pickedFileId = version.fileId.takeIf { state.hasExplicitVersionSelection },
                                        pickedEditionId = state.selectedEditionId,
                                    ),
                                    onDownload = { picked, quality ->
                                        viewModel.onDownloadTapped(
                                            picked, episode.title,
                                            forceRedownloadMissingLocal = episodeDownloadState.needsLocalRecovery,
                                            downloadQuality = quality,
                                            episode = episode,
                                            startOnly = true,
                                        )
                                    },
                                )
                            }
                        }
                        val selectedEpisodeResume = detailResumePosition(
                            selectedEpisode?.userData, selectedEpisodeDisplayed, selectedEpisodeVersions,
                        )
                        val episodeMatchesEdition = savedPositionMatchesEdition(
                            selectedEpisode?.userData, selectedEpisodeDisplayed, selectedEpisodeVersions,
                        )
                        val activeSeriesResume = if (selectedEpisode != null) {
                            selectedEpisodeResume
                        } else {
                            seriesResume
                        }
                        val seriesTv = siloCastState.playing((selectedEpisode ?: nextEpisode)?.contentId)
                        // An episode enters a party with the edition chosen for it on this page.
                        val episodePartyAction: (EpisodeListItem) -> DetailPartyAction? = { episode ->
                            partyActions.actionFor(
                                WatchPartyItem(
                                    contentId = episode.contentId,
                                    contentType = "episode",
                                    // The party item is sent to the server and shown to
                                    // every member, so its fallback text stays English data.
                                    title = episode.title?.takeIf { it.isNotBlank() }
                                        ?: "Episode ${episode.episodeNumber}",
                                    subtitle = "${detail.title} · " + EpisodeLabel.englishText(
                                        episode.seasonNumber, episode.episodeNumber, detail.episodeLabels, episode.airDate,
                                        EpisodeCodeStyle.Dotted,
                                    ),
                                    posterUrl = detail.posterUrl,
                                    fileId = selectedEpisodeVersion?.fileId
                                        ?.takeIf { episode.contentId == selectedEpisode?.contentId },
                                    libraryId = libraryId,
                                    // The series poster stands in for the episode.
                                    spoilers = WatchPartySpoilers(
                                        unwatchedEpisode = EpisodeSpoilers.isUnwatched(episode.userData),
                                        posterIsEpisodeStill = false,
                                        backdropIsEpisodeStill = false,
                                    ),
                                ),
                            )
                        }
                        val monitor by org.siloserver.silo.android.ui.screens.downloads.seriesMonitorViewModel(detail.contentId)
                            .uiState.collectAsState()
                        var showMonitor by rememberSaveable(detail.contentId) { mutableStateOf(false) }
                        if (showMonitor) {
                            org.siloserver.silo.android.ui.screens.downloads.SeriesMonitorSheet(
                                seriesId = detail.contentId,
                                seriesTitle = detail.title,
                                onDismiss = { showMonitor = false },
                            )
                        }
                        SeriesDetailContent(
                            trailerFetch = state.trailerFetch,
                            onMonitorClick = if (monitor.offersMonitor) {
                                { runDownloadAction { showMonitor = true } }
                            } else {
                                null
                            },
                            monitorBanner = {
                                org.siloserver.silo.android.ui.screens.downloads.SeriesMonitorBanner(
                                    seriesId = detail.contentId,
                                    onOpen = { runDownloadAction { showMonitor = true } },
                                    modifier = Modifier.padding(vertical = 8.dp),
                                )
                            },
                            onFindTrailers = viewModel::findTrailers,
                            onCollectionsChanged = viewModel::refreshCollections,
                            libraryId = libraryId,
                            translatingSeasonContentId = translatingSeasonContentId,
                            translation = translationSlot,
                            detail = detail,
                            similarItems = state.similarItems,
                            collectionsRow = state.collectionsRow,
                            onCollectionClick = onCollectionClick,
                            onCollectionItemClick = { item -> onCollectionItemClick(item.contentId) },
                            seasons = state.seasons,
                            selectedSeasonNumber = state.selectedSeasonNumber,
                            episodes = state.episodes,
                            episodesBySeason = state.episodesBySeason,
                            // A card seed has no episodes yet; show placeholders, not "No episodes".
                            isLoadingEpisodes = state.isLoadingEpisodes ||
                                ((state.isProvisional || state.isLoadingSeasons) && state.episodes.isEmpty()),
                            episodesLoadError = state.seriesLoadError,
                            onRetryEpisodes = viewModel::retrySeriesHierarchy,
                            isFavorite = state.isFavorite,
                            isInWatchlist = state.isInWatchlist,
                            nextEpisodeLabel = nextEpisodeLabel,
                            selectedEpisodeContentId = state.selectedEpisodeContentId,
                            selectedEpisodeDetail = selectedEpisodeDetail?.let(state::withPickedSeriesChoices),
                            isLoadingSelectedEpisodeDetail = state.isLoadingSelectedEpisodeDetail,
                            selectedVersionIndex = selectedEpisodeVersionIndex,
                            isAutoVersion = !state.hasExplicitVersionSelection,
                            preferredQuality = preferredQuality,
                            selectedAudioIndex = state.selectedAudioIndex.takeIf { state.hasExplicitAudioSelection },
                            selectedSubtitleIndex = state.selectedSubtitleIndex.takeIf { state.hasExplicitSubtitleSelection },
                            preferredSubtitleLanguage = state.preferredSubtitleLanguage,
                            activeProfile = selectedEpisodeDetail?.let { state.autoSubtitleProfile(it, activeProfile) },
                            onVersionSelected = { index ->
                                if (index == null) viewModel.selectAutoVersion() else viewModel.selectVersion(index)
                            },
                            onEditionSelected = viewModel::selectEdition,
                            onAudioSelected = { index ->
                                if (index == null) {
                                    viewModel.selectAutoAudioTrack()
                                } else {
                                    viewModel.selectAudioTrack(index, selectedEpisodeVersion)
                                }
                            },
                            onSubtitleSelected = { index ->
                                if (index == null) {
                                    viewModel.selectAutoSubtitle()
                                } else {
                                    viewModel.selectSubtitle(index, selectedEpisodeVersion)
                                }
                            },
                            playLabel = seriesTv?.let { playingOn(it) },
                            // Only an episode plays; the player can't open the series itself.
                            onPlayClick = onOpenCastRemote.takeIf { seriesTv != null } ?: selectedEpisode?.let {
                                {
                                    guardedPlay(
                                        it.contentId,
                                        selectedEpisodeFileId,
                                        state.hasExplicitVersionSelection && selectedEpisodeFileId != null,
                                        state.selectedAudioIndex.takeIf { state.hasExplicitAudioSelection },
                                        state.pickedSubtitleIndex,
                                        if (episodeMatchesEdition) selectedEpisodeResume else 0.0,
                                    )
                                }
                            } ?: nextEpisode?.let {
                                { guardedPlay(it.contentId, null, false, null, null, playbackResumePosition(it)) }
                            },
                            primaryProgress = if (seriesTv != null) null else resumeFraction(
                                activeSeriesResume,
                                when {
                                    selectedEpisode != null -> selectedEpisode.userData?.durationSeconds
                                    else -> nextEpisode?.userData?.durationSeconds
                                },
                            ),
                            onPlayFromBeginning = activeSeriesResume?.takeIf { seriesTv == null }?.let {
                                {
                                    selectedEpisode?.let { ep ->
                                        guardedPlay(
                                            ep.contentId,
                                            selectedEpisodeFileId,
                                            state.hasExplicitVersionSelection && selectedEpisodeFileId != null,
                                            state.selectedAudioIndex.takeIf { state.hasExplicitAudioSelection },
                                            state.pickedSubtitleIndex,
                                            fromBeginning = true,
                                        )
                                    } ?: nextEpisode?.let { ep ->
                                        guardedPlay(ep.contentId, null, false, null, null, fromBeginning = true)
                                    }
                                }
                            },
                            resumeStoppedAtLabel = activeSeriesResume?.let { formatResumeStoppedAt(it) },
                            onEpisodePlayClick = { contentId, resumePositionSeconds ->
                                guardedPlay(contentId, null, false, null, null, resumePositionSeconds)
                            },
                            onEpisodePlayFromBeginning = { contentId ->
                                guardedPlay(contentId, null, false, null, null, fromBeginning = true)
                            },
                            onEpisodeDetailClick = { viewModel.selectSeriesEpisode(it) },
                            onEpisodeWatchedChange = { episodeContentId, watched ->
                                viewModel.setEpisodeWatched(episodeContentId, watched)
                            },
                            onSeasonSelected = { viewModel.selectSeason(it) },
                            onUnavailableSeasonSelected = { viewModel.selectSeason(it, unavailable = true) },
                            onUnavailableSeasonsSettled = viewModel::reconcileUnavailableSelection,
                            onSeasonWatchedChange = { season, watched ->
                                viewModel.setSeasonWatched(season, watched)
                            },
                            onShuffleSeries = if (
                                shuffleLauncher.supports(org.siloserver.silo.model.shuffle.ShuffleScopeKind.SERIES)
                            ) {
                                {
                                    shuffleLauncher.start(
                                        org.siloserver.silo.model.shuffle.ShuffleScopeKind.SERIES,
                                        detail.contentId,
                                    )
                                }
                            } else {
                                null
                            },
                            onShuffleSeason = if (
                                shuffleLauncher.supports(org.siloserver.silo.model.shuffle.ShuffleScopeKind.SEASON)
                            ) {
                                { season ->
                                    shuffleLauncher.start(
                                        org.siloserver.silo.model.shuffle.ShuffleScopeKind.SEASON,
                                        season.contentId,
                                    )
                                }
                            } else {
                                null
                            },
                            onFavoriteClick = { viewModel.toggleFavorite() },
                            onWatchlistClick = { viewModel.toggleWatchlist() },
                            onToggleSeriesWatched = { viewModel.toggleWatched() },
                            onPersonClick = onPersonClick,
                            onSimilarItemClick = onSimilarItemClick,
                            onPlayExtra = { extra ->
                                guardedPlay(extra.contentId, extra.fileId, false, null, null, 0.0)
                            },
                            downloadOffer = downloadOffer,
                            // A saved episode keeps its own control; that doesn't offer the rest of the show.
                            onSeriesDownloadClick = if (!mayStartDownloads(downloadCapability)) null else ({
                                // Series/season batches are Original-only server-side
                                // (501 bulk_quality_unavailable otherwise), so no
                                // quality picker — just start the batch. GAP 3.
                                if (seriesDownloadState.isDownloaded) {
                                    runDownloadAction(requirePermission = false) {
                                        viewModel.onSeriesDownloadTapped()
                                    }
                                } else {
                                    runDownloadAction {
                                        viewModel.onSeriesDownloadTapped()
                                    }
                                }
                            }),
                            seriesDownloadState = seriesDownloadState,
                            onSeasonDownloadClick = if (mayStartDownloads(downloadCapability) && downloadCapability?.seasonDownload == true) {
                                { season ->
                                    runDownloadAction { viewModel.onSeasonDownloadTapped(season.seasonNumber) }
                                }
                            } else {
                                null
                            },
                            isSeasonDownloaded = seasonDownloaded,
                            episodeDownloadState = episodeDownloadState,
                            episodeDownloadActions = selectedEpisodeVersion?.let { version ->
                                downloadActions(episodeDownloadState, version, selectedEpisodeDetail?.title.orEmpty(), selectedEpisodeDetail, options = episodeDownloadOptions)
                            },
                            onEpisodeDownloadClick = selectedEpisodeVersion?.takeIf { downloadOffer != DetailDownloadOffer.Hidden }?.let { version ->
                                selectedEpisodeDetail?.let { episode ->
                                    {
                                        runDownloadTap(
                                            downloadState = episodeDownloadState,
                                            version = version,
                                            directAction = {
                                                viewModel.onDownloadTapped(
                                                    version, episode.title,
                                                    forceRedownloadMissingLocal = episodeDownloadState.needsLocalRecovery,
                                                    episode = episode,
                                                )
                                            },
                                            qualityAction = { quality ->
                                                viewModel.onDownloadTapped(
                                                    version, episode.title,
                                                    forceRedownloadMissingLocal = episodeDownloadState.needsLocalRecovery,
                                                    downloadQuality = quality,
                                                    startOnly = true,
                                                    episode = episode,
                                                )
                                            },
                                            options = episodeDownloadOptions,
                                        )
                                    }
                                }
                            },
                            // A series enters a party through the episode Play
                            // would start: the selected one, else next up.
                            partyAction = (selectedEpisode ?: nextEpisode)?.let(episodePartyAction),
                            episodePartyAction = episodePartyAction,
                        )
                    }

                    else -> {
                        val seriesId = detail.seriesId
                        val seasonNumber = detail.seasonNumber
                        val episodeSeason = if (detail.type == "episode") {
                            state.seasons.firstOrNull { it.seasonNumber == seasonNumber }
                        } else {
                            null
                        }
                        val seasonPosterUrl = episodeSeason?.posterUrl?.takeIf { it.isNotBlank() }
                        // The episode's own season/series poster, when the server sends it.
                        val parentPoster = detail.parentPoster()
                        val portraitArtwork = if (detail.type == "episode") {
                            DetailPortraitArtwork(
                                url = seasonPosterUrl ?: parentPoster?.url ?: state.episodeSeriesPosterUrl,
                                thumbhash = when {
                                    seasonPosterUrl != null -> episodeSeason?.posterThumbhash
                                    parentPoster != null -> parentPoster.thumbhash
                                    else -> state.episodeSeriesPosterThumbhash
                                },
                                reserveSpace = true,
                                isResolved = seasonPosterUrl != null || parentPoster != null ||
                                    state.episodeSeriesPosterResolved,
                            )
                        } else {
                            DetailPortraitArtwork(
                                url = detail.posterUrl,
                                thumbhash = detail.posterThumbhash,
                            )
                        }
                        // Derive download state for the currently-selected
                        // version. Re-reads on every UI emission so the
                        // worker's upsertLocal progress + status transitions
                        // flow through to the DownloadButton.
                        val downloadRecords by viewModel.downloads.collectAsState()
                        // Auto preview must resolve through the SAME shared
                        // selector as playback, not just lastFileId-else-[0] —
                        // otherwise the previewed version (and the audio/subtitle
                        // lists derived from it) can describe a file playback
                        // won't use. TV parity: selectTvDetailDisplayVersion
                        // does the same.
                        val videoDisplayVersionIndex = detailDisplayVersionIndex(
                            versions = detail.versions,
                            variants = detail.playbackVariants,
                            explicitIndex = effectiveSelectedVersionIndex.takeIf { state.hasExplicitVersionSelection },
                            editionId = state.selectedEditionId,
                            userData = detail.userData,
                            preferredQuality = preferredQuality,
                            fallbackIndex = effectiveSelectedVersionIndex,
                        )
                        val selectedVersion = detail.versions.getOrNull(videoDisplayVersionIndex)
                        val playbackFileId = detailPlaybackFileId(
                            displayed = selectedVersion,
                            pinned = state.hasExplicitVersionSelection,
                            tracksPicked = state.hasExplicitAudioSelection || state.pickedSubtitleIndex != null,
                            lastFileId = detail.userData?.lastFileId,
                        )
                        val downloadState = detailDownloadStateForTitle(
                            contentId = detail.contentId,
                            shownFileId = selectedVersion?.fileId,
                            records = downloadRecords,
                            hasLocalMedia = { localDownloadFor(it) != null },
                        )
                        val downloadOffer = detailDownloadOffer(downloadCapability, downloadState.hasDownload)

                        val movieResume = detailResumePosition(detail.userData, selectedVersion, detail.versions)
                        val canChooseDownload = detail.type == "movie" && downloadCapability?.isUsable == true &&
                            selectedVersion != null && downloadState.phase == DetailDownloadPhase.None
                        val movieDownloadOptions = selectedVersion?.let { version ->
                            DownloadOptionsRequest(
                                title = detail.title,
                                source = DownloadVersions(
                                    versions = detail.versions,
                                    variants = detail.playbackVariants,
                                    userData = detail.userData,
                                    preferredQuality = preferredQuality,
                                    pickedFileId = version.fileId.takeIf { state.hasExplicitVersionSelection },
                                    pickedEditionId = state.selectedEditionId,
                                ),
                                onDownload = { picked, quality ->
                                    viewModel.onDownloadTapped(
                                        picked, detail.title,
                                        forceRedownloadMissingLocal = downloadState.needsLocalRecovery,
                                        downloadQuality = quality,
                                        startOnly = true,
                                    )
                                },
                            )
                        }
                        val movieTv = siloCastState.playing(detail.contentId)
                        MovieDetailContent(
                            onDownloadOptions = if (canChooseDownload) ({ downloadOptions = movieDownloadOptions }) else null,
                            trailerFetch = state.trailerFetch,
                            onFindTrailers = viewModel::findTrailers,
                            onCollectionsChanged = viewModel::refreshCollections,
                            translation = translationSlot,
                            detail = state.withPickedSeriesChoices(detail),
                            similarItems = state.similarItems,
                            boxSet = state.boxSet,
                            onOpenBoxSet = { boxSet -> onBoxSetClick(boxSet.id, boxSet.libraryId) },
                            onBoxSetMovieClick = onBoxSetMovieClick,
                            collectionsRow = state.collectionsRow,
                            onCollectionClick = onCollectionClick,
                            onCollectionItemClick = { item -> onCollectionItemClick(item.contentId) },
                            portraitArtwork = portraitArtwork,
                            isFavorite = state.isFavorite,
                            isInWatchlist = state.isInWatchlist,
                            selectedVersionIndex = videoDisplayVersionIndex,
                            isAutoVersion = !state.hasExplicitVersionSelection,
                            preferredQuality = preferredQuality,
                            selectedAudioIndex = explicitAudioIndex,
                            selectedSubtitleIndex = explicitSubtitleIndex,
                            preferredSubtitleLanguage = state.preferredSubtitleLanguage,
                            activeProfile = state.autoSubtitleProfile(detail, activeProfile),
                            playLabel = movieTv?.let { playingOn(it) },
                            onPlayClick = if (movieTv != null) onOpenCastRemote else ({
                                guardedPlay(
                                    detail.contentId,
                                    playbackFileId,
                                    state.hasExplicitVersionSelection && playbackFileId != null,
                                    explicitAudioIndex,
                                    state.pickedSubtitleIndex,
                                    if (savedPositionMatchesEdition(detail.userData, selectedVersion, detail.versions)) movieResume else 0.0,
                                )
                            }),
                            primaryProgress = if (movieTv != null) null else resumeFraction(movieResume, detail.userData?.durationSeconds),
                            onPlayFromBeginning = movieResume?.takeIf { movieTv == null }?.let {
                                {
                                    guardedPlay(
                                        detail.contentId,
                                        playbackFileId,
                                        state.hasExplicitVersionSelection && playbackFileId != null,
                                        explicitAudioIndex,
                                        state.pickedSubtitleIndex,
                                        fromBeginning = true,
                                    )
                                }
                            },
                            resumeStoppedAtLabel = movieResume?.let { formatResumeStoppedAt(it) },
                            onFavoriteClick = { viewModel.toggleFavorite() },
                            onWatchlistClick = { viewModel.toggleWatchlist() },
                            onToggleWatched = { viewModel.toggleWatched() },
                            onVersionSelected = { index ->
                                if (index != null) viewModel.selectVersion(index) else viewModel.selectAutoVersion()
                            },
                            onEditionSelected = viewModel::selectEdition,
                            onAudioSelected = { index ->
                                if (index != null) {
                                    viewModel.selectAudioTrack(index, selectedVersion)
                                } else {
                                    viewModel.selectAutoAudioTrack()
                                }
                            },
                            onSubtitleSelected = { index ->
                                if (index != null) {
                                    viewModel.selectSubtitle(index, selectedVersion)
                                } else {
                                    viewModel.selectAutoSubtitle()
                                }
                            },
                            onPersonClick = onPersonClick,
                            onSimilarItemClick = onSimilarItemClick,
                            onPlayExtra = { extra ->
                                guardedPlay(extra.contentId, extra.fileId, false, null, null, 0.0)
                            },
                            onSeriesClick = seriesId?.let { resolvedSeriesId ->
                                { onSeriesClick(resolvedSeriesId) }
                            },
                            seasons = state.seasons,
                            selectedSeasonNumber = state.selectedSeasonNumber,
                            episodes = state.episodes,
                            episodesBySeason = state.episodesBySeason,
                            isLoadingEpisodes = state.isLoadingEpisodes,
                            episodesLoadError = state.seriesLoadError,
                            onRetryEpisodes = viewModel::retrySeriesHierarchy,
                            onSeasonSelected = { viewModel.selectSeason(it) },
                            onEpisodeDetailClick = onEpisodeDetailClick,
                            onEpisodeWatchedChange = { episodeContentId, watched ->
                                viewModel.setEpisodeWatched(episodeContentId, watched)
                            },
                            downloadState = downloadState,
                            downloadActions = selectedVersion?.let { version ->
                                downloadActions(downloadState, version, detail.title, options = movieDownloadOptions)
                            },
                            downloadOffer = downloadOffer,
                            onDownloadTapped = selectedVersion?.takeIf { downloadOffer != DetailDownloadOffer.Hidden }?.let { v ->
                                {
                                    runDownloadTap(
                                        downloadState = downloadState,
                                        version = v,
                                        directAction = {
                                            viewModel.onDownloadTapped(
                                                v,
                                                detail.title,
                                                forceRedownloadMissingLocal = downloadState.needsLocalRecovery,
                                            )
                                        },
                                        qualityAction = { quality ->
                                            viewModel.onDownloadTapped(
                                                v,
                                                detail.title,
                                                forceRedownloadMissingLocal = downloadState.needsLocalRecovery,
                                                downloadQuality = quality,
                                                startOnly = true,
                                            )
                                        },
                                        options = movieDownloadOptions,
                                    )
                                }
                            },
                            // Movies and episodes stage the displayed edition.
                            partyAction = partyActions.actionFor(
                                detail.takeIf { it.type == "movie" || it.type == "episode" }?.let {
                                    WatchPartyItem(
                                        contentId = detail.contentId,
                                        contentType = detail.type,
                                        title = detail.title,
                                        subtitle = if (detail.type == "episode") {
                                            listOfNotNull(
                                                detail.seriesTitle?.takeIf { value -> value.isNotBlank() },
                                                detail.seasonNumber?.let { season ->
                                                    // Sent to the server for the party: English data.
                                                    detail.episodeNumber?.let { episode ->
                                                        EpisodeLabel.englishText(season, episode, detail.episodeLabels, detail.airDate, EpisodeCodeStyle.Dotted)
                                                    }
                                                },
                                            ).joinToString(" · ").ifBlank { null }
                                        } else {
                                            detail.year.takeIf { year -> year > 0 }?.toString()
                                        },
                                        posterUrl = portraitArtwork.url ?: detail.posterUrl,
                                        fileId = selectedVersion?.fileId,
                                        libraryId = libraryId,
                                        spoilers = WatchPartySpoilers.of(detail).let { spoilers ->
                                            // A season or series poster stands in for an episode's still.
                                            if (portraitArtwork.url != null) spoilers.copy(posterIsEpisodeStill = false) else spoilers
                                        },
                                    )
                                },
                            ),
                        )
                    }
                }
            }
        }

        // An open sheet closes when the server withdraws downloads.
        downloadOptions?.takeIf { mayStartDownloads(downloadCapability) }?.let { request ->
            DownloadOptionsSheet(
                request = request,
                qualities = allowedVideoQualities,
                defaultQuality = downloadCapability.effectiveDefault(DownloadQuality.fromWire(savedDownloadQuality)),
                qualityLabel = { quality -> downloadQualityLabel(quality, downloadCapability) },
                availableBytes = remember { downloadStorage.usableSpaceBytes() },
                onDownload = { version, quality ->
                    downloadOptions = null
                    runDownloadAction {
                        // The right can be withdrawn while the storage prompt is up.
                        if (mayStartDownloads(viewModel.downloadCapability.value)) request.onDownload(version, quality)
                    }
                },
                onDismiss = { downloadOptions = null },
            )
        }

        downloadedPlayChoice?.let { choice ->
            DownloadedPlayChoiceDialog(choice, onDismiss = { downloadedPlayChoice = null })
        }
        WatchPartySoloGuardDialog(soloGuard)
        partyDialogs()

        (tvAction as? DetailTvAction.Pick)?.let { picker ->
            SiloCastTargetPickerSheet(
                launchRequest = picker.request,
                onDismiss = { tvAction = null },
                onLaunched = onOpenCastRemote,
                onOpenRemote = onOpenCastRemote,
                controller = siloCastController,
            )
        }

        pendingLargeDownload?.let { large ->
            LargeDownloadDialog(
                large = large,
                onConfirm = {
                    pendingLargeDownload = null
                    // The right can be withdrawn while the question is up.
                    if (mayStartDownloads(viewModel.downloadCapability.value)) large.start()
                },
                onDismiss = { pendingLargeDownload = null },
            )
        }

        pendingDownloadDelete?.let { record ->
            SiloConfirmDialog(
                title = stringResource(CommonR.string.downloads_bulk_title),
                body = pluralStringResource(CommonR.plurals.downloads_bulk_body, 1, 1),
                confirmLabel = stringResource(CommonR.string.downloads_action_delete),
                onConfirm = {
                    pendingDownloadDelete = null
                    // The mini player can be reading this file: end the book at its place first.
                    if (audiobookSession?.active?.value?.request?.contentId == record.titleId) audiobookSession.stop()
                    viewModel.deleteDownload(record)
                },
                onDismiss = { pendingDownloadDelete = null },
            )
        }

        pendingCancelDownloadAction?.let { confirmAction ->
            SiloConfirmDialog(
                title = stringResource(CommonR.string.detail_cancelDownload_title),
                body = stringResource(CommonR.string.detail_cancelDownload_body),
                confirmLabel = stringResource(CommonR.string.detail_cancelDownload_discard),
                dismissLabel = stringResource(CommonR.string.detail_cancelDownload_keep),
                onConfirm = {
                    pendingCancelDownloadAction = null
                    confirmAction()
                },
                onDismiss = { pendingCancelDownloadAction = null },
            )
        }

        }
        }
        }

        DetailTopChrome(
            glass = chromeGlass,
            // An audiobook's title without the series locator, as its hero shows it.
            title = displayDetail
                ?.let { if (isAudiobookItemType(it.type)) AudiobookText.title(it) else it.title }
                .orEmpty(),
            scroll = detailScroll,
            onBackClick = onBackClick,
            trailing = {
                TopBarGlassButton(
                    glass = chromeGlass,
                    onClick = {
                        val detail = state.detail
                        when {
                            siloCastController.state.value.hasActiveSession -> tvAction = DetailTvAction.Pick()
                            detail != null && detail.canPlayDirectlyOnTv -> soloGuard.run {
                                tvAction = DetailTvAction.Play(detail.contentId)
                            }
                            else -> tvAction = DetailTvAction.Pick()
                        }
                    },
                    // Remote playback needs the fetched detail, not the card.
                    enabled = !state.isProvisional && tvAction !is DetailTvAction.Play,
                    isActive = siloCastState.hasActiveSession,
                    modifier = Modifier
                        .alpha(if (state.isProvisional) DetailActionDisabledAlpha else 1f)
                        .semantics { remoteStatus?.let { stateDescription = it } },
                ) {
                    Icon(
                        imageVector = TvRemoteIcon,
                        contentDescription = stringResource(
                            if (!siloCastState.hasActiveSession && state.detail?.canPlayDirectlyOnTv == true) {
                                CommonR.string.remote_devices_title
                            } else {
                                CommonR.string.detail_remoteControl
                            },
                        ),
                        tint = Color.White,
                    )
                }
            },
        )
        TitleRatingMessages(
            editor = ratingEditor,
            isRated = state.userRating != null,
            failure = state.ratingFailure,
            onFailureShown = viewModel::dismissRatingFailure,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
        )
    }
}
