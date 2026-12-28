package org.siloserver.silo.tv.ui.screens.detail

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.common.companion.CatchMeUpSubject
import org.siloserver.silo.common.companion.CompanionNotice
import org.siloserver.silo.common.companion.RECAP_WAIT_DELAY_MS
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
import org.siloserver.silo.companion.RecapTranslationView
import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.tv.ui.components.tvDialogSurface
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.player.HudFadeBottom
import org.siloserver.silo.tv.ui.screens.player.HudFadeTop
import org.siloserver.silo.tv.ui.screens.player.TV_COMPANION_SETTLE_MS
import org.siloserver.silo.tv.ui.screens.player.TvCompanionNotice
import org.siloserver.silo.tv.ui.screens.player.TvCompanionWait
import org.siloserver.silo.tv.ui.screens.player.TvPlayerChrome
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType
import org.siloserver.silo.tv.ui.screens.player.TvQuotedLine
import org.siloserver.silo.tv.ui.screens.player.hasSwitch
import org.siloserver.silo.tv.ui.screens.player.hudFadingEdges
import org.siloserver.silo.common.R as CommonR

// The settled design's 1080p pixels, halved: 1456 x 680, a 350 px left column.
private val PanelWidth = 728.dp
private val PanelHeight = 340.dp
private val LeftWidth = 175.dp
private val DotSize = 9.dp
private val DotColumn = 22.dp

private val TextType: TextStyle
    @Composable @ReadOnlyComposable
    get() = TvPlayerType.Row.copy(fontSize = 13.sp, lineHeight = 17.5.sp)
private val HeadingType: TextStyle
    @Composable @ReadOnlyComposable
    get() = TvPlayerType.Row.copy(fontSize = 12.sp, lineHeight = 16.sp)
private val QuietType: TextStyle
    @Composable @ReadOnlyComposable
    get() = TvPlayerType.RowDetail.copy(fontSize = 11.sp, lineHeight = 15.sp)

/** What the right column shows: the timeline, or one stop's longer read. */
private sealed interface CatchMeUpPage {
    data object Timeline : CatchMeUpPage
    data class Episode(val id: String) : CatchMeUpPage
    data object Current : CatchMeUpPage
    data object LastSeason : CatchMeUpPage
}

private data class CatchMeUpRow(val page: CatchMeUpPage, val id: String)

private const val RETRY = "retry"
private const val TRANSLATION = "translation"
private const val LAST_SEASON = "last-season"
private const val CURRENT = "current"
private const val LINE = "line-"

/**
 * Catch Me Up over a dimmed title page. Resume is on the left; on the right a
 * timeline of the earlier episodes, oldest first, that ends where the viewer
 * stopped.
 *
 * Left always reaches Resume and Right returns to the row it came from. Select
 * on a stop shows its longer read in the timeline's place, and Select on a
 * sentence there shows the subtitle line under it. Back closes the line, the
 * read, then the panel; its own window means the page's focus is where the
 * viewer left it.
 */
