package org.siloserver.silo.tv.ui.screens.detail

import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.i18n.getStringWithNames
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.components.DescriptionTranslationAnnouncer
import org.siloserver.silo.common.ui.withSeasonDisplayTitle
import org.siloserver.silo.common.i18n.text
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import org.siloserver.silo.common.episodegaps.EpisodeGapRail
import org.siloserver.silo.common.episodegaps.rememberEpisodeGapRail
import org.siloserver.silo.common.episodegaps.rememberEpisodeGapsController
import org.siloserver.silo.common.episodegaps.rememberSeasonPicker
import org.siloserver.silo.common.episodegaps.SeasonPickerModel
import org.siloserver.silo.model.catalog.EpisodeRailEntry
import org.siloserver.silo.model.catalog.SeasonPickerEntry
import org.siloserver.silo.model.catalog.SeasonPicker
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.HeartBroken
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.RemoveDone
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.model.catalog.seriesHeroBackdrop
import org.siloserver.silo.common.ui.OnViewerAccessChanged
import org.siloserver.silo.network.AccessChangeSignals
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.audiobook.AudioPlaybackTrack
import org.siloserver.silo.audiobook.AudiobookTimeline
import org.siloserver.silo.audiobook.buildAudiobookTimeline
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.ui.detailResumePosition
import org.siloserver.silo.common.ui.movieDirectorCredit
import org.siloserver.silo.common.ui.resumeFraction
import org.siloserver.silo.common.ui.savedPositionMatchesEdition
import org.siloserver.silo.common.ui.openYoutubeTrailer
import org.siloserver.silo.metadata.DescriptionTranslationPhase
import org.siloserver.silo.metadata.descriptionTranslationOffer
import org.siloserver.silo.model.catalog.isEpisodeDescriptionTranslating
import org.siloserver.silo.model.catalog.hasMachineTranslatedOverview
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.pendingEpisodeTranslationLanguage
import org.siloserver.silo.model.audiobook.AudiobookNarration
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.RatingScore
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.takesRating
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.model.catalog.editionName
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.common.ui.seasonLabel
import org.siloserver.silo.model.catalog.selectedMediaRuntimeMinutes
import org.siloserver.silo.model.catalog.titleRatings
import org.siloserver.silo.model.catalog.trailerRailEntries
import org.siloserver.silo.model.ebook.MediaRelatedItem
import org.siloserver.silo.model.feature.MetadataAiFeatureStore
import org.siloserver.silo.model.metadata.MetadataAiOnView
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.settings.EpisodeSpoilerPrefs
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.tv.ui.navigation.TvSubtitleLaunchSelection
import org.siloserver.silo.tv.ui.navigation.explicitTvSubtitleLaunchSelection
import org.siloserver.silo.tv.ui.components.TvDialogOption
import org.siloserver.silo.tv.ui.components.TvErrorScreen
import org.siloserver.silo.tv.ui.components.TvHeroActionPill
import org.siloserver.silo.tv.ui.components.TvHeroFactToken
import org.siloserver.silo.tv.ui.components.TvLoadingScreen
import org.siloserver.silo.tv.ui.components.TvMediaRow
import org.siloserver.silo.tv.ui.components.TvOptionDialog
import org.siloserver.silo.tv.ui.components.TvPillVariant
import org.siloserver.silo.tv.ui.components.TvPrimaryPillButton
import org.siloserver.silo.tv.ui.components.TvRowStyle
import org.siloserver.silo.tv.ui.components.TvSquareToggleButton
import org.siloserver.silo.tv.ui.components.rememberAmbientBackdropTintState
import org.siloserver.silo.tv.ui.focus.TvObservedFocusResult
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.audiobook.formatAudiobookTime
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyDetailEffects
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyPlayGuardDialog
import org.siloserver.silo.tv.ui.screens.watchparty.rememberTvWatchPartyDetailEntry
import org.siloserver.silo.tv.ui.screens.watchparty.rememberTvWatchPartyDetailOption
import org.siloserver.silo.tv.ui.screens.watchparty.rememberTvWatchPartyPlayGuard
import org.siloserver.silo.tv.ui.screens.watchparty.tvWatchPartyItem
import org.siloserver.silo.watchtogether.WatchPartyDestination
import org.siloserver.silo.tv.ui.theme.Spacing
import org.siloserver.silo.tv.ui.theme.TvSmoothBringIntoViewSpec
import org.siloserver.silo.tv.ui.theme.tvTextGrowth
import org.siloserver.silo.viewmodel.WatchPartySpoilers
import org.siloserver.silo.playback.detailPlaybackFileId
import org.siloserver.silo.playback.detailStartOverFileId
import org.siloserver.silo.common.player.video.startOverAudioIndex
import org.siloserver.silo.common.player.video.startOverSubtitleIndex
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.audiobook.AudiobookText
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeCodeStyle

internal data class TvSeriesDetailRedirect(
    val seriesContentId: String,
    val seasonNumber: Int,
    val episodeContentId: String?,
)

/**
 * Maps a standalone season or episode detail onto the combined Series page.
 * Incomplete hierarchy data deliberately returns null so the existing detail
 * remains available as a resilient fallback.
 */
internal fun tvSeriesDetailRedirect(detail: ItemDetail): TvSeriesDetailRedirect? {
    val type = detail.type.trim().lowercase()
    if (type != "season" && type != "episode") return null

    val seriesContentId = detail.seriesId
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it != detail.contentId }
        ?: return null
    val seasonNumber = detail.seasonNumber ?: return null

    return TvSeriesDetailRedirect(
        seriesContentId = seriesContentId,
        seasonNumber = seasonNumber,
        episodeContentId = detail.contentId.takeIf { type == "episode" },
    )
}

internal fun ItemDetail?.isMatchingSeriesDetail(expectedContentId: String): Boolean =
    this != null &&
        type.equals("series", ignoreCase = true) &&
        contentId == expectedContentId

/**
 * The theme set this page plays. A series or season page plays the set its
 * hero episode resolves to (its season's, else its series'), so a season or
 * episode opened on its series page plays what its own page would. While the
 * hero episode's detail loads, the set already playing stands, so switching
 * seasons never fades the theme out and back in; if it cannot load, the
 * page's own set plays.
 */
@Composable
private fun rememberTvDetailThemes(state: TvItemDetailUiState): org.siloserver.silo.model.catalog.ThemeSelection? {
    val last = remember { arrayOfNulls<org.siloserver.silo.model.catalog.ThemeSelection>(1) }
    val type = state.detail?.type?.lowercase()
    val episode = state.nextUpPlaybackDetail
    val themes = when {
        type != "series" && type != "season" -> state.detail?.themes
        episode != null -> episode.themes ?: state.detail?.themes
        state.nextUpEpisode != null && !state.didLoadNextUpPlaybackDetail -> last[0] ?: state.detail?.themes
        else -> state.detail?.themes
    }
    SideEffect { last[0] = themes }
    return themes
}

