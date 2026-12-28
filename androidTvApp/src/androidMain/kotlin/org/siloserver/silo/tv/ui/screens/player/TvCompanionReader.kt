package org.siloserver.silo.tv.ui.screens.player

import android.os.SystemClock
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import org.siloserver.silo.common.companion.CompanionNotice
import org.siloserver.silo.common.companion.RECAP_PLACEHOLDERS
import org.siloserver.silo.common.companion.RECAP_WAIT_DELAY_MS
import org.siloserver.silo.common.companion.RecapArrival
import org.siloserver.silo.common.companion.RecapPlaceholder
import org.siloserver.silo.common.companion.RecapPlaceholderBar
import org.siloserver.silo.common.companion.bulletPlace
import org.siloserver.silo.common.companion.citedLineCaption
import org.siloserver.silo.common.companion.companionClock
import org.siloserver.silo.common.companion.companionScope
import org.siloserver.silo.common.companion.earlierNotice
import org.siloserver.silo.common.companion.justSaidNotice
import org.siloserver.silo.common.companion.labelRes
import org.siloserver.silo.common.companion.lastSeasonMeta
import org.siloserver.silo.common.companion.lastSeasonTitle
import org.siloserver.silo.common.companion.recapNotice
import org.siloserver.silo.common.companion.soFarNotice
import org.siloserver.silo.common.companion.translationNote
import org.siloserver.silo.common.companion.waitSweep
import org.siloserver.silo.companion.CompanionSection
import org.siloserver.silo.companion.PlayerCompanionController
import org.siloserver.silo.companion.PlayerCompanionState
import org.siloserver.silo.companion.RecapTranslationView
import org.siloserver.silo.companion.RecapView
import org.siloserver.silo.companion.replayPosition
import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.tv.ui.theme.endTextAlign

// The settled design's 1080p pixels, halved: 1040 wide, from 88 down to 764.
internal val TvCompanionReaderWidth = 520.dp
private val ReaderTop = 44.dp
private val ReaderBottom = 158.dp
private val ReaderPadding = 12.dp
private val RowCorner = 8.dp
private val RowGap = 3.dp
private val PlaceWidth = 74.dp
private val SeasonPlaceWidth = 100.dp

/** Bullets are 26 px on 35 px lines. */
private val BulletType: TextStyle
    @Composable @ReadOnlyComposable
    get() = TvPlayerType.Row.copy(fontSize = 13.sp, lineHeight = 17.5.sp)
private val PlaceType: TextStyle
    @Composable @ReadOnlyComposable
    get() = TvPlayerType.Figures.copy(fontSize = 11.sp, lineHeight = 17.5.sp)
private val QuoteType: TextStyle
    @Composable @ReadOnlyComposable
    get() = TvPlayerType.RowDetail.copy(fontSize = 12.sp, lineHeight = 16.sp)
private val SmallType: TextStyle
    @Composable @ReadOnlyComposable
    get() = TvPlayerType.RowDetail.copy(fontSize = 11.sp, lineHeight = 15.sp)

/**
 * What Back closes inside the reader before the panel itself; null when that
 * is all there is to close.
 */
@Stable
internal class TvCompanionBack {
    var step: (() -> Unit)? by mutableStateOf(null)
}

/** The rows of the reader, so focus can be told apart and returned. */
private sealed interface ReaderRowKey {
    data class Retry(val kind: RecapKind) : ReaderRowKey
    data class Bullet(val group: String, val index: Int) : ReaderRowKey
    data class Jump(val index: Int) : ReaderRowKey
    data object LastSeason : ReaderRowKey
    data object Translation : ReaderRowKey
    data object Earlier : ReaderRowKey
    data object BackToRecap : ReaderRowKey
}

