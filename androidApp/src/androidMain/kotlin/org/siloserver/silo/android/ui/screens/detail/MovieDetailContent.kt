package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.android.ui.components.ReportIssueRow
import org.siloserver.silo.common.ui.issues.*
import org.siloserver.silo.android.ui.navigation.rememberDetailListState
import org.siloserver.silo.android.ui.metadata.*
import org.siloserver.silo.android.ui.screens.collections.rememberCollectionPicker
import org.siloserver.silo.common.i18n.localizedResources
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.android.ui.components.MediaActionRow
import org.siloserver.silo.android.ui.theme.SiloAccent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.ClosedCaption
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.theme.SiloBackground
import org.siloserver.silo.android.ui.theme.SiloDetailActionControl
import org.siloserver.silo.android.ui.theme.SiloDetailActionControlActive
import org.siloserver.silo.android.ui.util.rememberDominantColor
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.ui.movieDirectorCredit
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.ItemExtra
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.trailerRailEntries
import org.siloserver.silo.model.catalog.selectedMediaRuntimeMinutes
import org.siloserver.silo.model.settings.EpisodeSpoilers
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling

/**
 * Phone movie / episode detail. Cinematic backdrop hero up top, then a
 * scrollable body of cast, details, and (for episodes) a series shortcut.
 *
 * Mirrors `MovieDetailContent.swift` semantically — same hero metadata,
 * same primary play + circle action row, same single consolidated
 * version selector — sized for touch.
 */