@Composable
fun TvItemDetailScreen(
    contentId: String,
    seasonNumber: Int? = null,
    libraryId: Int? = null,
    initialEpisodeContentId: String? = null,
    onPlay: (contentId: String, fileId: Int?, versionChosen: Boolean, audioTrackIndex: Int?, audioPickedThisSession: Boolean, subtitleSelection: TvSubtitleLaunchSelection?, itemType: String?, resumePositionSeconds: Double?) -> Unit,
    onItemDetail: (contentId: String) -> Unit,
    /** A title picked from the Related Movies / Recommended Series rail. */
    onSimilarItemDetail: (contentId: String) -> Unit,
    onItemDetailReplace: (contentId: String) -> Unit = onItemDetail,
    onSeriesDetailReplace: (
        seriesContentId: String,
        seasonNumber: Int,
        episodeContentId: String?,
    ) -> Unit,
    onSeriesClick: (seriesId: String) -> Unit,
    onSeasonClick: (seriesId: String, seasonNumber: Int) -> Unit,
    /** Open a Watch Party screen: the lobby or player, or the hub for null. */
    onWatchParty: (WatchPartyDestination?) -> Unit,
    onOpenPerson: (personId: Long) -> Unit,
    onBack: () -> Unit,
    /** Opens a box set's page from a movie's box set row. */
    onOpenBoxSet: (boxSetId: String, libraryId: String) -> Unit = { _, _ -> },
    /** Opens a movie from a box set row, scoped to the box set's library. */
    onBoxSetMovie: (contentId: String, libraryId: String) -> Unit = { contentId, _ -> onItemDetail(contentId) },
    /** Opens a collection from the collections row, with its library's type (empty for a personal one). */
    onOpenCollection: (org.siloserver.silo.model.section.SectionCollectionCard, libraryType: String) -> Unit = { _, _ -> },
    /**
     * Opens a title from a collection's preview, with no library: a
     * collection's titles can live in other libraries, as on its own page.
     */
    onCollectionItem: (contentId: String) -> Unit = onItemDetail,
    // Plays the first pick of a shuffle started from the More menu.
    onShuffleStarted: (org.siloserver.silo.model.shuffle.Shuffle) -> Unit = {},
    viewModel: TvItemDetailViewModel = koinViewModel(
        key = "item-detail-$contentId-$libraryId-${seasonNumber ?: "default"}-${initialEpisodeContentId ?: "default"}",
        parameters = { parametersOf(contentId, libraryId) },
    ),
) {
    val state by viewModel.uiState.collectAsState()
    org.siloserver.silo.common.thememusic.DetailThemeMusic(
        org.koin.compose.koinInject(),
        rememberTvDetailThemes(state),
    )
    val shuffleLauncher = org.siloserver.silo.common.ui.rememberShuffleLauncher(
        org.koin.compose.koinInject(),
        onShuffleStarted,
    )
    val seriesRedirect = remember(state.detail) {
        state.detail?.let(::tvSeriesDetailRedirect)
    }
    var seriesRedirectFailed by rememberSaveable(
        contentId,
        seriesRedirect?.seriesContentId,
        seriesRedirect?.seasonNumber,
        seriesRedirect?.episodeContentId,
    ) {
        mutableStateOf(false)
    }
    var pendingEntrySeasonNumber by rememberSaveable(contentId, seasonNumber) {
        mutableStateOf(seasonNumber)
    }

    BackHandler(enabled = true) { onBack() }

    // D5: while this TV is in a Watch Party, Play (and extras) first asks to
    // leave the party; leaving is never hidden behind a solo start.
    val watchPartyPlayGuard = rememberTvWatchPartyPlayGuard()
    // Each start says where it came from, and only once it runs: the party can cancel it.
    val guardedOnPlayEpisodeCard: (String, Int?, Boolean, Int?, Boolean, TvSubtitleLaunchSelection?, String?, Double?) -> Unit =
        { playContentId, fileId, versionChosen, audioTrackIndex, audioPicked, subtitleSelection, itemType, resume ->
            watchPartyPlayGuard.requestPlay {
                viewModel.onPlaybackStarted(fromEpisodeCard = true)
                onPlay(playContentId, fileId, versionChosen, audioTrackIndex, audioPicked, subtitleSelection, itemType, resume)
            }
        }
    val guardedOnPlay: (String, Int?, Boolean, Int?, Boolean, TvSubtitleLaunchSelection?, String?, Double?) -> Unit =
        { playContentId, fileId, versionChosen, audioTrackIndex, audioPicked, subtitleSelection, itemType, resume ->
            watchPartyPlayGuard.requestPlay {
                viewModel.onPlaybackStarted(fromEpisodeCard = false)
                onPlay(playContentId, fileId, versionChosen, audioTrackIndex, audioPicked, subtitleSelection, itemType, resume)
            }
        }
    TvWatchPartyPlayGuardDialog(watchPartyPlayGuard)

    LaunchedEffect(seriesRedirect, seriesRedirectFailed) {
        val redirect = seriesRedirect ?: return@LaunchedEffect
        if (seriesRedirectFailed) return@LaunchedEffect

        if (viewModel.hasSeriesDetailForRedirect(redirect.seriesContentId)) {
            onSeriesDetailReplace(
                redirect.seriesContentId,
                redirect.seasonNumber,
                redirect.episodeContentId,
            )
        } else {
            // Match tvOS's defensive behavior: if the parent is unavailable or
            // does not resolve as a Series, keep the standalone page usable.
            seriesRedirectFailed = true
        }
    }

    // Refresh on return (e.g. backing out of the player): the ViewModel loads
    // once in init, so without this the Play button keeps the resume label
    // computed before playback. Fires on every ON_RESUME (like TvHomeScreen);
    // no first-entry guard — the composable is recreated on back-stack pop, so
    // any effect-local "skip the first" flag would reset and swallow exactly
    // the resume we care about. refreshOnReturn() no-ops while detail is still
    // null, which covers the initial load.
    // The same quiet refresh when the server reports an access change, so
    // availability, versions, and quality limits follow the new policy; a
    // title the viewer can no longer see shows the unavailable state.
    OnViewerAccessChanged(koinInject<AccessChangeSignals>(), viewModel.accessChanges) { viewModel.refreshAfterAccessChange() }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        // A return to an episode card runs as the page appears, not once its
        // fade ends, so focus goes straight to the right card. The resume that
        // follows has nothing left to do.
        var returned = viewModel.returnsToEpisodeCard
        if (returned) viewModel.refreshOnReturn()
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> if (returned) returned = false else viewModel.refreshOnReturn()
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> viewModel.onRoutePaused()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(state.detail?.contentId, pendingEntrySeasonNumber, state.seasons) {
        val detail = state.detail ?: return@LaunchedEffect
        val entrySeason = pendingEntrySeasonNumber ?: return@LaunchedEffect
        if (detail.type != "series") {
            pendingEntrySeasonNumber = null
            return@LaunchedEffect
        }
        if (state.selectedSeason == entrySeason) {
            pendingEntrySeasonNumber = null
            return@LaunchedEffect
        }
        // Wait only until the season list resolves, then consume the route hint
        // exactly once. Later focus-driven season changes must never bounce back
        // to the season that originally opened this page.
        if (state.seasons.isEmpty()) return@LaunchedEffect
        pendingEntrySeasonNumber = null
        if (state.seasons.any { it.seasonNumber == entrySeason }) {
            viewModel.onSeasonSelected(entrySeason)
        }
    }

    LaunchedEffect(
        state.detail?.contentId,
        seasonNumber,
        initialEpisodeContentId,
        state.selectedSeason,
        state.episodes,
        state.episodesLoading,
        state.entryEpisodeSelectionApplied,
    ) {
        val detail = state.detail ?: return@LaunchedEffect
        val episodeContentId = initialEpisodeContentId ?: return@LaunchedEffect
        if (detail.type != "series" || state.entryEpisodeSelectionApplied) return@LaunchedEffect
        if (seasonNumber != null && state.selectedSeason != seasonNumber) return@LaunchedEffect
        if (state.episodesLoading || state.episodes.isEmpty()) return@LaunchedEffect
        viewModel.onEntrySeriesEpisodeRequested(episodeContentId)
    }

    when {
        state.isLoading && state.detail == null -> TvLoadingScreen(
            modifier = Modifier.background(MaterialTheme.colorScheme.background),
        )
        state.error != null && state.detail == null -> TvErrorScreen(
            message = state.error!!.text(),
            onRetry = viewModel::loadAll,
            modifier = Modifier.background(MaterialTheme.colorScheme.background),
        )
        seriesRedirect != null && !seriesRedirectFailed -> TvLoadingScreen(
            modifier = Modifier.background(MaterialTheme.colorScheme.background),
        )
        state.detail != null -> TvDetailContent(
            detail = state.detail!!.withSeasonDisplayTitle(localizedResources()),
            state = state,
            initialSeasonNumber = seasonNumber,
            initialEpisodeContentId = initialEpisodeContentId,
            viewModel = viewModel,
            libraryId = libraryId,
            onPlay = guardedOnPlay,
            onPlayEpisodeCard = guardedOnPlayEpisodeCard,
            onItemDetail = onItemDetail,
            onSimilarItemDetail = onSimilarItemDetail,
            onItemDetailReplace = onItemDetailReplace,
            onSeriesClick = onSeriesClick,
            onSeasonClick = onSeasonClick,
            onWatchParty = onWatchParty,
            onOpenPerson = onOpenPerson,
            onOpenBoxSet = onOpenBoxSet,
            onBoxSetMovie = onBoxSetMovie,
            onOpenCollection = onOpenCollection,
            onCollectionItem = onCollectionItem,
            shuffleLauncher = shuffleLauncher,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvDetailContent(
    detail: ItemDetail,
    state: TvItemDetailUiState,
    initialSeasonNumber: Int?,
    initialEpisodeContentId: String?,
    viewModel: TvItemDetailViewModel,
    libraryId: Int?,
    onPlay: (contentId: String, fileId: Int?, versionChosen: Boolean, audioTrackIndex: Int?, audioPickedThisSession: Boolean, subtitleSelection: TvSubtitleLaunchSelection?, itemType: String?, resumePositionSeconds: Double?) -> Unit,
    /** [onPlay] from an episode card of the Series rail, where focus returns to afterwards. */
    onPlayEpisodeCard: (contentId: String, fileId: Int?, versionChosen: Boolean, audioTrackIndex: Int?, audioPickedThisSession: Boolean, subtitleSelection: TvSubtitleLaunchSelection?, itemType: String?, resumePositionSeconds: Double?) -> Unit,
    onItemDetail: (contentId: String) -> Unit,
    onSimilarItemDetail: (contentId: String) -> Unit,
    onItemDetailReplace: (contentId: String) -> Unit,
    onSeriesClick: (seriesId: String) -> Unit,
    onSeasonClick: (seriesId: String, seasonNumber: Int) -> Unit,
    onWatchParty: (WatchPartyDestination?) -> Unit,
    onOpenPerson: (personId: Long) -> Unit,
    onOpenBoxSet: (boxSetId: String, libraryId: String) -> Unit,
    onBoxSetMovie: (contentId: String, libraryId: String) -> Unit,
    onOpenCollection: (org.siloserver.silo.model.section.SectionCollectionCard, libraryType: String) -> Unit,
    onCollectionItem: (contentId: String) -> Unit,
    shuffleLauncher: org.siloserver.silo.common.ui.ShuffleLauncher,
) {
    // Run only on the standalone page, after the series redirect decision.
    // A cache read must not delay the detail request or the redirect.
    if (detail.originalLanguage.isNullOrBlank()) {
        detail.seriesId?.takeIf { it.isNotBlank() }?.let { seriesId ->
            LaunchedEffect(viewModel, seriesId) { viewModel.loadSeriesAudioLanguage(seriesId) }
        }
    }
    val resources = localizedResources()
    val configuration = LocalConfiguration.current
    val playFocus = remember { FocusRequester() }
    val heroActionFocus = remember(detail.contentId) { TvHeroActionFocus(playFocus) }
    val firstCastFocus = remember { FocusRequester() }
    // Focus restore for the cast rail: remembers which cast card pushed the
    // person page so the return trip lands back on it instead of Play.
    // Saveable because the composable is recreated on back-stack pop.
    val castReturnFocus = remember { FocusRequester() }
    var pendingCastFocusIndex by rememberSaveable(detail.contentId) { mutableStateOf(-1) }
    // Flipped by the rail when the launch card genuinely gains focus — the
    // restore loop exits on it instead of re-requesting for a fixed window,
    // which held focus hostage on that card for ~a second after returning.
    val castRestoreFocused = remember { mutableStateOf(false) }
    // Same treatment for More Like This. Returning from a related item only
    // became reachable once item-detail navigation stopped reusing this entry;
    // before that you never came back to this page, so the generic
    // snap-to-hero below was the only outcome that existed.
    //
    // Stores the CONTENT ID, not the list index. After process death the saved
    // index could outlive the list it indexed: the rail reloads over the
    // network, so the index can arrive before the list does, and the reloaded
    // list can come back in a different order — restoring focus to whichever
    // title now happens to sit at that position.
    var pendingSimilarContentId by rememberSaveable(detail.contentId) {
        mutableStateOf<String?>(null)
    }
    // Paired with the id because the id alone is an ABA token: a newer request
    // for the SAME content passes every ownership check the old coroutine
    // makes, letting it clear or override the new one.
    var pendingSimilarGeneration by rememberSaveable(detail.contentId) { mutableStateOf(0) }
    // Which rail the pending id belongs to. The same return serves the box set
    // row (a movie, or [BoxSetExploreAllReturnId] for its Explore all card)
    // and the collections row (a card's return key, see [returnIndex]).
    var pendingReturnRail by rememberSaveable(detail.contentId) { mutableStateOf(TvDetailReturnRail.Similar) }
    val similarReturnFocus = remember { FocusRequester() }
    val similarRestoreFocused = remember { mutableStateOf(false) }
    // Bumped once the target resolves, so the row scrolls its own LazyRow to
    // that card: a card outside the composed window leaves the requester
    // unattached and every retry doomed.
    var similarRestoreRequest by remember { mutableStateOf(0) }
    val trailerEntries = remember(detail.videos, detail.extras) {
        trailerRailEntries(detail)
    }
    // Resolved against the CURRENT list, so it simply stays -1 until the rail
    // has loaded and becomes correct if the order changed.
    val pendingSimilarIndex = pendingSimilarContentId?.let { pendingId ->
        when (pendingReturnRail) {
            TvDetailReturnRail.Trailers -> trailerEntries.indexOfFirst { it.key == pendingId }
            TvDetailReturnRail.Collections ->
                state.collectionsRow?.returnIndex(state.collectionPreviewItems, pendingId) ?: -1
            // Explore all follows the box set's movies.
            TvDetailReturnRail.BoxSet -> if (pendingId == BoxSetExploreAllReturnId) {
                state.boxSetItems.size.takeIf { state.boxSetItems.isNotEmpty() } ?: -1
            } else {
                state.boxSetItems.indexOfFirst { it.contentId == pendingId }
            }
            TvDetailReturnRail.Similar -> state.moreLikeThis.indexOfFirst { it.contentId == pendingId }
        }
    } ?: -1
    fun restoreIndexFor(rail: TvDetailReturnRail) = if (pendingReturnRail == rail) pendingSimilarIndex else -1
    val similarRestoreIndex = restoreIndexFor(TvDetailReturnRail.Similar)
    val boxSetRestoreIndex = restoreIndexFor(TvDetailReturnRail.BoxSet)
    val collectionsRestoreIndex = restoreIndexFor(TvDetailReturnRail.Collections)
    val trailersRestoreIndex = restoreIndexFor(TvDetailReturnRail.Trailers)
    // Records the card a rail opened a page from, so Back lands on it again.
    fun recordReturn(rail: TvDetailReturnRail, returnKey: String) {
        pendingCastFocusIndex = -1
        pendingSimilarGeneration += 1
        pendingReturnRail = rail
        pendingSimilarContentId = returnKey
        similarRestoreFocused.value = false
    }
    // Entering the box set row lands on the movie on screen until the row
    // remembers a card of its own.
    val boxSetCurrentFocus = remember { FocusRequester() }
    val pendingSimilarIndexNow = rememberUpdatedState(pendingSimilarIndex)
    val firstSimilarFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val isAudiobook = isAudiobookItemType(detail.type)
    val isSeriesDetail = detail.type == "series"
    var isShowingSeriesOverview by rememberSaveable(
        detail.contentId,
        initialSeasonNumber,
        initialEpisodeContentId,
    ) {
        mutableStateOf(true)
    }
    // The route's entry (a season, or an entry episode) takes the hero once,
    // and never after the viewer chose Show Series Info. The page re-enters
    // composition on back-stack pop, which restarts these effects, and Show
    // Series Info restores the suggested episode as next up, which can be the
    // entry episode again; neither may switch the hero back.
    var entryHeroApplied by rememberSaveable(
        detail.contentId,
        initialSeasonNumber,
        initialEpisodeContentId,
    ) {
        mutableStateOf(false)
    }
    LaunchedEffect(
        initialSeasonNumber,
        initialEpisodeContentId,
        state.selectedSeason,
        state.episodesLoading,
        state.nextUpEpisode?.seasonNumber,
    ) {
        if (
            !entryHeroApplied &&
            initialSeasonNumber != null &&
            initialEpisodeContentId == null &&
            state.selectedSeason == initialSeasonNumber &&
            !state.episodesLoading &&
            (state.nextUpEpisode == null || state.nextUpEpisode.seasonNumber == initialSeasonNumber)
        ) {
            isShowingSeriesOverview = false
            entryHeroApplied = true
        }
    }
    LaunchedEffect(
        initialEpisodeContentId,
        state.entryEpisodeSelectionApplied,
        state.nextUpEpisode?.contentId,
    ) {
        if (
            !entryHeroApplied &&
            initialEpisodeContentId != null &&
            state.entryEpisodeSelectionApplied &&
            state.nextUpEpisode?.contentId == initialEpisodeContentId
        ) {
            isShowingSeriesOverview = false
            entryHeroApplied = true
        }
    }
    // tvOS treats the season tabs, Episodes and the playback selector as a
    // single fixed first viewport. Supporting rails only begin vertical page
    // movement after focus leaves that complete primary region.
    val seriesPrimaryViewportActive = remember(detail.contentId) { mutableStateOf(false) }
    var seriesPrimaryFocusGeneration by remember(detail.contentId) { mutableStateOf(0) }
    var seriesHeroHeightPx by remember(detail.contentId) { mutableStateOf(0) }
    // Large text makes the hero taller, which pushes the episode rail down. The
    // page rests this much lower while the rail has focus, and at its top while
    // the hero does.
    val seriesTextGrowthPx = if (detail.type == "series") {
        with(LocalDensity.current) { seriesHeroTextGrowth().roundToPx() }
    } else {
        0
    }
    val detailContext = LocalContext.current

    val episodeRailFocus = remember { FocusRequester() }
    val railEpisodeId = rememberUpdatedState(state.nextUpEpisode?.contentId)
    // Flipped by the rail when one of its cards genuinely gains focus.
    val episodeCardFocused = remember { mutableStateOf(false) }

    // Default focus → Play (user-initiated), mirroring Apple's
    // `defaultFocus($playFocused, true, priority: .userInitiated)`. This
    // re-runs whenever the page re-enters composition (fresh load, or
    // returning from the player / a pushed detail): the saved LazyListState
    // may restore the window at the episodes section while focus goes to
    // Play, so snap the window back to the hero first to keep them in sync.
    LaunchedEffect(detail.contentId) {
        // Returning from a person page opened via the cast rail: the saved
        // LazyListState already restores the window at the cast section, so
        // land focus back on the card that opened it instead of snapping to
        // Play. The requester only attaches once the restored rail
        // recomposes — retry across a few frames, then fall back to Play.
        if (pendingCastFocusIndex >= 0) {
            // requestFocus() can report success yet silently roll back when
            // it crosses the rail's enter redirect, so don't trust the return
            // value alone: keep the pending window open (the rail's enter
            // targets the launch card while it is) across the pop transition,
            // re-requesting every couple of frames.
            // Success comes ONLY from the rail's focus callback. Accumulating
            // requestFocus()'s return value defeated the very rollback this
            // loop exists to survive: one transient true skipped the Play
            // fallback even though focus had bounced back off the redirect.
            // This loop was already judging on observed focus, which is why it
            // worked; it just open-coded the pacing. The policy does the same
            // thing, and the two-frame cadence is preserved.
            var restored = requestFocusUntilObserved(
                maxAttempts = CAST_RESTORE_MAX_ATTEMPTS,
                awaitAttempt = {
                    withFrameNanos { }
                    withFrameNanos { }
                },
                requestFocus = castReturnFocus::requestFocus,
                isFocused = { castRestoreFocused.value },
            ) == TvObservedFocusResult.Focused
            // The last attempt's request can land after the loop's final check,
            // so re-read before giving up — otherwise Play immediately steals
            // focus from a restore that actually succeeded.
            if (!restored) restored = castRestoreFocused.value
            pendingCastFocusIndex = -1
            if (restored) {
                // Don't leave the other rail's requester armed.
                pendingSimilarContentId = null
                return@LaunchedEffect
            }
        }
        // A pending More Like This restore is owned by the effect below, which
        // can outlive this one while it waits for the rail to load. It performs
        // the hero fallback itself if the target never turns up.
        if (pendingSimilarContentId != null) return@LaunchedEffect
        // Back from an episode started on its card: focus goes to that card, or
        // to the next one after a finished episode. Until the rail shows the
        // selected episode its entry card is another one, and focusing that
        // would select it. Play takes focus only if this fails.
        if (viewModel.returnsToEpisodeCard) {
            requestReturnFocus(
                isPending = { viewModel.returnsToEpisodeCard && !episodeCardFocused.value },
                isLoading = { viewModel.uiState.value.episodesLoading },
                requestFocus = {
                    if (railEpisodeId.value != null && railEpisodeId.value == viewModel.returnEpisodeId) {
                        runCatching(episodeRailFocus::requestFocus)
                    }
                },
            )
            val viewerMovedOn = !viewModel.returnsToEpisodeCard
            viewModel.onEpisodeCardReturnEnded()
            if (viewerMovedOn || episodeCardFocused.value) return@LaunchedEffect
        }
        listState.scrollToItem(0)
        heroActionFocus.claimPrimary(action = "entry_fallback")
        // Play's initial focus claim can enqueue its own bring-into-view before
        // heroHasFocus observes the node. Let that request settle, then restore
        // the approved top framing (most visible on the compact Series hero).
        withFrameNanos { }
        withFrameNanos { }
        listState.scrollToItem(0)
    }

    // Returning from a related item: land back on the card that opened it
    // rather than snapping to the hero.
    //
    // Keyed on the CONTENT ID alone, deliberately. Keying it on the pending id
    // as well fired this on the way OUT — the moment the click recorded it —
    // so it spun its whole window against a page being navigated away from,
    // cleared the pending id, and left nothing to restore on the way back.
    // Content id only means it runs once per entry to this page, which is
    // exactly when a restore is due.
    LaunchedEffect(detail.contentId) {
        // The exact request this coroutine owns. Every step below re-checks it,
        // because clearing or replacing the pending id does NOT cancel this
        // coroutine — without the token it could keep requesting focus for the
        // rest of its window on behalf of a return nobody is waiting for.
        val ownedContentId = pendingSimilarContentId ?: return@LaunchedEffect
        val ownedGeneration = pendingSimilarGeneration
        fun stillOwned() =
            pendingSimilarContentId == ownedContentId &&
                pendingSimilarGeneration == ownedGeneration

        // Two different waits, on two different clocks.
        //
        // First the DATA. After process death the rail reloads over the network
        // — debounced, then several requests — so the target may not exist yet.
        // Counting frames for that was measuring the wrong thing entirely: a
        // ~120-frame budget is one or two seconds depending on refresh rate,
        // and a load finishing just past it silently became a hero fallback.
        val result = restoreMoreLikeThisFocus(
            awaitTarget = {
                snapshotFlow { pendingSimilarIndexNow.value }.first { it >= 0 }
            },
            stillOwned = ::stillOwned,
            // Once the target exists, ask the row to scroll it into its composed
            // window before focus requests begin.
            onTargetResolved = { similarRestoreRequest += 1 },
            isTargetFocused = { similarRestoreFocused.value },
            // The return value is not evidence: the row's enter redirect can
            // roll an accepted request back. Only its focus callback counts.
            requestTargetFocus = {
                similarReturnFocus.claimFocusOrReport(
                    target = "detail_similar_card",
                    action = "return_restore",
                )
            },
            awaitFocusAttempt = {
                withFrameNanos { }
                withFrameNanos { }
            },
            // Never turned up, or focus kept rolling back — leave the viewer
            // somewhere usable. The policy holds ownership across this
            // suspension and re-checks it before requesting Play focus.
            scrollToFallback = { listState.scrollToItem(0) },
            requestFallbackFocus = {
                heroActionFocus.claimPrimary(action = "similar_restore_fallback")
            },
            dataTimeoutMillis = RESTORE_DATA_TIMEOUT_MS,
            attachmentTimeoutMillis = RESTORE_ATTACH_TIMEOUT_MS,
        )
        if (result != TvSimilarFocusRestoreResult.Revoked && stillOwned()) {
            pendingSimilarContentId = null
        }
    }

    // The series' first viewport rests this far down while a failed season's
    // message pushes the rail past the bottom of the screen.
    var seriesErrorHeightPx by remember(detail.contentId) { mutableStateOf(0) }
    val shownSeriesErrorHeightPx = remember(detail.contentId) { mutableIntStateOf(0) }
    LaunchedEffect(seriesErrorHeightPx) {
        val change = seriesErrorHeightPx - shownSeriesErrorHeightPx.intValue
        shownSeriesErrorHeightPx.intValue = seriesErrorHeightPx
        if (change != 0 && listState.firstVisibleItemIndex == 0) {
            // With large text this can interrupt the scroll down to the rail,
            // so finish that one too instead of adding to where it stopped.
            val distance = if (seriesPrimaryViewportActive.value && seriesTextGrowthPx > 0) {
                seriesErrorHeightPx + seriesTextGrowthPx - listState.firstVisibleItemScrollOffset
            } else {
                change
            }
            listState.animateScrollBy(distance.toFloat(), DetailAnchorScrollSpec)
        }
    }

    val isEpisodicType = detail.type in setOf("series", "season", "episode")
    val showsEpisodeRail = isEpisodicType && state.episodes.isNotEmpty()
    val showsSeasonChips = isEpisodicType && if (isSeriesDetail) {
        true
    } else {
        state.seasons.size > 1
    }
    // Keep the whole Episodes section — and, crucially, the season chips —
    // mounted whenever the series has seasons, so selecting an empty or failed
    // season can't unmount the chips and strand the user (T15). The rail itself
    // reserves its footprint from the first Series frame, before seasons arrive.
    // A failed read alone keeps it too, for its Retry.
    val showsSeasonLoadError = isEpisodicType && state.seasonLoadErrorRes() != null
    val showsEpisodesSection = isEpisodicType &&
        (isSeriesDetail || state.seasons.isNotEmpty() || state.episodes.isNotEmpty() || showsSeasonLoadError)
    // Whether a focusable episode-navigation element (the rail, the season
    // chips or Retry) sits above the cast / similar rails — drives their
    // Up-return-to-hero fallback.
    val hasEpisodeNavAbove = showsEpisodeRail || showsSeasonChips || showsSeasonLoadError
    val showsBoxSetRow = !isAudiobook && detail.type == "movie" && state.boxSet != null && state.boxSetItems.isNotEmpty()
    val showsCastSection = !isAudiobook && detail.cast.isNotEmpty()
    // The collections row: below Cast & Crew on a series page, below the box
    // set row on a movie page (web).
    val collectionsRow = state.collectionsRow.takeIf { !isAudiobook }
    val seriesCollectionsRow = collectionsRow?.takeIf { detail.type == "series" }
    val movieCollectionsRow = collectionsRow?.takeIf { detail.type == "movie" }
    val showsTrailersSection = !isAudiobook && trailerEntries.isNotEmpty()
    val showsSimilarRail = !isAudiobook && detail.type != "episode" && state.moreLikeThis.isNotEmpty()
    val showsDetailsSection = !isAudiobook && remember(detail) { detail.hasTvDetailFacts() }
    // Whole-book timeline stitched from the item's audiobook-part files — the
    // same math the player VM uses. Drives the Parts section (one row per track)
    // and the stitched, globally-offset chapter list. Null when there are no
    // audio parts; single-part books yield a single track (no Parts section).
    val audiobookTimeline = remember(detail.versions, detail.audiobook?.totalDurationSeconds) {
        buildAudiobookTimeline(
            versions = detail.versions,
            serverTotalSeconds = detail.audiobook?.totalDurationSeconds?.toDouble(),
        )
    }
    val audiobookParts = audiobookTimeline?.tracks.orEmpty()
    val audiobookTotalSeconds = AudiobookText.totalDurationSeconds(detail, audiobookTimeline?.totalSeconds)
    // Keyed on the configuration too: the fallback chapter names are catalog text.
    val audiobookChapters = remember(audiobookTimeline, resources, configuration) {
        audiobookDisplayChapters(resources, audiobookTimeline, detail.versions)
    }
    // What the Chapters button opens: chapters, or the parts of a book without any.
    val audiobookPickerEntries = remember(audiobookChapters, audiobookParts, resources, configuration) {
        audiobookChapters.map { TvAudiobookPickerEntry(it.title, it.startSeconds, it.endSeconds) }.ifEmpty {
            audiobookParts.takeIf { it.size > 1 }.orEmpty().mapIndexed { index, part ->
                val version = detail.versions.firstOrNull { it.fileId == part.fileId }
                TvAudiobookPickerEntry(audiobookPartTitle(resources, version, index), part.startOffsetSeconds)
            }
        }
    }
    val audiobookSeries = detail.audiobook?.series
    val audiobookOtherNarrations = detail.audiobook?.otherNarrations.orEmpty()
    val audiobookAlsoByAuthor = detail.audiobook?.related?.alsoByAuthor.orEmpty()
    val audiobookRelated = detail.audiobook?.related?.similar.orEmpty()
    val audiobookFallbackRelated = remember(isAudiobook, audiobookRelated, state.moreLikeThis) {
        if (isAudiobook && audiobookRelated.isEmpty()) {
            state.moreLikeThis.map(::sectionItemToAudiobookRelatedItem)
        } else {
            emptyList()
        }
    }
    val heroSelectedFileId = if (detail.type == "series" || detail.type == "season") {
        state.selectedNextUpFileId
    } else {
        state.selectedFileId
    }
    // The selected season's upcoming and missing episodes in the Series
    // rail. While one of their cards has focus the hero shows it, with its
    // own main button and none of the episode actions.
    // The rail runs on across seasons: every season's gaps sit in its own
    // run, and the neighbours' are read ahead, so moving on from one season
    // meets the next one's leading missing episodes in episode order.
    val selectedSeasonIndex = state.seasons.indexOfFirst { it.seasonNumber == state.selectedSeason }
    // Counts the viewer's explicit picks in the season picker.
    var seasonPicks by remember(detail.contentId) { mutableIntStateOf(0) }
    // Only a Series page can show gaps, so only it starts the gap controller
    // (with its requests probe and date timer). The season picker also lists
    // the seasons the library has none of. One of them selected is a rail of
    // its own: its gap cards, with no episodes.
    val gapsController = if (!isSeriesDetail) null else rememberEpisodeGapsController(detail.contentId, libraryId)
    LaunchedEffect(gapsController, detail.contentId) {
        gapsController?.loadSeasons(detail.contentId)
    }
    val gapsState = gapsController?.state?.collectAsState()?.value
    // Back from another page, this read may no longer list the season still
    // selected: once it answers, such a selection returns to the opening season.
    LaunchedEffect(gapsState?.unavailableSeasonsSettled, gapsState?.unavailableSeasons, state.seasons, state.selectedSeason) {
        if (gapsState?.unavailableSeasonsSettled == true && state.seasons.isNotEmpty()) {
            viewModel.reconcileUnavailableSelection(
                SeasonPicker.listedSeasonNumbers(gapsState.unavailableSeasons),
                openingSeasonNumber = initialSeasonNumber,
            )
        }
    }
    val seasonPicker = rememberSeasonPicker(state.seasons, gapsState?.unavailableSeasons.orEmpty(), resetKey = detail.contentId)
    // The selected season as the picker lists it when the library has none of
    // it: the rail shows its gap cards.
    val selectedUnavailableSeason = if (gapsController == null) null else seasonPicker.season(state.selectedSeason)
    // Nothing to play while such a season is selected. Decided from the library
    // seasons, not the list above: back from another page that list is read
    // again, and until it answers the selection would offer Play.
    val offersPlay = gapsController == null || !SeasonPicker.selectsUnavailableSeason(state.seasons, state.selectedSeason)
    // Such a season's rail is its gap cards alone: it loads until they answer.
    // Back from another page, the list is read again: until it answers, a
    // selected season the library has none of is still loading.
    val awaitsUnavailableSeasonGaps = selectedUnavailableSeason?.let { gapsState?.gapsAnswered(it.contentId) == false } == true ||
        (gapsState?.unavailableSeasonsSettled == false && SeasonPicker.selectsUnavailableSeason(state.seasons, state.selectedSeason))
    val gapRail = if (gapsController == null) null else rememberEpisodeGapRail(
        series = detail,
        season = selectedUnavailableSeason ?: state.seasons.getOrNull(selectedSeasonIndex),
        episodes = if (selectedUnavailableSeason != null) emptyList() else state.carouselEpisodes.ifEmpty { state.episodes },
        episodesLoading = state.episodesLoading,
        libraryId = libraryId,
        controller = gapsController,
        railSeasons = selectedUnavailableSeason?.let(::listOf) ?: state.seasons,
        // The selected season follows focus along the rail; runs stay as the
        // viewer left them until the page's seasons change or the viewer
        // picks a season.
        unfoldResetKey = (state.seasons.map { it.contentId } + listOfNotNull(selectedUnavailableSeason?.contentId)) to seasonPicks,
        prefetch = if (selectedSeasonIndex < 0) emptyList() else
            listOfNotNull(state.seasons.getOrNull(selectedSeasonIndex - 1), state.seasons.getOrNull(selectedSeasonIndex + 1)),
        // Where the rail crosses missing seasons, a marker stands for them.
        missingSeasons = gapsState?.unavailableSeasons.orEmpty(),
    )
    // A gap belongs to its season: picking another season starts on the
    // series or episode hero, not a gap it no longer shows. Focus moving onto
    // another season's gap selects that season too, and keeps its gap hero.
    var focusedGapKey by remember(detail.contentId) { mutableStateOf<String?>(null) }
    val focusedGap = gapRail?.entries?.firstOrNull { it.key == focusedGapKey && it !is EpisodeRailEntry.Episode }
    val gapHero = if (focusedGap != null && gapRail != null) rememberTvGapHero(focusedGap, gapRail, detail.episodeLabels) else null
    val activeSeriesEpisode = state.nextUpEpisode.takeIf {
        isSeriesDetail && !isShowingSeriesOverview
    }
    val activeSeriesPlaybackDetail = state.nextUpPlaybackDetail.takeIf { playbackDetail ->
        activeSeriesEpisode?.contentId == playbackDetail?.contentId
    }
    // A video holding several episodes is listed as its first (the anchor);
    // an episode folded into one is focused only when opened directly.
    val rangeAnchor = activeSeriesEpisode?.takeIf(EpisodeRange::isMultiEpisode)
    val foldedAnchor = activeSeriesEpisode?.takeIf { rangeAnchor == null }?.let { episode ->
        EpisodeRange.anchorOf(state.carouselEpisodes.ifEmpty { state.episodes }, episode.contentId)
    }
    var selectedPartIndex by remember(rangeAnchor?.contentId) { mutableStateOf(0) }
    val heroTitle = activeSeriesEpisode?.let { episode ->
        activeSeriesPlaybackDetail?.title
            ?: episode.title
            ?: resources.getString(CommonR.string.detail_episode, LocaleFormat.integer(episode.episodeNumber))
    } ?: detail.title
    // Spoiler protection: the focused episode's (or an episode page's)
    // description stays hidden until the profile starts it. The rail row's
    // watch state is the one "Mark as Watched" updates, so it wins.
    val spoilerPrefs = LocalEpisodeSpoilerPrefs.current
    val hidesHeroOverview = when {
        activeSeriesEpisode != null -> spoilerPrefs.hidesOverview(
            EpisodeSpoilers.isUnwatched(
                activeSeriesEpisode.userData ?: activeSeriesPlaybackDetail?.userData,
            ),
        )
        detail.type == "episode" -> spoilerPrefs.hidesOverview(EpisodeSpoilers.isUnwatched(detail.userData))
        else -> false
    }
    val heroOverview = if (hidesHeroOverview) {
        null
    } else {
        activeSeriesEpisode?.let { episode ->
            activeSeriesPlaybackDetail?.overview ?: episode.overview
        } ?: detail.overview
    }
    // Episode tabs when the anchor's episodes have different descriptions;
    // spoiler protection hides the description, and the tabs with it.
    val partTabs = EpisodeRange.partTabs(rangeAnchor, hidesHeroOverview, selectedPartIndex)
    val shownPartIndex = partTabs?.selectedIndex ?: 0
    // Past the first tab, a tab shows its own episode's title (or "Episode 5")
    // and description.
    val shownHeroTitle = partTabs?.takeIf { it.selectedIndex > 0 }?.selected?.let { part ->
        part.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: resources.getString(CommonR.string.detail_episode, LocaleFormat.integer(part.episodeNumber))
    } ?: heroTitle
    val shownHeroOverview = if (partTabs != null) partTabs.overview(heroOverview) else heroOverview
    // Always derive the Series credit from the Show itself. Episode focus can
    // replace the synopsis and playback target, but must never make Starring or
    // the controls underneath it jump to a different position.
    val heroCreditText = if (isSeriesDetail) {
        seriesStarringNames(detail)?.let { stringResourceWithNames(CommonR.string.detail_starring, it) }
    } else {
        movieDirectorCredit(detail).takeIf { activeSeriesEpisode == null }
    }
    val heroSourceTokens = activeSeriesEpisode?.let { TvDetailMetadata.seriesEpisodeSourceTokens(resources, it, detail.episodeLabels) }
        ?: TvDetailMetadata.sourceTokens(resources, detail)
    val activeSeriesSelectedVersion = activeSeriesPlaybackDetail?.let { playbackDetail ->
        selectTvDetailDisplayVersion(
            detail = playbackDetail,
            selectedFileId = state.selectedNextUpFileId,
            selectedEditionId = state.selectedEditionId,
            preferredQuality = state.preferredQuality,
        )
    }
    val heroFactsLine = activeSeriesEpisode?.let { episode ->
        TvDetailMetadata.seriesEpisodeFactsLine(
            resources = resources,
            episode = episode,
            runtimeMinutes = activeSeriesPlaybackDetail?.let { playbackDetail ->
                selectedMediaRuntimeMinutes(playbackDetail, activeSeriesSelectedVersion)
            } ?: episode.runtime,
            // The episode's own scores, and none until its detail loads (tvOS heroRatings).
            ratings = activeSeriesPlaybackDetail?.titleRatings().orEmpty(),
            edition = activeSeriesPlaybackDetail?.editionName(activeSeriesSelectedVersion),
        )
    } ?: TvDetailMetadata.factsLine(
        resources = resources,
        detail = detail,
        preferredQuality = state.preferredQuality,
        selectedFileId = heroSelectedFileId,
        selectedEditionId = state.selectedEditionId,
        includePlaybackFormats = false,
        librarySeasons = state.seasons.takeIf { isSeriesDetail }.orEmpty(),
    )
    val ownRatingFacts = RatingScore.of(state.userRating).takeIf { it.isRated && detail.takesRating }
        ?.let { listOf(TvHeroFactToken.OwnRating(it, isSeries = isSeriesDetail, isSaving = state.isSavingRating)) }
        .orEmpty()
    val heroArtwork = resolveTvDetailHeroArtwork(detail, state.nextUpEpisode, spoilerPrefs)
    // Without a backdrop of its own, a series borrows the focused episode's
    // still. A gap has none, and the last episode's would sit under its title.
    val shownHeroArtwork = if (gapHero != null) resolveTvDetailHeroArtwork(detail, null, spoilerPrefs) else heroArtwork
    val detailPageTint = rememberAmbientBackdropTintState()
    LaunchedEffect(heroArtwork.url) {
        detailPageTint.set(item = null, url = heroArtwork.url)
    }
    val pageSurfaceColor = tvDetailPageSurfaceColor(detailPageTint.accent)
    var chaptersDialogOpen by remember(detail.contentId) { mutableStateOf(false) }

    // The first focusable body rail (episode rail, else cast). An Up press from
    // it scrolls back to the hero and returns focus into the action cluster —
    // the Compose analogue of Apple's `focusScope` Up traversal into the hero
    // actions section.
    val returnToHero: () -> Boolean = {
        // A gap hero with no button to act on has nothing to focus: Up leaves
        // the gap and lands on the page's own hero actions instead of staying put.
        if (gapHero != null && gapHero.button?.onClick == null) focusedGapKey = null
        coroutineScope.launch {
            // Land on the hero action the viewer left; otherwise fall back to
            // Play (audiobooks, or the next-up placeholder pill). Focus moves
            // BEFORE the scroll so the highlight travels with the window
            // instead of appearing only after it settles; when the hero has
            // been disposed off-screen the requests fail and we re-focus
            // after the scroll composes it again.
            // runCatching{}.isSuccess was true whenever the call did not THROW,
            // so a requestFocus that returned false still counted as focused —
            // the scroll then ran as though the highlight had already moved.
            // These report the request's own answer.
            val focusedImmediately = heroActionFocus.claim(action = "return_to_top")
            if (focusedImmediately) {
                // Let the focus system enqueue its automatic bring-into-view
                // first, then cancel/replace that scroll with the paced
                // return-to-top anchor.
                withFrameNanos { }
            }
            listState.animateScrollToItemPaced(0)
            if (!focusedImmediately) {
                heroActionFocus.claim(action = "return_to_top_retry")
            }
        }
        true
    }

    val metadataAiStore: MetadataAiFeatureStore = koinInject()
    val metadataAiStatus by metadataAiStore.status.collectAsState()
    val translationPhase by viewModel.translationPhase.collectAsState()
    val translatingSeasonContentId by viewModel.translatingSeasonContentId.collectAsState()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    // `auto` on-view mode fires once per (content, language); the
    // controller latches so recompositions can't re-queue jobs. Leaving the
    // page stops a translation, so coming back asks again.
    LaunchedEffect(detail.contentId, detail.pendingTranslationLanguage, metadataAiStatus.onView) {
        if (metadataAiStatus.onView == MetadataAiOnView.Auto &&
            detail.pendingTranslationLanguage != null
        ) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { viewModel.translateDescription(auto = true) }
        }
    }
    // A series page's rail lists the selected season's episodes; the season's
    // job fills any episode description still missing.
    val pendingEpisodeLanguage = state.episodes
        .filter { it.seasonNumber == state.selectedSeason }
        .pendingEpisodeTranslationLanguage()
    LaunchedEffect(
        detail.contentId,
        state.selectedSeason,
        state.seasons.isNotEmpty(),
        pendingEpisodeLanguage,
        metadataAiStatus.onView,
    ) {
        if (metadataAiStatus.onView == MetadataAiOnView.Auto && pendingEpisodeLanguage != null) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { viewModel.translateShownSeasonEpisodes() }
        }
    }
    // Label the shown description when the server reports it machine-translated:
    // the focused episode's on a series page, else the page item's own.
    val heroMachineTranslated = if (activeSeriesEpisode != null) {
        if (!activeSeriesPlaybackDetail?.overview.isNullOrBlank()) {
            hasMachineTranslatedOverview(activeSeriesPlaybackDetail?.machineTranslatedFields)
        } else {
            hasMachineTranslatedOverview(activeSeriesEpisode.machineTranslatedFields)
        }
    } else {
        hasMachineTranslatedOverview(detail.machineTranslatedFields) &&
            translationPhase != DescriptionTranslationPhase.Translating
    } && !heroOverview.isNullOrBlank()
    val shownHeroMachineTranslated =
        partTabs?.isMachineTranslated(heroMachineTranslated) ?: heroMachineTranslated
    // The focused episode's description while its season's job fills it. The
    // loaded playback detail tracks the rail's pending language once loaded.
    val activeEpisodeTranslating = activeSeriesEpisode != null && isEpisodeDescriptionTranslating(
        pendingLanguage = if (activeSeriesPlaybackDetail != null) {
            activeSeriesPlaybackDetail.pendingTranslationLanguage
        } else {
            activeSeriesEpisode.pendingTranslationLanguage
        },
        shownSeasonContentId = state.seasons
            .firstOrNull { it.seasonNumber == activeSeriesEpisode.seasonNumber }
            ?.contentId,
        translatingContentId = translatingSeasonContentId,
    )
    val seasonTranslationPhase by viewModel.seasonTranslationPhase.collectAsState()
    val seasonTranslationContentId by viewModel.seasonTranslationContentId.collectAsState()
    val shownSeasonContentId = state.seasons.firstOrNull { it.seasonNumber == state.selectedSeason }?.contentId
    val translationOffer = descriptionTranslationOffer(
        mode = metadataAiStatus.onView,
        item = translationPhase.takeIf { detail.pendingTranslationLanguage != null },
        season = when {
            !isSeriesDetail || pendingEpisodeLanguage == null -> null
            seasonTranslationContentId == shownSeasonContentId -> seasonTranslationPhase
            else -> DescriptionTranslationPhase.Idle
        },
    )
    DescriptionTranslationAnnouncer(
        contentId = detail.contentId,
        translating = translationOffer == DescriptionTranslationPhase.Translating,
        translated = hasMachineTranslatedOverview(detail.machineTranslatedFields),
    )
    val translationSlot: (@Composable () -> Unit)? =
        translationOffer
            // A series page offers it in the More menu, as Apple TV does: a
            // button that comes and goes in its hero would drop focus.
            ?.takeIf { !isSeriesDetail || it == DescriptionTranslationPhase.Translating }
            ?.let { phase ->
                {
                    if (isSeriesDetail) {
                        TvTranslatingDescriptionLabel()
                    } else {
                        TvDescriptionTranslationSection(phase = phase, onTranslate = viewModel::translateDescriptions)
                    }
                }
            }

    // While focus is anywhere inside the hero (actions, selectors, synopsis)
    // the window must stay put — every hero↔body transition already runs an
    // explicit paced anchor scroll, so the only thing the automatic
    // bring-into-view would add is a small gutter-correction jiggle when
    // hopping Play ↔ selector row. Suppress it for hero-origin requests and
    // keep the smooth spec for body rails.
    val heroHasFocus = remember { mutableStateOf(false) }
    val detailBringIntoViewSpec = remember(heroHasFocus, seriesPrimaryViewportActive, isSeriesDetail) {
        object : BringIntoViewSpec {
            override val scrollAnimationSpec: AnimationSpec<Float> = DetailAnchorScrollSpec

            override fun calculateScrollDistance(
                offset: Float,
                size: Float,
                containerSize: Float,
            ): Float = if (
                heroHasFocus.value ||
                (isSeriesDetail && seriesPrimaryViewportActive.value)
            ) {
                0f
            } else {
                TvSmoothBringIntoViewSpec.calculateScrollDistance(offset, size, containerSize)
            }
        }
    }

    // The collections row, placed below Cast & Crew on a series page and
    // below the box set row on a movie page. Opening a card records it, so
    // Back lands on that card again, as the box set and More Like This rows do.
    val collectionsSection: @Composable (
        row: org.siloserver.silo.viewmodel.ItemCollectionsRow,
        onReturnToHero: (() -> Boolean)?,
    ) -> Unit = { row, onReturnToHero ->
        TvItemCollectionsRowSection(
            row = row,
            previewItems = state.collectionPreviewItems,
            onCollectionClick = { card, returnKey ->
                recordReturn(TvDetailReturnRail.Collections, returnKey)
                onOpenCollection(card, card.libraryIdInt?.let(state.collectionLibraryTypes::get).orEmpty())
            },
            onItemClick = { clickedContentId ->
                recordReturn(TvDetailReturnRail.Collections, clickedContentId)
                onCollectionItem(clickedContentId)
            },
            onReturnToHero = onReturnToHero,
            restoreFocusIndex = collectionsRestoreIndex,
            restoreFocusRequester = similarReturnFocus.takeIf { collectionsRestoreIndex >= 0 },
            restoreFocusRequest = similarRestoreRequest.takeIf { collectionsRestoreIndex >= 0 } ?: 0,
            onCardFocused = { returnKey ->
                if (pendingReturnRail == TvDetailReturnRail.Collections && returnKey == pendingSimilarContentId) {
                    similarRestoreFocused.value = true
                }
            },
            modifier = Modifier
                .onFocusChanged { focusState ->
                    if (focusState.hasFocus && isSeriesDetail) {
                        seriesPrimaryFocusGeneration += 1
                        seriesPrimaryViewportActive.value = false
                    }
                }
                .detailBodySectionAnchor(listState, coroutineScope),
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // A pending restore is a convenience, and the moment the viewer
            // steers for themselves it stops being one. This is the only signal
            // that a move was genuinely user-initiated — a focus-gain callback
            // is not, because the rail's own enter redirect produces one.
            // Returns false throughout: this observes, it never consumes.
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key in tvDirectionalKeys) {
                    if (pendingSimilarContentId != null) pendingSimilarContentId = null
                    if (viewModel.returnsToEpisodeCard) viewModel.onEpisodeCardReturnEnded()
                }
                false
            }
            .background(pageSurfaceColor),
    ) {
        CompositionLocalProvider(LocalBringIntoViewSpec provides detailBringIntoViewSpec) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = PaddingValues(bottom = if (isAudiobook) 160.dp else TvDetailPageBottomPadding),
            ) {
                item(key = "hero", contentType = "detail-hero") {
                    Box(
                        modifier = Modifier
                            .onSizeChanged { seriesHeroHeightPx = it.height }
                            .onFocusChanged { focusState ->
                                val gainedFocus = focusState.hasFocus && !heroHasFocus.value
                                heroHasFocus.value = focusState.hasFocus
                                if (gainedFocus && seriesTextGrowthPx > 0) {
                                    seriesPrimaryViewportActive.value = false
                                    coroutineScope.launch { listState.animateScrollToItemPaced(0) }
                                }
                            },
                    ) {
                    if (isAudiobook) {
                        TvAudiobookDetailHero(
                            detail = detail,
                            state = state,
                            playFocus = playFocus,
                            onPlay = onPlay,
                            chapters = audiobookChapters.map { it.title to it.startSeconds },
                            showsChapters = audiobookPickerEntries.isNotEmpty(),
                            totalSeconds = audiobookTotalSeconds,
                            pageSurface = pageSurfaceColor,
                            onOpenChapters = { chaptersDialogOpen = true },
                            onToggleFavorite = viewModel::onToggleFavorite,
                            onToggleFinished = viewModel::onToggleWatched,
                        )
                    } else {
                        TvDetailHero(
                            title = gapHero?.title ?: shownHeroTitle,
                            seriesTitle = when {
                                gapHero != null -> detail.title
                                activeSeriesEpisode != null -> detail.title
                                detail.type == "episode" -> detail.seriesTitle
                                else -> null
                            },
                            logoUrl = detail.logoUrl,
                            backdropUrl = shownHeroArtwork.url,
                            backdropThumbhash = shownHeroArtwork.thumbhash,
                            sourceTokens = gapHero?.sourceTokens ?: heroSourceTokens,
                            ratingChip = TvDetailMetadata.ratingChip(detail),
                            advisoryAgeChip = detail.advisoryAgeBadgeLabel()
                                .takeIf { org.siloserver.silo.common.settings.LocalShowAdvisoryAge.current },
                            overview = if (gapHero != null) gapHero.overview else shownHeroOverview,
                            tagline = detail.tagline.takeIf { activeSeriesEpisode == null && gapHero == null },
                            factsLine = gapHero?.facts ?: (heroFactsLine + ownRatingFacts),
                            directorText = heroCreditText,
                            translation = when {
                                gapHero != null -> null
                                hidesHeroOverview -> null
                                activeSeriesEpisode == null -> translationSlot
                                shownPartIndex == 0 && activeEpisodeTranslating -> {
                                    { TvTranslatingDescriptionLabel() }
                                }
                                else -> null
                            },
                            machineTranslated = gapHero == null && shownHeroMachineTranslated && !hidesHeroOverview &&
                                !(shownPartIndex == 0 && activeEpisodeTranslating),
                            partOfLink = foldedAnchor?.takeIf { gapHero == null }?.let { anchor ->
                                {
                                    TvEpisodePartOfLink(
                                        anchor = anchor,
                                        onClick = { viewModel.onFoldedEpisodeAnchorRequested(anchor.contentId) },
                                    )
                                }
                            },
                            episodeTabs = partTabs?.takeIf { gapHero == null }?.let { tabs ->
                                {
                                    TvEpisodePartTabs(
                                        parts = tabs.parts,
                                        selectedIndex = tabs.selectedIndex,
                                        onSelect = { selectedPartIndex = it },
                                        downFocus = playFocus,
                                    )
                                }
                            },
                            compactSeries = isSeriesDetail,
                            namesEpisodeWithoutSynopsis = gapHero != null,
                            playbackSummary = {
                                if (gapHero == null && offersPlay) {
                                    TvDetailPlaybackSelectionSummary(
                                        detail = detail,
                                        state = state,
                                    )
                                }
                            },
                            actions = {
                                if (gapHero != null) {
                                    // Only the gap's own button, or none: Play,
                                    // the selectors and More would act on the
                                    // last real episode.
                                    TvGapHeroActionButton(
                                        button = gapHero.button,
                                        holdKey = focusedGapKey,
                                        modifier = Modifier.rememberHeroAction(heroActionFocus, heroActionFocus.play),
                                        focusRequester = heroActionFocus.play,
                                    )
                                } else {
                                // Series keeps the full action row whether the
                                // hero shows the series or an episode. Because
                                // episode focus updates state.nextUpEpisode,
                                // Play/Resume always follows the focused episode
                                // while the series-level actions stay available.
                                // A missing or upcoming season has nothing to
                                // play: its row keeps only the series actions.
                                HeroActionRow(
                                    detail = detail,
                                    state = state,
                                    viewModel = viewModel,
                                    focus = heroActionFocus,
                                    seriesActionsOnly = !offersPlay,
                                    translationOffer = translationOffer.takeIf { isSeriesDetail },
                                    onPlay = onPlay,
                                    onSeriesClick = onSeriesClick,
                                    onSeasonClick = onSeasonClick,
                                    libraryId = libraryId,
                                    onWatchParty = onWatchParty,
                                    // Season mode marks the selected season;
                                    // the series overview offers only the whole series.
                                    watchedSeason = state.seasons
                                        .firstOrNull { it.seasonNumber == state.selectedSeason }
                                        ?.takeIf { isSeriesDetail && !isShowingSeriesOverview && it.episodeCount > 0 },
                                    onShuffleSeries = if (
                                        isSeriesDetail &&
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
                                    // Season mode offers the season on screen,
                                    // hidden with fewer than two playable episodes.
                                    shuffleSeason = state.seasons
                                        .firstOrNull { it.seasonNumber == state.selectedSeason }
                                        ?.takeIf { season ->
                                            isSeriesDetail && !isShowingSeriesOverview && !state.episodesLoading &&
                                                state.episodes.all { it.seasonNumber == season.seasonNumber } &&
                                                org.siloserver.silo.model.shuffle.canShuffleSeason(state.episodes) &&
                                                shuffleLauncher.supports(org.siloserver.silo.model.shuffle.ShuffleScopeKind.SEASON)
                                        },
                                    onShuffleSeason = { season ->
                                        shuffleLauncher.start(
                                            org.siloserver.silo.model.shuffle.ShuffleScopeKind.SEASON,
                                            season.contentId,
                                        )
                                    },
                                    // As on tvOS, More > Show Series Info is the
                                    // way back from an episode to the series.
                                    onShowSeriesInfo = if (isSeriesDetail && !isShowingSeriesOverview) {
                                        {
                                            isShowingSeriesOverview = true
                                            entryHeroApplied = true
                                            viewModel.onSeriesEpisodeActivated(null)
                                        }
                                    } else {
                                        null
                                    },
                                )
                                }
                            },
                        )
                    }
                    }
                }

                // Approved hero→body rhythm: the artwork ends with the hero;
                // the first section begins one standard body gap below it.
                item(key = "body", contentType = "detail-body") {
                    Column(
                        // tvOS starts the first body section immediately after
                        // the hero; the 64pt token is only BETWEEN sections.
                        modifier = Modifier,
                        verticalArrangement = Arrangement.spacedBy(TvDetailSectionGap),
                    ) {
                        // tvOS About: the description beside the book's facts,
                        // the first stop below the hero (Chapters moved into the
                        // hero's action row).
                        if (isAudiobook) {
                            val aboutFacts = AudiobookText.facts(resources, detail, audiobookTotalSeconds, audiobookParts.size)
                            if (!detail.overview.isNullOrBlank() || aboutFacts.isNotEmpty()) {
                                TvAudiobookAboutSection(
                                    overview = detail.overview?.trim().orEmpty(),
                                    facts = aboutFacts,
                                    upFocusRequester = playFocus,
                                    onDirectionUp = returnToHero,
                                    modifier = Modifier.padding(horizontal = Spacing.safeArea),
                                )
                            }
                        }

                        if (isAudiobook && audiobookParts.size > 1) {
                            TvAudiobookPartsSection(
                                tracks = audiobookParts,
                                versions = detail.versions,
                                // Tap plays from the part's whole-book (global)
                                // start offset with no part fileId — the VM
                                // resolves the part. (Pinning the part's fileId +
                                // 0.0 would resolve to Part 1 at global 0.)
                                onPartSelected = { track ->
                                    onPlay(
                                        detail.contentId,
                                        null,
                                        false,
                                        state.selectedAudioIndex,
                                        state.audioPickedThisSession,
                                        explicitTvSubtitleLaunchSelection(state.selectedSubtitleIndex),
                                        detail.type,
                                        track.startOffsetSeconds,
                                    )
                                },
                                firstRowUpFocusRequester = playFocus,
                                modifier = Modifier.padding(horizontal = Spacing.safeArea),
                            )
                        }


                        if (isAudiobook && audiobookSeries?.entries?.isNotEmpty() == true) {
                            TvAudiobookRelatedRailSection(
                                title = audiobookSeries.name.takeIf { it.isNotBlank() }
                                    ?: stringResource(CommonR.string.detail_audiobook_series),
                                items = audiobookSeries.entries,
                                onItemDetail = onItemDetail,
                                upFocusRequester = playFocus,
                                onDirectionUp = returnToHero,
                                modifier = Modifier.padding(horizontal = Spacing.safeArea),
                            )
                        }

                        if (isAudiobook && audiobookOtherNarrations.isNotEmpty()) {
                            TvAudiobookNarrationsSection(
                                narrations = audiobookOtherNarrations,
                                onNarrationSelected = { narration -> onItemDetail(narration.contentId) },
                                firstRowUpFocusRequester = playFocus,
                                onDirectionUp = returnToHero,
                                modifier = Modifier.padding(horizontal = Spacing.safeArea),
                            )
                        }

                        if (isAudiobook && audiobookAlsoByAuthor.isNotEmpty()) {
                            TvAudiobookRelatedRailSection(
                                title = stringResource(CommonR.string.detail_audiobook_moreByAuthor),
                                items = audiobookAlsoByAuthor,
                                onItemDetail = onItemDetail,
                                upFocusRequester = playFocus,
                                onDirectionUp = returnToHero,
                                modifier = Modifier.padding(horizontal = Spacing.safeArea),
                            )
                        }

                        if (isAudiobook && (audiobookRelated.isNotEmpty() || audiobookFallbackRelated.isNotEmpty())) {
                            TvAudiobookRelatedRailSection(
                                title = stringResource(CommonR.string.detail_audiobook_related),
                                items = audiobookRelated.ifEmpty { audiobookFallbackRelated },
                                onItemDetail = onItemDetail,
                                upFocusRequester = playFocus,
                                onDirectionUp = returnToHero,
                                modifier = Modifier.padding(horizontal = Spacing.safeArea),
                            )
                        }

                        if (showsEpisodesSection) {
                            // Series owns a fixed first viewport through the
                            // selector. Entering it from Cast (or another
                            // supporting rail) restores the hero top with one
                            // smooth curve; internal mode/episode/selector
                            // moves then suppress native reveal entirely.
                            Box(
                                modifier = if (isSeriesDetail) {
                                    Modifier.onFocusChanged { focusState ->
                                        seriesPrimaryFocusGeneration += 1
                                        val generation = seriesPrimaryFocusGeneration
                                        if (focusState.hasFocus) {
                                            val needsRestore = !seriesPrimaryViewportActive.value
                                            seriesPrimaryViewportActive.value = true
                                            if (needsRestore) {
                                                coroutineScope.launch {
                                                    withFrameNanos { }
                                                    if (
                                                        seriesPrimaryViewportActive.value &&
                                                        seriesPrimaryFocusGeneration == generation
                                                    ) {
                                                        listState.animateSeriesPrimaryViewport(
                                                            seriesHeroHeightPx,
                                                            seriesErrorHeightPx + seriesTextGrowthPx,
                                                        )
                                                    }
                                                }
                                            }
                                        } else {
                                            // Preserve the lock across the tiny
                                            // hand-off gap between descendants.
                                            coroutineScope.launch {
                                                delay(180)
                                                if (seriesPrimaryFocusGeneration == generation) {
                                                    seriesPrimaryViewportActive.value = false
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    Modifier.detailSectionAnchor(listState, coroutineScope) { height, viewport ->
                                        (viewport - height) / 2f
                                    }
                                },
                            ) {
                            EpisodesSection(
                                detail = detail,
                                state = state,
                                entryEpisodeContentId = initialEpisodeContentId
                                    ?.takeUnless { state.entryEpisodeSelectionApplied },
                                showsSeasonChips = showsSeasonChips,
                                seasonPicker = seasonPicker.takeIf { isSeriesDetail },
                                selectedUnavailableSeason = selectedUnavailableSeason,
                                awaitsUnavailableSeasonGaps = awaitsUnavailableSeasonGaps,
                                onReturnToHero = returnToHero,
                                onReturnToHeroAction = if (isSeriesDetail) {
                                    {
                                        heroActionFocus.claim(action = "season_up") || returnToHero()
                                    }
                                } else {
                                    null
                                },
                                onSeasonSelected = { season ->
                                    if (detail.type == "series") {
                                        isShowingSeriesOverview = false
                                        focusedGapKey = null
                                        seasonPicks++
                                        viewModel.onSeasonSelected(
                                            season.seasonNumber,
                                            unavailable = seasonPicker.season(season.seasonNumber) != null,
                                        )
                                    } else if (season.contentId != detail.contentId) {
                                        // Season/episode pages own their hero and
                                        // metadata. Replace that detail entry so
                                        // the selected rail cannot appear under
                                        // a stale header, and repeated paging
                                        // does not grow the back stack.
                                        onItemDetailReplace(season.contentId)
                                    }
                                },
                                onEpisodeSelected = { episode ->
                                    if (isSeriesDetail) {
                                        // The combined tvOS Series page never
                                        // pushes an episode-detail route. OK on
                                        // the focused card quick-plays it.
                                        isShowingSeriesOverview = false
                                        viewModel.onSeriesEpisodeActivated(episode.contentId)
                                        val launch = seriesEpisodePlaybackLaunch(state, episode)
                                        onPlayEpisodeCard(
                                            episode.contentId,
                                            launch.fileId,
                                            launch.versionChosen,
                                            launch.audioTrackIndex,
                                            launch.audioPickedThisSession,
                                            launch.subtitleSelection,
                                            "episode",
                                            launch.resumePositionSeconds,
                                        )
                                    } else {
                                        // Season/episode routes use the same
                                        // direct-play contract: no legacy
                                        // episode-detail page is pushed.
                                        val launch = seriesEpisodePlaybackLaunch(state, episode)
                                        onPlay(
                                            episode.contentId,
                                            launch.fileId,
                                            launch.versionChosen,
                                            launch.audioTrackIndex,
                                            launch.audioPickedThisSession,
                                            launch.subtitleSelection,
                                            "episode",
                                            launch.resumePositionSeconds,
                                        )
                                    }
                                },
                                gapRail = gapRail,
                                railEntryFocus = episodeRailFocus,
                                onGapFocused = { entry ->
                                    isShowingSeriesOverview = false
                                    focusedGapKey = entry.key
                                    gapRail?.revisit(entry)
                                    if (isSeriesDetail) viewModel.onSeriesGapFocused(entry.seasonNumber)
                                },
                                // Focus on the rail outranks a season edge still loading;
                                // the selected season and the hero stay as they were.
                                onSeasonGapFocused = { state.selectedSeason?.let(viewModel::onSeriesGapFocused) },
                                onEpisodeFocused = { episode ->
                                    episodeCardFocused.value = true
                                    focusedGapKey = null
                                    if (isSeriesDetail) {
                                        // Entering the rail swaps the hero's
                                        // editorial and Play target to the
                                        // focused episode without hiding the
                                        // action row.
                                        isShowingSeriesOverview = false
                                        viewModel.onSeriesEpisodeActivated(episode.contentId)
                                    }
                                },
                                onCarouselEdgeRequested = viewModel::onCarouselEdgeRequested,
                                onCarouselFocusLost = viewModel::onCarouselFocusLost,
                                onSetEpisodeWatched = viewModel::onSetEpisodeWatched,
                                onSetEpisodeFavorite = viewModel::onSetEpisodeFavorite,
                                onRetrySeasonLoad = viewModel::retrySeasonLoad,
                                onFocusedRetryDone = { if (!viewModel.focusEpisodeRail()) returnToHero() },
                                onInlineErrorHeight = { seriesErrorHeightPx = it },
                            )
                            }
                        }

                        if (showsCastSection) {
                            Box(
                                modifier = Modifier
                                    .onFocusChanged { focusState ->
                                        if (focusState.hasFocus && isSeriesDetail) {
                                            seriesPrimaryFocusGeneration += 1
                                            seriesPrimaryViewportActive.value = false
                                        }
                                    }
                                    .detailBodySectionAnchor(listState, coroutineScope),
                            ) {
                            TvCastCrewSection(
                                cast = detail.cast,
                                horizontalContentPadding = TvDetailHorizontalInset,
                                firstItemFocusRequester = firstCastFocus,
                                // Cast is the first body rail only when there is no
                                // episode rail or season chips above it; Up then
                                // returns to the hero.
                                onDirectionUp = if (hasEpisodeNavAbove) null else returnToHero,
                                restoreFocusIndex = pendingCastFocusIndex,
                                // Only while the return is pending, so the
                                // rail's enter redirect reverts to card 0 for
                                // normal browsing afterwards.
                                restoreFocusRequester = castReturnFocus
                                    .takeIf { pendingCastFocusIndex >= 0 },
                                onRestoreCardFocused = { castRestoreFocused.value = true },
                                onCastMemberClick = { index, member ->
                                    // Record the index only once navigation
                                    // actually fires — openPerson can no-op when
                                    // the person can't be resolved.
                                    viewModel.openPerson(member) { personId ->
                                        pendingSimilarContentId = null
                                        pendingCastFocusIndex = index
                                        castRestoreFocused.value = false
                                        onOpenPerson(personId)
                                    }
                                },
                            )
                            }
                        }

                        if (seriesCollectionsRow != null) {
                            collectionsSection(seriesCollectionsRow, if (!hasEpisodeNavAbove && !showsCastSection) returnToHero else null)
                        }

                        if (showsTrailersSection) {
                            TvDetailTrailersSection(
                                entries = trailerEntries,
                                onSelectRemote = { video ->
                                    openYoutubeTrailer(detailContext, video)
                                },
                                onSelectLocal = { entry ->
                                    val extra = entry.extra
                                    recordReturn(TvDetailReturnRail.Trailers, entry.key)
                                    onPlay(
                                        extra.contentId,
                                        extra.fileId,
                                        false,
                                        null,
                                        false,
                                        null,
                                        "extra",
                                        0.0,
                                    )
                                },
                                onDirectionUp = if (!hasEpisodeNavAbove && !showsCastSection && seriesCollectionsRow == null) {
                                    returnToHero
                                } else {
                                    null
                                },
                                restoreFocusIndex = trailersRestoreIndex,
                                restoreFocusRequester = similarReturnFocus.takeIf { trailersRestoreIndex >= 0 },
                                restoreFocusRequest = similarRestoreRequest.takeIf { trailersRestoreIndex >= 0 } ?: 0,
                                onEntryFocused = { key ->
                                    if (key == pendingSimilarContentId) similarRestoreFocused.value = true
                                },
                                modifier = Modifier
                                    .onFocusChanged { focusState ->
                                        if (focusState.hasFocus && isSeriesDetail) {
                                            seriesPrimaryFocusGeneration += 1
                                            seriesPrimaryViewportActive.value = false
                                        }
                                    }
                                    .detailBodySectionAnchor(listState, coroutineScope),
                            )
                        }

                        if (showsBoxSetRow) {
                            val boxSet = state.boxSet!!
                            val boxSetCurrentIndex = state.boxSetItems.indexOfFirst { it.contentId == detail.contentId }
                            TvBoxSetRowSection(
                                boxSet = boxSet,
                                items = state.boxSetItems,
                                currentContentId = detail.contentId,
                                onExploreAll = {
                                    recordReturn(TvDetailReturnRail.BoxSet, BoxSetExploreAllReturnId)
                                    onOpenBoxSet(boxSet.id, boxSet.libraryId)
                                },
                                // Up from the row returns to the hero only when
                                // no episode nav, cast or trailers rail sits above.
                                onReturnToHero = if (!hasEpisodeNavAbove && !showsCastSection && !showsTrailersSection) {
                                    returnToHero
                                } else {
                                    null
                                },
                                onMovieClick = { clickedContentId ->
                                    // The movie on screen opens nothing new.
                                    if (clickedContentId != detail.contentId) {
                                        recordReturn(TvDetailReturnRail.BoxSet, clickedContentId)
                                        onBoxSetMovie(clickedContentId, boxSet.libraryId)
                                    }
                                },
                                // A pending return targets the card that opened a
                                // movie; otherwise entering lands on this movie.
                                restoreFocusIndex = if (boxSetRestoreIndex >= 0) boxSetRestoreIndex else boxSetCurrentIndex,
                                restoreFocusRequester = when {
                                    boxSetRestoreIndex >= 0 -> similarReturnFocus
                                    boxSetCurrentIndex >= 0 -> boxSetCurrentFocus
                                    else -> null
                                },
                                restoreFocusRequest = similarRestoreRequest.takeIf { boxSetRestoreIndex >= 0 } ?: 0,
                                onItemFocused = if (boxSetRestoreIndex >= 0) {
                                    { focusedItem ->
                                        if (focusedItem.contentId == pendingSimilarContentId) {
                                            similarRestoreFocused.value = true
                                        }
                                    }
                                } else {
                                    null
                                },
                                onExploreAllFocused = {
                                    if (pendingSimilarContentId == BoxSetExploreAllReturnId) {
                                        similarRestoreFocused.value = true
                                    }
                                },
                                modifier = Modifier.detailBodySectionAnchor(listState, coroutineScope),
                            )
                        }

                        if (movieCollectionsRow != null) {
                            collectionsSection(movieCollectionsRow, if (!hasEpisodeNavAbove && !showsCastSection && !showsTrailersSection && !showsBoxSetRow) returnToHero else null)
                        }

                        if (showsSimilarRail) {
                            // tvOS `TVSimilarRail`: an editorial detail section
                            // header (Recommended / More Like This) over a bare
                            // poster rail — no See-all on the detail page.
                            Column(
                                modifier = Modifier
                                    .onFocusChanged { focusState ->
                                        if (focusState.hasFocus && isSeriesDetail) {
                                            seriesPrimaryFocusGeneration += 1
                                            seriesPrimaryViewportActive.value = false
                                        }
                                    }
                                    .detailBodySectionAnchor(listState, coroutineScope),
                                verticalArrangement = Arrangement.spacedBy(20.dp),
                            ) {
                                val similarTitle = stringResource(
                                    if (isSeriesDetail) CommonR.string.detail_recommendedSeries else CommonR.string.detail_relatedMovies,
                                )
                                TvDetailSectionHeader(
                                    title = similarTitle,
                                    modifier = Modifier.padding(horizontal = TvDetailHorizontalInset),
                                )
                                TvMediaRow(
                                    title = similarTitle,
                                    showHeader = false,
                                    items = state.moreLikeThis,
                                    onItemClick = { clickedContentId ->
                                        recordReturn(TvDetailReturnRail.Similar, clickedContentId)
                                        onSimilarItemDetail(clickedContentId)
                                    },
                                    restoreFocusIndex = { similarRestoreIndex },
                                    // Only while a return is pending, so ordinary
                                    // re-entry stops being forced at the return
                                    // target and goes back to the row restorer's
                                    // own remembered card.
                                    restoreFocusRequester = similarReturnFocus
                                        .takeIf { similarRestoreIndex >= 0 },
                                    restoreFocusRequest = similarRestoreRequest
                                        .takeIf { similarRestoreIndex >= 0 } ?: 0,
                                    onItemFocusedAtIndex = if (similarRestoreIndex >= 0) {
                                        { focusedItem, _ ->
                                            // ONLY the target counts. Revoking
                                            // when some other card gains focus
                                            // was self-defeating: the row's own
                                            // enter redirect lands on card 0
                                            // first, so the restore cancelled
                                            // itself on the way to card N.
                                            // onFocusChanged carries no evidence
                                            // that a move was user-initiated —
                                            // the key handler on the root does.
                                            // Identity, not position: index
                                            // arithmetic is what broke when the
                                            // row learned to deduplicate, and
                                            // the item is right here anyway.
                                            if (focusedItem.contentId == pendingSimilarContentId) {
                                                similarRestoreFocused.value = true
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                    style = TvRowStyle.Poster,
                                    horizontalPadding = TvDetailHorizontalInset,
                                    rowTopPadding = 0.dp,
                                    firstItemFocusRequester = firstSimilarFocus,
                                    onDirectionUp = if (!hasEpisodeNavAbove && !showsCastSection && !showsTrailersSection && !showsBoxSetRow && collectionsRow == null) {
                                        returnToHero
                                    } else {
                                        null
                                    },
                                    // When Similar is the first body rail (movie with no
                                    // episode rail, cast, trailers or box set), Up returns to the hero
                                    // action the viewer left instead of relying on geometry.
                                    // Play, not heroActionFocus.target: the hero row's enter
                                    // redirects it, and reading target here would recompose the
                                    // whole body on every move along the hero row.
                                    upFocusRequester = if (!hasEpisodeNavAbove && !showsCastSection && !showsTrailersSection && !showsBoxSetRow && collectionsRow == null) {
                                        playFocus
                                    } else {
                                        null
                                    },
                                )
                            }
                        }

                        if (showsDetailsSection) {
                            DetailsSection(
                                detail = detail,
                                modifier = Modifier
                                    .onFocusChanged { focusState ->
                                        if (focusState.hasFocus && isSeriesDetail) {
                                            seriesPrimaryFocusGeneration += 1
                                            seriesPrimaryViewportActive.value = false
                                        }
                                    }
                                    .detailBodySectionAnchor(listState, coroutineScope)
                                    // The section pads its own inner inset so the
                                    // focus highlight box extends past the text
                                    // instead of starting flush at its left edge.
                                    .padding(horizontal = TvDetailHorizontalInset - TvDetailsFocusInset),
                            )
                        }
                    }
                }
            }
        }

        if (chaptersDialogOpen && audiobookPickerEntries.isNotEmpty()) {
            TvAudiobookChapterPicker(
                detail = detail,
                entries = audiobookPickerEntries,
                areChapters = audiobookChapters.isNotEmpty(),
                totalSeconds = audiobookTotalSeconds,
                isWatched = state.isWatched,
                onSelect = { startSeconds ->
                    chaptersDialogOpen = false
                    // Jump to the whole-book (global) start with no part
                    // fileId: the VM resolves the part.
                    onPlay(
                        detail.contentId,
                        null,
                        false,
                        state.selectedAudioIndex,
                        state.audioPickedThisSession,
                        explicitTvSubtitleLaunchSelection(state.selectedSubtitleIndex),
                        detail.type,
                        startSeconds,
                    )
                },
                onDismiss = { chaptersDialogOpen = false },
            )
        }
    }
}

/**
 * Quiet, non-pill playback readout directly under the fixed credit line.
 * It follows the same selected file and next-up episode state as Play, so a
 * Series episode focus change updates this line and the circular menus together.
 */
@Composable
private fun TvDetailPlaybackSelectionSummary(
    detail: ItemDetail,
    state: TvItemDetailUiState,
) {
    val usesNextUp = detail.type == "series" || detail.type == "season"
    val playbackDetail = if (usesNextUp) {
        state.nextUpPlaybackDetail.takeIf { state.nextUpTargetReady }
    } else {
        detail
    }
    val versions = playbackDetail?.versions.orEmpty()
    val selectedFileId = (if (usesNextUp) state.selectedNextUpFileId else state.selectedFileId)
        ?.takeIf { fileId -> versions.any { it.fileId == fileId } }
    val selectedAudioIndex = if (usesNextUp) state.selectedNextUpAudioIndex else state.selectedAudioIndex
    val selectedSubtitleIndex =
        if (usesNextUp) state.selectedNextUpSubtitleIndex else state.selectedSubtitleIndex
    val selectedVersion = remember(
        playbackDetail,
        selectedFileId,
        state.selectedEditionId,
        state.preferredQuality,
    ) {
        selectTvDetailDisplayVersion(
            detail = playbackDetail,
            selectedFileId = selectedFileId,
            selectedEditionId = state.selectedEditionId,
            preferredQuality = state.preferredQuality,
        )
    }
    val text = rememberTvPlaybackText()
    val resources = localizedResources()
    // The readout writes every resolved Auto the same way ("Auto · English").
    val readoutText = remember(text, resources) {
        val autoValue = { value: String -> resources.getString(CommonR.string.detail_autoValue, value) }
        text.copy(autoResolved = autoValue, autoTrack = autoValue)
    }
    val compactVersion = selectedVersion?.let { TvPlaybackFormatting.versionCompactLabel(it, text) }
    val versionValue = if (selectedVersion == null) {
        null
    } else if (selectedFileId == null && compactVersion != text.auto) {
        readoutText.autoResolved(compactVersion.orEmpty())
    } else {
        compactVersion
    }
    val automaticAudioTrackOrdinal = state.automaticAudioOrdinal(playbackDetail, selectedVersion)
    val automaticAudioResolutionKnown = state.audioSelectionCapabilities != null
    val audioValue = selectedVersion?.let { version ->
        if (selectedAudioIndex == null && !automaticAudioResolutionKnown) {
            text.auto
        } else {
            TvPlaybackFormatting.audioValueLabel(
                version = version,
                selectedAudioTrackIndex = selectedAudioIndex,
                automaticAudioTrackOrdinal = automaticAudioTrackOrdinal,
                text = readoutText,
            )
        }
    }
    val subtitleValue = selectedVersion?.let { version ->
        TvPlaybackFormatting.subtitleValueLabel(
            version = version,
            selectedSubtitleTrackIndex = selectedSubtitleIndex,
            autoContext = if (selectedAudioIndex != null || automaticAudioResolutionKnown) {
                state.subtitleAutoContext(
                    playbackDetail = playbackDetail,
                    audioLanguage = TvPlaybackFormatting.resolvedAudioLanguage(
                        version,
                        selectedAudioIndex,
                        automaticAudioTrackOrdinal,
                    ),
                )
            } else {
                null
            },
            text = readoutText,
        )
    }

    // Retain presentation only while the next episode resolves. Playback and
    // selector actions continue to use the live, identity-checked state.
    val resolvedValues = Triple(versionValue, audioValue, subtitleValue)
    var previousValues by remember(detail.contentId) {
        mutableStateOf<Triple<String?, String?, String?>?>(null)
    }
    val transitioning = usesNextUp && (
        state.isLoadingNextUpPlaybackDetail || state.episodesLoading || state.seasonsLoading
    )
    val displayedValues = if (transitioning) previousValues ?: resolvedValues else resolvedValues
    SideEffect {
        if (!transitioning) previousValues = resolvedValues
    }

    val growth = tvTextGrowth()
    // Larger text makes the row wider than the text column above it; the space
    // beside it is free, up to the edge of the screen.
    val widthGrowth = growth.coerceAtMost(TV_PLAYBACK_SUMMARY_MAX_WIDTH_GROWTH)
    Row(
        modifier = Modifier
            .wrapContentWidth(Alignment.Start, unbounded = true)
            .height(TV_PLAYBACK_SUMMARY_HEIGHT * growth),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TvPlaybackSummaryItem(
            label = stringResource(CommonR.string.detail_readout_version),
            value = displayedValues.first,
            itemWidth = TV_PLAYBACK_VERSION_ITEM_WIDTH * widthGrowth,
        )
        TvPlaybackSummaryItem(
            label = stringResource(CommonR.string.detail_readout_audio),
            value = displayedValues.second,
            itemWidth = TV_PLAYBACK_AUDIO_ITEM_WIDTH * widthGrowth,
        )
        TvPlaybackSummaryItem(
            label = stringResource(CommonR.string.detail_readout_subtitles),
            value = displayedValues.third,
            itemWidth = TV_PLAYBACK_SUBTITLE_ITEM_WIDTH * widthGrowth,
        )
    }
}

@Composable
private fun TvPlaybackSummaryItem(
    label: String,
    value: String?,
    itemWidth: androidx.compose.ui.unit.Dp,
) {
    val valueStyle = MaterialTheme.typography.bodyMedium.copy(
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        lineHeight = 14.sp,
        color = Color.White.copy(alpha = 0.82f),
    )
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val valueScale = remember(value, label, itemWidth, valueStyle, textMeasurer, density) {
        val labelWidth = textMeasurer.measure(
            label,
            valueStyle.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp),
        ).size.width
        val valueWidth = textMeasurer.measure(value.orEmpty(), valueStyle).size.width
        val availableWidth = with(density) { (itemWidth - 4.dp).toPx() } - labelWidth
        (availableWidth / valueWidth.coerceAtLeast(1)).coerceIn(0.75f, 1f)
    }
    // Stable columns keep Audio and Subtitles aligned while episode data loads.
    Row(
        modifier = Modifier.width(itemWidth),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            fontWeight = FontWeight.Bold,
            fontSize = 11.5.sp,
            lineHeight = 14.sp,
            letterSpacing = 0.5.sp,
            color = Color.White.copy(alpha = 0.48f),
            maxLines = 1,
        )
        if (value == null) {
            TvPlaybackSummarySkeleton(modifier = Modifier.weight(1f))
        } else {
            Text(
                text = value,
                modifier = Modifier.weight(1f),
                style = valueStyle.copy(fontSize = valueStyle.fontSize * valueScale),
                overflow = TextOverflow.Ellipsis,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun TvPlaybackSummarySkeleton(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .height(7.dp)
            .background(
                color = Color.White.copy(alpha = 0.14f),
                shape = RoundedCornerShape(2.dp),
            ),
    )
}

internal val TV_PLAYBACK_SUMMARY_HEIGHT = 22.dp
private val TV_PLAYBACK_VERSION_ITEM_WIDTH = 156.5.dp
private val TV_PLAYBACK_AUDIO_ITEM_WIDTH = 182.dp
private val TV_PLAYBACK_SUBTITLE_ITEM_WIDTH = 169.dp
private const val TV_PLAYBACK_SUMMARY_MAX_WIDTH_GROWTH = 1.6f

/** The Series Play pill's 170dp: its padding and icon, which keep their size, and its label, which grows. */
private val SERIES_PLAY_FIXED_WIDTH = 81.dp
private val SERIES_PLAY_LABEL_WIDTH = 89.dp

/** The first three cast names, for the series "Starring …" credit. */
internal fun seriesStarringNames(detail: ItemDetail): String? {
    val names = detail.cast
        .asSequence()
        .filter { it.name.isNotBlank() }
        .sortedBy { it.order }
        .map { it.name.trim() }
        .distinct()
        .take(3)
        .toList()
    return names.takeIf { it.isNotEmpty() }?.joinToString(", ")
}

/**
 * The hero action row's focus targets, hoisted above the lazy hero item so the
 * action the viewer left survives the hero scrolling out of composition. Up
 * from the body and entry into the row return to [last], else Play, matching
 * tvOS `TVDetailActionRow`.
 */
@Stable
private class TvHeroActionFocus(val play: FocusRequester) {
    val startOver = FocusRequester()
    val edition = FocusRequester()
    val version = FocusRequester()
    val audio = FocusRequester()
    val subtitles = FocusRequester()
    val watchlist = FocusRequester()
    val rating = FocusRequester()
    val more = FocusRequester()
    var last by mutableStateOf(play)
    var startOverShown by mutableStateOf(false)
    var editionShown by mutableStateOf(false)
    /** Play and the selectors are shown; a season the library has none of hides them. */
    var playbackShown by mutableStateOf(true)

    /**
     * Where focus returns: [last], unless that control is hidden right now.
     * Resolved on each read, not stored, because Start Over and Edition
     * can hide for a moment (while the next episode's details load) and
     * come back; Start Over also stays hidden on an episode with no resume
     * point.
     */
    val target: FocusRequester
        get() = when {
            !playbackShown && last !== watchlist && last !== rating && last !== more -> watchlist
            last === startOver && !startOverShown -> play
            last === edition && !editionShown -> version
            else -> last
        }

    /**
     * Focuses Play, or Watchlist while a season the library has none of
     * hides Play; false when neither is attached.
     */
    fun claimPrimary(action: String): Boolean =
        if (playbackShown) {
            play.claimFocusOrReport(target = "detail_play", action = action)
        } else {
            watchlist.claimFocusOrReport(target = "detail_hero_action", action = action) ||
                play.claimFocusOrReport(target = "detail_play", action = action)
        }

    /** Focuses [target], else Play; false when neither is attached. */
    fun claim(action: String): Boolean {
        val requester = target
        return (requester !== play && requester.claimFocusOrReport(target = "detail_hero_action", action = action)) ||
            play.claimFocusOrReport(target = "detail_play", action = action)
    }
}

private fun Modifier.rememberHeroAction(focus: TvHeroActionFocus, target: FocusRequester): Modifier =
    onFocusChanged { state -> if (state.hasFocus) focus.last = target }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun HeroActionRow(
    detail: ItemDetail,
    state: TvItemDetailUiState,
    viewModel: TvItemDetailViewModel,
    focus: TvHeroActionFocus,
    onPlay: (contentId: String, fileId: Int?, versionChosen: Boolean, audioTrackIndex: Int?, audioPickedThisSession: Boolean, subtitleSelection: TvSubtitleLaunchSelection?, itemType: String?, resumePositionSeconds: Double?) -> Unit,
    onSeriesClick: (seriesId: String) -> Unit,
    onSeasonClick: (seriesId: String, seasonNumber: Int) -> Unit,
    libraryId: Int?,
    onWatchParty: (WatchPartyDestination?) -> Unit,
    watchedSeason: org.siloserver.silo.model.catalog.Season? = null,
    onShuffleSeries: (() -> Unit)? = null,
    shuffleSeason: org.siloserver.silo.model.catalog.Season? = null,
    onShuffleSeason: (org.siloserver.silo.model.catalog.Season) -> Unit = {},
    /** Series page only, while the hero shows an episode: returns it to the series. */
    onShowSeriesInfo: (() -> Unit)? = null,
    /**
     * A season the library has none of is selected: no Play, Start Over or
     * selectors, only the actions that need no episode.
     */
    seriesActionsOnly: Boolean = false,
    /** Series page only: what the More menu offers for missing descriptions. */
    translationOffer: DescriptionTranslationPhase? = null,
) {
    val resources = localizedResources()
    val watchPartyEntry = rememberTvWatchPartyDetailEntry()
    val openCollectionPicker = rememberTvCollectionPicker(
        contentId = detail.contentId,
        scope = viewModel.viewModelScope,
        onChanged = viewModel::refreshCollections,
        picker = viewModel.collectionPicker,
    )
    var moreOpen by remember(detail.contentId) { mutableStateOf(false) }
    // Kept while the menu is open: a translation that lands or fails then
    // must not take away the focused row or move the others.
    val menuTranslationOffer = remember(moreOpen) { translationOffer }
    val ratingEditor = remember(viewModel, detail.contentId) { TvRatingEditor(owner = viewModel::ratingOwner, save = viewModel::onRate) }
    var playLaunchPending by remember(detail.contentId) { mutableStateOf(false) }
    LaunchedEffect(playLaunchPending) {
        if (playLaunchPending) {
            // Navigation is synchronous, but TV remotes can deliver a second
            // Select activation while the destination is still settling.
            // Keep the action latched briefly so one intent creates one player.
            delay(750)
            playLaunchPending = false
        }
    }
    // Series / season detail target the *next-up episode* rather than the
    // container itself (mirrors silo-apple's TVSeriesDetailView /
    // TVSeasonDetailView). For those types the hero Play button, the resume
    // position, and the circular selectors all bind to the next-up episode's
    // own playback detail; movie / episode detail keep the container behavior.
    val isSeriesOrSeason = detail.type == "series" || detail.type == "season"
    val nextUp = state.nextUpEpisode.takeIf { isSeriesOrSeason }
    val nextUpDetail = state.nextUpPlaybackDetail?.takeIf {
        state.nextUpTargetReady && it.contentId == nextUp?.contentId
    }

    // The contentId / type / versions / resume the Play action actually uses.
    val playContentId = nextUp?.contentId ?: detail.contentId
    val playType = if (nextUp != null) "episode" else detail.type
    // For series/season we must NOT fall back to playing the container — Play is
    // a no-op until the next-up episode resolves (episodes still loading, or an
    // empty/error season). Movie/episode are always ready.
    // A card seed (state.isProvisional) has no files or watch state yet, so
    // Play and the More menu wait for the fetched detail.
    val playReady = !state.isProvisional &&
        (!isSeriesOrSeason || (nextUp != null && state.nextUpTargetReady))

    // Every video detail owns a More menu. Favorite now lives there while the
    // higher-frequency Watchlist toggle is visible in the stable action row.
    val hasSeriesNavigation = detail.type in setOf("episode", "season") && detail.seriesId != null
    val hasOverflowNavigation = hasSeriesNavigation

    // Version set + selection state driving the selector row / Play file id.
    // Series/season use the next-up episode's versions + the next-up selection;
    // everything else uses the container's.
    val selectorVersions = if (isSeriesOrSeason) (nextUpDetail?.versions ?: emptyList()) else detail.versions
    val selectorSelectedFileId = (if (isSeriesOrSeason) state.selectedNextUpFileId else state.selectedFileId)
        // Drop a persisted/explicit fileId that no longer exists in the current
        // version set (e.g. the file was deleted since it was pinned). Otherwise
        // Play would launch a nonexistent fileId while the pill shows a valid
        // fallback version — so playback and the UI diverge (T22a). Falling to
        // null lets selectTvDetailDisplayVersion pick the pill's displayed
        // version, keeping Play and the UI in agreement.
        ?.takeIf { fileId -> selectorVersions.any { it.fileId == fileId } }
    val selectorAudioIndex = if (isSeriesOrSeason) state.selectedNextUpAudioIndex else state.selectedAudioIndex
    // Provenance has to follow the same branch as the ordinal: a fresh next-up
    // pick was otherwise reported using the unrelated container-level flag.
    val selectorAudioPicked =
        if (isSeriesOrSeason) state.nextUpAudioPickedThisSession else state.audioPickedThisSession
    val selectorSubtitleIndex =
        if (isSeriesOrSeason) state.selectedNextUpSubtitleIndex else state.selectedSubtitleIndex
    val selectorDetail = if (isSeriesOrSeason) nextUpDetail else detail
    val selectedVersion = remember(
        selectorDetail,
        selectorSelectedFileId,
        state.selectedEditionId,
        state.preferredQuality,
    ) {
        selectTvDetailDisplayVersion(
            detail = selectorDetail,
            selectedFileId = selectorSelectedFileId,
            selectedEditionId = state.selectedEditionId,
            preferredQuality = state.preferredQuality,
        )
    }
    val selectedFileId = selectedVersion?.fileId
    val playUserData = if (isSeriesOrSeason) nextUp?.userData else detail.userData
    val resumePosition = if (playReady) detailResumePosition(playUserData, selectedVersion, selectorVersions) else null
    val hasResume = resumePosition != null
    // Watch Party offers movies, episodes, and series (as the next-up
    // episode), staging the edition this page displays.
    val watchPartyItem = when {
        detail.type == "movie" || detail.type == "episode" -> tvWatchPartyItem(
            contentId = detail.contentId,
            contentType = detail.type,
            title = detail.title,
            subtitle = if (detail.type == "episode") {
                listOfNotNull(
                    detail.seriesTitle,
                    // Sent to the server for the party: English data.
                    detail.seasonNumber?.let { season ->
                        detail.episodeNumber?.let { EpisodeLabel.englishText(season, it, detail.episodeLabels, detail.airDate, EpisodeCodeStyle.Plain) }
                    },
                ).joinToString(" · ")
            } else {
                detail.year.takeIf { it > 0 }?.toString()
            },
            posterUrl = detail.posterUrl,
            fileId = selectedFileId,
            libraryId = libraryId,
            spoilers = WatchPartySpoilers.of(detail),
        )
        // A season the library has none of offers no Play, so no party either.
        detail.type == "series" && !seriesActionsOnly && nextUp != null && playReady -> tvWatchPartyItem(
            contentId = nextUp.contentId,
            contentType = "episode",
            // The party item is sent to the server and shown to every
            // member, so its fallback text stays English data.
            title = nextUp.title?.takeIf { it.isNotBlank() } ?: "Episode ${nextUp.episodeNumber}",
            subtitle = "${detail.title} · " +
                EpisodeLabel.englishText(
                    nextUp.seasonNumber, nextUp.episodeNumber, detail.episodeLabels, nextUp.airDate, EpisodeCodeStyle.Plain,
                ),
            posterUrl = nextUp.stillUrl ?: detail.posterUrl,
            fileId = selectedFileId,
            libraryId = libraryId,
            spoilers = WatchPartySpoilers(
                unwatchedEpisode = EpisodeSpoilers.isUnwatched(nextUp.userData),
                posterIsEpisodeStill = if (!nextUp.stillUrl.isNullOrBlank()) nextUp.stillIsEpisodeStill else false,
                backdropIsEpisodeStill = false,
            ),
        )
        else -> null
    }
    val watchPartyOption = rememberTvWatchPartyDetailOption(watchPartyEntry, watchPartyItem)
    val automaticAudioTrackOrdinal = state.automaticAudioOrdinal(
        playbackDetail = if (isSeriesOrSeason) nextUpDetail else detail,
        version = selectedVersion,
    )
    val automaticAudioResolutionKnown = state.audioSelectionCapabilities != null
    val hasTrackOverride = selectorAudioIndex != null || selectorSubtitleIndex != null
    // Exactly what the Subtitles pill is displaying — including the Auto
    // preview — so playback starts on that track instead of re-deciding from
    // the tracks Media3 happens to have mounted. Built from the SAME version
    // and the SAME context the pill renders from.
    val subtitleLaunchSelection = TvPlaybackFormatting.subtitleLaunchSelection(
        version = selectedVersion,
        selectedSubtitleTrackIndex = selectorSubtitleIndex,
        // No displayed version means no displayed pill: stay silent and let the
        // player resolve, rather than asserting an "Auto - None" nobody saw.
        autoContext = selectedVersion?.takeIf {
            selectorAudioIndex != null || automaticAudioResolutionKnown
        }?.let { version ->
            state.subtitleAutoContext(
                playbackDetail = if (isSeriesOrSeason) nextUpDetail else detail,
                audioLanguage = TvPlaybackFormatting.resolvedAudioLanguage(
                    version,
                    selectorAudioIndex,
                    automaticAudioTrackOrdinal,
                ),
            )
        },
    )
    val playFileId = detailPlaybackFileId(
        displayed = selectedVersion,
        pinned = selectorSelectedFileId != null,
        tracksPicked = hasTrackOverride,
        lastFileId = selectorDetail?.userData?.lastFileId,
    )
    val startOverFileId = detailStartOverFileId(
        versions = selectorVersions,
        displayed = selectedVersion,
        pinned = selectorSelectedFileId != null,
        tracksPicked = hasTrackOverride,
        lastFileId = selectorDetail?.userData?.lastFileId,
    )
    // Only a version the viewer picked pins the file; a track override's file is the automatic one.
    val playVersionChosen = selectorSelectedFileId != null
    // No separate next-up autofocus: the Play button is always rendered and
    // focusable, and the screen already focuses it on detail load, so re-focusing
    // when next-up resolves would only risk yanking focus back if the viewer had
    // already moved into the seasons/episodes rails.

    // Start Over shows only while the item is in progress.
    SideEffect {
        focus.startOverShown = hasResume && !seriesActionsOnly
        focus.playbackShown = !seriesActionsOnly
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Action row — approved tvOS `HStack(spacing: 18)` mapped through the
        // half-scale dp port as the button internals. Version and Subtitles use
        // circular chrome at rest and widen to reveal their labels on focus.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .focusProperties {
                    // Entering the cluster from outside (Down from the
                    // synopsis/facts, Up from the body) lands on the action
                    // the viewer left, else Play — geometric nearest-child
                    // search would otherwise pick whichever toggle sits closest.
                    enter = { focus.target }
                }
                .focusGroup(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                if (!seriesActionsOnly) {
                    TvPrimaryPillButton(
                        stableHero = true,
                        progress = resumeFraction(resumePosition, playUserData?.durationSeconds),
                        icon = Icons.Filled.PlayArrow,
                        title = if (state.isProvisional) {
                            stringResource(CommonR.string.common_loading)
                        } else {
                            playButtonLabel(
                                resources = resources,
                                isSeriesOrSeason = isSeriesOrSeason,
                                seriesContainer = detail.type == "series",
                                nextUp = nextUp,
                                hasResume = hasResume,
                                resumePosition = resumePosition,
                                episodeLabels = detail.episodeLabels,
                            )
                        },
                        onClick = {
                            if (playReady && !playLaunchPending) {
                                playLaunchPending = true
                                onPlay(
                                    playContentId, playFileId, playVersionChosen,
                                    // Only a pick on this page travels as the start's
                                    // audio. Auto is resolved by the start itself,
                                    // from the server's current answer: a preview
                                    // can be older than a choice cleared here.
                                    selectorAudioIndex,
                                    selectorAudioPicked,
                                    subtitleLaunchSelection,
                                    playType,
                                    // Null asks the player to fall back to the item's saved point.
                                    if (savedPositionMatchesEdition(playUserData, selectedVersion, selectorVersions)) {
                                        resumePosition
                                    } else {
                                        0.0
                                    },
                                )
                            }
                        },
                        // tvOS reserves 340pt for the Series Play/Resume label.
                        // Android's half-scale canvas maps that to 170dp, keeping
                        // every circular action on a fixed x-position as episode
                        // titles and progress state change.
                        // A date-labeled series (sports) reads "Play Nov 20, 2026", and a
                        // multi-episode video "Resume S1·E4–E5"; both outgrow that slot,
                        // so their pill grows from the same minimum.
                        modifier = when {
                            detail.type != "series" -> Modifier
                            EpisodeLabel.labelsByAirDate(detail.episodeLabels) -> Modifier.widthIn(min = 170.dp)
                            nextUp?.let(EpisodeRange::isMultiEpisode) == true -> Modifier.widthIn(min = 170.dp)
                            else -> Modifier.width(SERIES_PLAY_FIXED_WIDTH + SERIES_PLAY_LABEL_WIDTH * tvTextGrowth())
                        }.rememberHeroAction(focus, focus.play),
                        focusRequester = focus.play,
                    )


                    if (hasResume) {
                        // tvOS Start Over uses `backward.end.fill` (skip-to-start),
                        // not a replay arrow. It is an icon-only circular companion
                        // to the primary Play/Resume pill.
                        TvSquareToggleButton(
                            icon = Icons.Filled.SkipPrevious,
                            iconActive = Icons.Filled.SkipPrevious,
                            contentDescription = stringResource(CommonR.string.detail_startOver),
                            titleOnFocus = stringResource(CommonR.string.detail_startOver),
                            isActive = false,
                            modifier = Modifier.rememberHeroAction(focus, focus.startOver),
                            focusRequester = focus.startOver,
                            onClick = {
                                if (playReady && !playLaunchPending) {
                                    playLaunchPending = true
                                    onPlay(
                                        playContentId, startOverFileId, playVersionChosen,
                                        startOverAudioIndex(selectorVersions, selectedVersion, startOverFileId, selectorAudioIndex),
                                        selectorAudioPicked,
                                        subtitleLaunchSelection?.let { shown ->
                                            startOverSubtitleIndex(selectorVersions, selectedVersion, startOverFileId, shown.selectionIndex)
                                                ?.let { shown.copy(selectionIndex = it) }
                                        },
                                        playType, 0.0,
                                    )
                                }
                            },
                        )
                    }

                    TvPlaybackActionSelectors(
                        versions = selectorVersions,
                        playbackVariants = if (isSeriesOrSeason) nextUpDetail?.playbackVariants.orEmpty() else detail.playbackVariants,
                        currentVersion = selectedVersion,
                        selectedVersionFileId = selectorSelectedFileId,
                        selectedAudioTrackIndex = selectorAudioIndex,
                        selectedSubtitleTrackIndex = selectorSubtitleIndex,
                        automaticAudioTrackOrdinal = automaticAudioTrackOrdinal,
                        automaticAudioResolutionKnown = automaticAudioResolutionKnown,
                        preferredSubtitleLanguage = state.preferredSubtitleLanguage,
                        subtitleMode = state.subtitleMode,
                        showForcedSubtitles = state.showForcedSubtitles,
                        subtitleAutoContextFor = { audioLanguage ->
                            state.subtitleAutoContext(
                                playbackDetail = if (isSeriesOrSeason) nextUpDetail else detail,
                                audioLanguage = audioLanguage,
                            )
                        },
                        preferredQuality = state.preferredQuality,
                        onSelectVersion = if (isSeriesOrSeason) {
                            viewModel::onNextUpVersionSelected
                        } else {
                            viewModel::onVersionSelected
                        },
                        onSelectEdition = if (isSeriesOrSeason) {
                            viewModel::onNextUpEditionSelected
                        } else {
                            viewModel::onEditionSelected
                        },
                        onSelectAudioTrack = if (isSeriesOrSeason) {
                            viewModel::onNextUpAudioTrackSelected
                        } else {
                            viewModel::onAudioTrackSelected
                        },
                        onSelectSubtitleTrack = if (isSeriesOrSeason) {
                            viewModel::onNextUpSubtitleTrackSelected
                        } else {
                            viewModel::onSubtitleTrackSelected
                        },
                        editionFocusRequester = focus.edition,
                        versionFocusRequester = focus.version,
                        audioFocusRequester = focus.audio,
                        subtitleFocusRequester = focus.subtitles,
                        onTriggerFocused = { focus.last = it },
                        onEditionsShown = { focus.editionShown = it },
                    )
                }

                TvSquareToggleButton(
                    icon = Icons.Filled.BookmarkBorder,
                    iconActive = Icons.Filled.Bookmark,
                    isActive = state.inWatchlist,
                    contentDescription = if (state.inWatchlist) {
                        stringResource(CommonR.string.detail_watchlistRemove)
                    } else {
                        stringResource(CommonR.string.detail_watchlistAdd)
                    },
                    onClick = viewModel::onToggleWatchlist,
                    modifier = Modifier.rememberHeroAction(focus, focus.watchlist),
                    focusRequester = focus.watchlist,
                    titleOnFocus = stringResource(CommonR.string.detail_watchlist),
                )

                if (detail.takesRating) {
                    TvRatingActionButton(
                        current = RatingScore.of(state.userRating),
                        isSeries = detail.type == "series",
                        isWatched = state.isWatched,
                        isReady = !state.isProvisional,
                        editor = ratingEditor,
                        focusRequester = focus.rating,
                        modifier = Modifier.rememberHeroAction(focus, focus.rating),
                    )
                }

                TvSquareToggleButton(
                    icon = Icons.Filled.MoreHoriz,
                    iconActive = Icons.Filled.MoreHoriz,
                    isActive = false,
                    contentDescription = stringResource(CommonR.string.detail_moreOptions),
                    titleOnFocus = stringResource(CommonR.string.detail_more),
                    onClick = { if (!state.isProvisional) moreOpen = true },
                    modifier = Modifier.rememberHeroAction(focus, focus.more),
                    focusRequester = focus.more,
                )
            }
            if (detail.takesRating) {
                TvRatingHint(
                    editor = ratingEditor,
                    isSeries = detail.type == "series",
                    isSaving = state.isSavingRating,
                    failure = state.ratingFailure,
                    onFailureShown = viewModel::dismissRatingFailure,
                    modifier = Modifier.align(Alignment.BottomStart),
                )
            }
        }
    }

    if (moreOpen) {
        val options = buildList {
            // Shuffle leads the menu, as on the web.
            if (onShuffleSeries != null) {
                add(
                    TvDialogOption(
                        key = "shuffle-series",
                        title = resources.getString(CommonR.string.detail_more_shuffleSeries),
                        icon = Icons.Rounded.Shuffle,
                        onClick = {
                            moreOpen = false
                            onShuffleSeries()
                        },
                    ),
                )
            }
            shuffleSeason?.let { season ->
                add(
                    TvDialogOption(
                        key = "shuffle-season",
                        title = resources.getString(
                            CommonR.string.detail_more_shuffleSeason,
                            tvSeasonPickerLabel(resources, season),
                        ),
                        icon = Icons.Rounded.Shuffle,
                        onClick = {
                            moreOpen = false
                            onShuffleSeason(season)
                        },
                    ),
                )
            }
            // tvOS places this right after Shuffle.
            onShowSeriesInfo?.let { showSeriesInfo ->
                add(
                    TvDialogOption(
                        key = "show-series-info",
                        title = resources.getString(CommonR.string.detail_more_showSeriesInfo),
                        icon = Icons.Rounded.Info,
                        onClick = {
                            moreOpen = false
                            showSeriesInfo()
                        },
                    ),
                )
            }
            add(
                TvDialogOption(
                    key = "favorite",
                    title = resources.getString(
                        if (state.isFavorite) CommonR.string.detail_more_removeFavorite else CommonR.string.detail_more_addFavorite,
                    ),
                    // Actions take icons, not checks: a check means "selected".
                    icon = if (state.isFavorite) Icons.Rounded.HeartBroken else Icons.Rounded.FavoriteBorder,
                    onClick = {
                        moreOpen = false
                        viewModel.onToggleFavorite()
                    },
                ),
            )
            add(
                TvDialogOption(
                    key = "watched",
                    title = resources.getString(
                        if (state.isWatched) watchedUnmarkLabel(detail) else watchedMarkLabel(detail),
                    ),
                    icon = if (state.isWatched) Icons.Rounded.RemoveDone else Icons.Rounded.CheckCircleOutline,
                    onClick = {
                        moreOpen = false
                        viewModel.onToggleWatched()
                    },
                ),
            )
            watchedSeason?.let { season ->
                val seasonWatched = season.userData?.played == true
                add(
                    TvDialogOption(
                        key = "season-watched",
                        title = resources.getStringWithNames(
                            if (seasonWatched) {
                                CommonR.string.detail_more_markNamedSeasonUnwatched
                            } else {
                                CommonR.string.detail_more_markNamedSeasonWatched
                            },
                            tvSeasonPickerLabel(resources, season),
                        ),
                        icon = if (seasonWatched) Icons.Rounded.RemoveDone else Icons.Rounded.CheckCircleOutline,
                        onClick = {
                            moreOpen = false
                            viewModel.onSetSeasonWatched(season, !seasonWatched)
                        },
                    ),
                )
            }
            if (detail.type == "movie" || detail.type == "series") {
                add(
                    TvDialogOption(
                        key = "add-to-collection",
                        title = resources.getString(CommonR.string.collections_addTo_menuAction),
                        icon = Icons.Rounded.CreateNewFolder,
                        onClick = {
                            moreOpen = false
                            openCollectionPicker()
                        },
                    ),
                )
            }
            menuTranslationOffer?.takeIf { it != DescriptionTranslationPhase.Translating }?.let { offer ->
                add(
                    TvDialogOption(
                        key = "translate",
                        title = resources.getString(
                            if (offer == DescriptionTranslationPhase.Failed) {
                                CommonR.string.detail_translation_failedRetry
                            } else {
                                CommonR.string.detail_translation_translateDescription
                            },
                        ),
                        icon = Icons.Rounded.Translate,
                        onClick = {
                            moreOpen = false
                            viewModel.translateDescriptions()
                        },
                    ),
                )
            }
            watchPartyOption?.let { option ->
                add(
                    TvDialogOption(
                        key = "watch-party",
                        title = option.title,
                        subtitle = option.subtitle,
                        icon = Icons.Rounded.Groups,
                        onClick = {
                            moreOpen = false
                            option.onSelect()
                        },
                    ),
                )
            }
            if (hasOverflowNavigation) {
                detail.seriesId?.let { seriesId ->
                    // "Go to Season" is episode-only — a season page is already at
                    // the season level, so it offers just "Go to Series".
                    if (detail.type == "episode") {
                        detail.seasonNumber?.takeIf { it > 0 }?.let { season ->
                            add(
                                TvDialogOption(
                                    key = "season-$season",
                                    title = resources.getString(CommonR.string.detail_more_goToSeason, season),
                                    subtitle = detail.seriesTitle,
                                    icon = Icons.Rounded.VideoLibrary,
                                    onClick = {
                                        moreOpen = false
                                        onSeasonClick(seriesId, season)
                                    },
                                ),
                            )
                        }
                    }
                    add(
                        TvDialogOption(
                            key = "series",
                            title = resources.getString(CommonR.string.detail_goToSeries),
                            subtitle = detail.seriesTitle,
                            icon = Icons.Rounded.Tv,
                            onClick = {
                                moreOpen = false
                                onSeriesClick(seriesId)
                            },
                        ),
                    )
                }
            }
        }
        TvOptionDialog(
            title = stringResource(CommonR.string.detail_more_title),
            options = options,
            onDismiss = { moreOpen = false },
            // Let the padded popup bound the list so a two-line Watch Party row fits when space allows.
            maxListHeight = Dp.Infinity,
            // Shuffle is first and takes focus over a selected toggle below it.
            initialFocusKey = options.firstOrNull()?.key?.takeIf { it.startsWith("shuffle-") },
        )
    }

    TvWatchPartyDetailEffects(entry = watchPartyEntry, onNavigate = onWatchParty)
}

internal data class SeriesEpisodePlaybackLaunch(
    val fileId: Int?,
    /** [fileId] is a version the viewer picked, not the automatic one sent with a track override. */
    val versionChosen: Boolean,
    val audioTrackIndex: Int?,
    val audioPickedThisSession: Boolean,
    val subtitleSelection: TvSubtitleLaunchSelection?,
    val resumePositionSeconds: Double?,
)

/**
 * Builds the quick-play intent for one Series episode. Selection state is used
 * only when it belongs to this exact episode; a fast OK during an episode
 * focus hand-off must never carry the previous episode's file or track IDs.
 */
internal fun seriesEpisodePlaybackLaunch(
    state: TvItemDetailUiState,
    episode: EpisodeListItem,
): SeriesEpisodePlaybackLaunch {
    val selectionMatchesEpisode =
        state.nextUpEpisode?.contentId == episode.contentId &&
            state.nextUpPlaybackDetail?.contentId == episode.contentId
    val playbackDetail = state.nextUpPlaybackDetail.takeIf { selectionMatchesEpisode }
    val versions = playbackDetail?.versions.orEmpty()
    val explicitFileId = state.selectedNextUpFileId
        ?.takeIf { selectionMatchesEpisode }
        ?.takeIf { selected -> versions.any { it.fileId == selected } }
    val audioTrackIndex = state.selectedNextUpAudioIndex.takeIf { selectionMatchesEpisode }
    val subtitleTrackIndex = state.selectedNextUpSubtitleIndex.takeIf { selectionMatchesEpisode }
    val selectedVersion = selectTvDetailDisplayVersion(
        detail = playbackDetail,
        selectedFileId = explicitFileId,
        selectedEditionId = state.selectedEditionId.takeIf { selectionMatchesEpisode },
        preferredQuality = state.preferredQuality,
    )
    val automaticAudioTrackOrdinal = state.automaticAudioOrdinal(playbackDetail, selectedVersion)
    val automaticAudioResolutionKnown = state.audioSelectionCapabilities != null
    val hasTrackOverride = audioTrackIndex != null || subtitleTrackIndex != null
    val subtitleSelection = TvPlaybackFormatting.subtitleLaunchSelection(
        version = selectedVersion,
        selectedSubtitleTrackIndex = subtitleTrackIndex,
        autoContext = selectedVersion?.takeIf {
            audioTrackIndex != null || automaticAudioResolutionKnown
        }?.let { version ->
            state.subtitleAutoContext(
                playbackDetail = playbackDetail,
                audioLanguage = TvPlaybackFormatting.resolvedAudioLanguage(
                    version,
                    audioTrackIndex,
                    automaticAudioTrackOrdinal,
                ),
            )
        },
    )
    return SeriesEpisodePlaybackLaunch(
        fileId = detailPlaybackFileId(
            displayed = selectedVersion,
            pinned = explicitFileId != null,
            tracksPicked = hasTrackOverride,
            lastFileId = playbackDetail?.userData?.lastFileId,
        ),
        versionChosen = explicitFileId != null,
        // Only a pick travels; Auto is resolved by the start (see the hero row).
        audioTrackIndex = audioTrackIndex,
        audioPickedThisSession = selectionMatchesEpisode && state.nextUpAudioPickedThisSession,
        subtitleSelection = subtitleSelection,
        resumePositionSeconds = if (savedPositionMatchesEdition(episode.userData, selectedVersion, versions)) {
            episode.userData?.resumePositionSeconds()
        } else {
            0.0
        },
    )
}

@StringRes
private fun watchedMarkLabel(detail: ItemDetail): Int = when (detail.type) {
    "series" -> CommonR.string.detail_more_markSeriesWatched
    "season" -> CommonR.string.detail_more_markSeasonWatched
    "episode" -> CommonR.string.detail_more_markEpisodeWatched
    "movie" -> CommonR.string.detail_more_markMovieWatched
    else -> CommonR.string.detail_more_markWatched
}

@StringRes
private fun watchedUnmarkLabel(detail: ItemDetail): Int = when (detail.type) {
    "series" -> CommonR.string.detail_more_markSeriesUnwatched
    "season" -> CommonR.string.detail_more_markSeasonUnwatched
    "episode" -> CommonR.string.detail_more_markEpisodeUnwatched
    "movie" -> CommonR.string.detail_more_markMovieUnwatched
    else -> CommonR.string.detail_more_markUnwatched
}

/** Tiny breathing room between the fixed hero controls and the series modes. */

@Composable
private fun EpisodesSection(
    detail: ItemDetail,
    state: TvItemDetailUiState,
    entryEpisodeContentId: String?,
    showsSeasonChips: Boolean,
    onReturnToHero: () -> Boolean,
    onReturnToHeroAction: (() -> Boolean)? = null,
    /** A series' seasons with the ones the library has none of. */
    seasonPicker: SeasonPickerModel? = null,
    /** The selected season when the library has none of it: its rail is its gap cards alone. */
    selectedUnavailableSeason: org.siloserver.silo.model.catalog.Season? = null,
    /** [selectedUnavailableSeason]'s gap cards have not been read yet. */
    awaitsUnavailableSeasonGaps: Boolean = false,
    onSeasonSelected: (org.siloserver.silo.model.catalog.Season) -> Unit,
    onEpisodeSelected: (EpisodeListItem) -> Unit,
    onEpisodeFocused: (EpisodeListItem) -> Unit = {},
    gapRail: EpisodeGapRail? = null,
    /** Sits on the rail's entry card. */
    railEntryFocus: FocusRequester? = null,
    onGapFocused: (EpisodeRailEntry) -> Unit = {},
    onSeasonGapFocused: () -> Unit = {},
    onCarouselEdgeRequested: (String, Int) -> Unit,
    onCarouselFocusLost: () -> Unit,
    onSetEpisodeWatched: (contentId: String, watched: Boolean) -> Unit,
    onSetEpisodeFavorite: (contentId: String, favorite: Boolean) -> Unit,
    onRetrySeasonLoad: () -> Unit,
    /** A retry worked while its button had focus, which leaves with the button. */
    onFocusedRetryDone: () -> Unit,
    /** How far a failed season's message, over a rail still showing, moves that rail down; 0 without one. */
    onInlineErrorHeight: (px: Int) -> Unit,
) {
    val isSeries = detail.type == "series"
    // A selected season the library has none of has no episodes, only gaps.
    val railEpisodes = when {
        isSeries && selectedUnavailableSeason != null -> emptyList()
        isSeries -> state.carouselEpisodes.ifEmpty { state.episodes }
        else -> state.episodes
    }
    // Selecting a skipped-seasons marker on the rail does what its season
    // picker entry does, and focus moves to that entry as if it were pressed.
    var pickerFocus by remember { mutableStateOf<TvSeasonPickerFocus?>(null) }
    val onSeasonGapSelected: (EpisodeRailEntry.SeasonGap) -> Unit = { marker ->
        val run = marker.run
        if (run != null) {
            // An unfolded run stays open; focus goes to its first Fold entry, which keeps the run's key.
            if (seasonPicker?.entries.orEmpty().any { it is SeasonPickerEntry.Run && it.run.key == run.key }) {
                seasonPicker?.toggleRun(run)
            }
            pickerFocus = TvSeasonPickerFocus(run.key, (pickerFocus?.revision ?: 0) + 1)
        } else {
            val season = marker.seasons.single()
            onSeasonSelected(season.toSeason())
            pickerFocus = TvSeasonPickerFocus(season.contentId, (pickerFocus?.revision ?: 0) + 1)
        }
    }
    val sectionGap = if (isSeries) 7.dp else 20.dp
    val sectionGapPx = with(LocalDensity.current) { sectionGap.roundToPx() }
    Column(verticalArrangement = Arrangement.spacedBy(sectionGap)) {
        if (!isSeries) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = TvDetailHorizontalInset),
                verticalAlignment = Alignment.Bottom,
            ) {
                TvDetailSectionHeader(
                    eyebrow = episodeEyebrowLabel(localizedResources(), detail, state),
                    title = stringResource(CommonR.string.detail_episodes_title),
                )
                Spacer(modifier = Modifier.weight(1f))
                val count = state.episodes.size
                if (count > 0) {
                    Text(
                        text = pluralStringResource(CommonR.plurals.detail_episodeCount, count, count, LocaleFormat.integer(count)),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Medium,
                            fontSize = 16.sp,
                        ),
                        color = Color.White.copy(alpha = 0.55f),
                    )
                }
            }
        }

        val loadError = state.seasonLoadErrorRes()
        val retryFocus = remember { FocusRequester() }
        if (showsSeasonChips) {
            // Retry sits at the start of the row below, so from a later season
            // Down would pass it by for the rail.
            val downToRetry = Modifier.onPreviewKeyEvent { event ->
                loadError != null && event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown &&
                    retryFocus.claimFocusOrReport(target = "detail_season_retry", action = "season_tab_down")
            }
            if (isSeries) {
                TvSeriesModePicker(
                    seasons = state.seasons,
                    selectedSeason = state.selectedSeason,
                    onSeasonSelected = onSeasonSelected,
                    modifier = downToRetry,
                    picker = seasonPicker,
                    focusRequest = pickerFocus,
                    // Return to the hero action the viewer left, else Play.
                    onDirectionUp = onReturnToHeroAction ?: onReturnToHero,
                    horizontalContentPadding = TvDetailHorizontalInset,
                )
            } else {
                TvSeasonPicker(
                    seasons = state.seasons,
                    selectedSeason = state.selectedSeason,
                    onSeasonSelected = onSeasonSelected,
                    modifier = downToRetry,
                    onDirectionUp = onReturnToHero,
                    horizontalContentPadding = TvDetailHorizontalInset,
                )
            }
        }

        // In the rail's place while it has no episodes; above it otherwise. A
        // season the library has none of keeps its gap cards. The error stays
        // where it is while a retry runs, so its focused button isn't replaced.
        val retrying = state.seasonsLoading || state.episodesLoading
        val replacesRail = railEpisodes.isEmpty() && selectedUnavailableSeason == null
        var errorReplacesRail by remember { mutableStateOf(replacesRail) }
        if (loadError == null || !retrying) errorReplacesRail = replacesRail
        var retryFocused by remember { mutableStateOf(false) }
        val seasonLoadError: @Composable () -> Unit = {
            TvSeasonLoadError(
                message = loadError!!,
                inline = !errorReplacesRail,
                retrying = retrying,
                onRetry = onRetrySeasonLoad,
                retryFocus = retryFocus,
                onRetryFocusChanged = { retryFocused = it },
                onDirectionUp = onReturnToHero.takeIf {
                    !showsSeasonChips || (seasonPicker?.entries ?: state.seasons).isEmpty()
                },
            )
        }
        // Read while the button is still there: it loses focus as it leaves.
        val retryLeavesWithFocus = loadError == null && retryFocused
        LaunchedEffect(loadError == null) { if (retryLeavesWithFocus) onFocusedRetryDone() }

        // Right under the season tab that failed, one Down away. It pushes the
        // rail down by its height, which the page scrolls to keep in view.
        if (loadError != null && !errorReplacesRail) {
            Box(Modifier.onSizeChanged { onInlineErrorHeight(it.height + sectionGapPx) }) { seasonLoadError() }
            DisposableEffect(Unit) { onDispose { onInlineErrorHeight(0) } }
        }

        // Reserve the rail's measured height while a newly-selected season
        // loads (and for empty seasons), so the spinner/empty states don't
        // collapse the section and flash Cast & Crew up into the viewport.
        var railHeightPx by remember { mutableStateOf(0) }
        val measuredRailHeight = with(LocalDensity.current) { railHeightPx.toDp() }
        val railMinHeight = if (isSeries) maxOf(measuredRailHeight, tvSeriesEpisodeRailHeight()) else measuredRailHeight
        Box(
            modifier = Modifier
                .heightIn(min = railMinHeight),
        ) {
            when {
                loadError != null && errorReplacesRail -> seasonLoadError()
                isSeries && railEpisodes.isEmpty() &&
                    (state.isLoading || state.seasonsLoading || state.episodesLoading || awaitsUnavailableSeasonGaps) -> {
                    TvSeriesEpisodeRailSkeleton()
                }
                // Keep the loaded rail mounted during season jumps. Legacy routes use a spinner.
                state.episodesLoading && (!isSeries || railEpisodes.isEmpty()) -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = TvDetailHorizontalInset, vertical = 24.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        CircularProgressIndicator()
                    }
                }
                // A season that legitimately has zero episodes: keep the section and
                // chips mounted and say so, rather than unmounting everything and
                // stranding the user (T15a).
                // A season with gap cards and no episodes shows the cards alone.
                railEpisodes.isEmpty() && gapRail == null -> {
                    Text(
                        text = stringResource(CommonR.string.detail_episodes_empty),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                        color = Color.White.copy(alpha = 0.55f),
                        modifier = Modifier.padding(horizontal = TvDetailHorizontalInset, vertical = 8.dp),
                    )
                }
                else -> {
                    val renderEpisodeRail: @Composable (List<EpisodeListItem>) -> Unit = { episodes ->
                        TvDetailEpisodeRail(
                            episodes = episodes,
                            episodeLabels = detail.episodeLabels,
                            currentContentId = currentEpisodeRailContentId(
                                detail = detail,
                                state = state,
                                entryEpisodeContentId = entryEpisodeContentId,
                            ),
                            favoriteStates = state.episodeFavoriteStates,
                            onEpisodeSelected = onEpisodeSelected,
                            onEpisodeFocused = onEpisodeFocused.takeIf { isSeries },
                            gapRail = gapRail.takeIf { isSeries },
                            onGapFocused = onGapFocused.takeIf { isSeries },
                            onSeasonGapFocused = onSeasonGapFocused,
                            onSeasonGapSelected = onSeasonGapSelected,
                            onSetWatched = onSetEpisodeWatched,
                            onSetFavorite = onSetEpisodeFavorite,
                            // Up returns to the hero only when neither the season chips nor
                            // Retry are above the rail (they own the Up traversal when present).
                            onDirectionUp = if (showsSeasonChips || loadError != null) null else onReturnToHero,
                            usesSeriesGeometry = isSeries,
                            carouselJump = state.carouselJump.takeIf { isSeries },
                            entryFocusRequester = railEntryFocus,
                            hasPreviousEpisodes = isSeries && state.carouselPreviousSeason != null,
                            hasNextEpisodes = isSeries && state.carouselNextSeason != null,
                            carouselLoadError = state.carouselLoadError,
                            onCarouselEdgeRequested = onCarouselEdgeRequested,
                            onCarouselFocusLost = onCarouselFocusLost,
                            modifier = Modifier.onSizeChanged { railHeightPx = it.height },
                        )
                    }

                    renderEpisodeRail(railEpisodes)
                }
            }
        }
    }
}