/**
 * The Catch Up panel above the timeline: three tabs, and rows of text.
 *
 * Left and Right move across the tabs, and only Select loads one. Up and Down
 * move whole rows. Select on a recap row opens the subtitle line under it;
 * on Just said it plays from the line. Focus never leaves the panel: Up from
 * the first row reaches the open tab, and Back closes the quote, then the page
 * of earlier episodes, then the panel.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun TvCompanionReader(
    state: PlayerCompanionState,
    companion: PlayerCompanionController,
    /** A Watch Party guest reads only: nothing to open, replay or jump to. */
    canSeek: Boolean,
    back: TvCompanionBack,
    onPlayFrom: (Double) -> Unit,
) {
    val tabs = remember { CompanionSection.entries.associateWith { FocusRequester() } }
    val rows = remember { mutableStateMapOf<ReaderRowKey, FocusRequester>() }
    fun row(key: ReaderRowKey): FocusRequester = rows.getOrPut(key) { FocusRequester() }
    val scroll = rememberScrollState()
    val hold = remember(scroll) { TvRowHold<ReaderRowKey>(scroll) }
    var focusedRow by remember { mutableStateOf<ReaderRowKey?>(null) }
    var lastRow by remember { mutableStateOf<ReaderRowKey?>(null) }
    var tabsFocused by remember { mutableStateOf(false) }
    // The row whose subtitle line is open. Other text in its place is another row.
    var openRow by remember(
        // A viewer who may no longer seek has nothing open: the line has the button that jumps to it.
        canSeek, state.section, state.lastSeasonOpen, state.earlier,
        state.previously.bullets, state.lastSeason.bullets, state.soFar.bullets,
    ) {
        mutableStateOf<ReaderRowKey.Bullet?>(null)
    }
    // Since when focus waits to go to the text. A press of any key gives the choice back to the viewer.
    var landing by remember { mutableStateOf<Long?>(SystemClock.uptimeMillis()) }

    val keys = readerRowKeys(state, openRow.takeIf { state.section == CompanionSection.SoFar })
    val first = keys.firstOrNull()
    // The newest line is the one a viewer missed.
    val entry = if (state.section == CompanionSection.JustSaid) keys.lastOrNull() else first

    LaunchedEffect(landing, entry, state.section) {
        val since = landing ?: return@LaunchedEffect
        val target = entry?.let(::row) ?: tabs.getValue(state.section)
        requestFocusUntilObserved(
            maxAttempts = 20,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = target::requestFocus,
            isFocused = { if (entry != null) focusedRow == entry else tabsFocused },
        )
        // A recap that comes after its wait has shown leaves focus on its tab. The lines of Just said are one press from playing.
        if (state.section == CompanionSection.JustSaid) return@LaunchedEffect
        delay(since + RECAP_WAIT_DELAY_MS - SystemClock.uptimeMillis())
        landing = null
    }
    // A move back in the film takes its text away, and the row that had focus with it.
    LaunchedEffect(keys) {
        if (landing != null) return@LaunchedEffect
        // It can have said so already.
        val row = focusedRow ?: lastRow.takeUnless { tabsFocused } ?: return@LaunchedEffect
        if (row in keys) return@LaunchedEffect
        focusedRow = null
        val target = first?.let(::row) ?: tabs.getValue(state.section)
        requestFocusUntilObserved(
            maxAttempts = 8,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = target::requestFocus,
            isFocused = { focusedRow != null || tabsFocused },
        )
    }
    val onRows = focusedRow != null
    LaunchedEffect(onRows) { companion.setReaderBusy(onRows) }

    // One lambda each for the panel's life: the HUD reads the step, so a new one would recompose it again.
    val latestOpenRow by rememberUpdatedState(openRow)
    val latestCloseRow by rememberUpdatedState { openRow = null }
    val closeQuote = remember {
        {
            latestOpenRow?.let { runCatching { row(it).requestFocus() } }
            latestCloseRow()
        }
    }
    val leaveEarlier = remember(companion) {
        {
            landing = SystemClock.uptimeMillis()
            companion.hideEarlier()
        }
    }
    val step = when {
        openRow != null -> closeQuote
        state.earlier != null -> leaveEarlier
        else -> null
    }
    SideEffect { back.step = step }
    DisposableEffect(back) { onDispose { back.step = null } }

    fun toggle(key: ReaderRowKey.Bullet, bullet: RecapBullet) {
        if (bullet.line == null) return
        openRow = key.takeIf { openRow != key }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // Over its button, which stays on the right in every language with the transport row.
            .absolutePadding(top = ReaderTop, right = TvPlayerChrome.SideInset, bottom = ReaderBottom),
        contentAlignment = AbsoluteAlignment.TopRight,
    ) {
        Column(
            modifier = Modifier
                .width(TvCompanionReaderWidth)
                .fillMaxHeight()
                // Nothing under the panel, the transport included, can take focus from it.
                // Its own group, or the rule would also keep focus from leaving the list for the tabs.
                .focusProperties { exit = { FocusRequester.Cancel } }
                .focusGroup()
                .onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown) landing = null
                    false
                }
                .hudPanel()
                .padding(ReaderPadding),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().onFocusChanged { tabsFocused = it.hasFocus },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                state.sections.forEach { section ->
                    ReaderPill(
                        text = stringResource(section.labelRes),
                        selected = section == state.section,
                        onClick = {
                            landing = SystemClock.uptimeMillis()
                            companion.select(section)
                        },
                        modifier = Modifier
                            .focusRequester(tabs.getValue(section))
                            .focusProperties {
                                up = FocusRequester.Cancel
                                down = first?.let(::row) ?: FocusRequester.Cancel
                            },
                    )
                }
                companionScope(state)?.let { scope ->
                    Text(
                        text = scope,
                        style = SmallType,
                        // Long languages leave little beside the tabs.
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = LocalLayoutDirection.current.endTextAlign,
                        modifier = Modifier.weight(1f).padding(start = 8.dp, end = 4.dp),
                    )
                }
            }

            LaunchedEffect(state.section, state.earlier) { scroll.scrollTo(0) }
            val list = remember(companion) { ReaderListScope() }.apply {
                this.first = first
                this.requester = ::row
                this.onPlaced = hold::placed
                this.selectedTab = tabs.getValue(state.section)
                this.onFocused = { key, focused ->
                    if (focused) {
                        focusedRow = key
                        lastRow = key
                        hold.hold(key)
                    } else if (focusedRow == key) {
                        focusedRow = null
                        hold.hold(null)
                    }
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .then(hold.viewport())
                    .hudFadingEdges(scroll)
                    .verticalScroll(scroll)
                    .then(hold.text()),
                verticalArrangement = Arrangement.spacedBy(RowGap),
            ) {
                val earlier = state.earlier
                when {
                    state.section == CompanionSection.JustSaid -> JustSaidRows(list, state, canSeek, onPlayFrom)
                    earlier != null -> {
                        earlierNotice(earlier)?.let { ReaderNotice(it) }
                        val sentences = earlier.items.flatMap { it.sentences }
                        BulletRows(list, "earlier", sentences, showSeason = false, canSeek, openRow, ::toggle)
                        if (earlier.hasMore || earlier.failed) {
                            list.ActionRow(ReaderRowKey.Earlier, stringResource(if (earlier.failed) CommonR.string.common_tryAgain else CommonR.string.watchCompanion_previously_earlierButton)) {
                                landing = SystemClock.uptimeMillis()
                                companion.showEarlier()
                            }
                        }
                        list.ActionRow(ReaderRowKey.BackToRecap, stringResource(CommonR.string.watchCompanion_previously_backToRecap)) {
                            landing = SystemClock.uptimeMillis()
                            companion.hideEarlier()
                        }
                    }
                    state.section == CompanionSection.SoFar -> SoFarRows(list, state, companion, canSeek, openRow, ::toggle, onPlayFrom)
                    else -> PreviouslyRows(
                        list, state, companion, canSeek, openRow, ::toggle,
                        onShowEarlier = {
                            landing = SystemClock.uptimeMillis()
                            companion.showEarlier()
                        },
                    )
                }
            }

            readerFooter(state, canSeek)?.let {
                Text(text = it, style = SmallType, modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 8.dp))
            }
        }
    }
}

