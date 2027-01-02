package org.siloserver.silo.android.ui.screens.player

import android.graphics.Rect
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.seasonLabel
import org.siloserver.silo.common.player.EarlyEndReason
import org.siloserver.silo.common.player.videoViewportBounds
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.ui.components.WatchProgressBar
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.common.i18n.text

/** Episode details and controls beside the mounted player's preview pane. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerNextUpScreen(
    nextEpisode: PlayerViewModel.NextEpisodeInfo?,
    // Why nothing is offered while [nextEpisode] is null.
    lookup: PlayerViewModel.NextUpLookup,
    // The series or movie the viewer finished; null when that isn't certain.
    finishedTitle: String?,
    finishedItemIsEpisode: Boolean,
    // The next item is on its way.
    starting: Boolean,
    onDeckItems: List<PlayerViewModel.OnDeckItem>,
    videoEnded: Boolean,
    countdownSeconds: Int?,
    countdownTotalSeconds: Int,
    autoPlayEnabled: Boolean,
    onPlayNow: () -> Unit,
    onKeepWatching: () -> Unit,
    onToggleAutoPlay: () -> Unit,
    onPlayOnDeckItem: (String) -> Unit,
    onBack: () -> Unit,
    onVideoBoundsChanged: (Rect) -> Unit,
    // The video playing in the frame is loading; the spinner sits on it.
    spinnerVisible: Boolean = false,
    compactTabletop: Boolean = false,
    // Set while a shuffle plays: the next item is a random pick, and the
    // viewer can pick another or stop shuffling.
    shuffle: PlayerViewModel.ShuffleUiState? = null,
    // Why [nextEpisode] did not start when playback moved on to it.
    startFailure: PlayerMessage? = null,
    // Why this item stopped before its end.
    earlyEnd: EarlyEndReason? = null,
    onPickAnother: () -> Unit = {},
    onStopShuffling: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val lookingUp = nextEpisode == null && lookup == PlayerViewModel.NextUpLookup.Loading
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val sideBySide = maxWidth > maxHeight && !compactTabletop
        val panelAlignment = if (sideBySide) Alignment.Start else Alignment.CenterHorizontally
        val panel: @Composable (Modifier) -> Unit = { panelModifier ->
            Column(
                modifier = panelModifier.widthIn(max = 620.dp),
                horizontalAlignment = panelAlignment,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                shuffle?.scopeLabel?.let { scope ->
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.10f))
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Shuffle,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.75f),
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = stringResourceWithNames(CommonR.string.upNext_shuffling, scope.text(localizedResources()::seasonLabel)),
                            color = Color.White.copy(alpha = 0.75f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text(
                    // The heading is shown in capitals, as before.
                    text = stringResource(
                        when {
                            nextEpisode == null && !lookingUp && earlyEnd != null -> CommonR.string.upNext_headingNothing
                            nextEpisode == null && !lookingUp -> CommonR.string.upNext_headingFinished
                            shuffle != null -> CommonR.string.upNext_headingShuffle
                            videoEnded && startFailure == null -> CommonR.string.upNext_headingEnded
                            else -> CommonR.string.upNext_heading
                        },
                    ).displayUppercase(),
                    color = Color.White.copy(alpha = 0.52f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 2.sp,
                )
                if (nextEpisode != null) {
                    // A shuffled movie has no series line; its own title heads the card.
                    val heading = nextEpisode.seriesTitle?.takeIf { it.isNotBlank() }
                        ?: nextEpisode.title.takeUnless { nextEpisode.isEpisode }
                    heading?.let { title ->
                        Text(
                            text = title,
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (nextEpisode.isEpisode) {
                        Text(
                            text = nextEpisodeLabel(nextEpisode),
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (nextEpisode.runtimeMinutes > 0) {
                        Text(
                            text = stringResource(CommonR.string.catalog_runtimeMinutes, LocaleFormat.integer(nextEpisode.runtimeMinutes)),
                            color = Color.White.copy(alpha = 0.62f),
                            fontSize = 13.sp,
                        )
                    }
                    val hidesOverview =
                        LocalEpisodeSpoilerPrefs.current.hidesOverview(nextEpisode.isUnwatched)
                    val overview = nextEpisode.overview?.takeIf { it.isNotBlank() && !hidesOverview }
                    if (overview != null) {
                        Text(
                            text = overview,
                            color = Color.White.copy(alpha = 0.58f),
                            fontSize = 13.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else if (lookingUp) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                        Text(
                            stringResource(if (shuffle != null) CommonR.string.upNext_picking else CommonR.string.upNext_finding),
                            color = Color.White,
                            fontSize = 17.sp,
                        )
                    }
                } else if (earlyEnd == null) {
                    Text(
                        text = finishedTitle?.let { stringResourceWithNames(CommonR.string.upNext_finishedTitle, it) }
                            ?: stringResource(CommonR.string.upNext_endOfPlayback),
                        color = Color.White,
                        fontSize = 17.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    nothingFollowsMessage(lookup, finishedItemIsEpisode, shuffling = shuffle != null)?.let { message ->
                        Text(stringResource(message), color = Color.White.copy(alpha = 0.62f), fontSize = 13.sp)
                    }
                }
                // A failed start is the newer news, and it says what to do now.
                earlyEnd?.takeIf { startFailure == null }?.let { reason ->
                    Column(
                        modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                        horizontalAlignment = panelAlignment,
                    ) {
                        Text(
                            text = stringResource(reason.titleRes),
                            color = Color(0xFFFFB4AB),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(stringResource(reason.textRes), color = Color(0xFFFFB4AB), fontSize = 13.sp)
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, panelAlignment),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NextUpActionButtons(
                        hasNextEpisode = nextEpisode != null,
                        starting = starting,
                        // Moving on ended the stream behind this card; only an early end leaves more to watch.
                        videoEnded = videoEnded || (startFailure != null && earlyEnd == null),
                        onPlayNow = onPlayNow,
                        onKeepWatching = onKeepWatching,
                        onBack = onBack,
                        // A pick that failed is the shuffle's current one already: Play tries it again.
                        pickAnother = if (shuffle != null && nextEpisode != null && startFailure == null) {
                            PickAnotherAction(enabled = !shuffle.pickingAnother, onClick = onPickAnother)
                        } else {
                            null
                        },
                    )
                    if (countdownSeconds != null) {
                        CountdownRing(countdownSeconds, countdownTotalSeconds)
                    }
                }
                shuffle?.message?.let { message ->
                    Text(stringResource(message), color = Color(0xFFFFB4AB), fontSize = 13.sp)
                }
                startFailure?.let { reason ->
                    Text(
                        text = startFailureText(reason, shuffling = shuffle != null, hasOnDeck = !compactTabletop && onDeckItems.isNotEmpty()),
                        color = Color(0xFFFFB4AB),
                        fontSize = 13.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Nothing will play next, so Auto-play has nothing to say.
                    if (nextEpisode != null) {
                        Text(
                            text = stringResource(if (autoPlayEnabled) CommonR.string.upNext_autoPlayOn else CommonR.string.upNext_autoPlayOff),
                            color = Color.White.copy(alpha = 0.54f),
                            fontSize = 12.sp,
                            modifier = Modifier.clip(CircleShape).clickable(onClick = onToggleAutoPlay)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                    if (shuffle != null) {
                        if (nextEpisode != null) Text("·", color = Color.White.copy(alpha = 0.54f), fontSize = 12.sp)
                        Text(
                            text = stringResource(CommonR.string.upNext_stopShuffling),
                            color = Color.White.copy(alpha = 0.54f),
                            fontSize = 12.sp,
                            modifier = Modifier.clip(CircleShape).clickable(onClick = onStopShuffling)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
                if (!compactTabletop && onDeckItems.isNotEmpty()) {
                    Text(stringResource(CommonR.string.upNext_onDeck), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    val onDeckState = rememberLazyListState()
                    DeferImagePresentationWhileScrolling(onDeckState) {
                        LazyRow(state = onDeckState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(onDeckItems, key = { it.contentId }) { item ->
                                OnDeckCard(item = item, onClick = { onPlayOnDeckItem(item.contentId) })
                            }
                        }
                    }
                }
            }
        }
        val scrollState = rememberScrollState()
        DeferImagePresentationWhileScrolling(scrollState) {
            if (sideBySide) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NextUpVideoPane(onVideoBoundsChanged, spinnerVisible, Modifier.weight(0.45f))
                    panel(Modifier.weight(0.55f).verticalScroll(scrollState))
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState)
                        .padding(horizontal = 24.dp, vertical = if (compactTabletop) 12.dp else 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    if (!compactTabletop) {
                        NextUpVideoPane(
                            onVideoBoundsChanged,
                            spinnerVisible,
                            Modifier.widthIn(max = 620.dp).fillMaxWidth(),
                        )
                    }
                    panel(Modifier)
                }
            }
        }
    }
}

@Composable
private fun NextUpVideoPane(onBoundsChanged: (Rect) -> Unit, spinnerVisible: Boolean, modifier: Modifier) {
    Box(
        modifier = modifier.aspectRatio(16f / 9f)
            .onGloballyPositioned { onBoundsChanged(it.videoViewportBounds()) }
            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (spinnerVisible) PlayerLoadingSpinner()
    }
}

/** Why nothing plays next, or null when the headline already says it all. */
@StringRes
private fun nothingFollowsMessage(
    lookup: PlayerViewModel.NextUpLookup,
    finishedItemIsEpisode: Boolean,
    shuffling: Boolean,
): Int? = when {
    shuffling && lookup == PlayerViewModel.NextUpLookup.Failed -> CommonR.string.upNext_shuffleContinueFailed
    shuffling -> CommonR.string.upNext_shuffleDone
    lookup == PlayerViewModel.NextUpLookup.Failed -> CommonR.string.upNext_lookupFailedAlone
    lookup == PlayerViewModel.NextUpLookup.Nothing && finishedItemIsEpisode -> CommonR.string.upNext_noNext
    else -> null
}