internal fun currentEpisodeRailContentId(
    detail: ItemDetail,
    state: TvItemDetailUiState,
    entryEpisodeContentId: String? = null,
): String? =
    when (detail.type) {
        "episode" -> detail.contentId
        "series",
        "season",
        -> entryEpisodeContentId ?: state.nextUpEpisode?.contentId
        else -> null
    }

internal fun episodeEyebrowLabel(resources: Resources, detail: ItemDetail, state: TvItemDetailUiState): String {
    state.seasons.firstOrNull { it.seasonNumber == state.selectedSeason }
        ?.let { return resources.seasonLabel(it) }
    state.selectedSeason?.let { return resources.seasonLabel(it) }
    if (detail.type == "episode") {
        detail.seasonNumber?.let { return resources.seasonLabel(it) }
    }
    return resources.getString(CommonR.string.detail_thisSeason)
}

@Composable
private fun DetailsSection(
    detail: ItemDetail,
    modifier: Modifier = Modifier,
) {
    // Focusable (QA 2026-07-08): without a focus stop the D-pad drives from
    // Cast & Crew straight past Details to the Recommended rail, so the facts
    // can never be brought into view deliberately. The section is a passive
    // stop — focusing it just scroll-anchors and highlights subtly.
    var factsFocused by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .onFocusChanged { factsFocused = it.isFocused }
            .focusable()
            .background(
                color = if (factsFocused) Color.White.copy(alpha = 0.06f) else Color.Transparent,
                shape = RoundedCornerShape(18.dp),
            )
            .padding(horizontal = TvDetailsFocusInset, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        TvDetailSectionHeader(title = stringResource(CommonR.string.detail_details))
        TvDetailFactsTable(detail = detail)
    }
}