/**
 * Holds the row in focus where it is on screen while text above it comes, goes
 * or changes its height. The viewer can be in the middle of reading it.
 *
 * Where the row went is known only once it is laid out, and the scroll that
 * makes up for it is laid out a frame later. The frame between is drawn as if
 * it had scrolled already.
 */
internal class TvRowHold<K : Any>(private val scroll: ScrollState) {
    private val rows = mutableMapOf<K, LayoutCoordinates>()

    /** What the text scrolls in. */
    private var view: LayoutCoordinates? = null

    /** All of the text. */
    private var text: LayoutCoordinates? = null
    private var held: K? = null
    private var top: Float? = null

    /** The scroll that [top] was laid out with. */
    private var scrolledTo = 0

    /** How much of the scroll is not laid out yet. */
    private var ahead = 0f
    private var redraws by mutableIntStateOf(0)

    fun viewport(): Modifier = Modifier.onPlaced { view = it }

    fun text(): Modifier = Modifier
        .onPlaced { text = it }
        .drawWithContent {
            redraws
            translate(top = -ahead) { this@drawWithContent.drawContent() }
        }

    /** [key] has focus now, or no row has. */
    fun hold(key: K?) {
        held = key
        top = rows[key]?.let(::topOf)
        scrolledTo = scroll.value
        drawAhead(0f)
    }

