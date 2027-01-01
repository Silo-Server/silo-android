package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.livetv.LiveControlsEntry
import org.siloserver.silo.common.livetv.LiveListChoice
import org.siloserver.silo.common.livetv.LiveSkipLimit
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.common.livetv.LiveTrack
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LiveTvControls
import org.siloserver.silo.common.livetv.MarkedTitle
import org.siloserver.silo.common.player.PlaybackStatsSection
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.common.player.SleepTimerState
import org.siloserver.silo.livetv.FavoriteMark
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.livetv.PlayerRows
import org.siloserver.silo.livetv.earliestChangeMs
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.model.livetv.ProgramMark
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.player.ChapterInfo
import org.siloserver.silo.tv.ui.screens.player.LiveRed
import org.siloserver.silo.tv.ui.screens.player.TvChannelBar
import org.siloserver.silo.tv.ui.screens.player.TvClockTexts
import org.siloserver.silo.tv.ui.screens.player.TvHoldSeekIndicator
import org.siloserver.silo.tv.ui.screens.player.TvPausedLabel
import org.siloserver.silo.tv.ui.screens.player.TvPlayerChrome
import org.siloserver.silo.tv.ui.screens.player.TvPlayerControlsFrame
import org.siloserver.silo.tv.ui.screens.player.TvPlayerHeaderWidth
import org.siloserver.silo.tv.ui.screens.player.TvPlayerInfoCard
import org.siloserver.silo.tv.ui.screens.player.TvPlayerMenu
import org.siloserver.silo.tv.ui.screens.player.TvPlayerMetrics
import org.siloserver.silo.tv.ui.screens.player.TvPlayerScrubber
import org.siloserver.silo.tv.ui.screens.player.TvPlayerShelf
import org.siloserver.silo.tv.ui.screens.player.TvPlayerTransportCluster
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType
import org.siloserver.silo.tv.ui.screens.player.TvPlayerViewModel
import org.siloserver.silo.tv.ui.screens.player.TvReturnButton
import org.siloserver.silo.tv.ui.screens.player.TvShelfRow
import org.siloserver.silo.tv.ui.screens.player.TvShelfState
import org.siloserver.silo.tv.ui.screens.player.TvSleepChip
import org.siloserver.silo.tv.ui.screens.player.TvSleepChipTop
import org.siloserver.silo.tv.ui.screens.player.TvTransportFocus
import org.siloserver.silo.tv.ui.screens.player.TvTransportTarget
import org.siloserver.silo.tv.ui.screens.player.VideoFillMode
import org.siloserver.silo.tv.ui.screens.player.chapterIndexAt
import org.siloserver.silo.tv.ui.screens.player.fillParentCardWidth
import org.siloserver.silo.tv.ui.screens.player.formatScrubberTime
import org.siloserver.silo.tv.ui.screens.player.shelfEntryKeys
import org.siloserver.silo.tv.ui.screens.player.tvChapterTitle
import org.siloserver.silo.tv.ui.screens.player.tvPeekShade
import org.siloserver.silo.tv.ui.theme.LeftToRight
import org.siloserver.silo.viewmodel.GuideFilter

/**
 * What the player of a channel knows about its picture, whichever player that
 * is: the live one, or the library's for a scheduled channel.
 */
@Stable
internal class TvChannelPicture(
    /** Saved for films and channels alike. */
    val chooseFillMode: (VideoFillMode) -> Unit = {},
) {
    var audio by mutableStateOf<List<LiveTrack>>(emptyList())

    /** Off first. Nothing but Off is no choice. */
    var subtitles by mutableStateOf<List<LiveTrack>>(emptyList())

    /** Chapters of a scheduled channel's program. */
    var chapters by mutableStateOf<List<VersionChapter>>(emptyList())

    var fillMode by mutableStateOf(VideoFillMode.Fit)

    /** The library's player, which a scheduled channel plays in. */
    var library by mutableStateOf<TvPlayerViewModel?>(null)

    /** Read where they are drawn: they change all the time, and mostly nobody looks. */
    var facts: @Composable () -> List<Pair<String, String>> by mutableStateOf({ emptyList() })
    var stats: @Composable () -> List<PlaybackStatsSection> by mutableStateOf({ emptyList() })
}

/** Where focus is in the controls, to come back to. */
private sealed interface Place {
    data object Timeline : Place
    data class Button(val target: TvTransportTarget) : Place
    data class Row(val row: TvShelfRow, val index: Int, val key: Any? = null) : Place
}

private data class Landing(val place: Place, val nonce: Int)

/** A held OK on a channel card. */
internal data class TvChannelPanelTarget(val row: TvShelfRow, val index: Int, val channelId: String)

/** The part of the channel its timeline covers, on the player's own time line. */
internal data class TvChannelStretch(val start: Double, val end: Double) {
    val length: Double get() = (end - start).coerceAtLeast(1.0)
}

/**
 * The program that is on. A viewer who went back past its start still finds
 * their place, and a channel without listings shows what can be rewound.
 * With a place [picked] before all that, it goes back to the oldest moment, so
 * that the place can be seen to move.
 */
internal fun tvChannelStretch(span: LiveSpan, program: OnNowProgram?, nowMs: Long, picked: Double? = null): TvChannelStretch {
    if (program == null || nowMs !in program.startMs until program.endMs) {
        return TvChannelStretch(span.start, maxOf(span.live, span.start + 1))
    }
    val start = minOf(span.live - (nowMs - program.startMs) / 1_000.0, span.position)
    return TvChannelStretch(
        start = if (picked != null && picked < start) minOf(start, span.earliest) else start,
        end = span.live + (program.endMs - nowMs) / 1_000.0,
    )
}