/**
 * Inner inset between the Details focus-highlight box and its text; the
 * caller subtracts it from the safe-area padding so the text stays aligned
 * with the other sections while the box breathes around it.
 */
private val TvDetailsFocusInset = 20.dp

@Composable
private fun TvAudiobookPartsSection(
    tracks: List<AudioPlaybackTrack>,
    versions: List<FileVersion>,
    onPartSelected: (AudioPlaybackTrack) -> Unit,
    firstRowUpFocusRequester: FocusRequester?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.widthIn(max = 720.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TvDetailSectionHeader(title = stringResource(CommonR.string.detail_audiobook_parts))
        val resources = localizedResources()
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            tracks.forEachIndexed { index, track ->
                val version = versions.firstOrNull { it.fileId == track.fileId }
                TvAudiobookDetailActionRow(
                    title = audiobookPartTitle(resources, version, track.index),
                    subtitle = audiobookPartSubtitle(resources, version),
                    trailing = audiobookDurationLabel(track.durationSeconds),
                    onClick = { onPartSelected(track) },
                    upFocusRequester = if (index == 0) firstRowUpFocusRequester else null,
                )
            }
        }
    }
}

/**
 * tvOS `TVAudiobookDetailSections.aboutSection`: one full-width focus stop
 * holding the description beside the book's facts. Select shows the whole
 * description in place (tvOS opens it full screen) when it is cut off; a
 * description taller than the card scrolls with Down and Up before focus
 * leaves the card.
 */