@Composable
internal fun TvCatchMeUpPanel(
    subject: CatchMeUpSubject,
    state: CatchMeUpState,
    controller: CatchMeUpController,
    onPlay: () -> Unit,
    onClose: () -> Unit,
) {
    // A movie has one stop, so its read is the page.
    val home = if (subject.target.isMovie) CatchMeUpPage.Current else CatchMeUpPage.Timeline
    var page by remember { mutableStateOf<CatchMeUpPage>(home) }
    // New text for the title itself takes the place of the sentence whose line was open.
    val soFarPoint = state.soFar.upToSeconds.takeIf { page == CatchMeUpPage.Current }
    var openLine by remember(page, soFarPoint) { mutableStateOf<String?>(null) }

    val playFocus = remember { FocusRequester() }
    val requesters = remember { mutableStateMapOf<CatchMeUpRow, FocusRequester>() }
    fun requester(row: CatchMeUpRow) = requesters.getOrPut(row) { FocusRequester() }
    val views = remember { mutableMapOf<CatchMeUpRow, BringIntoViewRequester>() }
    var focusedRow by remember { mutableStateOf<CatchMeUpRow?>(null) }
    var lastRow by remember { mutableStateOf<CatchMeUpRow?>(null) }
    var playFocused by remember { mutableStateOf(false) }
    // Where focus lands next, when that is there at once; null leaves it with the viewer.
    var landing by remember { mutableStateOf<Landing?>(Landing(null)) }

    val rows = catchMeUpRows(subject, state, page)
    fun leavePage() {
        val from = when (val p = page) {
            is CatchMeUpPage.Episode -> p.id
            CatchMeUpPage.LastSeason -> LAST_SEASON
            else -> CURRENT
        }
        if (page == CatchMeUpPage.LastSeason) controller.setLastSeasonOpen(false)
        controller.closeEpisode()
        landing = Landing(CatchMeUpRow(home, from))
        page = home
    }
    val step: (() -> Unit)? = when {
        openLine != null -> ({ openLine = null })
        page != home -> ::leavePage
        else -> null
    }
    fun open(next: CatchMeUpPage) {
        page = next
        landing = Landing(null)
        when (next) {
            is CatchMeUpPage.Episode -> controller.openEpisode(next.id)
            CatchMeUpPage.LastSeason -> controller.setLastSeasonOpen(true)
            else -> Unit
        }
    }

    Dialog(
        onDismissRequest = { step?.invoke() ?: onClose() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler { step?.invoke() ?: onClose() }
        // The first row with something to read, or Resume while there is none.
        val target = landing?.let { wanted -> wanted.row?.takeIf { it in rows } ?: rows.firstOrNull() }
        LaunchedEffect(landing, target) {
            val wanted = landing ?: return@LaunchedEffect
            requestFocusUntilObserved(
                maxAttempts = 20,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = { (target?.let(::requester) ?: playFocus).requestFocus() },
                isFocused = { if (target != null) focusedRow == target else playFocused },
            )
            // A recap that comes after its wait has shown leaves focus alone: Select on Resume must play.
            delay(wanted.at + RECAP_WAIT_DELAY_MS - SystemClock.uptimeMillis())
            landing = null
        }
        // On Resume the viewer is off the text, so a movie's newer recap can take its place.
        val onSoFar = focusedRow?.id == CURRENT ||
            (page == CatchMeUpPage.Current && (openLine != null || focusedRow?.id?.startsWith(LINE) == true))
        LaunchedEffect(onSoFar) { controller.setSoFarBusy(onSoFar) }
        LaunchedEffect(rows) {
            if (landing != null) return@LaunchedEffect
            // The row that had focus went, as "Try again" does once it is pressed. It can have said so already.
            val row = focusedRow ?: lastRow.takeUnless { playFocused } ?: return@LaunchedEffect
            if (row in rows) return@LaunchedEffect
            focusedRow = null
            landing = Landing(null)
        }
        LaunchedEffect(state.stops) {
            // What the open page is about went too, once the server is turned off.
            val open = page as? CatchMeUpPage.Episode ?: return@LaunchedEffect
            if (state.stops.none { it.episode.id == open.id }) leavePage()
        }
        // The earlier episodes push the row in focus down as they arrive.
        var textHeight by remember { mutableIntStateOf(0) }
        LaunchedEffect(textHeight) {
            delay(TV_COMPANION_SETTLE_MS)
            focusedRow?.let { views[it]?.bringIntoView() }
        }
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .width(PanelWidth)
                    .heightIn(min = PanelHeight, max = PanelHeight)
                    .tvDialogSurface(RoundedCornerShape(10.dp))
                    .onPreviewKeyEvent {
                        if (it.type == KeyEventType.KeyDown) landing = null
                        false
                    }
                    .padding(24.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Column(modifier = Modifier.width(LeftWidth).fillMaxHeight()) {
                    Text(
                        text = stringResource(CommonR.string.watchCompanion_catchMeUp_action),
                        style = TvPlayerType.ConfirmTitle,
                        modifier = Modifier.padding(top = 5.dp),
                    )
                    catchMeUpSubtitle(subject, state)?.let {
                        Text(text = it, style = TextType, color = TvPlayerChrome.Graphite, modifier = Modifier.padding(top = 7.dp))
                    }
                    PlayPill(
                        text = catchMeUpPlayLabel(subject, state),
                        onClick = onPlay,
                        modifier = Modifier
                            .padding(top = 15.dp)
                            .focusRequester(playFocus)
                            .onFocusChanged { playFocused = it.isFocused }
                            .focusProperties {
                                val returnTo = (lastRow?.takeIf { it in rows } ?: rows.firstOrNull())?.let(::requester)
                                // In reading order: the columns swap sides in a right-to-left language.
                                end = returnTo ?: FocusRequester.Cancel
                                up = FocusRequester.Cancel
                                down = FocusRequester.Cancel
                            },
                    )
                    Spacer(Modifier.weight(1f))
                    Text(text = stringResource(CommonR.string.watchCompanion_footer_plain), style = QuietType)
                }

                val scroll = rememberScrollState()
                LaunchedEffect(page) { scroll.scrollTo(0) }
                val density = LocalDensity.current
                val follow = remember(scroll, density) { with(density) { PanelScroll(scroll, HudFadeTop.toPx(), HudFadeBottom.toPx()) } }
                val scope = rememberCoroutineScope()
                var paging by remember { mutableStateOf<Job?>(null) }
                val rowModifier: @Composable (String) -> Modifier = { id ->
                    val row = CatchMeUpRow(page, id)
                    Modifier
                        .focusRequester(requester(row))
                        .bringIntoViewRequester(views.getOrPut(row) { BringIntoViewRequester() })
                        .onPlaced { follow.rows[row] = it }
                        .onFocusChanged {
                            if (it.isFocused) {
                                focusedRow = row
                                lastRow = row
                            } else if (focusedRow == row) {
                                focusedRow = null
                            }
                        }
                        .focusProperties {
                            start = playFocus
                            end = FocusRequester.Cancel
                        }
                }
                // The page behind holds still while its header has focus, which it keeps under this window.
                CompositionLocalProvider(LocalBringIntoViewSpec provides follow) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .onPreviewKeyEvent { event ->
                                val rest = when {
                                    event.type != KeyEventType.KeyDown -> 0f
                                    event.key == Key.DirectionDown -> follow.unread(focusedRow, down = true)
                                    event.key == Key.DirectionUp -> follow.unread(focusedRow, down = false)
                                    else -> 0f
                                }
                                // A held key waits for the step it started.
                                val busy = paging?.isActive == true
                                if (rest != 0f && !busy) paging = scope.launch { scroll.animateScrollBy(rest) }
                                rest != 0f || busy
                            }
                            .onPlaced { follow.view = it }
                            .hudFadingEdges(scroll)
                            .verticalScroll(scroll)
                            .onSizeChanged { textHeight = it.height }
                            .padding(vertical = 4.dp),
                    ) {
                        CatchMeUpPageContent(
                            subject = subject,
                            state = state,
                            controller = controller,
                            page = page,
                            openLine = openLine,
                            rowModifier = rowModifier,
                            onOpen = ::open,
                            onToggleLine = { id -> openLine = id.takeIf { openLine != id } },
                        )
                    }
                }
            }
        }
    }
}