/**
 * A channel's controls, laid out as the library player's are. Apple TV's
 * `LiveTVHUD`, for live and scheduled channels alike.
 */
@Composable
internal fun BoxScope.TvChannelControls(
    controls: LiveTvControls,
    picture: TvChannelPicture,
    rows: PlayerRows,
    store: LiveTvStore,
    sleepTimer: SleepTimerController,
    skipBackSeconds: Int,
    skipForwardSeconds: Int,
    /** Null where there is no other device. */
    onOpenRooms: (() -> Unit)? = null,
) {
    val link = controls.link
    val actions = controls.actions
    val format = controls.format
    val visible = controls.visible
    val live = controls.station.mode == "live"
    val library = picture.library
    val shelfRows by rows.state.collectAsState()
    val marks by store.favoriteMarks.collectAsState()
    val shelfState = remember { TvShelfState() }
    val timelineFocus = remember { FocusRequester() }
    val buttonFocus = remember { TvTransportFocus() }
    var timelineHasFocus by remember { mutableStateOf(false) }
    var focusedButton by remember { mutableStateOf<TvTransportTarget?>(null) }
    var lastButton by remember { mutableStateOf<TvTransportTarget>(TvTransportTarget.PlayPause) }
    var lastPlace by remember { mutableStateOf<Place>(Place.Button(TvTransportTarget.PlayPause)) }
    // Focus wanders as the list opens, so its place is noted before.
    var returnPlace by remember { mutableStateOf(lastPlace) }
    var landing by remember { mutableStateOf<Landing?>(null) }
    // The landing that is over. Presses before that count from where it ends.
    var landed by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf<TvPlayerMenu?>(null) }
    val menuState = remember { TvChannelMenuState() }
    val menuStarts = remember { mutableMapOf<TvPlayerMenu, Int>() }
    var panel by remember { mutableStateOf<TvChannelPanelTarget?>(null) }
    // The press that opened the panel has ended.
    var panelReady by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var picked by remember { mutableDoubleStateOf(0.0) }
    val noThumbnail = remember { MutableStateFlow<ImageBitmap?>(null) }
    val thumbnail by (library?.trickplayThumbnail ?: noThumbnail).collectAsState()
    var moves by remember { mutableIntStateOf(0) }

    var note by remember { mutableStateOf<LiveSkipLimit?>(null) }
    var notes by remember { mutableIntStateOf(0) }
    fun tell(limit: LiveSkipLimit?) {
        note = limit
        notes++
    }
    LaunchedEffect(notes) {
        if (note == null) return@LaunchedEffect
        delay(NOTE_MS)
        note = null
    }

    val scope = rememberCoroutineScope()
    val latestSpan by rememberUpdatedState(actions.span)
    val run = remember(controls.station.id) { TvChannelRun(scope, { latestSpan() }) }
    val hidden = !visible && !controls.listOpen && controls.status.hasPicture
    LaunchedEffect(run, hidden) { if (!hidden) run.stop() }
    DisposableEffect(run) { onDispose(run::stop) }

    // After a skip over the picture, or a run, the timeline shows by itself.
    var peek by remember(controls.station.id) { mutableStateOf(false) }
    var runs by remember(controls.station.id) { mutableIntStateOf(0) }
    LaunchedEffect(controls.skips) { if (controls.skips != 0) tell(controls.limit) }
    LaunchedEffect(controls.skips, runs) {
        if (visible || controls.skips + runs == 0) return@LaunchedEffect
        peek = true
        delay(NOTE_MS)
        peek = false
    }
    LaunchedEffect(visible) { if (visible) peek = false }
    // A scheduled channel's run has a card of its own, as over a film.
    val peeks = (peek || run.isRunning && live) && !visible && !controls.listOpen && !controls.status.tuning

    // Followed only while something shows it.
    val follows = visible || peeks || run.isRunning
    // Only the timeline and the badge read it: it ticks, and the rest stays as it is.
    val clock = produceState(
        remember { actions.span() to controls.serverNow() },
        follows, controls.station.id, controls.status, controls.skips, moves, runs,
    ) {
        while (follows) {
            value = actions.span() to controls.serverNow()
            // At live nothing on a bar this long moves in a second. Behind it, the seconds are counted.
            delay(if (value.first?.isBehind == true || controls.status.paused) 1_000 else 5_000)
        }
    }
    val canSeek by remember { derivedStateOf { clock.value.first != null } }
    val isBehind by remember { derivedStateOf { clock.value.first?.isBehind == true } }

    // The opening that a second quick press went on from, before it had put focus anywhere.
    var passedEntry by remember { mutableIntStateOf(-1) }
    fun land(place: Place) {
        landing = Landing(place, (landing?.nonce ?: 0) + 1)
        passedEntry = link.entryNonce
    }
    var enteredEntry by remember { mutableIntStateOf(-1) }

    /** Where the controls open, if on one of the first two buttons. */
    fun openingButton(): Place.Button? = when (link.entry) {
        LiveControlsEntry.Pause -> Place.Button(TvTransportTarget.PlayPause)
        LiveControlsEntry.Channels -> Place.Button(TvTransportTarget.Channels)
        else -> null
    }

    /** Where focus is on its way to, and null once it is there. Quick presses go on from it. */
    fun awaited(): Place? = when {
        !visible -> null
        link.entryNonce != enteredEntry && link.entryNonce != passedEntry && openingButton() != null -> openingButton()
        landing != null && landing?.nonce != landed -> landing?.place
        else -> null
    }

    val neighbours = shelfRows.neighbours
    val shown = remember(shelfRows) {
        buildList {
            if (shelfRows.recent.isNotEmpty()) add(TvShelfRow.RecentChannels)
            if (shelfRows.neighbours != null) add(TvShelfRow.Neighbours)
            add(TvShelfRow.Info)
        }
    }
    val cards = remember(shelfRows) {
        shown.associateWith { row ->
            when (row) {
                TvShelfRow.RecentChannels -> shelfRows.recent.map { it.channel.id }
                TvShelfRow.Neighbours -> neighbours?.items.orEmpty().map { it.channel.id }
                    .let { ids -> (if (neighbours?.hasEarlier == true) listOf(ALL_EARLIER) else emptyList()) + ids + ALL_LATER }
                else -> listOf(row.name)
            }
        }
    }
    fun entryOf(row: TvShelfRow): Int = if (row != TvShelfRow.Neighbours || neighbours == null) 0 else {
        neighbours.items.indexOfFirst { it.channel.id == controls.station.id }.coerceAtLeast(0) +
            if (neighbours.hasEarlier) 1 else 0
    }

    val hasSubtitles = picture.subtitles.size > 1
    // One service has nothing to choose, so its button turns it on and off.
    val togglesSubtitles = picture.subtitles.size == 2 && live
    val menus = remember(hasSubtitles, picture.audio.size > 1) {
        buildList {
            if (hasSubtitles) add(TvPlayerMenu.Subtitles)
            if (picture.audio.size > 1) add(TvPlayerMenu.Audio)
            add(TvPlayerMenu.Playback)
        }
    }
    fun openMenu(which: TvPlayerMenu) {
        actions.interact()
        if (which == TvPlayerMenu.Subtitles && togglesSubtitles) {
            picture.subtitles.firstOrNull { !it.selected }?.select?.invoke()
        } else {
            menuState.reset()
            menu = which
        }
    }
    fun closeMenu() {
        val closing = menu ?: return
        menu = null
        actions.interact()
        land(
            when (closing) {
                TvPlayerMenu.Info -> Place.Row(TvShelfRow.Info, 0)
                in menus -> Place.Button(TvTransportTarget.Menu(closing))
                else -> Place.Button(TvTransportTarget.PlayPause)
            },
        )
    }
    fun closePanel() {
        val closing = panel ?: return
        panel = null
        panelReady = false
        actions.interact()
        land(if (closing.row in shown) Place.Row(closing.row, closing.index, closing.channelId) else Place.Button(lastButton))
    }
    fun cancelPick() {
        picking = false
        actions.interact()
    }

    fun enterRow(row: TvShelfRow) = shelfState.enter(row, entryOf(row))
    /** The button used last, or Pause where it has gone, such as Audio after a change of stream. */
    fun buttonLeft(): Place.Button = Place.Button(
        lastButton.takeUnless { it is TvTransportTarget.Menu && it.menu !in menus || it == TvTransportTarget.Corner && !isBehind }
            ?: TvTransportTarget.PlayPause,
    )
    fun move(up: Boolean) {
        // Also the row that focus is still on its way to, from the buttons or from another row.
        val row = if (shelfState.isEntering) shelfState.current else shelfState.focused
        val awaited = awaited()
        when {
            awaited is Place.Button -> if (!up) land(Place.Row(shown.first(), entryOf(shown.first()))) else if (canSeek) land(Place.Timeline)
            awaited is Place.Timeline -> if (!up) land(buttonLeft())
            awaited is Place.Row -> {
                val to = shown.indexOf(awaited.row) + if (up) -1 else 1
                if (to < 0) land(buttonLeft()) else shown.getOrNull(to)?.let { land(Place.Row(it, entryOf(it))) }
            }
            timelineHasFocus -> if (!up) land(buttonLeft())
            row != null -> {
                val to = shown.indexOf(row) + if (up) -1 else 1
                if (to < 0) {
                    // The button may never have lost focus, and then it says nothing.
                    if (shelfState.isEntering) shelfState.onLeft()
                    land(buttonLeft())
                } else shown.getOrNull(to)?.let(::enterRow)
            }
            !up -> enterRow(shown.first())
            canSeek -> land(Place.Timeline)
            // Nothing above to go to: say why.
            else -> tell(LiveSkipLimit.Unavailable)
        }
    }
    fun back(): Boolean {
        when {
            menu != null -> if (!menuState.back()) closeMenu()
            panel != null -> closePanel()
            picking -> cancelPick()
            shelfState.focused != null -> land(if (live) buttonLeft() else Place.Button(TvTransportTarget.PlayPause))
            else -> return false
        }
        return true
    }

    val rowsOpen = shelfState.focused != null || menu == TvPlayerMenu.Info || panel != null
    val rise = animateFloatAsState(
        targetValue = if (rowsOpen) 1f else 0f,
        animationSpec = tween(TvPlayerMetrics.OPEN_MS, easing = TvPlayerMetrics.EaseOut),
        label = "channelShelfRise",
    )
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    SideEffect {
        link.onVertical = ::move
        link.onBack = ::back
        link.hasFocus = { awaited() == null }
        link.onEarlySideways = { right ->
            val buttons = listOf(TvTransportTarget.PlayPause, TvTransportTarget.Channels) + menus.map { TvTransportTarget.Menu(it) }
            val place = awaited()
            if (place is Place.Row) {
                val by = if (right != rtl) 1 else -1
                val last = (shelfState.counts[place.row] ?: Int.MAX_VALUE) - 1
                land(Place.Row(place.row, (place.index + by).coerceIn(0, last.coerceAtLeast(0))))
            } else if (place is Place.Timeline) {
                // What it does once the timeline has focus.
                actions.skip(if (right) skipForwardSeconds.toDouble() else -skipBackSeconds.toDouble())
            } else {
                val at = buttons.indexOf((place as? Place.Button)?.target).coerceAtLeast(0)
                // The buttons run left to right in every language.
                land(Place.Button(buttons[(at + if (right) 1 else -1).coerceIn(buttons.indices)]))
            }
        }
        link.onEarlySelect = {
            val place = awaited()
            when (val target = (place as? Place.Button)?.target) {
                TvTransportTarget.Channels -> {
                    lastPlace = Place.Button(target)
                    actions.openList(null, null)
                    true
                }
                is TvTransportTarget.Menu -> {
                    openMenu(target.menu)
                    true
                }
                TvTransportTarget.PlayPause -> false
                // On the timeline or a card, OK counts once it has focus. It must not pause the channel instead.
                else -> place != null
            }
        }
        link.isRunning = { run.isRunning }
        link.onRun = { forward, held ->
            if (!held) run.changeSpeed(forward) else if (live || !run.isRunning) run.start(forward, speedsUp = !live)
        }
        link.onRunEnds = { goThere ->
            if (run.isRunning) {
                if (goThere) actions.seekTo(run.at)
                run.stop()
                if (live) runs++
            }
        }
        link.onListOpens = { returnPlace = lastPlace }
        link.modal = visible && (menu != null || panel != null)
        link.picking = visible && picking
        link.rowsOpen = visible && rowsOpen
        link.covered = visible && menu == TvPlayerMenu.Info
        val reach = when {
            // Info stands alone, with nothing under it.
            menu == TvPlayerMenu.Info -> 0.dp
            visible && menu != null && menuState.showsChapters -> TvPlayerMetrics.MenuBottom + ChapterStripHeight
            visible && picking && thumbnail != null -> TvPlayerMetrics.DockHeight + PreviewReach
            visible && rowsOpen -> TvPlayerMetrics.DockHeight + TvPlayerMetrics.ShelfRise
            visible -> TvPlayerMetrics.DockHeight
            peeks -> TvPlayerMetrics.PeekHeight
            else -> 0.dp
        }
        link.reachPx = with(density) { reach.roundToPx() }
    }
    DisposableEffect(link) {
        onDispose {
            link.onVertical = null
            link.onBack = null
            link.hasFocus = null
            link.onEarlySideways = null
            link.onEarlySelect = null
            link.isRunning = null
            link.onRun = null
            link.onRunEnds = null
            link.onListOpens = null
            link.modal = false
            link.picking = false
            link.rowsOpen = false
            link.covered = false
            link.reachPx = 0
        }
    }

    LaunchedEffect(visible, controls.listOpen) {
        if (visible) return@LaunchedEffect
        menu = null
        panel = null
        panelReady = false
        picking = false
        note = null
        passedEntry = -1
        enteredEntry = -1
        // The list leads back to where it was opened from.
        if (!controls.listOpen) {
            lastButton = TvTransportTarget.PlayPause
            lastPlace = Place.Button(TvTransportTarget.PlayPause)
        }
        // The rows stay where they are while the controls fade.
        delay(TvPlayerMetrics.HIDE_MS.toLong())
        shelfState.reset()
    }
    LaunchedEffect(visible, controls.station.id) { if (visible) rows.refresh(controls.station) }
    // A program that ends makes way for the next one, also while the rows stay open.
    LaunchedEffect(visible, controls.station.id, shelfRows) {
        while (visible) {
            val change = (shelfRows.recent + shelfRows.neighbours?.items.orEmpty()).earliestChangeMs() ?: break
            // One that has passed already is asked for again in a while.
            delay((change + 1_000 - controls.serverNow()).coerceAtLeast(15_000))
            rows.refresh(controls.station)
        }
    }
    LaunchedEffect(visible, link.entryNonce) {
        if (!visible) return@LaunchedEffect
        enteredEntry = link.entryNonce
        // A second press went on already.
        if (passedEntry == link.entryNonce) return@LaunchedEffect
        when (link.entry) {
            LiveControlsEntry.Pause, LiveControlsEntry.Channels -> openingButton()?.let(::land)
            LiveControlsEntry.Info -> land(Place.Row(TvShelfRow.Info, 0))
            LiveControlsEntry.WhereLeft -> land(returnPlace)
            LiveControlsEntry.Subtitles -> {
                land(Place.Button(if (hasSubtitles) TvTransportTarget.Menu(TvPlayerMenu.Subtitles) else TvTransportTarget.PlayPause))
                if (hasSubtitles) openMenu(TvPlayerMenu.Subtitles)
            }
            LiveControlsEntry.Audio -> {
                val offered = TvPlayerMenu.Audio in menus
                land(Place.Button(if (offered) TvTransportTarget.Menu(TvPlayerMenu.Audio) else TvTransportTarget.PlayPause))
                if (offered) openMenu(TvPlayerMenu.Audio)
            }
        }
    }
    LaunchedEffect(landing) {
        val (place, nonce) = landing ?: return@LaunchedEffect
        // A menu takes focus itself.
        if (menu != null) {
            landed = nonce
            return@LaunchedEffect
        }
        if (place is Place.Row) {
            // Focus can be nowhere yet, as after a panel.
            withFrameNanos { }
            if (place.row in shown) shelfState.returnTo(place.row, place.index, place.key) else enterRow(TvShelfRow.Info)
            // Until a card has focus a press would go to whatever Compose finds first.
            withTimeoutOrNull(ROW_FOCUS_MS) { snapshotFlow { shelfState.focused }.first { it != null } }
            landed = nonce
            return@LaunchedEffect
        }
        val button = (place as? Place.Button)?.target
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = (if (button != null) buttonFocus.requester(button) else timelineFocus)::requestFocus,
            isFocused = { if (button != null) focusedButton == button else timelineHasFocus },
        )
        landed = nonce
    }
    // Focus must not leave with what it stands on.
    LaunchedEffect(canSeek) {
        if (!canSeek) {
            picking = false
            if (visible && timelineHasFocus) land(Place.Button(TvTransportTarget.PlayPause))
        }
    }
    // The channel went on to a program or a stream without the choice.
    LaunchedEffect(menu, menus) {
        if (menu != null && menu != TvPlayerMenu.Info && menu !in menus) closeMenu()
    }
    // A scheduled channel's picture stands still while a place is picked. Play from elsewhere drops the place.
    LaunchedEffect(controls.status.paused) {
        if (!controls.status.paused && picking && !live) cancelPick()
    }
    LaunchedEffect(library, run) {
        if (library == null) return@LaunchedEffect
        snapshotFlow { if (picking) picked else run.at.takeIf { run.isRunning } }.distinctUntilChanged().drop(1).collect(library::showTrickplay)
    }
    val behind = visible && isBehind
    LaunchedEffect(behind) {
        if (!behind && focusedButton == TvTransportTarget.Corner) land(Place.Button(TvTransportTarget.PlayPause))
    }

    val program = controls.program
    // As last read: while the controls are hidden, nothing asks the player.
    val lastFacts = remember { arrayOf(emptyList<Pair<String, String>>()) }
    val description by produceState(
        program?.summary?.overview ?: program?.program?.description, visible, program?.program?.id,
    ) {
        val known = program?.summary?.overview?.takeIf(String::isNotBlank)
        value = known ?: program?.program?.description
        // Lists leave the description out.
        if (visible && known == null && program != null) {
            (store.program(program.program.id) as? ApiResult.Success)?.data?.description?.takeIf(String::isNotBlank)?.let { value = it }
        }
    }

    val timeline: @Composable (Boolean) -> Unit = { interactive ->
        TvChannelTimeline(
            controls = controls,
            chapters = picture.chapters,
            clock = clock,
            note = note,
            picking = if (interactive) picking else run.isRunning,
            picked = if (interactive) picked else run.at,
            runRate = if (interactive) 0 else run.rate,
            preview = thumbnail.takeIf { interactive },
            overPicture = !interactive,
            focus = timelineFocus,
            focusEnabled = interactive && visible && menu == null && panel == null,
            skipBackSeconds = skipBackSeconds,
            skipForwardSeconds = skipForwardSeconds,
            onSkip = actions.skip,
            onPlayPause = actions.playPause,
            pausedWith = { library?.pausedWith },
            onPick = { picking = true },
            onPicked = { picked = it; actions.interact() },
            onCommit = {
                picking = false
                actions.seekTo(picked)
                moves++
            },
            onCancel = { cancelPick() },
            onLeave = { land(buttonLeft()) },
            onHide = actions.hide,
            onFocused = { has ->
                timelineHasFocus = has
                if (has) {
                    shelfState.onLeft()
                    lastPlace = Place.Timeline
                }
            },
        )
    }

    // Built with the first opening and kept, asleep, for the next.
    var built by remember { mutableStateOf(false) }
    SideEffect { if (visible) built = true }
    if (visible || built) TvPlayerControlsFrame(
        visible = visible,
        shelfOpen = rowsOpen,
        menuOpen = menu != null || panel != null,
        replaced = menu == TvPlayerMenu.Info,
        modifier = Modifier.shelfEntryKeys(
            shelfState, enabled = visible && menu == null && panel == null && !picking,
        ) { _, down, _ -> move(up = !down) },
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = TvPlayerChrome.SideInset).padding(top = TvPlayerMetrics.Top)) {
            TvChannelHeader(
                controls, behind = { clock.value.first?.takeIf { it.isBehind }?.behind },
                modifier = Modifier.weight(1f).graphicsLayer { alpha = if (menu != null) 0f else 1f },
            )
            TvClockTexts(time = format.time(controls.now), ends = program?.takeIf { it.endMs > controls.now }?.let { format.time(it.endMs) })
        }
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .graphicsLayer { translationY = (1f - rise.value) * TvPlayerMetrics.ShelfRise.toPx() },
        ) {
            Column(Modifier.fillMaxWidth()) {
                LeftToRight { timeline(true) }
                Spacer(Modifier.height(TvPlayerMetrics.ButtonSpacing))
                Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.padding(horizontal = TvPlayerChrome.SideInset)) {
                    LeftToRight {
                        TvPlayerTransportCluster(
                            isPlaying = !controls.status.paused,
                            onPlayPause = actions.playPause,
                            dimsPlayPause = live && !controls.status.hasPicture,
                            menus = menus,
                            openMenu = menu,
                            onOpenMenu = { openMenu(it) },
                            onNextEpisode = null,
                            enabled = visible && menu == null && !panelReady && !picking,
                            focus = buttonFocus,
                            onMoveUp = { move(up = true) },
                            onMoveDown = { move(up = false) },
                            onFocusedTarget = {
                                focusedButton = it
                                lastButton = it
                                lastPlace = Place.Button(it)
                            },
                            onMenuPlaced = { which, x -> menuStarts[which] = x },
                            onChannels = { actions.openList(null, null) },
                            subtitlesLabel = if (!togglesSubtitles) null else stringResource(
                                if (picture.subtitles.first().selected) R.string.tv_player_subtitlesOff else R.string.tv_player_subtitlesOn,
                            ),
                            modifier = Modifier
                                .onFocusChanged { if (it.hasFocus) shelfState.onLeft() else focusedButton = null }
                                .graphicsLayer { alpha = if (picking) 0f else 1f },
                        )
                    }
                    if (picking) Text(stringResource(R.string.player_scrubber_hint), style = TvPlayerType.ControlLabel, maxLines = 1)
                }
                Spacer(Modifier.height(TvPlayerMetrics.ShelfSpacing))
                TvPlayerShelf(
                    cards = cards,
                    state = shelfState,
                    enabled = visible && menu == null && !panelReady && !picking,
                    title = { row ->
                        when (row) {
                            TvShelfRow.RecentChannels -> stringResource(R.string.tv_player_recentChannels)
                            TvShelfRow.Neighbours -> stringResourceWithNames(R.string.tv_player_moreIn, neighbours?.scope?.name.orEmpty())
                            else -> stringResource(R.string.options_tabInfo)
                        }
                    },
                    cardWidth = { ChannelCardSize.width },
                    entry = { entryOf(it) },
                    onLeave = { land(buttonLeft()) },
                    modifier = Modifier
                        .graphicsLayer { alpha = if (menu != null || picking) 0f else 1f },
                ) { row, index, focus ->
                    if (row == TvShelfRow.Info) {
                        TvPlayerInfoCard(
                            overview = description,
                            facts = if (visible) channelFacts(controls, picture).also { lastFacts[0] = it } else lastFacts[0],
                            onClick = { openMenu(TvPlayerMenu.Info) },
                            focus = focus.onFocusChanged { if (it.hasFocus) lastPlace = Place.Row(row, index) },
                            modifier = Modifier.fillParentCardWidth(),
                            time = program?.let { format.zonedTimeRange(it.startMs, it.endMs) },
                        )
                        return@TvPlayerShelf
                    }
                    val first = if (row == TvShelfRow.Neighbours && neighbours?.hasEarlier == true) 1 else 0
                    val entries = if (row == TvShelfRow.RecentChannels) shelfRows.recent else neighbours?.items.orEmpty()
                    val entry = entries.getOrNull(index - first)
                    val noted = focus.onFocusChanged { if (it.hasFocus) lastPlace = Place.Row(row, index, cards[row]?.getOrNull(index)) }
                    if (entry == null) {
                        neighbours?.scope?.let { scope ->
                            TvAllChannelsCard(scope.name, noted) {
                                actions.openList(
                                    LiveListChoice(
                                        when (scope) {
                                            is PlayerRows.Scope.Group -> GuideFilter.Group(scope.name)
                                            is PlayerRows.Scope.Collection -> GuideFilter.Collection(scope.id)
                                        },
                                    ),
                                    // Where the row stopped.
                                    (if (index == 0 && neighbours.hasEarlier) neighbours.items.first() else neighbours.items.last()).channel.id,
                                )
                            }
                        }
                    } else {
                        val watching = entry.channel.id == controls.station.id
                        TvChannelCard(
                            entry = entry, favorite = store.isFavorite(entry, marks), watching = watching, nowMs = controls.now, format = format, focus = noted,
                            lit = panel?.let { it.row == row && it.channelId == entry.channel.id } == true,
                            onSelect = { if (watching) actions.hide() else actions.watch(entry.channel) },
                            onHold = {
                                actions.interact()
                                panel = TvChannelPanelTarget(row, index, entry.channel.id)
                            },
                            onHeldReleased = { panelReady = panel != null },
                        )
                    }
                }
            }
            // A menu reaches over the end of the button row. On a live channel the button stays under it.
            if (behind && !picking && (menu == null || live)) {
                TvReturnButton(
                    label = stringResource(R.string.tv_player_goLive),
                    icon = Icons.Rounded.Sensors,
                    focus = buttonFocus,
                    enabled = menu == null && !panelReady,
                    onClick = {
                        // This button leaves with the delay.
                        land(Place.Button(TvTransportTarget.PlayPause))
                        actions.goLive()
                        moves++
                    },
                    onMoveUp = { move(up = true) },
                    onMoveDown = { move(up = false) },
                    onFocusedTarget = { focusedButton = it },
                    modifier = Modifier.align(Alignment.BottomEnd)
                        .onFocusChanged {
                            if (it.hasFocus) shelfState.onLeft()
                            else if (focusedButton == TvTransportTarget.Corner) focusedButton = null
                        }
                        .padding(end = TvPlayerChrome.SideInset, bottom = TvPlayerMetrics.ShelfOpen + TvPlayerMetrics.ShelfSpacing),
                )
            }
        }
    }

    // The timeline alone says where the viewer is, and what plays is no news then.
    if (controls.banner && !peeks) {
        Box(
            Modifier.fillMaxWidth().height(140.dp)
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.66f), Color.Transparent)))
                .padding(horizontal = TvPlayerChrome.SideInset).padding(top = TvPlayerMetrics.Top),
        ) { TvChannelHeader(controls, behind = { actions.span()?.takeIf { it.isBehind }?.behind }) }
    }
    AnimatedVisibility(
        visible = peeks,
        enter = fadeIn(tween(TvPlayerMetrics.PEEK_FADE_MS)),
        exit = fadeOut(tween(TvPlayerMetrics.PEEK_FADE_MS)),
        modifier = Modifier.align(Alignment.BottomCenter),
    ) {
        Box(
            Modifier.fillMaxWidth()
                .tvPeekShade()
                // Only a limit is worth saying: TalkBack reads it, not the bar.
                .semantics { liveRegion = LiveRegionMode.Polite },
        ) { LeftToRight { timeline(false) } }
    }
    if (run.isRunning && !live) {
        Box(Modifier.align(Alignment.TopCenter).padding(top = 80.dp)) {
            LeftToRight {
                val (span, nowMs) = clock.value
                TvHoldSeekIndicator(
                    isVisible = true,
                    rate = run.rate,
                    previewTimeSec = run.at,
                    durationSec = span?.let { tvChannelStretch(it, controls.program, nowMs).end } ?: 0.0,
                    thumbnail = thumbnail,
                )
            }
        }
    }
    // A run says itself where it is, and a live channel's timeline stands in for the word.
    if (hidden && controls.status.paused && !run.isRunning && !(if (live) peeks else controls.status.loading)) TvPausedLabel()
    if (visible && menu != TvPlayerMenu.Info) TvChannelSleepChip(sleepTimer)

    menu?.takeIf { visible }?.let { open ->
        TvChannelMenu(
            menu = open,
            state = menuState,
            anchorPx = menuStarts[open] ?: 0,
            controls = controls,
            picture = picture,
            description = description,
            sleepTimer = sleepTimer,
            onOpenRooms = onOpenRooms,
            onSeek = {
                actions.seekTo(it)
                moves++
            },
            onClose = { closeMenu() },
        )
    }
    panel?.takeIf { visible }?.let { target ->
        val entries = if (target.row == TvShelfRow.RecentChannels) shelfRows.recent else neighbours?.items.orEmpty()
        val held = remember(target) { entries.firstOrNull { it.channel.id == target.channelId } } ?: return@let
        TvChannelPanel(
            entry = held,
            watching = held.channel.id == controls.station.id,
            ready = panelReady,
            store = store,
            format = format,
            onWatch = { actions.watch(held.channel) },
            onRemoveRecent = if (target.row != TvShelfRow.RecentChannels) null else {
                {
                    // The next one takes its place, and its focus.
                    val isLast = shelfRows.recent.size <= 1
                    rows.removeRecent(held.channel.id, controls.station)
                    if (isLast) shelfState.onLeft()
                    panel = null
                    panelReady = false
                    land(if (isLast) buttonLeft() else Place.Row(TvShelfRow.RecentChannels, target.index))
                }
            },
        )
    }
}