    val viewHeight: Int get() = view?.size?.height ?: 0

    /** Where [key] is drawn in the view. */
    fun boundsOf(key: K?): Rect? {
        val view = view?.takeIf { it.isAttached } ?: return null
        val row = rows[key]?.takeIf { it.isAttached } ?: return null
        return view.localBoundingBoxOf(row, clipBounds = false).translate(0f, -ahead)
    }

    fun placed(key: K, coordinates: LayoutCoordinates) {
        rows[key] = coordinates
        if (key != held) return
        val now = topOf(coordinates) ?: return
        top?.let {
            // Text that got shorter has cut the scroll back to its new end by itself.
            val cut = if (now < it && scroll.value == scroll.maxValue) (scrolledTo - scroll.value).coerceAtLeast(0) else 0
            val rest = now - it + cut
            if (rest != 0f) scroll.dispatchRawDelta(rest)
        }
        top = now
        scrolledTo = scroll.value
        val scrolled = view?.takeIf { it.isAttached }?.localPositionOf(text ?: return)?.y ?: return
        drawAhead(scroll.value + scrolled)
    }

    private fun drawAhead(pending: Float) {
        if (pending == ahead) return
        ahead = pending
        redraws++
    }

    private fun topOf(row: LayoutCoordinates): Float? =
        text?.takeIf { it.isAttached && row.isAttached }?.localPositionOf(row)?.y
}

/** Every focusable row, top to bottom, as the sections below draw them. */
private fun readerRowKeys(state: PlayerCompanionState, soFarQuote: ReaderRowKey.Bullet?): List<ReaderRowKey> = buildList {
    fun bullets(group: String, count: Int) = repeat(count) { add(ReaderRowKey.Bullet(group, it)) }
    val earlier = state.earlier
    when {
        state.section == CompanionSection.JustSaid -> bullets("said", state.justSaid.lines.size)
        earlier != null -> {
            bullets("earlier", earlier.items.sumOf { it.sentences.size })
            if (earlier.hasMore || earlier.failed) add(ReaderRowKey.Earlier)
            add(ReaderRowKey.BackToRecap)
        }
        state.section == CompanionSection.SoFar && !state.soFarTooEarly -> {
            if (state.soFar.canRetry) add(ReaderRowKey.Retry(RecapKind.SoFar))
            state.soFar.bullets.indices.forEach { index ->
                val key = ReaderRowKey.Bullet("soFar", index)
                add(key)
                if (key == soFarQuote) add(ReaderRowKey.Jump(index))
            }
            if (state.soFar.hasSwitch()) add(ReaderRowKey.Translation)
        }
        state.section == CompanionSection.Previously -> {
            if (state.previously.canRetry) add(ReaderRowKey.Retry(RecapKind.Previously))
            bullets("previously", state.previously.bullets.size)
            if (!state.lastSeasonOpen && state.previously.hasSwitch()) add(ReaderRowKey.Translation)
            if (state.earlierAvailable) add(ReaderRowKey.Earlier)
            if (state.hasLastSeason) {
                add(ReaderRowKey.LastSeason)
                if (state.lastSeasonOpen) {
                    if (state.lastSeason.canRetry) add(ReaderRowKey.Retry(RecapKind.LastSeason))
                    bullets("lastSeason", state.lastSeason.bullets.size)
                    if (state.lastSeason.hasSwitch()) add(ReaderRowKey.Translation)
                }
            }
        }
    }
}

internal fun RecapView.hasSwitch(): Boolean =
    translation is RecapTranslationView.Translated || translation == RecapTranslationView.Original

