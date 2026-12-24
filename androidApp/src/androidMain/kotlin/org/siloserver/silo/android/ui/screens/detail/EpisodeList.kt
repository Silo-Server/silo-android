package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.android.ui.metadata.*
import android.content.res.Resources
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.android.ui.components.WatchedActionRow
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import org.siloserver.silo.android.ui.components.CardMenuState
import org.siloserver.silo.android.ui.components.cardMenuClickable
import org.siloserver.silo.android.ui.components.CardActionMenu
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import org.siloserver.silo.android.ui.util.formatCardDate
import org.siloserver.silo.android.ui.screens.watchparty.DetailPartyAction
import org.siloserver.silo.android.ui.util.playbackResumePosition
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.overlays.CardOverlayVariant
import org.siloserver.silo.common.overlays.CardWatchStatusBadge
import org.siloserver.silo.overlays.CardWatchStatus
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.model.catalog.EpisodeCardCaption
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.hasMachineTranslatedOverview
import org.siloserver.silo.model.settings.EpisodeSpoilers
import kotlin.math.abs
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.WatchProgressBar
import androidx.compose.runtime.staticCompositionLocalOf
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.common.ui.components.EpisodeRangeCountTag
import org.siloserver.silo.common.episodegaps.EpisodeGapRail
import org.siloserver.silo.model.catalog.EpisodeRailEntry

/**
 * PR #212's phone episode carousel: a 240dp card settles in the centre and,
 * when scrolling becomes idle, that centred episode becomes the series Play
 * and playback-selector target.
 */
@Composable
fun EpisodeList(
    episodes: List<EpisodeListItem>,
    onEpisodePlayClick: ((String, Double?) -> Unit)? = null,
    onEpisodeDetailClick: (String) -> Unit,
    onEpisodeWatchedChange: ((String, Boolean) -> Unit)? = null,
    /** The Watch Party action for an episode's menu, when one applies. */
    episodePartyAction: (EpisodeListItem) -> DetailPartyAction? = { null },
    highlightContentId: String? = null,
    selectsCenteredEpisode: Boolean = false,
    /** Expanded rails select on tap and never force the card into centre. */
    tapToFocusEpisode: Boolean = false,
    /** The season's upcoming and missing episodes placed among [episodes]; null shows the episodes alone. */
    gapRail: EpisodeGapRail? = null,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth()) {
        val cardWidth = 240.dp
        val listState = rememberLazyListState()
        val flingBehavior = rememberSnapFlingBehavior(lazyListState = listState)
        val entries = gapRail?.entries ?: remember(episodes) { episodes.map { EpisodeRailEntry.Episode(it) } }
        val currentEntries by rememberUpdatedState(entries)
        val currentHighlightId by rememberUpdatedState(highlightContentId)
        val currentOnSelect by rememberUpdatedState(onEpisodeDetailClick)
        var wasScrolling by remember { mutableStateOf(false) }
        val railHasCurrentEpisode = episodes.any { it.contentId == highlightContentId }
        val partSelection = LocalEpisodePartSelection.current ?: remember { EpisodePartSelection() }
        val spoilers = LocalEpisodeSpoilerPrefs.current
        val railHasPartTabs = episodes.any {
            EpisodeRange.partTabs(it, spoilers.hidesOverview(EpisodeSpoilers.isUnwatched(it.userData)), 0) != null
        }

        // Gaps arriving after the episodes move the current card, so centre it once more then.
        LaunchedEffect(episodes.map(EpisodeListItem::contentId), highlightContentId, gapRail != null) {
            val selectedIndex = entries.indexOfFirst { it.key == highlightContentId }
            if (selectedIndex >= 0) {
                val isVisible = listState.layoutInfo.visibleItemsInfo.any { it.index == selectedIndex }
                val needsScroll = if (tapToFocusEpisode) {
                    !isVisible
                } else {
                    centeredItemIndex(listState) != selectedIndex
                }
                when {
                    !needsScroll -> Unit
                    // Composed ahead of its first layout, a rail can wait for an animation that never starts.
                    listState.layoutInfo.visibleItemsInfo.isEmpty() -> listState.requestScrollToItem(selectedIndex)
                    else -> listState.animateScrollToItem(selectedIndex)
                }
            }
        }

        // Do not act on the initial idle emission. A real scroll or centring
        // animation must finish before the visible card can select an episode.
        LaunchedEffect(listState) {
            snapshotFlow { listState.isScrollInProgress }
                .distinctUntilChanged()
                .collect { isScrolling ->
                    if (isScrolling) {
                        wasScrolling = true
                    } else if (wasScrolling) {
                        wasScrolling = false
                        // A gap card in the centre selects nothing; the hero keeps its episode.
                        val episode = centeredItemIndex(listState)
                            ?.let(currentEntries::getOrNull)
                            ?.let { (it as? EpisodeRailEntry.Episode)?.episode }
                        if (
                            selectsCenteredEpisode &&
                            episode != null &&
                            episode.contentId != currentHighlightId
                        ) {
                            currentOnSelect(episode.contentId)
                        }
                    }
                }
        }

        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = SafePadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            flingBehavior = flingBehavior,
        ) {
            items(entries, key = EpisodeRailEntry::key) { entry ->
                if (entry !is EpisodeRailEntry.Episode) {
                    if (gapRail != null) {
                        EpisodeGapRailCard(entry, gapRail, cardWidth, reservesNowViewing = railHasCurrentEpisode)
                    }
                    return@items
                }
                val episode = entry.episode
                EpisodeRailCard(
                    episode = episode,
                    onPlayClick = onEpisodePlayClick?.let { play -> {
                        play(
                            episode.contentId,
                            playbackResumePosition(episode),
                        )
                    } },
                    onSelect = { onEpisodeDetailClick(episode.contentId) },
                    onWatchedChange = onEpisodeWatchedChange?.let { change ->
                        { watched -> change(episode.contentId, watched) }
                    },
                    partyAction = episodePartyAction(episode),
                    isCurrent = episode.contentId == highlightContentId,
                    reservesNowViewing = railHasCurrentEpisode,
                    partSelection = partSelection,
                    reservesPartTabs = railHasPartTabs,
                    cardWidth = cardWidth,
                )
            }
        }
    }
}