/** As the viewer left it: [marks] know of a change that the entry's answer can't. */
internal fun LiveTvStore.isFavorite(entry: OnNowEntry, marks: Map<String, FavoriteMark>): Boolean =
    if (entry.channel.id in marks) withFavorites(entry.channel, entry.readStamp).favorite else entry.channel.favorite

/** How far the preview of a picked place reaches above the timeline. */
private val PreviewReach = 130.dp

private const val NOTE_MS = 3_000L
private const val ROW_FOCUS_MS = 1_000L

/** The cards that open the list, before the first channel and after the last. */
private const val ALL_EARLIER = "all.earlier"
private const val ALL_LATER = "all.later"

/** What reaches the screen, and what comes next. */
@Composable
private fun channelFacts(controls: LiveTvControls, picture: TvChannelPicture): List<Pair<String, String>> {
    val next = controls.next ?: return picture.facts()
    return picture.facts() +
        (stringResource(R.string.tv_player_nextLabel) to next.heading + ", " + controls.format.time(next.startMs))
}

@Composable
private fun BoxScope.TvChannelSleepChip(sleepTimer: SleepTimerController) {
    val state by sleepTimer.state.collectAsState()
    val remaining = (state as? SleepTimerState.Active)?.remainingSeconds ?: return
    TvSleepChip(
        remaining,
        Modifier.align(Alignment.TopEnd).padding(top = TvSleepChipTop, end = TvPlayerChrome.SideInset),
    )
}