/** Tall enough for most descriptions, short enough to stay on one screen with its heading. */
private val AboutExpandedMaxHeight = 300.dp

/** About three lines of the description per Down or Up. */
private val AboutScrollStep = 63.dp

@Composable
private fun TvAudiobookAboutSection(
    overview: String,
    facts: List<Pair<String, String>>,
    upFocusRequester: FocusRequester?,
    onDirectionUp: (() -> Boolean)?,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val textScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val scrollStep = with(LocalDensity.current) { AboutScrollStep.toPx() }
    LaunchedEffect(expanded) { if (!expanded) textScroll.scrollTo(0) }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TvDetailSectionHeader(title = stringResource(CommonR.string.audiobook_about_title))
        Surface(
            onClick = { expanded = !expanded },
            interactionSource = interactionSource,
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Color.Transparent,
                contentColor = Color.White,
                focusedContainerColor = Color.White.copy(alpha = 0.08f),
                focusedContentColor = Color.White,
                pressedContainerColor = Color.White.copy(alpha = 0.12f),
                pressedContentColor = Color.White,
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown -> if (expanded && textScroll.canScrollForward) {
                            scope.launch { textScroll.animateScrollBy(scrollStep) }
                            true
                        } else {
                            false
                        }
                        Key.DirectionUp -> if (expanded && textScroll.canScrollBackward) {
                            scope.launch { textScroll.animateScrollBy(-scrollStep) }
                            true
                        } else {
                            onDirectionUp?.invoke() == true
                        }
                        else -> false
                    }
                }
                .then(if (upFocusRequester != null) Modifier.focusProperties { up = upFocusRequester } else Modifier),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(40.dp),
            ) {
                if (overview.isNotEmpty()) {
                    Text(
                        text = overview,
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        color = Color.White.copy(alpha = if (isFocused) 0.95f else 0.82f),
                        maxLines = if (expanded) Int.MAX_VALUE else 4,
                        overflow = TextOverflow.Ellipsis,
                        // tvOS keeps the description to a readable measure with
                        // the facts right beside it.
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .widthIn(max = 500.dp)
                            .then(
                                if (expanded) {
                                    Modifier.heightIn(max = AboutExpandedMaxHeight).verticalScroll(textScroll)
                                } else {
                                    Modifier
                                },
                            ),
                    )
                }
                if (facts.isNotEmpty()) {
                    Column(
                        modifier = Modifier.width(240.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        facts.forEach { (label, value) ->
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(
                                    text = label.displayUppercase(),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.2.sp,
                                    color = Color.White.copy(alpha = 0.5f),
                                    maxLines = 1,
                                )
                                Text(
                                    text = value,
                                    fontSize = 14.sp,
                                    color = Color.White.copy(alpha = 0.9f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvAudiobookNarrationsSection(
    narrations: List<AudiobookNarration>,
    onNarrationSelected: (AudiobookNarration) -> Unit,
    firstRowUpFocusRequester: FocusRequester?,
    onDirectionUp: (() -> Boolean)?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.widthIn(max = 720.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TvDetailSectionHeader(title = stringResource(CommonR.string.detail_audiobook_alternateNarrations))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            narrations.forEachIndexed { index, narration ->
                TvAudiobookDetailActionRow(
                    title = narration.title,
                    subtitle = narration.narrators.joinToString(", ").takeIf { it.isNotBlank() },
                    trailing = narration.year?.takeIf { it > 0 }?.let { LocaleFormat.integer(it, currentNumberLocale()) },
                    onClick = { onNarrationSelected(narration) },
                    upFocusRequester = if (index == 0) firstRowUpFocusRequester else null,
                    onDirectionUp = if (index == 0) onDirectionUp else null,
                )
            }
        }
    }
}

@Composable
private fun TvAudiobookRelatedRailSection(
    title: String,
    items: List<MediaRelatedItem>,
    onItemDetail: (String) -> Unit,
    upFocusRequester: FocusRequester,
    onDirectionUp: () -> Boolean,
    modifier: Modifier = Modifier,
) {
    val rowItems = remember(items) { items.mapNotNull(::audiobookRelatedItemToSectionItem) }
    if (rowItems.isEmpty()) return

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        TvDetailSectionHeader(title = title)
        TvMediaRow(
            title = title,
            showHeader = false,
            items = rowItems,
            onItemClick = onItemDetail,
            style = TvRowStyle.Poster,
            horizontalPadding = 0.dp,
            rowTopPadding = 0.dp,
            rowBottomPadding = 0.dp,
            upFocusRequester = upFocusRequester,
            onDirectionUp = onDirectionUp,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvAudiobookDetailActionRow(
    title: String,
    subtitle: String?,
    trailing: String?,
    onClick: () -> Unit,
    upFocusRequester: FocusRequester? = null,
    onDirectionUp: (() -> Boolean)? = null,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val secondaryColor = if (isFocused) Color.Black.copy(alpha = 0.62f) else Color.White.copy(alpha = 0.58f)
    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.06f),
            contentColor = Color.White,
            focusedContainerColor = Color.White,
            focusedContentColor = Color.Black,
            pressedContainerColor = Color.White,
            pressedContentColor = Color.Black,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.015f),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                shape = RoundedCornerShape(8.dp),
            ),
            focusedBorder = Border(
                border = BorderStroke(1.5.dp, Color.Black.copy(alpha = 0.18f)),
                shape = RoundedCornerShape(8.dp),
            ),
        ),
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onDirectionUp != null) {
                    Modifier.onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp) {
                            onDirectionUp.invoke()
                        } else {
                            false
                        }
                    }
                } else {
                    Modifier
                },
            )
            .then(
                if (upFocusRequester != null) {
                    Modifier.focusProperties { up = upFocusRequester }
                } else {
                    Modifier
                },
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                subtitle?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = secondaryColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            trailing?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = secondaryColor,
                    maxLines = 1,
                )
            }
        }
    }
}

