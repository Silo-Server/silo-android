package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import org.siloserver.silo.android.ui.screens.player.CompanionNoticeBlock
import org.siloserver.silo.android.ui.screens.player.CompanionQuote
import org.siloserver.silo.android.ui.screens.player.CompanionTranslationRow
import org.siloserver.silo.android.ui.screens.player.CompanionWait
import org.siloserver.silo.android.ui.screens.player.PlayerChrome
import org.siloserver.silo.android.ui.screens.player.PlayerDisc
import org.siloserver.silo.android.ui.screens.player.PlayerSheetBackground
import org.siloserver.silo.android.ui.screens.player.PlayerSheetSelectedColor
import org.siloserver.silo.android.ui.screens.player.PlayerSheetDividerColor
import org.siloserver.silo.android.ui.screens.player.PlayerType
import org.siloserver.silo.common.companion.CatchMeUpSubject
import org.siloserver.silo.common.companion.CatchMeUpViewModel
import org.siloserver.silo.common.companion.RecapArrival
import org.siloserver.silo.common.companion.catchMeUpPlayLabel
import org.siloserver.silo.common.companion.catchMeUpSubtitle
import org.siloserver.silo.common.companion.citedLineCaption
import org.siloserver.silo.common.companion.earlierRecapArrival
import org.siloserver.silo.common.companion.earlierRecapNotice
import org.siloserver.silo.common.companion.lastSeasonMeta
import org.siloserver.silo.common.companion.lastSeasonTitle
import org.siloserver.silo.common.companion.recapCurrentHeading
import org.siloserver.silo.common.companion.recapEpisodeHeading
import org.siloserver.silo.common.companion.recapNotice
import org.siloserver.silo.common.companion.soFarStatus
import org.siloserver.silo.common.companion.translationNote
import org.siloserver.silo.common.companion.waitSweep
import org.siloserver.silo.companion.CatchMeUpController
import org.siloserver.silo.companion.CatchMeUpState
import org.siloserver.silo.companion.RecapStatus
import org.siloserver.silo.companion.RecapStop
import org.siloserver.silo.companion.RecapTranslationView
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.common.R as CommonR

/** Tells the page's Catch Me Up what Play would start, and shows the sheet while it is open. */
@Composable
internal fun CatchMeUpHost(
    catchMeUp: CatchMeUpViewModel,
    /** What the page's Play button would start; null when that has no recap. */
    subject: CatchMeUpSubject?,
    onPlay: () -> Unit,
    /** Plays the episode whose card the sheet was opened from. */
    onPlayEpisode: (EpisodeListItem) -> Unit = {},
) {
    val state by catchMeUp.controller.state.collectAsState()
    LaunchedEffect(subject?.target) { catchMeUp.controller.preview(subject?.target) }
    // Nothing is asked for while the page is away; coming back reads again.
    LifecycleStartEffect(catchMeUp) {
        catchMeUp.controller.setBackground(false)
        onStopOrDispose { catchMeUp.controller.setBackground(true) }
    }
    val opened = catchMeUp.opened ?: return
    CatchMeUpSheet(
        subject = opened.subject,
        state = state,
        controller = catchMeUp.controller,
        onPlay = {
            catchMeUp.close()
            opened.episode?.let(onPlayEpisode) ?: onPlay()
        },
        onClose = catchMeUp::close,
    )
}