/** The channel over its program, at the top of the picture. */
@Composable
private fun TvChannelHeader(controls: LiveTvControls, behind: () -> Double?, modifier: Modifier = Modifier) {
    val station = controls.station
    val program = controls.program
    val latestBehind by rememberUpdatedState(behind)
    val atLive by remember { derivedStateOf { latestBehind() == null } }
    Column(
        modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.widthIn(max = TvPlayerHeaderWidth).padding(bottom = 3.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            LiveTvChannelTile(station, 26.dp)
            station.number?.takeIf(String::isNotBlank)?.let {
                Text(it, style = TvPlayerType.HeaderLine.copy(fontWeight = FontWeight.Bold), maxLines = 1)
            }
            Text(
                station.name, style = TvPlayerType.HeaderLine, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (controls.status.hasPicture) TvLiveBadge(behind)
        }
        // "Live" beside the channel says where the viewer is, and there is only one of them.
        val mark = program?.mark(controls.now)?.takeUnless { it == ProgramMark.Live && atLive && controls.status.hasPicture }
        MarkedTitle(mark, Modifier.widthIn(max = TvPlayerHeaderWidth), size = 13) {
            Text(
                controls.title, it, style = TvPlayerType.HeaderTitle,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        val line = program?.let { listOfNotNull(controls.format.episodeLine(it.program), it.rating).joinToString(" · ") }
        val kind = program?.program?.programKind
        if (!line.isNullOrBlank() || kind != null) {
            val style = TvPlayerType.HeaderLine.copy(color = Color.White.copy(alpha = 0.82f))
            Row(
                Modifier.widthIn(max = TvPlayerHeaderWidth),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                // A long one gives way to the type.
                if (!line.isNullOrBlank()) Text(
                    line, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                if (kind != null) TvKindLabel(kind, style)
            }
        }
    }
}

/** Live in red, or how far the viewer is behind it. */
@Composable
private fun TvLiveBadge(behindNow: () -> Double?) {
    val behind = behindNow()
    Row(
        Modifier
            .background(if (behind == null) Color(0xFFC4171C) else Color(0xEB4A4A4A), CircleShape)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (behind == null) Box(Modifier.size(5.dp).background(Color.White, CircleShape))
        Text(
            if (behind == null) stringResource(R.string.tv_player_live)
            else stringResource(R.string.tv_live_atPosition, formatScrubberTime(behind)),
            style = TvPlayerType.TimeRow.copy(fontSize = 12.8.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold), maxLines = 1,
        )
    }
}

/** The program that is on, how much of it can be reached, and where the viewer is in it. */
@Composable
private fun TvChannelTimeline(
    controls: LiveTvControls,
    chapters: List<VersionChapter>,
    clock: State<Pair<LiveSpan?, Long>>,
    note: LiveSkipLimit?,
    picking: Boolean,
    picked: Double,
    runRate: Int,
    /** What the program shows at [picked]. */
    preview: ImageBitmap?,
    overPicture: Boolean,
    focus: FocusRequester,
    focusEnabled: Boolean,
    skipBackSeconds: Int,
    skipForwardSeconds: Int,
    onSkip: (Double) -> Unit,
    onPlayPause: () -> Unit,
    pausedWith: () -> Long?,
    onPick: () -> Unit,
    onPicked: (Double) -> Unit,
    onCommit: () -> Unit,
    onCancel: () -> Unit,
    onLeave: () -> Unit,
    onHide: () -> Unit,
    onFocused: (Boolean) -> Unit,
) {
    val (span, nowMs) = clock.value
    val format = controls.format
    val program = controls.program
    val live = controls.station.mode == "live"
    // Without rewind the bar only shows how far the program is.
    val shownSpan = span ?: LiveSpan(0.0, 0.0, 0.0)
    val stretch = if (span == null && program == null) TvChannelStretch(-1.0, 0.0) else {
        tvChannelStretch(shownSpan, program, nowMs, picked.takeIf { picking })
    }
    val position = if (picking) picked else shownSpan.position
    fun moment(at: Double): String = format.time(nowMs + ((at - shownSpan.live) * 1_000).toLong())
    val limit = when (note) {
        LiveSkipLimit.Live -> stringResource(R.string.tv_player_live)
        LiveSkipLimit.Unavailable -> stringResource(R.string.tv_player_rewindUnavailable)
        null -> null
    }
    val lag = if (picking && live) stringResource(R.string.tv_live_atPosition, formatScrubberTime(shownSpan.live - picked)) else null
    val middle = when {
        lag != null || limit != null -> lag ?: limit
        chapters.isNotEmpty() -> tvChapterTitle(chapters[chapterIndexAt(chapters, position)])
        live && span != null && (span.earliest - stretch.start) / stretch.length > 0.015 ->
            stringResource(R.string.tv_player_rewindFrom, moment(span.earliest))
        else -> null
    }
    val ticks = remember(chapters) { chapters.map { ChapterInfo(it.startSeconds, null) } }
    TvPlayerScrubber(
        modifier = Modifier
            .padding(horizontal = TvPlayerChrome.SideInset)
            .then(if (focusEnabled) Modifier.onFocusChanged { onFocused(it.hasFocus) } else Modifier.clearAndSetSemantics { }),
        positionSec = shownSpan.position,
        durationSec = stretch.length,
        bufferedAheadSec = 0.0,
        isScrubbing = picking,
        scrubPreviewSec = picked,
        previewThumbnail = preview,
        chapters = ticks,
        cancelOnBlur = true,
        skipBackSeconds = skipBackSeconds,
        skipForwardSeconds = skipForwardSeconds,
        onSkipBack = { onSkip(-skipBackSeconds.toDouble()) },
        onSkipForward = { onSkip(skipForwardSeconds.toDouble()) },
        onBeginScrub = {
            onPicked(shownSpan.position)
            onPick()
            true
        },
        onUpdateScrub = { onPicked(shownSpan.clamped(it)) },
        onCommitScrub = onCommit,
        onCancelScrub = onCancel,
        onRequestFocus = focus,
        onPlayPause = onPlayPause,
        isPaused = controls.status.paused,
        // A live channel goes on, and a pause would put the viewer behind it.
        pausesToPick = !live,
        pausedWith = pausedWith,
        onMoveDownToTransport = { onLeave() },
        onExitWhenIdle = onHide,
        focusEnabled = focusEnabled && span != null,
        overPicture = overPicture,
        channel = TvChannelBar(
            startSec = stretch.start,
            earliestSec = shownSpan.earliest,
            liveSec = span?.live,
            isLive = live,
            // Without a program or rewind there is no time to name, and a note stands in its place.
            leading = if (span == null && program == null) middle.orEmpty() else moment(if (picking) picked else stretch.start),
            middle = middle.takeUnless { span == null && program == null },
            // The last minute counts until the next program is here.
            trailing = program?.let { format.timeLeft(maxOf(it.endMs, nowMs + 1), nowMs) },
            isMiddleNote = lag != null || limit != null,
            runRate = runRate,
        ),
    )
}