/** Keeps the focused row clear of the fades at [top] and [bottom]. One that is taller than the room between them is read by scrolling. */
private class PanelScroll(private val scroll: ScrollState, private val top: Float, private val bottom: Float) : BringIntoViewSpec {
    var view: LayoutCoordinates? = null
    val rows = mutableMapOf<CatchMeUpRow, LayoutCoordinates>()

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val end = containerSize - bottom
        val distance = when {
            // Taller than the room: to the edge it came in at, and where the viewer has read to once it fills the room.
            size > end - top -> if (offset > top) offset - top else (offset + size - end).coerceAtMost(0f)
            offset < top -> offset - top
            offset + size > end -> offset + size - end
            else -> 0f
        }
        // No further than there is to scroll, or it would be asked for again with every layout.
        return distance.coerceIn(-scroll.value.toFloat(), (scroll.maxValue - scroll.value).toFloat())
    }

    /** How far to scroll for what [row] still has [down] there or up there; 0 when the next press may leave it. */
    fun unread(row: CatchMeUpRow?, down: Boolean): Float {
        val view = view?.takeIf { it.isAttached } ?: return 0f
        val box = rows[row]?.takeIf { it.isAttached }?.let { view.localBoundingBoxOf(it, clipBounds = false) } ?: return 0f
        val end = view.size.height - bottom
        val room = end - top
        return when {
            box.height <= room -> 0f
            down && scroll.canScrollForward -> (box.bottom - end).coerceIn(0f, room)
            !down && scroll.canScrollBackward -> (box.top - top).coerceIn(-room, 0f)
            else -> 0f
        }
    }
}