@Composable
private fun readerFooter(state: PlayerCompanionState, canSeek: Boolean): String? = when (state.section) {
    CompanionSection.JustSaid -> state.justSaid.lines.takeIf { it.isNotEmpty() }?.let {
        stringResource(if (canSeek) CommonR.string.watchCompanion_justSaid_hint else CommonR.string.watchCompanion_justSaid_guestNote)
    }
    CompanionSection.SoFar -> when {
        state.soFar.bullets.isEmpty() -> stringResource(CommonR.string.watchCompanion_footer_plain)
        canSeek -> stringResource(CommonR.string.watchCompanion_footer_checkLine)
        else -> stringResource(CommonR.string.watchCompanion_footer_plain) + " " +
            stringResource(CommonR.string.watchCompanion_justSaid_guestNote)
    }
    CompanionSection.Previously -> {
        val readable = state.earlier != null || state.previously.bullets.isNotEmpty() || state.lastSeason.bullets.isNotEmpty()
        stringResource(
            if (readable && canSeek) CommonR.string.watchCompanion_footer_checkLine else CommonR.string.watchCompanion_footer_plain,
        )
    }
}

/** What every row shares: where Up goes from the first one, and who is told about focus. */
private class ReaderListScope {
    var first: ReaderRowKey? = null
    lateinit var requester: (ReaderRowKey) -> FocusRequester
    lateinit var onPlaced: (ReaderRowKey, LayoutCoordinates) -> Unit
    lateinit var selectedTab: FocusRequester
    lateinit var onFocused: (ReaderRowKey, Boolean) -> Unit

    /** A row's place in the panel's focus order. */
    fun Modifier.readerRow(key: ReaderRowKey): Modifier = this
        .focusRequester(requester(key))
        .onGloballyPositioned { onPlaced(key, it) }
        .onFocusChanged { onFocused(key, it.isFocused) }
        .focusProperties {
            left = FocusRequester.Cancel
            right = FocusRequester.Cancel
            if (key == first) up = selectedTab
        }
}

@Composable
private fun JustSaidRows(list: ReaderListScope, state: PlayerCompanionState, canSeek: Boolean, onPlayFrom: (Double) -> Unit) {
    justSaidNotice(state.justSaid)?.let { return ReaderNotice(it) }
    state.justSaid.lines.forEachIndexed { index, line ->
        key(index, line.startSeconds) {
            val time = companionClock(line.startSeconds)
            val spoken = if (canSeek) {
                stringResource(CommonR.string.watchCompanion_justSaid_replayAria, time, line.text)
            } else {
                null
            }
            list.ReaderRow(
                key = ReaderRowKey.Bullet("said", index),
                place = time,
                text = "“${line.text}”",
                icon = Icons.Rounded.PlayArrow.takeIf { canSeek },
                spoken = spoken,
                onClick = { if (canSeek) onPlayFrom(replayPosition(line.startSeconds)) },
            )
        }
    }
}

@Composable
private fun SoFarRows(
    list: ReaderListScope,
    state: PlayerCompanionState,
    companion: PlayerCompanionController,
    canSeek: Boolean,
    openRow: ReaderRowKey.Bullet?,
    onToggle: (ReaderRowKey.Bullet, RecapBullet) -> Unit,
    onPlayFrom: (Double) -> Unit,
) {
    val view = state.soFar
    val notice = soFarNotice(state)
    val status = notice.takeIf { view.bullets.isEmpty() }
    RecapArrival(
        notice = status,
        arrived = companionScope(state),
        version = view.upToSeconds,
        spacing = RowGap,
        wait = { ReaderWait(it) },
    ) {
        if (status != null) {
            if (!status.waiting) ReaderNotice(status, Modifier.arrives(), said = false)
        } else {
            state.soFarWritingUpTo?.let {
                ReaderStatusLine(stringResource(CommonR.string.watchCompanion_soFar_writingUpTo, companionClock(it.toDouble())), waiting = true)
            } ?: notice?.takeIf { !it.waiting }?.let { ReaderStatusLine(it.text) }
            TranslationStatus(view)
        }
        if (view.canRetry && !state.soFarTooEarly) RetryRow(list, companion, RecapKind.SoFar, Modifier.arrives())
        view.bullets.forEachIndexed { index, bullet ->
            val key = ReaderRowKey.Bullet("soFar", index)
            val line = bullet.line
            list.ReaderRow(
                key = key,
                modifier = Modifier.arrives(index),
                place = bulletPlace(bullet, showSeason = false),
                text = bullet.text,
                icon = quoteIcon(open = openRow == key).takeIf { canSeek && line != null },
                quote = line?.takeIf { openRow == key }?.let { null to it.text },
                onClick = { if (canSeek) onToggle(key, bullet) },
                action = if (openRow == key && line != null) {
                    { JumpButton(list, index, line.startSeconds, onPlayFrom) }
                } else {
                    null
                },
            )
        }
        TranslationRow(list, view, companion, Modifier.arrives(view.bullets.size))
    }
}