/**
 * Catch Me Up on a phone or tablet: a dark sheet with a timeline of the earlier
 * episodes, oldest first, that ends where the viewer stopped. An episode opens
 * in place into its longer read, and tapping a sentence shows the subtitle line
 * it rests on. Resume stays pinned at the bottom in every state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CatchMeUpSheet(
    subject: CatchMeUpSubject,
    state: CatchMeUpState,
    controller: CatchMeUpController,
    onPlay: () -> Unit,
    onClose: () -> Unit,
) {
    var openStop by rememberSaveable(subject.target.contentId) { mutableStateOf<String?>(null) }
    var openLine by rememberSaveable(subject.target.contentId) { mutableStateOf<String?>(null) }
    val toggleLine: (String) -> Unit = { id -> openLine = id.takeIf { openLine != id } }
    val readsSoFar = openLine?.startsWith("current/") == true
    LaunchedEffect(readsSoFar) { controller.setSoFarBusy(readsSoFar) }

    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = 640.dp,
        shape = RoundedCornerShape(topStart = PlayerChrome.PanelRadius, topEnd = PlayerChrome.PanelRadius),
        containerColor = PlayerSheetBackground,
        contentColor = PlayerChrome.Paper,
        contentWindowInsets = { WindowInsets(0) },
        // The page's own edge stays in sight above it.
        modifier = Modifier.statusBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxWidth().fillMaxHeight().navigationBarsPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 12.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(CommonR.string.watchCompanion_catchMeUp_action),
                        style = PlayerType.PanelTitle.copy(fontSize = 20.sp),
                        modifier = Modifier.semantics { heading() },
                    )
                    catchMeUpSubtitle(subject, state)?.let {
                        Text(text = it, style = PlayerType.Value, modifier = Modifier.padding(top = 3.dp))
                    }
                }
                PlayerDisc(
                    contentDescription = stringResource(CommonR.string.player_menu_close),
                    onClick = onClose,
                    size = 34.dp,
                    fill = Color.White.copy(alpha = 0.08f),
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = null, tint = PlayerChrome.Paper, modifier = Modifier.size(20.dp))
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 6.dp),
            ) {
                state.translation?.let { CompanionTranslationRow(it, controller::showOriginal, Modifier.padding(bottom = 8.dp)) }
                state.otherTranslation?.let { CompanionTranslationRow(it, controller::showOriginal, Modifier.padding(bottom = 8.dp)) }
                if (state.hasLastSeason && state.opensSeason) LastSeasonStop(state, controller, openLine, toggleLine)
                val alone = state.stops.isEmpty() && !state.hasSoFar && !state.hasLastSeason
                val notice = earlierRecapNotice(subject, state)
                RecapArrival(
                    notice = notice,
                    arrived = earlierRecapArrival(subject, state),
                    wait = { CompanionWait(it, Modifier.padding(start = StopIndent, top = 8.dp, bottom = 14.dp), heading = 150.dp, style = SentenceType) },
                ) {
                    notice?.takeIf { !it.waiting }?.let {
                        CompanionNoticeBlock(it, Modifier.arrives().fillMaxWidth().padding(vertical = if (alone) 56.dp else 20.dp), said = false)
                    }
                    state.stops.forEachIndexed { index, stop ->
                        val id = stop.episode.id
                        EpisodeStop(
                            stop = stop,
                            open = openStop == id,
                            last = !state.hasSoFar && stop === state.stops.last(),
                            openLine = openLine,
                            onToggleLine = toggleLine,
                            onToggle = {
                                openLine = null
                                if (openStop == id) {
                                    openStop = null
                                    controller.closeEpisode()
                                } else {
                                    openStop = id
                                    controller.openEpisode(id)
                                }
                            },
                            modifier = Modifier.arrives(index),
                        )
                    }
                }
                if (state.hasSoFar) SoFarStop(subject, state, openLine, toggleLine)
                if (state.previously.canRetry || state.soFar.canRetry || state.lastSeason.canRetry) {
                    RetryButton(onClick = { controller.retry(RecapKind.Previously, RecapKind.SoFar, RecapKind.LastSeason) })
                }
            }

            HorizontalDivider(color = PlayerSheetDividerColor, modifier = Modifier.padding(horizontal = 18.dp))
            Button(
                onClick = onPlay,
                colors = ButtonDefaults.buttonColors(containerColor = PlayerChrome.Paper, contentColor = PlayerChrome.Ink),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 12.dp).fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(22.dp))
                Text(
                    text = catchMeUpPlayLabel(subject, state),
                    style = PlayerType.PanelTitle.copy(fontSize = 16.sp),
                    color = PlayerChrome.Ink,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
            Text(
                text = stringResource(CommonR.string.watchCompanion_footer_plain),
                style = PlayerType.Footnote,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp, bottom = 12.dp),
            )
        }
    }
}

/** Recap text follows its own direction: it can be in another language than the app. */
private val SentenceType = PlayerType.RowTitle.copy(
    fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal, textDirection = TextDirection.Content,
)
private val HeadingType = PlayerType.RowTitle.copy(fontWeight = FontWeight.SemiBold)