// MARK: - Helpers

private data class TvAudiobookDisplayChapter(
    val title: String,
    /** Whole-book (global) start offset; the chapter tap seeks here. */
    val startSeconds: Double,
    val endSeconds: Double?,
)

/**
 * Chapter list for the detail dialog, in whole-book (global) space.
 *
 * Multi-part books use the stitched [AudiobookTimeline.chapters] (each chapter's
 * `startSeconds` already offset by its part's start) so a tap jumps to the right
 * place in the right part. Single-part / no-timeline books keep the single
 * file's own chapters unchanged, so their behaviour is exactly as before.
 */
private fun audiobookDisplayChapters(
    resources: Resources,
    timeline: AudiobookTimeline?,
    versions: List<FileVersion>,
): List<TvAudiobookDisplayChapter> {
    if (timeline != null && !timeline.isSingle) {
        return timeline.chapters.map { chapter ->
            TvAudiobookDisplayChapter(
                title = chapter.title?.trim()?.takeIf { it.isNotBlank() }
                    ?: resources.getString(CommonR.string.detail_audiobook_chapter, LocaleFormat.integer(chapter.index + 1)),
                startSeconds = chapter.startSeconds,
                endSeconds = chapter.endSeconds,
            )
        }
    }
    val file = timeline?.tracks?.firstOrNull()?.fileId
        ?.let { fileId -> versions.firstOrNull { it.fileId == fileId } }
        ?: versions.firstOrNull()
    return file?.chapters.orEmpty().mapIndexed { index, chapter ->
        TvAudiobookDisplayChapter(
            title = audiobookChapterTitle(resources, index, chapter),
            startSeconds = chapter.startSeconds,
            endSeconds = chapter.endSeconds,
        )
    }
}