@Composable
private fun PreviouslyRows(
    list: ReaderListScope,
    state: PlayerCompanionState,
    companion: PlayerCompanionController,
    canSeek: Boolean,
    openRow: ReaderRowKey.Bullet?,
    onToggle: (ReaderRowKey.Bullet, RecapBullet) -> Unit,
    onShowEarlier: () -> Unit,
) {
    val view = state.previously
    val notice = recapNotice(view, RecapKind.Previously).takeIf { view.bullets.isEmpty() }
    RecapArrival(notice, arrived = companionScope(state), spacing = RowGap, wait = { ReaderWait(it) }) {
        notice?.takeIf { !it.waiting }?.let { ReaderNotice(it, Modifier.arrives(), fills = !state.hasLastSeason, said = false) }
        if (notice == null) TranslationStatus(view)
        if (view.canRetry) RetryRow(list, companion, RecapKind.Previously, Modifier.arrives())
        BulletRows(list, "previously", view.bullets, showSeason = false, canSeek, openRow, onToggle) { Modifier.arrives(it) }
        if (!state.lastSeasonOpen) TranslationRow(list, view, companion, Modifier.arrives(view.bullets.size))
    }
    if (state.earlierAvailable) {
        list.ActionRow(ReaderRowKey.Earlier, stringResource(CommonR.string.watchCompanion_previously_earlierButton), onClick = onShowEarlier)
    }
    if (!state.hasLastSeason) return
    val group = state.lastSeason
    list.ActionRow(
        key = ReaderRowKey.LastSeason,
        text = lastSeasonTitle(group.range),
        detail = lastSeasonMeta(group.range, state.lastSeasonOpen),
        icon = quoteIcon(state.lastSeasonOpen),
    ) { companion.setLastSeasonOpen(!state.lastSeasonOpen) }
    if (!state.lastSeasonOpen) return
    val groupNotice = recapNotice(group, RecapKind.LastSeason).takeIf { group.bullets.isEmpty() }
    RecapArrival(groupNotice, arrived = lastSeasonTitle(group.range), spacing = RowGap, wait = { ReaderWait(it, placeWidth = SeasonPlaceWidth) }) {
        groupNotice?.takeIf { !it.waiting }?.let { ReaderNotice(it, Modifier.arrives(), fills = false, said = false) }
        if (groupNotice == null) TranslationStatus(group)
        if (group.canRetry) RetryRow(list, companion, RecapKind.LastSeason, Modifier.arrives())
        BulletRows(list, "lastSeason", group.bullets, showSeason = true, canSeek, openRow, onToggle) { Modifier.arrives(it) }
        TranslationRow(list, group, companion, Modifier.arrives(group.bullets.size))
    }
}

@Composable
private fun BulletRows(
    list: ReaderListScope,
    group: String,
    bullets: List<RecapBullet>,
    showSeason: Boolean,
    canSeek: Boolean,
    openRow: ReaderRowKey.Bullet?,
    onToggle: (ReaderRowKey.Bullet, RecapBullet) -> Unit,
    row: @Composable (Int) -> Modifier = { Modifier },
) {
    bullets.forEachIndexed { index, bullet ->
        val key = ReaderRowKey.Bullet(group, index)
        val line = bullet.line
        list.ReaderRow(
            key = key,
            modifier = row(index),
            place = bulletPlace(bullet, showSeason),
            placeWidth = if (showSeason) SeasonPlaceWidth else PlaceWidth,
            text = bullet.text,
            note = stringResource(CommonR.string.watchCompanion_bullet_episodeDescription).takeIf { line == null },
            icon = quoteIcon(open = openRow == key).takeIf { canSeek && line != null },
            quote = line?.takeIf { openRow == key }?.let { citedLineCaption(bullet, showSeason) to it.text },
            onClick = { if (canSeek) onToggle(key, bullet) },
        )
    }
}

private fun quoteIcon(open: Boolean): ImageVector =
    if (open) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown

@Composable
private fun RetryRow(list: ReaderListScope, companion: PlayerCompanionController, kind: RecapKind, modifier: Modifier) =
    list.ActionRow(ReaderRowKey.Retry(kind), stringResource(CommonR.string.common_tryAgain), modifier) { companion.retry(kind) }