/** "Try again", offered only once the server would accept it. */
@Composable
internal fun RetryButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .wrapContentWidth()
            .padding(vertical = 8.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(PlayerChrome.Chip)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 44.dp)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = stringResource(CommonR.string.common_tryAgain), style = PlayerType.PillLabel)
    }
}

@Composable
private fun EpisodeStop(
    stop: RecapStop,
    open: Boolean,
    last: Boolean,
    openLine: String?,
    onToggleLine: (String) -> Unit,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TimelineStop(
        modifier = modifier,
        heading = recapEpisodeHeading(stop.episode),
        current = false,
        last = last,
        open = open,
        onToggle = onToggle.takeIf { stop.canOpen },
    ) {
        if (open) {
            stop.translation?.let { translationNote(it) }?.let { note ->
                note.text?.let { Text(text = it, style = PlayerType.Footnote, modifier = Modifier.padding(top = 3.dp).waitSweep(note.waiting)) }
            }
            Sentences(stop.episode.id, stop.sentences, openLine, onToggleLine)
        } else if (stop.summary.isNotBlank()) {
            Text(text = stop.summary, style = SentenceType, modifier = Modifier.padding(top = 3.dp))
        }
    }
}

/** The title itself, up to where the viewer stopped. */
@Composable
private fun SoFarStop(subject: CatchMeUpSubject, state: CatchMeUpState, openLine: String?, onToggleLine: (String) -> Unit) {
    val heading = recapCurrentHeading(subject, state)
    TimelineStop(heading = heading, current = true, last = true) {
        // The earlier episodes say how long it takes, while both are written.
        val notice = recapNotice(state.soFar, RecapKind.SoFar)?.takeIf { state.soFar.bullets.isEmpty() }
            ?.let { if (state.previously.status == RecapStatus.Preparing) it.copy(help = null) else it }
        RecapArrival(
            notice = notice,
            arrived = heading,
            version = state.soFar.upToSeconds,
            wait = { CompanionWait(it, Modifier.padding(top = 3.dp, bottom = 4.dp), rows = 2, heading = null, style = SentenceType.copy(color = PlayerChrome.Graphite)) },
        ) {
            if (notice != null) {
                if (!notice.waiting) Text(text = notice.text, style = SentenceType, color = PlayerChrome.Graphite, modifier = Modifier.arrives().padding(top = 3.dp).clearAndSetSemantics { })
            } else {
                soFarStatus(state)?.let { Text(text = it, style = PlayerType.Footnote, modifier = Modifier.padding(top = 3.dp).waitSweep(state.soFarWritingUpTo != null)) }
                Sentences("current", state.soFar.bullets, openLine, onToggleLine) { Modifier.arrives(it) }
            }
        }
    }
}

/** The season before, closed until the viewer opens it, which is what asks for its recap. */
@Composable
private fun LastSeasonStop(
    state: CatchMeUpState,
    controller: CatchMeUpController,
    openLine: String?,
    onToggleLine: (String) -> Unit,
) {
    val group = state.lastSeason
    val open = state.lastSeasonOpen
    TimelineStop(
        heading = lastSeasonTitle(group.range),
        current = false,
        last = !state.hasSoFar,
        open = open,
        onToggle = { controller.setLastSeasonOpen(!open) },
    ) {
        if (!open) {
            lastSeasonMeta(group.range, open = false)?.let { Text(text = it, style = PlayerType.Value, modifier = Modifier.padding(top = 3.dp)) }
        } else {
            val notice = recapNotice(group, RecapKind.LastSeason).takeIf { group.bullets.isEmpty() }
            RecapArrival(
                notice = notice,
                arrived = lastSeasonTitle(group.range),
                wait = { CompanionWait(it, Modifier.padding(vertical = 6.dp), heading = 150.dp, style = SentenceType) },
            ) {
                notice?.takeIf { !it.waiting }?.let { CompanionNoticeBlock(it, Modifier.arrives().fillMaxWidth().padding(vertical = 12.dp), said = false) }
                // The whole recap's switch covers this one once anything else carries it.
                group.translation?.takeIf { state.translation == null || it is RecapTranslationView.Translating || it is RecapTranslationView.Failed }
                    ?.let { CompanionTranslationRow(it, controller::showOriginal, Modifier.arrives().padding(top = 4.dp)) }
                Sentences("last-season", group.bullets, openLine, onToggleLine, showEpisode = true) { Modifier.arrives(it) }
            }
        }
    }
}