private class Landing(val row: CatchMeUpRow?, val at: Long = SystemClock.uptimeMillis())

/** Every focusable row of [page], top to bottom, as [CatchMeUpPageContent] draws them. */
private fun catchMeUpRows(subject: CatchMeUpSubject, state: CatchMeUpState, page: CatchMeUpPage): List<CatchMeUpRow> = buildList {
    fun row(id: String) = add(CatchMeUpRow(page, id))
    fun sentences(count: Int) = repeat(count) { row("$LINE$it") }
    val canRetry = state.previously.canRetry || state.soFar.canRetry
    val switches = state.translation is RecapTranslationView.Translated || state.translation == RecapTranslationView.Original
    when (page) {
        CatchMeUpPage.Timeline -> {
            state.stops.filter { it.canOpen }.forEach { row(it.episode.id) }
            if (state.hasSoFar && state.soFar.bullets.isNotEmpty()) row(CURRENT)
            if (state.hasLastSeason && state.opensSeason) row(LAST_SEASON)
            if (canRetry) row(RETRY)
            if (switches) row(TRANSLATION)
        }
        is CatchMeUpPage.Episode -> sentences(state.stops.firstOrNull { it.episode.id == page.id }?.sentences?.size ?: 0)
        CatchMeUpPage.Current -> {
            sentences(state.soFar.bullets.size)
            if (subject.target.isMovie) {
                if (canRetry) row(RETRY)
                if (switches) row(TRANSLATION)
            }
        }
        CatchMeUpPage.LastSeason -> {
            sentences(state.lastSeason.bullets.size)
            if (state.lastSeason.canRetry) row(RETRY)
            if (state.lastSeason.hasSwitch()) row(TRANSLATION)
        }
    }
}