/** The switch between a translation and the original, last in the list so it never moves the text. */
@Composable
private fun TranslationRow(list: ReaderListScope, view: RecapView, companion: PlayerCompanionController, modifier: Modifier) {
    val note = translationNote(view.translation ?: return)
    val switch = note.switchRes ?: return
    list.ActionRow(ReaderRowKey.Translation, stringResource(switch), modifier, detail = note.text) {
        companion.showOriginal(note.switchShowsOriginal)
    }
}

@Composable
private fun TranslationStatus(view: RecapView) {
    val note = translationNote(view.translation ?: return)
    if (note.switchRes == null) note.text?.let { ReaderStatusLine(it, note.waiting) }
}

/** One line over text that stays readable: what is on its way, or what went wrong. */
@Composable
private fun ReaderStatusLine(text: String, waiting: Boolean = false) {
    Text(
        text = text,
        style = SmallType,
        modifier = Modifier
            .padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .waitSweep(waiting),
    )
}

/** The wait for a recap, with bars where its rows will be. */
@Composable
private fun ReaderWait(notice: CompanionNotice, placeWidth: Dp = PlaceWidth) =
    TvCompanionWait(notice, Modifier.padding(horizontal = 10.dp, vertical = 7.dp), placeWidth = placeWidth)

/**
 * The wait for a recap: what is on its way, over bars that hold the place of
 * its rows. It takes no focus, so nothing moves when the rows replace it.
 */
@Composable
internal fun TvCompanionWait(
    notice: CompanionNotice,
    modifier: Modifier = Modifier,
    rows: Int = RECAP_PLACEHOLDERS,
    /** The column beside each sentence that names its place; null where there is none. */
    placeWidth: Dp? = null,
    /** The heading over each sentence has a bar too. */
    headed: Boolean = false,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(text = notice.text, style = BulletType, modifier = Modifier.waitSweep())
        notice.help?.let { Text(text = it, style = SmallType, modifier = Modifier.padding(top = 2.dp)) }
        repeat(rows) { row ->
            Row(modifier = Modifier.padding(top = 14.dp)) {
                placeWidth?.let { Box(Modifier.width(it)) { RecapPlaceholderBar(row, TvPlayerChrome.Paper, Modifier.width(40.dp), WaitBar) } }
                Column {
                    if (headed) RecapPlaceholderBar(row, TvPlayerChrome.Paper, Modifier.padding(bottom = 7.dp).width(120.dp), WaitBar)
                    RecapPlaceholder(row, TvPlayerChrome.Paper, thickness = WaitBar)
                }
            }
        }
    }
}

private val WaitBar = 8.dp

@Composable
private fun ReaderNotice(notice: CompanionNotice, modifier: Modifier = Modifier, fills: Boolean = true, said: Boolean = true) = TvCompanionNotice(
    notice = notice,
    modifier = modifier
        .fillMaxWidth()
        .then(if (fills) Modifier.heightIn(min = 190.dp) else Modifier.padding(vertical = 10.dp)),
    said = said,
)

/** A state in place of text, centred: a short wait, or why there is nothing to read. */
@Composable
internal fun TvCompanionNotice(
    notice: CompanionNotice,
    modifier: Modifier = Modifier,
    /** False inside a [RecapArrival], which says it. */
    said: Boolean = true,
) {
    Column(
        modifier = modifier
            .padding(horizontal = 40.dp)
            .then(
                if (said) Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite } else Modifier.clearAndSetSemantics { },
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (notice.waiting) {
            Icon(
                imageVector = Icons.Rounded.HourglassEmpty,
                contentDescription = null,
                tint = TvPlayerChrome.Paper,
                modifier = Modifier.padding(bottom = 8.dp).size(16.dp),
            )
        }
        Text(text = notice.text, style = BulletType, textAlign = TextAlign.Center, modifier = Modifier.waitSweep(notice.waiting))
        notice.help?.let {
            Text(
                text = it,
                style = QuoteType,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 5.dp).widthIn(max = 260.dp),
            )
        }
    }
}

/** A subtitle line quoted under the sentence that rests on it. */
@Composable
internal fun TvQuotedLine(caption: String?, text: String, color: Color, quiet: Color, modifier: Modifier = Modifier) {
    Row(modifier = modifier.height(IntrinsicSize.Min)) {
        Box(Modifier.width(1.dp).fillMaxHeight().background(quiet))
        Column(modifier = Modifier.padding(start = 8.dp)) {
            caption?.let { Text(text = it, style = SmallType, color = quiet) }
            Text(text = "“$text”", style = QuoteType, color = color)
        }
    }
}