private fun centeredItemIndex(state: LazyListState): Int? {
    val layout = state.layoutInfo
    val viewportCenter = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
    return layout.visibleItemsInfo.minByOrNull { item ->
        abs((item.offset + item.size / 2) - viewportCenter)
    }?.index
}

/** The shown series' `episode_labels`, provided by [SeasonEpisodePager]; "air_date" labels its episodes by date. */
internal val LocalEpisodeLabels = staticCompositionLocalOf<String?> { null }

@Composable
private fun EpisodeRailCard(
    episode: EpisodeListItem,
    onPlayClick: (() -> Unit)?,
    onSelect: () -> Unit,
    onWatchedChange: ((Boolean) -> Unit)?,
    partyAction: DetailPartyAction?,
    isCurrent: Boolean,
    /** The rail marks a current episode, so every card keeps room for the tag. */
    reservesNowViewing: Boolean,
    partSelection: EpisodePartSelection,
    /** A card in the rail has episode tabs, so every card keeps room for them. */
    reservesPartTabs: Boolean,
    cardWidth: Dp,
) {
    val menu = remember { CardMenuState() }
    val catchMeUp = LocalEpisodeCatchMeUp.current(episode)
    val isWatched = episode.userData?.played == true
    val stillShape = RoundedCornerShape(8.dp)
    val spoilers = LocalEpisodeSpoilerPrefs.current
    val unwatched = EpisodeSpoilers.isUnwatched(episode.userData)
    val hidesOverview = spoilers.hidesOverview(unwatched)
    val partTabs = partSelection.tabs(episode, hidesOverview)
    val rowOverview = episode.overview?.takeIf { it.isNotBlank() && !hidesOverview }
    val visibleOverview = if (partTabs != null) partTabs.overview(rowOverview) else rowOverview
    val progress = episodeProgressFraction(
        positionSeconds = episode.userData?.positionSeconds,
        durationSeconds = episode.userData?.durationSeconds,
    )

    Column(
        modifier = Modifier
            .width(cardWidth)
            .cardMenuClickable(
                menu = menu,
                hasMenu = LocalManagement.current != null || onWatchedChange != null || partyAction != null || catchMeUp != null,
                onClick = onSelect,
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(stillShape)
                .border(
                    width = 2.dp,
                    color = if (isCurrent) Color.White.copy(alpha = 0.70f) else Color.Transparent,
                    shape = stillShape,
                ),
        ) {
            SpoilerImage(
                url = episode.stillUrl,
                thumbhash = episode.stillThumbhash,
                hidden = spoilers.hidesImage(unwatched, episode.stillIsEpisodeStill),
                contentDescription = episode.title,
                modifier = Modifier.fillMaxSize(),
                // The play button covers the centre, so no mark under it.
                defaultArtwork = if (onPlayClick != null) DefaultArtworkKind.GlowOnly else DefaultArtworkKind.Tv,
            )

            if (isWatched) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.32f)),
                )
                CardWatchStatusBadge(CardWatchStatus.Watched, variant = CardOverlayVariant.Wide)
            }

            if (onPlayClick != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.94f))
                        .clickable(onClick = onPlayClick),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = EpisodeLabel.airDate(LocalEpisodeLabels.current, episode.airDate)
                            ?.let { stringResource(CommonR.string.detail_playEpisodeCode, it.text()) }
                            ?: EpisodeRange.spoken(episode)
                                ?.let { stringResource(CommonR.string.detail_playEpisodeCode, it.text()) }
                            ?: stringResource(
                                CommonR.string.detail_playSeasonEpisode,
                                LocaleFormat.integer(episode.seasonNumber),
                                LocaleFormat.integer(episode.episodeNumber),
                            ),
                        tint = Color.Black,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }

            if (progress != null) WatchProgressBar(progress)

            // In the artwork box: an open menu adds an empty child, which the spaced Column would add a gap for.
            CardActionMenu(menu) {
                val part = partTabs?.selected
                val code = episodeCode(localizedResources(), episode.seasonNumber, part?.episodeNumber ?: episode.episodeNumber)
                val title = listOfNotNull(code, part?.title ?: episode.title).joinToString(" · ")
                if (partyAction != null) DetailPartyActionRow(partyAction, menu::dismiss)
                if (onWatchedChange != null) WatchedActionRow(
                    text = stringResource(
                        if (isWatched) CommonR.string.detail_more_markUnwatched else CommonR.string.detail_more_markWatched,
                    ),
                    isWatched = isWatched,
                    onClick = {
                        menu.dismiss()
                        onWatchedChange?.invoke(!isWatched)
                    },
                )
                if (catchMeUp != null) CatchMeUpRow(catchMeUp, menu::dismiss)
                ManageRow(MetadataTarget(part?.contentId ?: episode.contentId, "episode", title, series = LocalSeries.current)) { menu.dismiss() }
            }
        }

        // The iOS card's caption: NOW VIEWING, "S01E02 · Title", air date and
        // runtime, then up to three lines of description. A LazyRow is as tall
        // as its tallest visible card, so every card keeps the same lines, empty
        // where there's nothing to show, and the rail doesn't change height as it
        // scrolls. Accessibility font sizes lift the line limits, as on iOS.
        val accessibilityText = LocalDensity.current.fontScale > 1.3f
        val reservesLines = !accessibilityText
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (isCurrent || reservesNowViewing) {
                Text(
                    text = stringResource(CommonR.string.detail_nowViewing),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 0.8.sp,
                    color = Color.Black,
                    modifier = Modifier
                        .then(if (isCurrent) Modifier else Modifier.alpha(0f).clearAndSetSemantics {})
                        .clip(RoundedCornerShape(50))
                        .background(Color.White)
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
            Text(
                text = EpisodeCardCaption.title(episode, LocalEpisodeLabels.current).text(),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = DetailPrimaryText,
                maxLines = if (accessibilityText) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
            )
            val metadata = EpisodeCardCaption.metadata(
                airDate = formatCardDate(episode.airDate, currentFormatLocale()) ?: episode.airDate,
                runtimeMinutes = episode.runtime,
            )?.text()
            val rowMachineTranslated = hasMachineTranslatedOverview(episode.machineTranslatedFields)
            val showsTranslationLabel = visibleOverview != null &&
                (partTabs?.isMachineTranslated(rowMachineTranslated) ?: rowMachineTranslated)
            // The job fills the row's own description, which the first tab shows.
            val isTranslating = !hidesOverview && (partTabs?.selectedIndex ?: 0) == 0 &&
                !episode.pendingTranslationLanguage.isNullOrBlank() &&
                LocalSeasonTranslating.current
            val rangeCount = EpisodeRange.countOrNull(episode)
            if (metadata != null || showsTranslationLabel || isTranslating || rangeCount != null || reservesLines) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (metadata != null || reservesLines) {
                        Text(
                            text = metadata.orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = DetailSecondaryText,
                            maxLines = if (accessibilityText) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    if (rangeCount != null) {
                        EpisodeRangeCountTag(
                            count = rangeCount,
                            color = DetailSecondaryText,
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            iconSize = 11.dp,
                        )
                    }
                    if (isTranslating) {
                        TranslatingDescriptionLabel(compact = true)
                    } else if (showsTranslationLabel) {
                        DetailMachineTranslatedLabel(compact = true, iconSize = 11.dp)
                    }
                }
            }
            if (partTabs != null) {
                EpisodePartTabs(
                    parts = partTabs.parts,
                    selectedIndex = partTabs.selectedIndex,
                    onSelect = { partSelection.select(episode.contentId, it) },
                )
            }
            // Spoiler protection leaves the description out; the title and
            // metadata still identify the episode.
            if (visibleOverview != null || reservesLines) {
                Text(
                    text = visibleOverview.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = DetailSecondaryText,
                    minLines = if (accessibilityText) 1 else 3,
                    maxLines = if (accessibilityText) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (partTabs == null && reservesPartTabs && reservesLines) EpisodePartTabsSpace()
        }
    }
}

internal fun episodeProgressFraction(positionSeconds: Double?, durationSeconds: Double?): Float? {
    val position = positionSeconds?.takeIf { it.isFinite() && it > 0 } ?: return null
    val duration = durationSeconds?.takeIf { it.isFinite() && it > 0 } ?: return null
    if (position >= duration) return null
    return (position / duration).toFloat().coerceIn(0f, 1f)
}

/** Static loading footprint matching the artwork and the card caption. */
@Composable
internal fun EpisodeListSkeleton(
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth()) {
        val cardWidth = 240.dp
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = SafePadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            userScrollEnabled = false,
        ) {
            items(3) { index ->
                Column(
                    modifier = Modifier.width(cardWidth),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.White.copy(alpha = 0.09f + index * 0.01f)),
                    )
                    EpisodeSkeletonLine(width = 150.dp, height = 14.dp)
                    EpisodeSkeletonLine(width = 112.dp, height = 10.dp)
                    EpisodeSkeletonLine(width = 224.dp, height = 10.dp)
                    EpisodeSkeletonLine(width = 224.dp, height = 10.dp)
                    EpisodeSkeletonLine(width = 196.dp, height = 10.dp)
                }
            }
        }
    }
}

@Composable
private fun EpisodeSkeletonLine(width: Dp, height: Dp) {
    Box(
        modifier = Modifier
            .width(width)
            .height(height)
            .clip(RoundedCornerShape(4.dp))
            .background(Color.White.copy(alpha = 0.09f)),
    )
}

internal fun episodeNumberText(resources: Resources, episode: EpisodeListItem, episodeLabels: String? = null): String =
    EpisodeLabel.text(episode, episodeLabels, EpisodeCodeStyle.Dotted).text(resources)