/** A stop on the timeline: a hollow dot joined to the next, or a filled one where the viewer stopped. */
@Composable
private fun TimelineStop(
    heading: String,
    current: Boolean,
    last: Boolean,
    modifier: Modifier = Modifier,
    open: Boolean = false,
    /** Null for a stop that has nothing more to open. */
    onToggle: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Box(
        modifier = modifier
            .fillMaxWidth()
            .drawBehind {
                val radius = 4.5.dp.toPx()
                val x = if (rtl) size.width - radius else radius
                val y = 18.dp.toPx()
                if (!last) drawLine(StopLine, Offset(x, y + radius), Offset(x, size.height + y - radius), 1.dp.toPx())
                if (current) {
                    drawCircle(PlayerChrome.Paper, radius, Offset(x, y))
                } else {
                    drawCircle(StopDot, radius - 1.dp.toPx(), Offset(x, y), style = Stroke(1.5.dp.toPx()))
                }
            }
            .padding(start = StopIndent - StopPadding, bottom = 6.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(if (open) PlayerSheetSelectedColor else Color.Transparent)
                .then(
                    // Open, the heading alone closes it, so a tap on a sentence is the sentence's.
                    if (onToggle != null && !open) Modifier.clickable(role = Role.Button, onClick = onToggle) else Modifier,
                )
                .padding(horizontal = StopPadding, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (onToggle != null && open) Modifier.clickable(role = Role.Button, onClick = onToggle) else Modifier),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(text = heading, style = HeadingType, modifier = Modifier.weight(1f))
                if (onToggle != null) {
                    Icon(
                        imageVector = if (open) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        tint = PlayerChrome.Graphite,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            content()
        }
    }
}

/** Where the text of a stop starts, beside its dot. */
private val StopIndent = 26.dp
private val StopPadding = 10.dp
private val StopLine = Color.White.copy(alpha = 0.22f)
private val StopDot = Color.White.copy(alpha = 0.55f)

/** A longer read. Tapping a sentence shows the subtitle line it rests on, under it. */
@Composable
private fun Sentences(
    group: String,
    bullets: List<RecapBullet>,
    openLine: String?,
    onToggle: (String) -> Unit,
    /** Names each sentence's episode, where the stop is not about one. */
    showEpisode: Boolean = false,
    row: @Composable (Int) -> Modifier = { Modifier },
) {
    bullets.forEachIndexed { index, bullet ->
        val id = "$group/$index"
        val line = bullet.line
        val open = openLine == id && line != null
        Column(
            modifier = row(index)
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .then(if (line != null) Modifier.clickable(role = Role.Button) { onToggle(id) } else Modifier)
                .padding(vertical = 5.dp),
        ) {
            if (showEpisode) bullet.episode?.let { Text(text = recapEpisodeHeading(it), style = PlayerType.Value) }
            Text(
                text = bullet.text,
                style = SentenceType,
                modifier = if (open) Modifier.clip(RoundedCornerShape(4.dp)).background(Color.White.copy(alpha = 0.14f)) else Modifier,
            )
            if (line == null) Text(text = stringResource(CommonR.string.watchCompanion_bullet_episodeDescription), style = PlayerType.Footnote)
            if (open && line != null) {
                CompanionQuote(
                    caption = bullet.episode?.let { citedLineCaption(it, line.startSeconds) },
                    text = line.text,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}