@Composable
private fun CatchMeUpPageContent(
    subject: CatchMeUpSubject,
    state: CatchMeUpState,
    controller: CatchMeUpController,
    page: CatchMeUpPage,
    openLine: String?,
    rowModifier: @Composable (String) -> Modifier,
    onOpen: (CatchMeUpPage) -> Unit,
    onToggleLine: (String) -> Unit,
) {
    val canRetry = state.previously.canRetry || state.soFar.canRetry
    val wholeNote = state.translation?.let { translationNote(it) }
    @Composable
    fun Footer() {
        if (canRetry) {
            ActionRow(stringResource(CommonR.string.common_tryAgain), rowModifier(RETRY)) {
                controller.retry(RecapKind.Previously, RecapKind.SoFar)
            }
        }
        wholeNote?.switchRes?.let { switch ->
            ActionRow(stringResource(switch), rowModifier(TRANSLATION), detail = wholeNote.text) {
                controller.showOriginal(wholeNote.switchShowsOriginal)
            }
        }
    }

    when (page) {
        CatchMeUpPage.Timeline -> {
            wholeNote?.takeIf { it.switchRes == null }?.let { StatusLine(it.text, it.waiting) }
            state.otherTranslation?.let { translationNote(it) }?.let { StatusLine(it.text, it.waiting) }
            val hasOther = state.stops.isNotEmpty() || state.hasSoFar || state.hasLastSeason
            val notice = earlierRecapNotice(subject, state)
            RecapArrival(
                notice = notice,
                arrived = earlierRecapArrival(subject, state),
                wait = { TvCompanionWait(it, Modifier.padding(start = DotColumn + 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp), headed = true) },
            ) {
                notice?.takeIf { !it.waiting }?.let {
                    val space = if (hasOther) Modifier.padding(vertical = 12.dp) else Modifier.heightIn(min = noticeHeight(250.dp, canRetry))
                    TvCompanionNotice(it, Modifier.arrives().fillMaxWidth().then(space), said = false)
                }
                state.stops.forEachIndexed { index, stop ->
                    Stop(
                        heading = recapEpisodeHeading(stop.episode),
                        current = false,
                        last = !state.hasSoFar && stop === state.stops.last(),
                        focus = if (stop.canOpen) rowModifier(stop.episode.id) else null,
                        onClick = { onOpen(CatchMeUpPage.Episode(stop.episode.id)) },
                        modifier = Modifier.arrives(index),
                    ) { ink -> if (stop.summary.isNotBlank()) StopText(stop.summary, ink) }
                }
            }
            if (state.hasSoFar) {
                val heading = recapCurrentHeading(subject, state)
                val text = state.soFar.bullets.joinToString(" ") { it.text }
                // The earlier episodes say how long it takes, while both are written.
                val soFarNotice = recapNotice(state.soFar, RecapKind.SoFar)?.takeIf { text.isEmpty() }
                    ?.let { if (state.previously.status == RecapStatus.Preparing) it.copy(help = null) else it }
                Stop(
                    heading = heading,
                    status = soFarStatus(state),
                    waiting = state.soFarWritingUpTo != null,
                    current = true,
                    last = true,
                    focus = if (text.isNotEmpty()) rowModifier(CURRENT) else null,
                    onClick = { onOpen(CatchMeUpPage.Current) },
                ) { ink ->
                    RecapArrival(
                        notice = soFarNotice,
                        arrived = heading,
                        version = state.soFar.upToSeconds,
                        wait = { TvCompanionWait(it, Modifier.padding(top = 3.dp, bottom = 6.dp), rows = 2) },
                    ) {
                        if (soFarNotice == null) {
                            StopText(text, ink, Modifier.arrives())
                        } else if (!soFarNotice.waiting) {
                            StopText(soFarNotice.text, ink, Modifier.arrives().clearAndSetSemantics { })
                        }
                    }
                }
            }
            if (state.hasLastSeason && state.opensSeason) {
                ActionRow(
                    text = lastSeasonTitle(state.lastSeason.range),
                    modifier = rowModifier(LAST_SEASON),
                    detail = lastSeasonMeta(state.lastSeason.range, open = false),
                    icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                ) { onOpen(CatchMeUpPage.LastSeason) }
            }
            Footer()
        }
        is CatchMeUpPage.Episode -> {
            val stop = state.stops.firstOrNull { it.episode.id == page.id } ?: return
            PageHeading(recapEpisodeHeading(stop.episode))
            stop.translation?.let { translationNote(it) }?.let { StatusLine(it.text, it.waiting) }
            Sentences(stop.sentences, openLine, rowModifier, onToggleLine)
        }
        CatchMeUpPage.Current -> {
            if (state.hasSoFar) PageHeading(recapCurrentHeading(subject, state))
            StatusLine(soFarStatus(state), waiting = state.soFarWritingUpTo != null)
            wholeNote?.takeIf { it.switchRes == null }?.let { StatusLine(it.text, it.waiting) }
            state.otherTranslation?.let { translationNote(it) }?.let { StatusLine(it.text, it.waiting) }
            val notice = if (state.hasSoFar) recapNotice(state.soFar, RecapKind.SoFar) else earlierRecapNotice(subject, state)
            PageText(
                notice = notice.takeIf { state.soFar.bullets.isEmpty() },
                arrived = recapCurrentHeading(subject, state),
                canRetry = canRetry,
                version = state.soFar.upToSeconds,
                bullets = state.soFar.bullets,
                openLine = openLine,
                rowModifier = rowModifier,
                onToggleLine = onToggleLine,
            )
            if (subject.target.isMovie) Footer()
        }
        CatchMeUpPage.LastSeason -> {
            PageHeading(lastSeasonTitle(state.lastSeason.range))
            val note = state.lastSeason.translation?.let { translationNote(it) }
            note?.takeIf { it.switchRes == null }?.let { StatusLine(it.text, it.waiting) }
            PageText(
                notice = recapNotice(state.lastSeason, RecapKind.LastSeason).takeIf { state.lastSeason.bullets.isEmpty() },
                arrived = lastSeasonTitle(state.lastSeason.range),
                canRetry = state.lastSeason.canRetry,
                bullets = state.lastSeason.bullets,
                openLine = openLine,
                rowModifier = rowModifier,
                onToggleLine = onToggleLine,
                showEpisode = true,
            )
            if (state.lastSeason.canRetry) {
                ActionRow(stringResource(CommonR.string.common_tryAgain), rowModifier(RETRY)) { controller.retry(RecapKind.LastSeason) }
            }
            note?.switchRes?.let { switch ->
                ActionRow(stringResource(switch), rowModifier(TRANSLATION), detail = note.text) {
                    controller.showOriginal(note.switchShowsOriginal)
                }
            }
        }
    }
}