private fun audiobookChapterTitle(
    resources: Resources,
    fallbackIndex: Int,
    chapter: VersionChapter,
): String = chapter.title.trim().takeIf { it.isNotBlank() }
    ?: resources.getString(CommonR.string.detail_audiobook_chapter, LocaleFormat.integer(fallbackIndex + 1))

/** Part row label: the file name when present, else "Part {presentationPartIndex}"
 *  (falling back to the 0-based track [position], displayed 1-based). Mirrors the
 *  phone AudiobookDetailContent `partTitle`. */
private fun audiobookPartTitle(resources: Resources, version: FileVersion?, position: Int): String {
    version?.fileName?.takeIf { it.isNotBlank() }?.let { return it }
    return resources.getString(CommonR.string.detail_audiobook_part, LocaleFormat.integer(audiobookPartNumber(version, position)))
}

internal fun audiobookPartNumber(version: FileVersion?, position: Int): Int =
    version?.presentationPartIndex?.let { if (it <= 0) it + 1 else it } ?: (position + 1)

private fun audiobookPartSubtitle(resources: Resources, part: FileVersion?): String? =
    listOfNotNull(
        part?.codecAudio?.takeIf { it.isNotBlank() }?.uppercase(),
        part?.container?.takeIf { it.isNotBlank() }?.uppercase(),
        part?.bitrate?.takeIf { it > 0 }?.let { resources.getString(CommonR.string.settings_rate_kbps, LocaleFormat.integer(it / 1000)) },
    )
        .joinToString("  ")
        .takeIf { it.isNotBlank() }