/** Why the next item did not start and what the viewer can do now, worded as on Apple TV. */
@Composable
private fun startFailureText(reason: PlayerMessage, shuffling: Boolean, hasOnDeck: Boolean): String = when {
    shuffling -> stringResource(CommonR.string.upNext_nextPickFailed)
    // This reason says no more than the sentence around it.
    reason == PlayerMessage.Res(CommonR.string.player_error_playbackFailed) -> stringResource(CommonR.string.upNext_startFailed)
    else -> stringResource(
        if (hasOnDeck) CommonR.string.upNext_startFailedWithErrorOnDeck else CommonR.string.upNext_startFailedWithError,
        // "Failed to start playback: " would say the same twice.
        (reason as? PlayerMessage.Res)?.takeIf { it.id == CommonR.string.player_error_startFailed }?.args?.singleOrNull()
            ?: reason.text(),
    )
}

private class PickAnotherAction(val enabled: Boolean, val onClick: () -> Unit)

@Composable
private fun NextUpActionButtons(
    hasNextEpisode: Boolean,
    starting: Boolean,
    videoEnded: Boolean,
    onPlayNow: () -> Unit,
    onKeepWatching: () -> Unit,
    onBack: () -> Unit,
    pickAnother: PickAnotherAction? = null,
    modifier: Modifier = Modifier,
) {
    if (hasNextEpisode) {
        Button(
            onClick = onPlayNow,
            enabled = !starting,
            modifier = modifier,
            colors = ButtonDefaults.buttonColors(
                containerColor = Color.White,
                contentColor = Color.Black,
                disabledContainerColor = Color.White.copy(alpha = 0.7f),
                disabledContentColor = Color.Black,
            ),
        ) {
            if (starting) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Color.Black, strokeWidth = 2.dp)
            } else {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(stringResource(CommonR.string.upNext_playNow))
        }
    }
    if (pickAnother != null) {
        OutlinedButton(
            onClick = pickAnother.onClick,
            enabled = pickAnother.enabled,
            modifier = modifier,
        ) {
            Icon(
                imageVector = Icons.Filled.Shuffle,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(stringResource(CommonR.string.upNext_pickAnother), color = Color.White)
        }
    }
    if (!videoEnded) {
        OutlinedButton(
            onClick = onKeepWatching,
            modifier = modifier,
        ) {
            Text(stringResource(CommonR.string.upNext_keepWatching), color = Color.White)
        }
    }
    OutlinedButton(
        onClick = onBack,
        modifier = modifier,
    ) {
        Icon(
            imageVector = Icons.Filled.Close,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(stringResource(CommonR.string.upNext_close), color = Color.White)
    }
}

@Composable
private fun OnDeckCard(
    item: PlayerViewModel.OnDeckItem,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(180.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(8.dp)),
        ) {
            SpoilerImage(
                url = item.artUrl,
                thumbhash = item.artThumbhash,
                hidden = LocalEpisodeSpoilerPrefs.current.hidesImage(item.isUnwatchedEpisode, item.imageIsEpisodeStill),
                contentDescription = item.title,
                modifier = Modifier.fillMaxSize(),
            )
            item.progressFraction?.let { WatchProgressBar(it) }
        }
        Text(
            text = item.title,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        (item.episodeLine?.let { onDeckEpisodeText(it) } ?: item.year?.let { LocaleFormat.integer(it, currentNumberLocale()) } ?: item.subtitle)?.let { subtitle ->
            Text(
                text = subtitle,
                color = Color.White.copy(alpha = 0.8f),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** iOS `CountdownRing`: a 44pt circular trim showing seconds remaining. */
@Composable
private fun CountdownRing(
    seconds: Int,
    totalSeconds: Int,
) {
    val fraction = if (totalSeconds > 0) {
        (seconds.toFloat() / totalSeconds.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    Box(
        modifier = Modifier.size(44.dp).clip(CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            drawCircle(
                color = Color.White.copy(alpha = 0.2f),
                style = stroke,
                radius = size.minDimension / 2f - stroke.width / 2f,
            )
            drawArc(
                color = Color.White,
                startAngle = -90f,
                sweepAngle = 360f * fraction,
                useCenter = false,
                style = stroke,
                topLeft = Offset(stroke.width / 2f, stroke.width / 2f),
                size = androidx.compose.ui.geometry.Size(
                    size.width - stroke.width,
                    size.height - stroke.width,
                ),
            )
        }
        Text(
            text = LocaleFormat.integer(seconds, currentNumberLocale()),
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** "S2·E4 — Title" under an On Deck card's title; the air date leads for a date-labeled series. */
@Composable
private fun onDeckEpisodeText(line: PlayerViewModel.OnDeckEpisodeLine): String {
    val code = EpisodeLabel.text(line.season, line.episode, line.episodeLabels, line.airDate, EpisodeCodeStyle.Dotted).text()
    return code + (line.title?.let { " — $it" } ?: "")
}

/** "S2·E4 — Title", the next episode's line on the card; the air date leads for a date-labeled series. */
@Composable
private fun nextEpisodeLabel(episode: PlayerViewModel.NextEpisodeInfo): String {
    val code = EpisodeLabel.text(
        episode.seasonNumber, episode.episodeNumber, episode.episodeLabels, episode.airDate, EpisodeCodeStyle.Dotted,
    ).text()
    return code + (episode.title?.let { " — $it" } ?: "")
}