/** A page's sentences, or the wait for them, or why there are none. */
@Composable
private fun PageText(
    notice: CompanionNotice?,
    arrived: String,
    canRetry: Boolean,
    bullets: List<RecapBullet>,
    openLine: String?,
    rowModifier: @Composable (String) -> Modifier,
    onToggleLine: (String) -> Unit,
    version: Any? = null,
    showEpisode: Boolean = false,
) = RecapArrival(
    notice = notice,
    arrived = arrived,
    version = version,
    wait = { TvCompanionWait(it, Modifier.padding(horizontal = 12.dp, vertical = 7.dp), headed = showEpisode) },
) {
    notice?.takeIf { !it.waiting }?.let {
        TvCompanionNotice(it, Modifier.arrives().fillMaxWidth().heightIn(min = noticeHeight(220.dp, canRetry)), said = false)
    }
    Sentences(bullets, openLine, rowModifier, onToggleLine, showEpisode) { Modifier.arrives(it) }
}

/** A notice fills the page, but leaves room for Try again under it, clear of the fade at the edge. */
private fun noticeHeight(page: Dp, canRetry: Boolean): Dp = if (canRetry) page - 56.dp else page

@Composable
private fun PageHeading(text: String) =
    Text(text = text, style = TvPlayerType.Row.copy(fontSize = 15.sp, lineHeight = 20.sp), modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 8.dp))

@Composable
private fun StatusLine(text: String?, waiting: Boolean) {
    Text(text = text ?: return, style = QuietType, modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp).waitSweep(waiting))
}

@Composable
private fun StopText(text: String, color: Color, modifier: Modifier = Modifier) =
    Text(text = text, style = TextType, color = color, modifier = modifier.padding(top = 3.dp))

/** One stop of the timeline: a hollow dot for an episode seen, a filled one where the viewer stopped. */
@Composable
private fun Stop(
    heading: String,
    current: Boolean,
    last: Boolean,
    /** Its place in the focus order; null for a stop with nothing more to open, which takes none. */
    focus: Modifier?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** A line over [text]: what is on its way, while [waiting], or went wrong. */
    status: String? = null,
    waiting: Boolean = false,
    text: @Composable (ink: Color) -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Row(
        modifier = modifier
            .fillMaxWidth()
            .drawBehind {
                // The dot sits on the heading's line; the line runs on to the next stop.
                val x = (DotSize / 2).toPx().let { if (rtl) size.width - it else it }
                val y = 14.dp.toPx()
                val radius = (DotSize / 2).toPx()
                if (!last) {
                    drawLine(LineColor, Offset(x, y + radius), Offset(x, size.height + y - radius), 1.dp.toPx())
                }
                if (current) {
                    drawCircle(TvPlayerChrome.Paper, radius, Offset(x, y))
                } else {
                    drawCircle(DotColor, radius - 1.dp.toPx(), Offset(x, y), style = Stroke(1.5.dp.toPx()))
                }
            }
            .padding(start = DotColumn),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(5.dp))
                .background(if (focused) TvPlayerChrome.Paper else Color.Transparent)
                .then(
                    if (focus != null) {
                        focus.clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = heading, style = HeadingType, color = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Graphite)
                status?.let { Text(text = it, style = QuietType, color = if (focused) TvPlayerChrome.InkMuted else TvPlayerChrome.Graphite, modifier = Modifier.padding(top = 2.dp).waitSweep(waiting)) }
                text(if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper)
            }
            if (focus != null) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Graphite,
                    modifier = Modifier.padding(start = 8.dp).size(16.dp),
                )
            }
        }
    }
}