/** A row the remote moves over as a whole: white with black text while it has focus. */
@Composable
private fun ReaderListScope.ReaderRow(
    key: ReaderRowKey,
    place: String?,
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    note: String? = null,
    quote: Pair<String?, String>? = null,
    spoken: String? = null,
    placeWidth: Dp = PlaceWidth,
    /** A control inside the open row, with its own focus. */
    action: (@Composable () -> Unit)? = null,
) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val fill by animateColorAsState(
        when {
            focused -> TvPlayerChrome.Paper
            quote != null -> TvPlayerChrome.Selected
            else -> Color.Transparent
        },
        tween(120),
        label = "readerRow",
    )
    val ink = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper
    val quiet = if (focused) TvPlayerChrome.InkMuted else TvPlayerChrome.Graphite
    val view = remember { BringIntoViewRequester() }
    if (quote != null) {
        // The row grows down, maybe past the edge.
        LaunchedEffect(Unit) {
            withFrameNanos { }
            view.bringIntoView()
        }
    }
    Column(modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(RowCorner)).background(fill)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .bringIntoViewRequester(view)
                .readerRow(key)
                .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick)
                .then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier)
                .padding(horizontal = 10.dp, vertical = 7.dp),
        ) {
            place?.let { Text(text = it, style = PlaceType, color = quiet, modifier = Modifier.width(placeWidth).padding(end = 8.dp)) }
            Column(modifier = Modifier.weight(1f)) {
                Text(text = text, style = BulletType, color = ink)
                note?.let { Text(text = it, style = SmallType, color = quiet) }
                quote?.let { (caption, line) -> TvQuotedLine(caption, line, ink, quiet, Modifier.padding(top = 5.dp)) }
            }
            icon?.let {
                Icon(imageVector = it, contentDescription = null, tint = quiet, modifier = Modifier.padding(start = 10.dp).size(15.dp))
            }
        }
        action?.let { Box(Modifier.padding(start = PlaceWidth + 10.dp, bottom = 8.dp)) { it() } }
    }
}

/** A row that does something rather than says something. */
@Composable
private fun ReaderListScope.ActionRow(
    key: ReaderRowKey,
    text: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val ink = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper
    val quiet = if (focused) TvPlayerChrome.InkMuted else TvPlayerChrome.Graphite
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(RowCorner))
            .background(if (focused) TvPlayerChrome.Paper else TvPlayerChrome.Selected)
            .readerRow(key)
            .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = text, style = BulletType, color = ink)
        Text(
            text = detail.orEmpty(),
            style = SmallType,
            color = quiet,
            textAlign = LocalLayoutDirection.current.endTextAlign,
            modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
        icon?.let { Icon(imageVector = it, contentDescription = null, tint = quiet, modifier = Modifier.padding(start = 8.dp).size(15.dp)) }
    }
}

@Composable
private fun JumpButton(list: ReaderListScope, index: Int, seconds: Double, onPlayFrom: (Double) -> Unit) {
    val key = ReaderRowKey.Jump(index)
    // Opening the line is asking about the moment, so its button is the next press.
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { list.requester(key).requestFocus() }
    }
    ReaderPill(
        text = stringResource(CommonR.string.watchCompanion_soFar_jump, companionClock(seconds)),
        selected = true,
        icon = Icons.Rounded.PlayArrow,
        onClick = { onPlayFrom(seconds) },
        modifier = with(list) { Modifier.readerRow(key) },
    )
}

/** A tab or a small button: white while focused, a light wash while selected. */
@Composable
internal fun ReaderPill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val fill by animateColorAsState(
        when {
            focused -> TvPlayerChrome.Paper
            selected -> Color.White.copy(alpha = 0.18f)
            else -> Color.White.copy(alpha = 0.06f)
        },
        tween(120),
        label = "readerPill",
    )
    val ink = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(fill)
            .then(modifier)
            .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .heightIn(min = 26.dp)
            .padding(horizontal = 11.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let {
            Icon(imageVector = it, contentDescription = null, tint = ink, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(text = text, style = TvPlayerType.Button.copy(fontSize = 12.sp, lineHeight = 16.sp), color = ink, maxLines = 1)
    }
}
