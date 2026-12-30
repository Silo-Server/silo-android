package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.android.ui.navigation.rememberDetailListState
import org.siloserver.silo.android.ui.metadata.*
import org.siloserver.silo.android.ui.screens.collections.rememberCollectionPicker
import org.siloserver.silo.common.episodegaps.rememberEpisodeGapsController
import org.siloserver.silo.common.episodegaps.rememberSeasonPicker
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.localizedResources
import android.content.res.Resources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.android.ui.components.MediaActionRow
import org.siloserver.silo.android.ui.components.WatchedActionRow
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.theme.SiloBackground
import org.siloserver.silo.android.ui.util.rememberDominantColor
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.ItemExtra
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.SeasonPicker
import org.siloserver.silo.model.catalog.trailerRailEntries
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.common.episodegaps.rememberEpisodeGapRail
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling

/**
 * Phone series detail. Cinematic backdrop hero up top, then a scrollable
 * body of season chips + episode list, cast, and the details list.
 */
@Composable
fun SeriesDetailContent(
    detail: ItemDetail,
    similarItems: List<org.siloserver.silo.model.catalog.BrowseItem> = emptyList(),
    /** The collections row; null shows none. */
    collectionsRow: org.siloserver.silo.viewmodel.ItemCollectionsRow? = null,
    onCollectionClick: (org.siloserver.silo.model.section.SectionCollectionCard) -> Unit = {},
    onCollectionItemClick: (org.siloserver.silo.model.catalog.BrowseItem) -> Unit = {},
    seasons: List<Season>,
    selectedSeasonNumber: Int,
    episodes: List<EpisodeListItem>,
    episodesBySeason: Map<Int, List<EpisodeListItem>>,
    isLoadingEpisodes: Boolean,
    /** Why the seasons or episodes are missing or old, with a way to read them again. */
    episodesLoadError: UiText? = null,
    onRetryEpisodes: () -> Unit = {},
    isFavorite: Boolean,
    isInWatchlist: Boolean,
    nextEpisodeLabel: String?,
    selectedEpisodeContentId: String?,
    selectedEpisodeDetail: ItemDetail?,
    isLoadingSelectedEpisodeDetail: Boolean,
    selectedVersionIndex: Int,
    isAutoVersion: Boolean,
    preferredQuality: String?,
    selectedAudioIndex: Int?,
    selectedSubtitleIndex: Int?,
    preferredSubtitleLanguage: String?,
    /** The profile whose subtitle preferences Auto falls back to; null until known. */
    activeProfile: Profile?,
    onVersionSelected: (Int?) -> Unit,
    onEditionSelected: (String) -> Unit,
    onAudioSelected: (Int?) -> Unit,
    onSubtitleSelected: (Int?) -> Unit,
    /** Null while there is no episode to play: they are loading, failed to load, or there are none. */
    onPlayClick: (() -> Unit)?,
    onPlayFromBeginning: (() -> Unit)? = null,
    resumeStoppedAtLabel: String? = null,
    /** Says what Play does, where that is not to play or resume here. */
    playLabel: String? = null,
    primaryProgress: Float?,
    onEpisodePlayClick: (String, Double?) -> Unit,
    onEpisodePlayFromBeginning: (String) -> Unit,
    onEpisodeDetailClick: (String) -> Unit,
    onEpisodeWatchedChange: (String, Boolean) -> Unit,
    onSeasonSelected: (Int) -> Unit,
    /** A season the library has none of was picked; it has no episodes to read. */
    onUnavailableSeasonSelected: (Int) -> Unit = onSeasonSelected,
    /** The page's list of such seasons has answered: their numbers, to drop a selection it no longer lists. */
    onUnavailableSeasonsSettled: (Set<Int>) -> Unit = {},
    onSeasonWatchedChange: ((Season, Boolean) -> Unit)? = null,
    // Shuffle the whole series, or the season on screen; null where the
    // server doesn't offer that scope.
    onShuffleSeries: (() -> Unit)? = null,
    onShuffleSeason: ((Season) -> Unit)? = null,
    onFavoriteClick: () -> Unit,
    onWatchlistClick: () -> Unit,
    /** Marks every episode of the series; the hero's Watched button marks the shown episode. */
    onToggleSeriesWatched: () -> Unit,
    onPersonClick: (String) -> Unit,
    onSimilarItemClick: (String) -> Unit,
    onPlayExtra: (ItemExtra) -> Unit = {},
    onSeriesDownloadClick: (() -> Unit)? = null,
    /** Opens the monitoring options; null where the series can't be monitored. */
    onMonitorClick: (() -> Unit)? = null,
    /** The monitored series' status line; it draws nothing for any other series. */
    monitorBanner: @Composable () -> Unit = {},
    onEpisodeDownloadClick: (() -> Unit)? = null,
    episodeDownloadState: DetailDownloadState = DetailDownloadState(),
    downloadOffer: DetailDownloadOffer = DetailDownloadOffer.Available,
    episodeDownloadActions: DetailDownloadActions? = null,
    /** Series-level roll-up across ALL seasons: isDownloaded when every episode
     *  is downloaded, progress = downloaded/total fraction while partial. */
    seriesDownloadState: DetailDownloadState = DetailDownloadState(),
    /** Downloads the season on screen; null where the server doesn't offer season downloads. */
    onSeasonDownloadClick: ((Season) -> Unit)? = null,
    isSeasonDownloaded: Boolean = false,
    /** The Watch Party overflow action (host, add, or suggest), when one applies. */
    partyAction: org.siloserver.silo.android.ui.screens.watchparty.DetailPartyAction? = null,
    /** The same action for any episode, in its card's long-press menu. */
    episodePartyAction: (EpisodeListItem) -> org.siloserver.silo.android.ui.screens.watchparty.DetailPartyAction? = { null },
    /** Opens Catch Me Up for the episode Play would start; null when there is nothing to recap. */
    onCatchMeUp: (() -> Unit)? = null,
    trailerFetch: TrailerFetchState = TrailerFetchState.Hidden,
    onFindTrailers: () -> Unit = {},
    onCollectionsChanged: () -> Unit = {},
    translation: (@Composable () -> Unit)? = null,
    // The season whose translation job, which fills its episodes' descriptions, is running.
    translatingSeasonContentId: String? = null,
    /** The library the page was opened from; picks the series' presentation for its gaps. */
    libraryId: Int? = null,
    modifier: Modifier = Modifier,
) {
    val dominantColor by rememberDominantColor(
        imageUrl = detail.backdropUrl,
        fallback = SiloBackground,
        thumbhash = detail.backdropThumbhash,
    )
    val addToCollection = rememberCollectionPicker(detail.contentId, detail.title, onCollectionsChanged)

    val sourceTokens = HeroMetadata.seriesSourceTokens(detail)
    val factsLine = HeroMetadata.seriesFactsLine(detail, seasons)

    // The season picker also lists the seasons the library has none of;
    // selecting one shows its episodes as gap cards.
    val gapsController = rememberEpisodeGapsController(detail.contentId, libraryId)
    LaunchedEffect(gapsController, detail.contentId) { gapsController.loadSeasons(detail.contentId) }
    val gapsState = gapsController.state.collectAsState().value
    // Back from another page, this read may no longer list the season still
    // selected: once it answers, such a selection returns to the opening season.
    LaunchedEffect(gapsState.unavailableSeasonsSettled, gapsState.unavailableSeasons, seasons, selectedSeasonNumber) {
        if (gapsState.unavailableSeasonsSettled && seasons.isNotEmpty()) {
            onUnavailableSeasonsSettled(SeasonPicker.listedSeasonNumbers(gapsState.unavailableSeasons))
        }
    }
    val seasonPicker = rememberSeasonPicker(seasons, gapsState.unavailableSeasons, resetKey = detail.contentId)
    val selectedUnavailableSeason = seasonPicker.season(selectedSeasonNumber)
    // Such a season's rail is its gap cards alone: it loads until they answer,
    // and back from another page until the list read again answers.
    val awaitsUnavailableSeasonGaps = selectedUnavailableSeason?.let { !gapsState.gapsAnswered(it.contentId) } == true ||
        (!gapsState.unavailableSeasonsSettled && SeasonPicker.selectsUnavailableSeason(seasons, selectedSeasonNumber))
    val selectedSeason = selectedUnavailableSeason ?: seasons.firstOrNull { it.seasonNumber == selectedSeasonNumber }
    // Nothing to play while a season the library has none of is selected:
    // decided from the library seasons, since the unavailable list is read
    // again on return from another page. Watch Party plays the episode Play
    // would, so it drops out with Play, as on TV.
    val offersPlay = !SeasonPicker.selectsUnavailableSeason(seasons, selectedSeasonNumber)
    val seasonPartyAction = partyAction.takeIf { offersPlay }
    val gapRail = rememberEpisodeGapRail(
        series = detail,
        season = selectedSeason,
        episodes = episodes,
        episodesLoading = isLoadingEpisodes,
        libraryId = libraryId,
        controller = gapsController,
    )
    // An episode folded into another row's video (opened from search or an
    // old link) is no rail row; its page shows it from that row's video.
    val foldedAnchor = EpisodeRange.anchorOf(episodes, selectedEpisodeContentId)
    val selectedEpisode = EpisodeRange.rowFor(episodes, selectedEpisodeContentId)
    val loadedSelectedEpisodeDetail = selectedEpisodeDetail
        ?.takeIf { it.contentId == selectedEpisodeContentId }
    // A video holding several episodes is listed as its first one. Its card
    // offers a tab per episode, and More manages the one whose tab is chosen.
    val partSelection = remember(detail.contentId) { EpisodePartSelection() }
    // Opened for a later episode of such a video, the card starts on its tab.
    LaunchedEffect(partSelection, foldedAnchor?.contentId, selectedEpisodeContentId) {
        if (foldedAnchor != null) {
            val part = EpisodeRange.parts(foldedAnchor).indexOfFirst { it.contentId == selectedEpisodeContentId }
            partSelection.select(foldedAnchor.contentId, part)
        }
    }
    val selectedRow = foldedAnchor ?: selectedEpisode
    val hidesSelectedRowOverview = LocalEpisodeSpoilerPrefs.current
        .hidesOverview(EpisodeSpoilers.isUnwatched(selectedRow?.userData))
    val selectedPart = partSelection.tabs(selectedRow, hidesSelectedRowOverview)?.selected
    // iOS keeps the series cast credit stable while the selected episode's
    // playback options change. Reusing the series credit avoids
    // replacing it with a skeleton (and repainting different names) on every
    // horizontal episode selection.
    val resources = localizedResources()
    val mediaInfoVersion = loadedSelectedEpisodeDetail?.versions?.getOrNull(selectedVersionIndex)
    val mediaInfo = remember(resources, mediaInfoVersion) { mediaInfoOf(resources, mediaInfoVersion) }
    var mediaInfoExpanded by rememberSaveable(detail.contentId) { mutableStateOf(false) }
    val seriesCastNames = remember(detail.contentId, detail.cast) {
        detail.cast.take(3).map { it.name }.takeIf { it.isNotEmpty() }?.joinToString(separator = ", ")
    }
    val fixedSeriesCredit = seriesCastNames?.let { stringResourceWithNames(CommonR.string.detail_starring, it) }
    val markableSelectedSeason = selectedSeason?.takeIf {
        onSeasonWatchedChange != null && it.episodeCount > 0
    }
    // Hidden on a season with fewer than two playable episodes.
    val shuffleableSelectedSeason = selectedSeason?.takeIf {
        onShuffleSeason != null && org.siloserver.silo.model.shuffle.canShuffleSeason(episodes)
    }
    // A season the library has none of has nothing to download.
    val downloadableSelectedSeason = selectedSeason?.takeIf {
        onSeasonDownloadClick != null && selectedUnavailableSeason == null && it.episodeCount > 0
    }
    val episodeCountSubtitle = selectedSeason?.episodeCount?.takeIf { it > 0 }?.let { count ->
        pluralStringResource(CommonR.plurals.detail_episodeCount, count, count, LocaleFormat.integer(count))
    }

    val playbackSelector: @Composable () -> Unit = {
        if (selectedEpisodeContentId != null) {
            when {
                isLoadingSelectedEpisodeDetail || loadedSelectedEpisodeDetail == null ->
                    PlaybackSelectorSkeleton()
                else -> {
                    val selectedVersion = loadedSelectedEpisodeDetail.versions.getOrNull(selectedVersionIndex)
                    val audioTracks = selectedVersion?.audioTracks.orEmpty()
                    val subtitleTracks = selectedVersion?.subtitleTracks.orEmpty()
                    PlaybackSelectorCard {
                        EditionVersionSelectorRows(
                            detail = loadedSelectedEpisodeDetail,
                            selectedVersionIndex = selectedVersionIndex,
                            isAutoVersion = isAutoVersion,
                            preferredQuality = preferredQuality,
                            onVersionSelected = onVersionSelected,
                            onEditionSelected = onEditionSelected,
                        )
                        PlaybackSelectorDivider()
                        AudioSelectorRow(
                            value = if (audioTracks.isEmpty()) {
                                stringResource(CommonR.string.detail_trackUnavailable)
                            } else formatAudioValueLabel(
                                resources,
                                audioTracks,
                                selectedAudioIndex,
                                selectedVersion?.effectiveAudioTrackIndex,
                            ),
                            pillValue = formatAudioPillValue(
                                resources,
                                audioTracks,
                                selectedAudioIndex,
                                selectedVersion?.effectiveAudioTrackIndex,
                            ),
                            tracks = audioTracks,
                            selectedIndex = selectedAudioIndex,
                            onSelect = onAudioSelected,
                        )
                        PlaybackSelectorDivider()
                        SubtitleSelectorRow(
                            value = if (subtitleTracks.isEmpty()) {
                                stringResource(CommonR.string.detail_trackUnavailable)
                            } else formatSubtitleValueLabel(
                                resources,
                                subtitleTracks,
                                selectedSubtitleIndex,
                                subtitleAutoContext(loadedSelectedEpisodeDetail, selectedVersion, selectedAudioIndex, activeProfile),
                            ),
                            tracks = subtitleTracks,
                            selectedIndex = selectedSubtitleIndex,
                            preferredLanguage = preferredSubtitleLanguage,
                            onSelect = onSubtitleSelected,
                        )
                    }
                }
            }
        }
    }

    // Play waits for the episode a load is about to select. Picking a season drops a tap it kept.
    // Where it already plays on a TV, Play opens the remote at once.
    val awaitsEpisode = playLabel == null && selectedEpisode == null && (isLoadingEpisodes || episodes.isNotEmpty())
    var seasonPicks by remember(detail.contentId) { mutableIntStateOf(0) }
    // So does a failed load: it returns to the season before, whose episode nobody asked for.
    val keptPlayKey = seasonPicks to (episodesLoadError != null)

    // A card's Play asks like the main one when its episode has a saved position.
    var cardResume by remember(detail.contentId) { mutableStateOf<CardResume?>(null) }
    val onCardPlayClick: (String, Double?) -> Unit = { contentId, position ->
        // The shown episode plays the version picked on the page, as the main Play does.
        val isShownEpisode = contentId == selectedEpisode?.contentId
        val asks = if (isShownEpisode) onPlayFromBeginning != null else position != null
        when {
            asks -> cardResume = CardResume(contentId, position)
            isShownEpisode -> onPlayClick?.invoke()
            else -> onEpisodePlayClick(contentId, null)
        }
    }
    cardResume?.let { choice ->
        // Read now, not at the tap: a return from the player can move the page to another episode.
        val isShownEpisode = choice.contentId == selectedEpisode?.contentId
        ResumePlaybackDialog(
            stoppedAtLabel = if (isShownEpisode) {
                resumeStoppedAtLabel
            } else {
                choice.position?.let(::formatResumeStoppedAt)
            },
            onResume = {
                if (isShownEpisode) onPlayClick?.invoke() else onEpisodePlayClick(choice.contentId, choice.position)
            },
            onPlayFromBeginning = {
                if (isShownEpisode && onPlayFromBeginning != null) {
                    onPlayFromBeginning()
                } else {
                    onEpisodePlayFromBeginning(choice.contentId)
                }
            },
            onDismiss = { cardResume = null },
        )
    }

    val feedState = rememberDetailListState()
    // A picked season can change the hero's height (one with nothing to play
    // has no Play or version card): the season row stays where it was tapped,
    // whether it is its own feed item or, on a wide screen, inside the hero.
    val heldFeedPosition = rememberHeldListPosition(feedState)
    val episodeSection: @Composable (Boolean) -> Unit = { showsEpisodeDetails ->
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (seasons.isNotEmpty()) {
                SeasonChips(
                    seasons = seasons,
                    selectedSeasonNumber = selectedSeasonNumber,
                    modifier = Modifier.holdAnchor(heldFeedPosition),
                    onSeasonSelected = { number ->
                        seasonPicks++
                        heldFeedPosition.hold(if (showsEpisodeDetails) HeroFeedItemKey else EpisodesFeedItemKey)
                        if (seasonPicker.season(number) != null) onUnavailableSeasonSelected(number) else onSeasonSelected(number)
                    },
                    onSeasonWatchedChange = onSeasonWatchedChange,
                    picker = seasonPicker,
                )
            }
            if (showsEpisodeDetails) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    SectionHeader(
                        title = seriesSeasonSectionTitle(resources, selectedSeason),
                        trailingText = episodeCountSubtitle,
                    )
                    Text(
                        text = stringResource(CommonR.string.detail_tapToFocus),
                        fontSize = 11.sp,
                        color = DetailTertiaryText,
                        modifier = Modifier.padding(horizontal = SafePadding),
                    )
                }
            } else {
                SectionHeader(
                    title = seriesSeasonSectionTitle(resources, selectedSeason),
                    trailingText = episodeCountSubtitle,
                )
            }
            CompositionLocalProvider(
                LocalEpisodePartSelection provides partSelection,
                LocalSeasonTranslating provides (selectedSeason != null && translatingSeasonContentId == selectedSeason.contentId),
            ) {
                SeasonEpisodePager(
                    seasons = seasons,
                    selectedSeasonNumber = selectedSeasonNumber,
                    episodes = episodes,
                    episodesBySeason = episodesBySeason,
                    isLoadingEpisodes = isLoadingEpisodes || awaitsUnavailableSeasonGaps,
                    onSeasonSelected = onSeasonSelected,
                    onEpisodePlayClick = onCardPlayClick,
                    onEpisodeDetailClick = onEpisodeDetailClick,
                    onEpisodeWatchedChange = onEpisodeWatchedChange,
                    episodePartyAction = episodePartyAction,
                    // A folded episode has no card; its row is the current one.
                    highlightContentId = foldedAnchor?.contentId ?: selectedEpisodeContentId,
                    showsSeasonSelector = false,
                    selectsCenteredEpisode = !showsEpisodeDetails,
                    allowsSeasonPaging = false,
                    tapToFocusEpisode = showsEpisodeDetails,
                    episodeLabels = detail.episodeLabels,
                    gapRail = gapRail,
                    loadError = episodesLoadError,
                    onRetry = onRetryEpisodes,
                )
            }
        }
    }

    ReportDetailScroll(feedState)
    val primaryLabel = if (awaitsEpisode) {
        stringResource(CommonR.string.detail_episodes_loading)
    } else {
        playLabel ?: computePlayLabel(
            resources,
            detail,
            nextEpisodeLabel = selectedEpisode?.let { episodeNumberText(resources, it, detail.episodeLabels) }
                ?: nextEpisodeLabel,
            resumes = onPlayFromBeginning != null,
        )
    }
    val playEnabled = onPlayClick != null || awaitsEpisode
    val onPlay = rememberPlayTap(
        contentId = selectedEpisodeContentId,
        // A season the library has none of has nothing to play.
        onPlay = (onPlayClick ?: {}).takeIf { offersPlay },
        onPlayFromBeginning = onPlayFromBeginning.takeIf { offersPlay },
        resumeStoppedAtLabel = resumeStoppedAtLabel,
        enabled = onPlayClick != null,
        isLoading = awaitsEpisode,
        keptTapKey = detail.contentId to keptPlayKey,
    )
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
    val isExpandedDetailLayout = maxWidth >= ExpandedDetailBreakpoint
    val pageHeight = maxHeight
    val isLandscape = usesLandscapeDetail(maxWidth, maxHeight)
    if (isLandscape) PinnedPlay(label = primaryLabel, onPlay = onPlay, enabled = playEnabled)
    DetailPageSurface(
        backdropUrl = detail.backdropUrl,
        backdropThumbhash = detail.backdropThumbhash,
        tint = dominantColor,
    ) {
    DeferImagePresentationWhileScrolling(feedState) {
    // iOS below-fold section spacing is 36 (hero→first section 32). Use 36
    // uniformly — the closest single-value match to the iOS column rhythm.
    LazyColumn(
        state = feedState,
        modifier = Modifier
            .fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(36.dp),
    ) {
        item(key = HeroFeedItemKey, contentType = "detail-hero") {
            AdaptiveDetailHero(
                detail = detail,
                eyebrow = null,
                sourceTokens = sourceTokens,
                factsLine = factsLine,
                dominantColor = dominantColor,
                overviewText = detail.overview,
                directorText = fixedSeriesCredit,
                translation = translation,
                belowOverview = if (isExpandedDetailLayout) null else playbackSelector,
                belowTitle = foldedAnchor?.let { anchor ->
                    { EpisodePartOfLink(anchor = anchor, onClick = { onEpisodeDetailClick(anchor.contentId) }) }
                },
                expandedBelowOverview = {
                    // Above the episodes, so they are on the first screen with Play.
                    // A phone on its side is too short for both, and keeps the episodes first.
                    val pickersFirst = pageHeight >= LandscapeMinHeight
                    if (!isLandscape && pickersFirst) playbackSelector()
                    episodeSection(true)
                    if (!isLandscape && !pickersFirst) playbackSelector()
                },
                landscapePageHeight = maxHeight.takeIf { isLandscape },
            ) {
                // A folded episode has no watch state of its own: its video's row is marked, as in the rail.
                val markedRow = foldedAnchor ?: selectedEpisode
                val episodeWatched = markedRow?.userData?.played == true
                HeroActionStack(
                    primaryLabel = primaryLabel,
                    onPlay = onPlay,
                    playEnabled = playEnabled,
                    besidePlay = playbackSelector.takeIf { isLandscape },
                    primaryProgress = primaryProgress,
                    isFavorite = isFavorite,
                    isInWatchlist = isInWatchlist,
                    isWatched = episodeWatched,
                    onToggleFavorite = onFavoriteClick,
                    onToggleWatchlist = onWatchlistClick,
                    onToggleWatched = {
                        markedRow?.let { onEpisodeWatchedChange(it.contentId, !episodeWatched) }
                    },
                    watchedLabels = HeroToggleLabels(
                        caption = stringResource(CommonR.string.detail_watched),
                        turnOn = stringResource(CommonR.string.detail_more_markEpisodeWatched),
                        turnOff = stringResource(CommonR.string.detail_more_markEpisodeUnwatched),
                    ),
                    watchedEnabled = markedRow != null,
                    overflow = { dismiss ->
                        val part = selectedPart
                        val episodeId = part?.contentId ?: selectedEpisodeContentId
                        val children = listOfNotNull(
                            // Only a library season has metadata to manage.
                            selectedSeason?.takeIf { selectedUnavailableSeason == null }
                                ?.let { MetadataTarget(it.contentId, "season", phoneSeasonLabel(resources, it), series = detail.contentId) },
                            episodeId?.let {
                                val number = part?.episodeNumber ?: selectedEpisode?.episodeNumber ?: loadedSelectedEpisodeDetail?.episodeNumber
                                val code = number?.let { n -> episodeCode(resources, selectedSeasonNumber, n) }
                                val title = part?.title ?: selectedEpisode?.title ?: loadedSelectedEpisodeDetail?.title
                                MetadataTarget(it, "episode", listOfNotNull(code, title).joinToString(" · "), series = detail.contentId)
                            },
                        )
                        if (onShuffleSeries != null) {
                            MediaActionRow(
                                text = stringResource(CommonR.string.detail_more_shuffleSeries),
                                icon = Icons.Filled.Shuffle,
                                onClick = {
                                    dismiss()
                                    onShuffleSeries()
                                },
                            )
                        }
                        if (shuffleableSelectedSeason != null && onShuffleSeason != null) {
                            MediaActionRow(
                                text = stringResource(
                                    CommonR.string.detail_more_shuffleSeason,
                                    phoneSeasonLabel(resources, shuffleableSelectedSeason),
                                ),
                                icon = Icons.Filled.Shuffle,
                                onClick = {
                                    dismiss()
                                    onShuffleSeason(shuffleableSelectedSeason)
                                },
                            )
                        }
                        // With the other ways to watch, after Shuffle, but never first in the menu.
                        val offersShuffle = onShuffleSeries != null || (shuffleableSelectedSeason != null && onShuffleSeason != null)
                        if (offersShuffle && onCatchMeUp != null) CatchMeUpRow(onCatchMeUp, dismiss)
                        if (markableSelectedSeason != null && onSeasonWatchedChange != null) {
                            val seasonWatched = markableSelectedSeason.userData?.played == true
                            WatchedActionRow(
                                text = stringResourceWithNames(
                                    if (seasonWatched) {
                                        CommonR.string.detail_more_markNamedSeasonUnwatched
                                    } else {
                                        CommonR.string.detail_more_markNamedSeasonWatched
                                    },
                                    phoneSeasonLabel(resources, markableSelectedSeason),
                                ),
                                isWatched = seasonWatched,
                                onClick = {
                                    dismiss()
                                    onSeasonWatchedChange(markableSelectedSeason, !seasonWatched)
                                },
                            )
                        }
                        val seriesWatched = detail.userData?.played == true
                        WatchedActionRow(
                            text = stringResource(
                                if (seriesWatched) {
                                    CommonR.string.detail_more_markSeriesUnwatched
                                } else {
                                    CommonR.string.detail_more_markSeriesWatched
                                },
                            ),
                            isWatched = seriesWatched,
                            onClick = {
                                dismiss()
                                onToggleSeriesWatched()
                            },
                        )
                        if (!offersShuffle && onCatchMeUp != null) CatchMeUpRow(onCatchMeUp, dismiss)
                        if (seasonPartyAction != null) DetailPartyActionRow(seasonPartyAction, dismiss)
                        TitleMenuActions(detail, addToCollection, trailerFetch, onFindTrailers, dismiss)
                        ManageRow(MetadataTarget(detail.contentId, "series", detail.title), children, dismiss)
                    },
                    downloadSlot = if (downloadOffer == DetailDownloadOffer.Restricted) {
                        { DownloadUnavailableButton() }
                    } else if (
                        onSeriesDownloadClick != null || onEpisodeDownloadClick != null || onMonitorClick != null ||
                        downloadOffer == DetailDownloadOffer.Loading
                    ) {
                        {
                            var showDownloadMenu by remember { mutableStateOf(false) }
                            val downloadState = if (onEpisodeDownloadClick != null) {
                                episodeDownloadState
                            } else {
                                seriesDownloadState
                            }
                            Box {
                                DownloadCircleButton(
                                    state = downloadState,
                                    // A selected episode must never fall back to
                                    // downloading the whole series while it loads.
                                    enabled = downloadOffer != DetailDownloadOffer.Loading &&
                                        (selectedEpisodeContentId == null || onEpisodeDownloadClick != null),
                                    onClick = {
                                        val choices = listOfNotNull(
                                            onEpisodeDownloadClick,
                                            downloadableSelectedSeason,
                                            onSeriesDownloadClick,
                                            onMonitorClick,
                                        )
                                        // A viewer who may not download any more still manages the episode that is here.
                                        val managesEpisode = onEpisodeDownloadClick != null && episodeDownloadActions != null &&
                                            episodeDownloadState.phase != DetailDownloadPhase.None
                                        if (choices.size > 1 || managesEpisode) {
                                            showDownloadMenu = true
                                        } else {
                                            (onEpisodeDownloadClick ?: onSeriesDownloadClick ?: onMonitorClick)?.invoke()
                                        }
                                    },
                                )
                                SiloDropdownMenu(
                                    expanded = showDownloadMenu,
                                    onDismissRequest = { showDownloadMenu = false },
                                ) {
                                    if (onEpisodeDownloadClick != null && episodeDownloadState.phase == DetailDownloadPhase.None) {
                                        SiloDropdownMenuItem(
                                            text = { Text(stringResource(CommonR.string.detail_downloadEpisode)) },
                                            onClick = {
                                                showDownloadMenu = false
                                                onEpisodeDownloadClick()
                                            },
                                        )
                                    } else if (episodeDownloadActions != null) {
                                        DownloadMenuItems(
                                            phase = episodeDownloadState.phase,
                                            actions = episodeDownloadActions,
                                            dismiss = { showDownloadMenu = false },
                                        )
                                    }
                                    if (downloadableSelectedSeason != null && onSeasonDownloadClick != null) {
                                        SiloDropdownMenuItem(
                                            text = {
                                                Text(seasonDownloadLabel(resources, downloadableSelectedSeason, isSeasonDownloaded))
                                            },
                                            enabled = !isSeasonDownloaded,
                                            onClick = {
                                                showDownloadMenu = false
                                                onSeasonDownloadClick(downloadableSelectedSeason)
                                            },
                                        )
                                    }
                                    if (onSeriesDownloadClick != null) {
                                        SiloDropdownMenuItem(
                                            text = {
                                                Text(
                                                    stringResource(
                                                        if (seriesDownloadState.isDownloaded) {
                                                            CommonR.string.detail_seriesDownloaded
                                                        } else {
                                                            CommonR.string.detail_downloadSeries
                                                        },
                                                    ),
                                                )
                                            },
                                            enabled = !seriesDownloadState.isDownloaded,
                                            onClick = {
                                                showDownloadMenu = false
                                                onSeriesDownloadClick()
                                            },
                                        )
                                    }
                                    if (onMonitorClick != null) {
                                        SiloDropdownMenuItem(
                                            text = { Text(stringResource(CommonR.string.downloads_seriesSheet_monitor)) },
                                            onClick = {
                                                showDownloadMenu = false
                                                onMonitorClick()
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        null
                    },
                    downloadPhase = if (onEpisodeDownloadClick != null) episodeDownloadState.phase else seriesDownloadState.phase,
                )
                TrailerFetchStatusPill(trailerFetch)
                monitorBanner()
            }
        }

        if (!isExpandedDetailLayout) {
            item(key = EpisodesFeedItemKey, contentType = "detail-episodes") {
                episodeSection(false)
            }
        }

        if (detail.cast.isNotEmpty()) {
            item(contentType = "detail-cast") {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    SectionHeader(title = stringResource(CommonR.string.detail_cast))
                    CastCrewSection(
                        cast = detail.cast,
                        onPersonClick = onPersonClick,
                    )
                }
            }
        }

        // The collections holding the series, below Cast & Crew (web).
        if (collectionsRow != null) {
            item(contentType = "detail-collections") {
                ItemCollectionsRail(
                    row = collectionsRow,
                    onCollectionClick = onCollectionClick,
                    onItemClick = onCollectionItemClick,
                )
            }
        }

        val trailerEntries = trailerRailEntries(detail)
        if (trailerEntries.isNotEmpty()) {
            item(contentType = "detail-trailers") {
                TrailersRail(entries = trailerEntries, onPlayExtra = onPlayExtra)
            }
        }

        item(contentType = "detail-facts") {
            // Header renders inside DetailFactsList, gated on having facts.
            DetailFactsList(detail = detail)
        }

        // Skip it when empty so it leaves no extra gap above Media Info.
        if (similarItems.isNotEmpty()) {
            item(contentType = "detail-similar") {
                SimilarRail(
                    items = similarItems,
                    onSelect = onSimilarItemClick,
                )
            }
        }

        if (mediaInfo != null) {
            item(contentType = "detail-media-info") {
                MediaInfoSection(
                    info = mediaInfo,
                    expanded = mediaInfoExpanded,
                    onExpandedChange = { mediaInfoExpanded = it },
                    episodeCode = selectedEpisode?.let { episodeNumberText(resources, it, detail.episodeLabels) },
                )
            }
        }

        item(contentType = "detail-spacer") {
            Spacer(modifier = Modifier.height(40.dp))
        }
    }
    }
    }
    }
}

internal fun seriesSeasonSectionTitle(resources: Resources, season: Season?): String =
    season?.let { resources.getString(CommonR.string.detail_seasonEpisodes, phoneSeasonLabel(resources, it)) }
        ?: resources.getString(CommonR.string.detail_episodes_title)

// Retained for formatter tests and non-visual accessibility copy.
internal fun seriesSeasonSectionLabel(resources: Resources, season: Season?): String =
    season?.let { phoneSeasonLabel(resources, it) } ?: resources.getString(CommonR.string.detail_episodes_title)

/** The Download menu's season item: "Download Season 2", or "Season 2 downloaded" once it is. */
internal fun seasonDownloadLabel(
    resources: Resources,
    season: Season,
    isDownloaded: Boolean,
): String {
    val label = phoneSeasonLabel(resources, season)
    return if (isDownloaded) {
        resources.getString(CommonR.string.detail_seasonDownloaded, label)
    } else {
        resources.getString(CommonR.string.detail_downloadSeason, label)
    }
}

/** An episode card's Play waiting for Resume or Play from Beginning. */
private data class CardResume(val contentId: String, val position: Double?)

private const val HeroFeedItemKey = "detail-hero"
private const val EpisodesFeedItemKey = "detail-episodes"