private val LineColor = Color.White.copy(alpha = 0.22f)
private val DotColor = Color.White.copy(alpha = 0.55f)

/** A longer read, a row to a sentence. Select shows the subtitle line a sentence rests on. */
@Composable
private fun Sentences(
    bullets: List<RecapBullet>,
    openLine: String?,
    rowModifier: @Composable (String) -> Modifier,
    onToggle: (String) -> Unit,
    /** Names each sentence's episode, where the page is not about one. */
    showEpisode: Boolean = false,
    row: @Composable (Int) -> Modifier = { Modifier },
) {
    bullets.forEachIndexed { index, bullet ->
        val id = "$LINE$index"
        val line = bullet.line
        val open = openLine == id && line != null
        val interactions = remember(id) { MutableInteractionSource() }
        val focused by interactions.collectIsFocusedAsState()
        val ink = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper
        val quiet = if (focused) TvPlayerChrome.InkMuted else TvPlayerChrome.Graphite
        Column(modifier = row(index).fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(5.dp))
                    .background(if (focused) TvPlayerChrome.Paper else Color.Transparent)
                    .then(rowModifier(id))
                    .clickable(interactionSource = interactions, indication = null, role = Role.Button) { if (line != null) onToggle(id) }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (showEpisode) bullet.episode?.let { Text(text = recapEpisodeHeading(it), style = HeadingType, color = quiet) }
                    Text(text = bullet.text, style = TextType, color = ink)
                    if (line == null) Text(text = stringResource(CommonR.string.watchCompanion_bullet_episodeDescription), style = QuietType, color = quiet)
                }
                if (line != null) {
                    Icon(
                        imageVector = if (open) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        tint = quiet,
                        modifier = Modifier.padding(start = 8.dp).size(16.dp),
                    )
                }
            }
            if (open && line != null) {
                val quote = remember { BringIntoViewRequester() }
                LaunchedEffect(quote) {
                    withFrameNanos { }
                    quote.bringIntoView()
                }
                TvQuotedLine(
                    caption = bullet.episode?.let { citedLineCaption(it, line.startSeconds) },
                    text = line.text,
                    color = TvPlayerChrome.Paper,
                    quiet = TvPlayerChrome.Graphite,
                    modifier = Modifier.bringIntoViewRequester(quote).padding(start = 18.dp, end = 12.dp, top = 6.dp, bottom = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun ActionRow(text: String, modifier: Modifier, detail: String? = null, icon: ImageVector? = null, onClick: () -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val quiet = if (focused) TvPlayerChrome.InkMuted else TvPlayerChrome.Graphite
    Row(
        modifier = Modifier
            .padding(start = DotColumn, top = 6.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(5.dp))
            .background(if (focused) TvPlayerChrome.Paper else TvPlayerChrome.Selected)
            .then(modifier)
            .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = text, style = TextType, color = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper)
        Text(text = detail.orEmpty(), style = QuietType, color = quiet, modifier = Modifier.weight(1f).padding(start = 12.dp))
        icon?.let { Icon(imageVector = it, contentDescription = null, tint = quiet, modifier = Modifier.size(16.dp)) }
    }
}

@Composable
private fun PlayPill(text: String, onClick: () -> Unit, modifier: Modifier) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val shape = RoundedCornerShape(percent = 50)
    val ink = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper
    Row(
        modifier = modifier
            .clip(shape)
            .background(if (focused) TvPlayerChrome.Paper else TvPlayerChrome.Chip)
            .border(1.dp, if (focused) Color.Transparent else TvPlayerChrome.ButtonRing, shape)
            .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick)
            .heightIn(min = 38.dp)
            .padding(horizontal = 17.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(imageVector = Icons.Rounded.PlayArrow, contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
        Text(text = text, style = TvPlayerType.Button.copy(fontSize = 13.sp, lineHeight = 17.sp), color = ink, modifier = Modifier.padding(start = 6.dp))
    }
}