@Composable
fun MovieDetailContent(
    detail: ItemDetail,
    portraitArtwork: DetailPortraitArtwork = DetailPortraitArtwork(
        url = detail.posterUrl,
        thumbhash = detail.posterThumbhash,
    ),
    similarItems: List<org.siloserver.silo.model.catalog.BrowseItem> = emptyList(),
    /** The box set this movie belongs to; null shows no box set row. */
    boxSet: org.siloserver.silo.model.catalog.CatalogBoxSetDetail? = null,
    onOpenBoxSet: (org.siloserver.silo.model.catalog.CatalogBoxSet) -> Unit = {},
    onBoxSetMovieClick: (contentId: String, libraryId: String) -> Unit = { _, _ -> },
    /** The collections row; null shows none. */
    collectionsRow: org.siloserver.silo.viewmodel.ItemCollectionsRow? = null,
    onCollectionClick: (org.siloserver.silo.model.section.SectionCollectionCard) -> Unit = {},
    onCollectionItemClick: (org.siloserver.silo.model.catalog.BrowseItem) -> Unit = {},
    isFavorite: Boolean,
    isInWatchlist: Boolean,
    selectedVersionIndex: Int,
    isAutoVersion: Boolean,
    preferredQuality: String?,
    selectedAudioIndex: Int?,
    selectedSubtitleIndex: Int?,
    onPlayClick: () -> Unit,
    onPlayFromBeginning: (() -> Unit)? = null,
    resumeStoppedAtLabel: String? = null,
    primaryProgress: Float?,
    onFavoriteClick: () -> Unit,
    onWatchlistClick: () -> Unit,
    onToggleWatched: () -> Unit,
    onVersionSelected: (Int?) -> Unit,
    onEditionSelected: (String) -> Unit,
    onAudioSelected: (Int?) -> Unit,
    onSubtitleSelected: (Int?) -> Unit,
    onPersonClick: (String) -> Unit,
    onSimilarItemClick: (String) -> Unit,
    onSeriesClick: (() -> Unit)? = null,
    onPlayExtra: (ItemExtra) -> Unit = {},
    // Episode pages only: the parent series' seasons + the selected
    // season's siblings, for the in-page season/episode selector.
    seasons: List<Season> = emptyList(),
    selectedSeasonNumber: Int = 1,
    episodes: List<EpisodeListItem> = emptyList(),
    episodesBySeason: Map<Int, List<EpisodeListItem>> = emptyMap(),
    isLoadingEpisodes: Boolean = false,
    onSeasonSelected: (Int) -> Unit = {},
    onEpisodeDetailClick: (String) -> Unit = {},
    onEpisodeWatchedChange: (String, Boolean) -> Unit = { _, _ -> },
    isDownloaded: Boolean = false,
    downloadProgress: Float? = null,
    onDownloadTapped: (() -> Unit)? = null,
    /** The Watch Party overflow action (host, add, or suggest), when one applies. */
    partyAction: org.siloserver.silo.android.ui.screens.watchparty.DetailPartyAction? = null,
    trailerFetch: TrailerFetchState = TrailerFetchState.Hidden,
    onFindTrailers: () -> Unit = {},
    onCollectionsChanged: () -> Unit = {},
    onDownloadOptions: (() -> Unit)? = null,
    translation: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val addToCollection = rememberCollectionPicker(detail.contentId, detail.title, onCollectionsChanged)
    var showAudioPicker by remember { mutableStateOf(false) }
    var showSubtitlePicker by remember { mutableStateOf(false) }

    val dominantColor by rememberDominantColor(
        imageUrl = detail.backdropUrl,
        fallback = SiloBackground,
        thumbhash = detail.backdropThumbhash,
    )

    val selectedVersion = detail.versions.getOrNull(selectedVersionIndex)
    val audioTracks = selectedVersion?.audioTracks.orEmpty()
    val subtitleTracks = selectedVersion?.subtitleTracks.orEmpty()
    val hasTrackSelectors = detail.versions.isNotEmpty()
    val target = MetadataTarget(detail.contentId, detail.type, detail.title, series = detail.seriesId)
    val hasOverflow = LocalIssues.current != null || detail.type == "movie" || onSeriesClick != null || partyAction != null || (LocalManagement.current != null && target.supported)

    val resources = localizedResources()
    val eyebrow = if (detail.type == "episode") {
        HeroMetadata.episodeEyebrow(resources, detail)
    } else {
        null
    }
    // Spoiler protection: an unwatched episode's page drops its description.
    val hidesEpisodeOverview = detail.type == "episode" &&
        LocalEpisodeSpoilerPrefs.current.hidesOverview(EpisodeSpoilers.isUnwatched(detail.userData))
    val sourceTokens = HeroMetadata.movieSourceTokens(detail)
    val selectedRuntimeMinutes = selectedMediaRuntimeMinutes(detail, selectedVersion)
    val factsLine = HeroMetadata.movieFactsLine(detail, selectedRuntimeMinutes)

    // iOS below-fold section spacing is 36 (hero→first section 32). Use 36
    // uniformly — the closest single-value match to the iOS column rhythm.
    val feedState = rememberDetailListState()
    // Feed the pinned header. Only the first item (the hero) matters: it is
    // taller than the fade range, so once it has scrolled away the header is
    // already fully settled.
    val detailScroll = LocalDetailScrollState.current
    if (detailScroll != null) {
        val density = LocalDensity.current
        LaunchedEffect(feedState, detailScroll, density) {
            snapshotFlow {
                if (feedState.firstVisibleItemIndex > 0) {
                    HeaderSettledDp
                } else {
                    with(density) { feedState.firstVisibleItemScrollOffset.toDp().value }
                }
            }.collect { detailScroll.update(it) }
        }
    }
    DetailPageSurface(
        backdropUrl = detail.backdropUrl,
        backdropThumbhash = detail.backdropThumbhash,
        tint = dominantColor,
    ) {
    DeferImagePresentationWhileScrolling(feedState) {
    LazyColumn(
        state = feedState,
        modifier = modifier
            .fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(36.dp),
    ) {
        item(contentType = "detail-hero") {
            AdaptiveDetailHero(
                detail = detail,
                eyebrow = eyebrow,
                sourceTokens = sourceTokens,
                factsLine = factsLine,
                portraitArtwork = portraitArtwork,
                dominantColor = dominantColor,
                directorText = movieDirectorCredit(detail),
                overviewText = if (hidesEpisodeOverview) null else detail.overview,
                // No "Translate description" under a hidden description.
                translation = if (hidesEpisodeOverview) null else translation,
                belowOverview = {
                    // PR #212 places the grouped playback card after overview,
                    // credits, and translation—not inside the action stack.
                    if (hasTrackSelectors) {
                        PlaybackSelectorCard {
                            EditionVersionSelectorRows(
                                detail = detail,
                                selectedVersionIndex = selectedVersionIndex,
                                isAutoVersion = isAutoVersion,
                                preferredQuality = preferredQuality,
                                onVersionSelected = onVersionSelected,
                                onEditionSelected = onEditionSelected,
                            )
                            if (audioTracks.isNotEmpty()) {
                                PlaybackSelectorDivider()
                                TrackSelectorRow(
                                    icon = Icons.Outlined.AudioFile,
                                    label = stringResource(CommonR.string.detail_audio),
                                    value = formatAudioValueLabel(
                                        resources,
                                        audioTracks,
                                        selectedAudioIndex,
                                        selectedVersion?.effectiveAudioTrackIndex,
                                    ),
                                    onClick = { showAudioPicker = true },
                                    interactive = audioTracks.size > 1,
                                )
                            }
                            if (subtitleTracks.isNotEmpty()) {
                                PlaybackSelectorDivider()
                                TrackSelectorRow(
                                    icon = Icons.Outlined.ClosedCaption,
                                    label = stringResource(CommonR.string.detail_subtitles),
                                    value = formatSubtitleValueLabel(
                                        resources,
                                        subtitleTracks,
                                        selectedSubtitleIndex,
                                        seriesSignature = detail.effectiveSubtitleTrackSignature,
                                        seriesOff = detail.effectiveSubtitleTrackSignature == null &&
                                            detail.effectiveSubtitleMode.equals("off", ignoreCase = true),
                                    ),
                                    onClick = { showSubtitlePicker = true },
                                    interactive = subtitleTracks.size > 1,
                                )
                            }
                        }
                    }
                },
            ) {
                HeroActionStack(
                    primaryLabel = computePlayLabel(resources, detail, resumes = onPlayFromBeginning != null),
                    onPlay = onPlayClick,
                    onPlayFromBeginning = onPlayFromBeginning,
                    resumeStoppedAtLabel = resumeStoppedAtLabel,
                    primaryProgress = primaryProgress,
                    isFavorite = isFavorite,
                    isInWatchlist = isInWatchlist,
                    isWatched = detail.userData?.played == true,
                    onToggleFavorite = onFavoriteClick,
                    onToggleWatchlist = onWatchlistClick,
                    onToggleWatched = onToggleWatched,
                    overflow = if (hasOverflow) {
                        { dismiss ->
                            if (onSeriesClick != null) {
                                MediaActionRow(
                                    text = stringResource(CommonR.string.detail_goToSeries),
                                    icon = Icons.Outlined.Tv,
                                    accent = SiloAccent.Blue,
                                    navigates = true,
                                    onClick = {
                                        dismiss()
                                        onSeriesClick()
                                    },
                                )
                            }
                            if (partyAction != null) DetailPartyActionRow(partyAction, dismiss)
                            if (detail.type == "movie") {
                                TitleMenuActions(detail, addToCollection, trailerFetch, onFindTrailers, dismiss, onDownloadOptions)
                            }
                            ReportIssueRow(resources.issueSubjects(detail, selectedVersion?.fileId?.takeUnless { isAutoVersion }), dismiss)
                            ManageRow(target, dismiss = dismiss)
                        }
                    } else {
                        null
                    },
                    downloadSlot = if (onDownloadTapped != null) {
                        {
                            DownloadCircleButton(
                                isDownloaded = isDownloaded,
                                progress = downloadProgress,
                                onClick = onDownloadTapped,
                            )
                        }
                    } else {
                        null
                    },
                )
                TrailerFetchStatusPill(trailerFetch)
            }
        }

        // Episode pages: season chips + this season's episodes as the first
        // below-fold section, mirroring iOS's episode detail. Tapping a
        // sibling navigates to its own detail page.
        // Keep the section mounted whenever the parent series has seasons —
        // an empty (or failed) season must still show the chips so the user
        // can switch back, mirroring SeriesDetailContent. Gating on episodes
        // alone stranded the user with no way out of an empty season.
        if (detail.type == "episode" && (seasons.isNotEmpty() || episodes.isNotEmpty() || isLoadingEpisodes)) {
            item(contentType = "detail-episodes") {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (seasons.isNotEmpty()) {
                        SeasonChips(
                            seasons = seasons,
                            selectedSeasonNumber = selectedSeasonNumber,
                            onSeasonSelected = onSeasonSelected,
                        )
                    }
                    val selectedSeason = seasons.firstOrNull {
                        it.seasonNumber == selectedSeasonNumber
                    }
                    SectionHeader(
                        title = selectedSeason?.let { seriesSeasonSectionTitle(resources, it) }
                            ?: stringResource(
                                CommonR.string.detail_seasonEpisodes,
                                phoneSeasonNumberLabel(resources, selectedSeasonNumber),
                            ),
                    )
                    SeasonEpisodePager(
                        seasons = seasons,
                        selectedSeasonNumber = selectedSeasonNumber,
                        episodes = episodes,
                        episodesBySeason = episodesBySeason,
                        isLoadingEpisodes = isLoadingEpisodes,
                        onSeasonSelected = onSeasonSelected,
                        onEpisodePlayClick = null,
                        onEpisodeDetailClick = onEpisodeDetailClick,
                        onEpisodeWatchedChange = onEpisodeWatchedChange,
                        // A folded episode has no card; its row is the current one.
                        highlightContentId = EpisodeRange.rowIdFor(episodes, detail.contentId),
                        showsSeasonSelector = false,
                        allowsSeasonPaging = false,
                        episodeLabels = detail.episodeLabels,
                    )
                }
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

        val trailerEntries = trailerRailEntries(detail)
        if (trailerEntries.isNotEmpty()) {
            item(contentType = "detail-trailers") {
                TrailersRail(entries = trailerEntries, onPlayExtra = onPlayExtra)
            }
        }

        // A movie in a box set: its sibling films, between the trailers and
        // More Like This.
        if (boxSet != null && detail.type == "movie") {
            item(contentType = "detail-box-set") {
                BoxSetRail(
                    boxSet = boxSet,
                    currentContentId = detail.contentId,
                    onOpenBoxSet = onOpenBoxSet,
                    onMovieClick = onBoxSetMovieClick,
                )
            }
        }

        // The collections holding the movie, below the box set row (web).
        if (collectionsRow != null) {
            item(contentType = "detail-collections") {
                ItemCollectionsRail(
                    row = collectionsRow,
                    onCollectionClick = onCollectionClick,
                    onItemClick = onCollectionItemClick,
                )
            }
        }

        // Hide the similar rail on episode pages — viewers usually want
        // the next episode, not a tangentially related title. Skip it when
        // empty so it leaves no extra gap above Details.
        if (detail.type != "episode" && similarItems.isNotEmpty()) {
            item(contentType = "detail-similar") {
                SimilarRail(
                    items = similarItems,
                    onSelect = onSimilarItemClick,
                )
            }
        }

        item(contentType = "detail-facts") {
            // Header renders inside DetailFactsList, gated on having facts.
            DetailFactsList(detail = detail, runtimeMinutes = selectedRuntimeMinutes)
        }

        item(contentType = "detail-spacer") {
            Spacer(modifier = Modifier.height(40.dp))
        }
    }
    }

    if (showAudioPicker && audioTracks.isNotEmpty()) {
        AudioPickerSheet(
            tracks = audioTracks,
            selectedIndex = selectedAudioIndex,
            onSelect = { index ->
                onAudioSelected(index)
                showAudioPicker = false
            },
            onDismiss = { showAudioPicker = false },
        )
    }

    if (showSubtitlePicker) {
        SubtitlePickerSheet(
            tracks = subtitleTracks,
            selectedIndex = selectedSubtitleIndex,
            onSelect = { index ->
                onSubtitleSelected(index)
                showSubtitlePicker = false
            },
            onDismiss = { showSubtitlePicker = false },
        )
    }
    }

}

/**
 * 42dp circle download button styled to sit alongside [CircleActionButton]
 * (favorite / watchlist / watched) in [HeroActionStack]. Three visual states:
 *
 *   - Not downloaded:  white download icon over a ghost circle (matches the
 *                      idle treatment of the sibling toggle buttons).
 *   - Downloading / queued: white circular progress + faint download icon.
 *   - Downloaded (complete): SOLID white-filled circle with a black filled
 *                            check — distinctly heavier than the "active"
 *                            translucent treatment of favorite/bookmark so
 *                            the user can tell at a glance that the bytes
 *                            are on disk.
 */
@Composable
internal fun DownloadCircleButton(
    isDownloaded: Boolean,
    progress: Float?,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val clickable = enabled && LocalDetailActionsReady.current
    val isInFlight = progress != null && !isDownloaded
    Box(
        modifier = Modifier
            .size(42.dp)
            .alpha(if (clickable) 1f else DetailActionDisabledAlpha)
            .clip(CircleShape)
            .background(
                if (isDownloaded) SiloDetailActionControlActive
                else SiloDetailActionControl
            )
            .clickable(enabled = clickable, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (isInFlight) {
            CircularProgressIndicator(
                progress = { progress!! },
                modifier = Modifier.size(28.dp),
                color = Color.White,
                trackColor = Color.White.copy(alpha = 0.2f),
                strokeWidth = 2.dp,
            )
        }
        Icon(
            imageVector = if (isDownloaded) Icons.Filled.Check else Icons.Filled.Download,
            contentDescription = stringResource(
                if (isDownloaded) CommonR.string.detail_downloaded else CommonR.string.detail_download,
            ),
            tint = Color.White,
            modifier = Modifier.size(if (isDownloaded) 22.dp else 18.dp),
        )
    }
}