private fun audiobookDurationLabel(seconds: Double): String? =
    seconds.takeIf { it.isFinite() && it > 0.0 }?.let(::formatAudiobookTime)

private fun audiobookRelatedItemToSectionItem(item: MediaRelatedItem): SectionItem? {
    val contentId = item.contentId.takeIf { it.isNotBlank() } ?: return null
    val title = item.title.takeIf { it.isNotBlank() } ?: return null
    return SectionItem(
        contentId = contentId,
        type = "audiobook",
        title = title,
        year = item.year ?: 0,
        posterUrl = item.posterUrl,
    )
}

private fun sectionItemToAudiobookRelatedItem(item: SectionItem): MediaRelatedItem =
    MediaRelatedItem(
        contentId = item.contentId,
        title = item.title,
        year = item.year.takeIf { it > 0 },
        posterUrl = item.posterUrl,
    )

internal fun org.siloserver.silo.model.catalog.LeafItemUserData.resumePositionSeconds(): Double? =
    detailResumePosition(this)

/**
 * Hero Play button label. Movie / episode detail keep the plain Play /
 * Resume<hms> form; series / season detail target the next-up episode and read
 * "Play S2:E3" / "Resume S2:E3" (series) or "Play E4" / "Resume E4"
 * (season). A multi-episode video reads its range on both, "Play S1·E4–E5"
 * / "Resume S1·E4–E5", and a date-labeled series its air date ("Play Nov 20,
 * 2026") or a plain "Resume". Mirrors silo-apple's `playButtonLabel(for:)`.
 */
private fun playButtonLabel(
    resources: Resources,
    isSeriesOrSeason: Boolean,
    seriesContainer: Boolean,
    nextUp: EpisodeListItem?,
    hasResume: Boolean,
    resumePosition: Double?,
    episodeLabels: String? = null,
): String {
    // A date-labeled series (sports): "Play Nov 20, 2026"; resuming reads a plain
    // "Resume", since the catalog's "Resume %s" names a time, not a date.
    val airDate = nextUp?.let { EpisodeLabel.airDate(episodeLabels, it.airDate) }
    if (isSeriesOrSeason && airDate != null) {
        return if (hasResume) {
            resources.getString(CommonR.string.detail_resume)
        } else {
            resources.getString(CommonR.string.detail_playEpisodeCode, airDate.text(resources))
        }
    }
    // A video holding several episodes plays its range: "Play S1·E4–E5",
    // "Resume S1·E4–E5", on a season page too.
    if (isSeriesOrSeason && nextUp != null && EpisodeRange.isMultiEpisode(nextUp)) {
        val label = if (hasResume) CommonR.string.detail_resumeEpisodeCode else CommonR.string.detail_playEpisodeCode
        return resources.getString(label, EpisodeLabel.code(nextUp, EpisodeCodeStyle.Dotted).text(resources))
    }
    if (isSeriesOrSeason && nextUp != null) {
        val season = LocaleFormat.codeNumber(nextUp.seasonNumber)
        val episode = LocaleFormat.codeNumber(nextUp.episodeNumber)
        return when {
            seriesContainer && hasResume -> resources.getString(CommonR.string.detail_resumeEpisode, season, episode)
            seriesContainer -> resources.getString(CommonR.string.detail_playEpisode, season, episode)
            hasResume -> resources.getString(CommonR.string.detail_resumeEpisodeNumber, episode)
            else -> resources.getString(CommonR.string.detail_playEpisodeNumber, episode)
        }
    }
    return if (hasResume && resumePosition != null) {
        resources.getString(CommonR.string.detail_resumeAt, resumePosition.formatHms())
    } else {
        resources.getString(CommonR.string.common_play)
    }
}

private fun Double.formatHms(): String {
    val totalSeconds = roundToInt().coerceAtLeast(0)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return LocaleFormat.clock(hours, minutes, seconds)
}

/** Approved tvOS 64pt body rhythm and 140pt page tail at Android's 0.5 scale. */
internal val TvDetailSectionGap = 32.dp
internal val TvDetailPageBottomPadding = 70.dp
internal val TvDetailHorizontalInset = 50.dp

/** Pending-return id of the box set row's Explore all card; content ids never contain NUL. */
private const val BoxSetExploreAllReturnId = "\u0000box-set-explore-all"

/** The rail a pending focus return belongs to. */
private enum class TvDetailReturnRail { Similar, BoxSet, Collections, Trailers }

private val TvDetailDefaultTint = Color(red = 0.04f, green = 0.12f, blue = 0.14f)
private const val TvDetailTintOpacity = 0.42f

/**
 * The sampled tint is composited over black into a fully opaque color. Keeping
 * this pure makes it explicit that detail never uses a live blur/material.
 */
internal fun tvDetailPageSurfaceColor(sampledTint: Color?): Color {
    val tint = sampledTint ?: TvDetailDefaultTint
    return Color(
        red = tint.red * TvDetailTintOpacity,
        green = tint.green * TvDetailTintOpacity,
        blue = tint.blue * TvDetailTintOpacity,
        alpha = 1f,
    )
}

internal data class TvDetailHeroArtwork(
    val url: String?,
    val thumbhash: String?,
)

/**
 * Item detail responses can legitimately omit series/season artwork even
 * though their loaded episode rows carry landscape stills. Prefer an episode's
 * series backdrop, then the real backdrop, then an episodic landscape still; never stretch a portrait poster
 * across a movie/series hero. A still that spoiler protection hides is never
 * shown full-size here: only its ThumbHash colour field is used.
 */
internal fun resolveTvDetailHeroArtwork(
    detail: ItemDetail,
    nextUpEpisode: EpisodeListItem?,
    spoilerPrefs: EpisodeSpoilerPrefs = EpisodeSpoilerPrefs.NONE,
): TvDetailHeroArtwork {
    // An episode's series backdrop is never a still, so protection keeps it.
    detail.seriesHeroBackdrop()?.let { return TvDetailHeroArtwork(it.url, it.thumbhash) }
    if (!detail.backdropUrl.isNullOrBlank() || !detail.backdropThumbhash.isNullOrBlank()) {
        val hidesBackdrop = detail.type.equals("episode", ignoreCase = true) &&
            spoilerPrefs.hidesImage(EpisodeSpoilers.isUnwatched(detail.userData), detail.backdropIsEpisodeStill)
        return TvDetailHeroArtwork(detail.backdropUrl.takeUnless { hidesBackdrop }, detail.backdropThumbhash)
    }
    return when (detail.type.lowercase()) {
        "series", "season" -> {
            val hidesStill = nextUpEpisode != null &&
                spoilerPrefs.hidesImage(EpisodeSpoilers.isUnwatched(nextUpEpisode.userData), nextUpEpisode.stillIsEpisodeStill)
            TvDetailHeroArtwork(
                nextUpEpisode?.stillUrl.takeUnless { hidesStill },
                nextUpEpisode?.stillThumbhash,
            )
        }
        "episode" -> TvDetailHeroArtwork(
            detail.posterUrl.takeUnless {
                spoilerPrefs.hidesImage(EpisodeSpoilers.isUnwatched(detail.userData), detail.posterIsEpisodeStill)
            },
            detail.posterThumbhash,
        )
        else -> TvDetailHeroArtwork(null, null)
    }
}

/**
 * The ONE motion spec for every scroll on the detail page — section anchors,
 * return-to-hero, and the fallback bring-into-view. tvOS's detail focus
 * choreography runs `easeInOut(0.45)` (`TVDetailFocusScroll.swift`); here a
 * slightly quicker fast-out/slow-in reads calmer over long distances than
 * ease-in-out (which lurches mid-flight) and the page no longer mixes a
 * 260ms anchor with a 620ms rail reveal.
 */
private val DetailAnchorScrollSpec = tween<Float>(durationMillis = 400, easing = FastOutSlowInEasing)

/** tvOS Series uses a slower, single smooth curve when supporting content
 * hands focus back to the fixed Season/Episodes/Version viewport. */
private val SeriesPrimaryScrollSpec = tween<Float>(durationMillis = 800, easing = FastOutSlowInEasing)

/**
 * Where a body section's top edge lands when focus enters it, as a fraction
 * of the viewport height. Anchoring the SECTION (not the focused card) means
 * Cast, Details and More Like This all frame identically, so each Down is a
 * uniform section-sized step instead of a gutter nudge of a different size.
 */
private const val DetailSectionAnchorFraction = 0.18f

/**
 * Anchors the section to a fixed viewport line the moment focus ENTERS it
 * (moving within the section does nothing). [targetY] receives the section's
 * height and the viewport height and returns the y (in viewport px) its top
 * should sit at. The generalisation of the episodes-section centering, so
 * every body section shares one choreography.
 */
private fun Modifier.detailSectionAnchor(
    listState: LazyListState,
    scope: CoroutineScope,
    targetY: (sectionHeight: Float, viewportHeight: Float) -> Float,
): Modifier = composed {
    var hasFocus by remember { mutableStateOf(false) }
    var topInRoot by remember { mutableStateOf<Float?>(null) }
    var height by remember { mutableStateOf(0f) }
    this
        .onGloballyPositioned { coords ->
            topInRoot = coords.positionInRoot().y
            height = coords.size.height.toFloat()
        }
        .onFocusChanged { focusState ->
            val nowFocused = focusState.hasFocus
            if (nowFocused && !hasFocus) {
                scope.launch {
                    // Let the focus system enqueue its automatic bring-into-view
                    // first, then cancel/replace that scroll with the anchor.
                    withFrameNanos { }
                    if (!hasFocus) return@launch
                    val top = topInRoot ?: return@launch
                    val viewport = listState.layoutInfo.viewportSize.height.toFloat()
                    listState.animateScrollBy(
                        value = top - targetY(height, viewport),
                        animationSpec = DetailAnchorScrollSpec,
                    )
                }
            }
            hasFocus = nowFocused
        }
}

/** Section-top anchor shared by Cast, Details and More Like This. */
private fun Modifier.detailBodySectionAnchor(listState: LazyListState, scope: CoroutineScope): Modifier =
    detailSectionAnchor(listState, scope) { _, viewport -> viewport * DetailSectionAnchorFraction }

/**
 * Paced anchor scroll used for the return-to-hero jump.
 * `animateScrollToItem` animates with a fixed internal spec that can't be
 * customized, so when the target item is already composed we animate the
 * exact remaining distance with our own spec; otherwise (deep off-screen
 * target) fall back to the stock jump.
 */
private suspend fun LazyListState.animateScrollToItemPaced(index: Int) {
    val item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    if (item != null) {
        animateScrollBy(
            value = item.offset.toFloat(),
            animationSpec = DetailAnchorScrollSpec,
        )
    } else {
        animateScrollToItem(index)
    }
}

/**
 * Restores the complete Series primary viewport without the stock LazyList
 * snap that otherwise appears when the hero item has already been disposed.
 * This page has two vertical list items (hero + body), so the measured hero
 * height plus the body's current offset gives the exact distance back to the
 * top, or to [restOffsetPx] while large text or a failed season's message
 * pushes the rail down.
 */
private suspend fun LazyListState.animateSeriesPrimaryViewport(heroHeightPx: Int, restOffsetPx: Int) {
    // Not laid out yet, as when Back returns to a rail further down.
    if (heroHeightPx <= 0) {
        animateScrollToItem(0, restOffsetPx)
        return
    }
    val distance = when (firstVisibleItemIndex) {
        0 -> (restOffsetPx - firstVisibleItemScrollOffset).toFloat()
        1 -> (restOffsetPx - heroHeightPx - firstVisibleItemScrollOffset).toFloat()
        else -> {
            animateScrollToItem(0)
            return
        }
    }
    if (distance != 0f) {
        animateScrollBy(
            value = distance,
            animationSpec = SeriesPrimaryScrollSpec,
        )
    }
}

/**
 * Wall-clock budget for the More Like This rail to load a restore target.
 *
 * Deliberately short. Landing back on the card you came from is a nicety, and
 * one that stops being welcome the moment the user has started doing something
 * else — a restore that fires seconds later reads as the app yanking focus, not
 * as helpfulness. Past this the ordinary hero fallback runs instead.
 *
 * Bounds the DATA wait only. Once the target resolves, focus attachment gets a
 * further ~80 frames, so the whole restore can outlast this value.
 */
/**
 * Frames the cast return-restore will keep trying for. Was an open-coded
 * `for (attempt in 0 until 40)`; the number is preserved so the window is the
 * same length it has always been.
 */
private const val CAST_RESTORE_MAX_ATTEMPTS = 40

private const val RESTORE_DATA_TIMEOUT_MS = 1_500L

/**
 * Wall-clock ceiling on the focus-attachment retries.
 *
 * The retry budget is a frame count because attachment is a composition
 * concern, but a frame count is not a duration — at 24Hz eighty frames is over
 * three seconds, and with frame production paused it is unbounded. This caps
 * how long the viewer can be fighting a restore for.
 */
private const val RESTORE_ATTACH_TIMEOUT_MS = 2_000L

/** Enough frames for the episode rail to appear and scroll to its entry card. */
private const val RETURN_FOCUS_MIN_FRAMES = 30

/**
 * Asks for focus each frame while [isPending]. A player screen can refuse to
 * give focus up until it has faded out, so one request, or a few, can all be
 * refused. When that screen goes, Android focuses the page's first control,
 * Play, so [isPending] has to watch the card and not just any focus.
 *
 * Stops only after both [RESTORE_ATTACH_TIMEOUT_MS] and
 * [RETURN_FOCUS_MIN_FRAMES]: a slow device can spend longer than the timeout
 * drawing the page's first frames. Neither counts while [isLoading]: the next
 * episode can be in a season that is still being read.
 */
private suspend fun requestReturnFocus(isPending: () -> Boolean, isLoading: () -> Boolean, requestFocus: () -> Unit) {
    var startedAt = withFrameNanos { it }
    var frames = 0
    while (isPending()) {
        requestFocus()
        val now = withFrameNanos { it }
        if (isLoading()) {
            startedAt = now
            frames = 0
        } else if (++frames >= RETURN_FOCUS_MIN_FRAMES && now - startedAt >= RESTORE_ATTACH_TIMEOUT_MS * 1_000_000) {
            return
        }
    }
}

/** Direction keys that count as the viewer steering for themselves. */
private val tvDirectionalKeys = setOf(
    Key.DirectionUp,
    Key.DirectionDown,
    Key.DirectionLeft,
    Key.DirectionRight,
)
