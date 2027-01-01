package org.siloserver.silo.common.livetv

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.livetv.ChannelPhase
import org.siloserver.silo.livetv.ChannelSessionState
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.GuideRow
import org.siloserver.silo.livetv.GUIDE_STEP_MS
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.livetv.LAST_CHANNEL_DWELL_MS
import org.siloserver.silo.livetv.ListFilter
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.OnNowList
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.livetv.find
import org.siloserver.silo.livetv.nowAndNext
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvProgramKind
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.LiveTvV2Api
import org.siloserver.silo.network.apiv2.isTvNotFound
import org.siloserver.silo.util.parseRfc3339ToEpochMillis
import org.siloserver.silo.util.wallClockMillis
import org.siloserver.silo.viewmodel.GuideFilter
import org.siloserver.silo.viewmodel.GuideUiState
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

internal sealed interface ChannelLinkState {
    data object Loading : ChannelLinkState
    data object Missing : ChannelLinkState
    data class Failed(val channelId: String?) : ChannelLinkState
}

/** A change that was refused while another channel played. That one is back, under a notice about [channel]. */
data class RefusedSwitch(val channel: TvChannel, val why: LiveStop)

/**
 * One channel on this screen, from the change to it until the next one. Remotes name it, so a command that was
 * meant for the channel before is refused. Going back to a channel goes back to its viewing.
 */
data class ChannelViewing(
    val id: String = UUID.randomUUID().toString(),
    /** What a remote calls its request for this channel; null when it was picked on this device. */
    val requestId: String? = null,
)

/** [station] with a picture on this screen. */
internal data class OnAir(val station: TvChannel, val viewing: ChannelViewing)

/** A remote's request to open [station] here. Exactly one of its answers comes. */
class ChannelLaunch(
    /** What admitted it, if a phone nearby asked. Kept with the channel until its picture shows, also when its screen is made anew. */
    val id: String?,
    val station: TvChannel,
    val requestId: String?,
    /** The channel takes the screen now. False when the request has lapsed. */
    val onOpening: () -> Boolean,
    /** Nothing came of it. A channel that played before is back; one without is for the listener to close. */
    val onRefused: (LiveStop) -> Unit,
    /** The viewer left it, or went elsewhere, before its picture. */
    val onCancelled: () -> Unit,
    /** Its picture is there. */
    val onShown: () -> Unit = {},
    /** The ID the remote gave the viewing, if it did. */
    val viewingId: String? = null,
)

/** The guide and the player share a destination. Only a channel change replaces playback. */
class LiveViewer(private val saved: SavedStateHandle = SavedStateHandle()) : ViewModel() {
    var channel by mutableStateOf<TvChannel?>(null)
        private set

    /** Null without a channel. */
    var viewing by mutableStateOf<ChannelViewing?>(null)
        private set
    var docked by mutableStateOf(false)
        private set

    /** The full player is up, or a channel is about to open in it. The small player and the guide leave room for the app's own bars. */
    val fillsScreen: Boolean get() = (channel != null && !docked) || linkState == ChannelLinkState.Loading
    var expanded by mutableStateOf(false)
    var drawer by mutableStateOf(false)
    /** What the TV's list was narrowed to. It stays so until the viewer leaves the player. */
    var listChoice: LiveListChoice? = null

    /** The channel the TV's list opens at, when that is not the one playing. */
    var listStart: String? = null
    var listOpener = LiveListOpener.Button
    var returnToPlayer by mutableStateOf(false)
        private set
    var refreshRequest by mutableIntStateOf(0)
        private set
    var scheduledStatus by mutableStateOf(StreamStatus())
    var audio by mutableStateOf<List<LiveTrack>>(emptyList())
    var subtitles by mutableStateOf<List<LiveTrack>>(emptyList())
    var seek: ((Double) -> Unit)? = null

    /** Where the viewer is in a scheduled channel's program and how far they can go; null without a picture. */
    var scheduledSpan: (() -> LiveSpan?)? = null
    var scheduledSeek: ((Double) -> Unit)? = null

    /** Told of each channel that shows a picture. */
    var onPictureShown: ((TvChannel) -> Unit)? = null

    /** The channel to go back to that was watched before this player opened. */
    var earlierChannel by mutableStateOf<TvChannel?>(null)
    var scheduledToggle: (() -> Unit)? = null

    /** The viewer's other devices, for a press that doesn't come from the controls here. */
    var rooms: LiveRooms? = null
        internal set
    var scheduledLive: (() -> Unit)? = null

    /** Ends a scheduled channel's player at once. Composition, which removes it otherwise, rests while the app is away. */
    var releaseScheduled: (() -> Unit)? = null
    var refusedSwitch by mutableStateOf<RefusedSwitch?>(null)
        private set

    /** A link to a channel that arrived while another played. The screen follows it, because only the screen can ask to leave a Watch Party. */
    var link by mutableStateOf<String?>(null)

    /** Why the last link led nowhere, over the channel that goes on playing. */
    internal var lostLink by mutableStateOf<ChannelLinkState?>(null)
        private set

    /** The app left and stopped the picture. It comes back on this channel. */
    internal var away by mutableStateOf(false)
        private set

    /** The viewer had the channel paused when the app went away. It comes back paused. */
    internal var pausedWhenLeft = false
        private set

    /** Another device took the channel over, or is about to. */
    var gaveWay by mutableStateOf(false)
        private set

    /** The app went away while the channel was in its small window. */
    internal var leftFromWindow = false
        private set

    /** A scheduled channel nobody could reach for ten minutes. */
    var scheduledStop by mutableStateOf<LiveStop?>(null)
        internal set

    /** The live channel stopped and says why. It stays so until the viewer picks a channel or tries again. */
    internal var liveStopped by mutableStateOf(false)

    /**
     * Where a second quick press of Play/Pause goes: the channel watched before this one. While a channel
     * tunes, that is the one that showed a picture last.
     */
    internal var previousChannel: TvChannel? = null
        get() = listOf(shown, field, earlierChannel).firstOrNull { it != null && it.id != channel?.id }
        private set

    /** The channel list was opened over the bare picture, where closing it returns. */
    internal var drawerOverPicture = false

    /** The last channel that showed a picture, to go back to when a change is refused. */
    private var shown: TvChannel? = null
    private var shownViewing: ChannelViewing? = null

    /**
     * What the screen shows, for the other devices. The channel before stays so while the next one opens, and is
     * it again when that was refused. Nothing is once the picture stopped for good or the app is away.
     */
    internal var onAir by mutableStateOf<OnAir?>(null)
        private set

    /** The viewing that let go of its stream for the next channel. It counts again with its next picture. */
    internal var letGo by mutableStateOf<String?>(null)

    /** Told when the channel that plays goes on under another viewing. */
    internal var onRenamed: ((from: String, to: String) -> Unit)? = null

    /** The channel before a refused one is on its way back. */
    internal var comesBack by mutableStateOf(false)
        private set

    /** The channel has not shown a picture yet. */
    val isOpening: Boolean get() = channel.let { it != null && it.id != shown?.id }

    /** A remote's launch until its channel shows a picture or is refused. */
    @Volatile
    private var launching: ChannelLaunch? = null
    val isLaunching: Boolean get() = launching != null

    /** [ChannelLaunch.id] of the launch whose channel is still opening. */
    val launchId: String? get() = launching?.id

    /** A newer launch is being looked up. What was opening for the one before it has stopped, and shows nothing. */
    internal var launchHeld by mutableStateOf(false)
        private set

    /** Goes up with a launch of the channel that is on already, which waits for a picture of its own. */
    internal var relaunches by mutableIntStateOf(0)
        private set
    private var launchLimit: Job? = null

    /** Told when the viewer picks a channel on this device, before it is looked up. */
    var onPicked: (() -> Unit)? = null

    /** Whether the server may still have to answer the stop of a live channel, or of a scheduled one, whatever was picked since. */
    private var liveStops = false
    private var scheduledStops = false
    private var stepping: Job? = null

    /** Counts what the viewer does other than stepping. A press from before it has nothing left to do. */
    private var picks = 0

    /** The channel that was refused last. The next step counts from it, or the same direction would ask for it again. */
    private var stepFrom: TvChannel? = null
    private var stepFromExpiry: Job? = null

    /** Channel keys pass over channels. Only the one they rest on is tuned. */
    internal var settling = false
        private set
    private var directory: OnNowList? = null

    /** The list of channels under or beside the player. It reads only while it is on screen. */
    fun directory(store: LiveTvStore): OnNowList = directory
        ?: OnNowList(store, viewModelScope, ::wallClockMillis) { filter, ask -> store.onNow(filter, ask, null) }.also {
            directory = it
            // Its rows are one profile's.
            viewModelScope.launch { store.profileChanges.collect { _ -> it.open(ListFilter()) } }
        }

    private var launchView: GuideView? = null
    private var opened = false

    /** Android restores this page after killing the app. The channel it was opened with was closed or left by then. */
    private var initialChannelConsumed: Boolean
        get() = saved[INITIAL_CHANNEL_CONSUMED] ?: false
        set(value) {
            saved[INITIAL_CHANNEL_CONSUMED] = value
        }
    private var pending: Job? = null

    internal var linkState by mutableStateOf<ChannelLinkState?>(null)
        private set

    /**
     * Opens a channel for a remote: from the guide, or in place of the one that plays. [again] is for a channel
     * that is on already, which goes on under the new request.
     */
    fun launch(request: ChannelLaunch, guide: LiveTvGuideViewModel, requestPlay: (() -> Unit) -> Unit, again: () -> Unit) {
        picks++
        cancelLookup()
        lostLink = null
        requestPlay {
            when {
                !request.onOpening() -> Unit
                request.station.id == channel?.id -> {
                    endLaunch()?.onCancelled?.invoke()
                    val now = ChannelViewing(request.viewingId ?: viewing?.id ?: UUID.randomUUID().toString(), request.requestId)
                    rename(viewing, now)
                    viewing = now
                    if (!isOpening) {
                        shownViewing = now
                        onAir = onAir?.copy(viewing = now)
                    }
                    beginLaunch(request)
                    relaunches++
                    restore()
                    again()
                }
                else -> {
                    opened = true
                    select(request.station, guide.state.value, request = request)
                }
            }
        }
    }

    private fun rename(from: ChannelViewing?, to: ChannelViewing) {
        if (from != null && from.id != to.id) onRenamed?.invoke(from.id, to.id)
    }

    private fun beginLaunch(request: ChannelLaunch) {
        launching = request
        launchLimit = viewModelScope.launch {
            // A source may take most of a minute. After this the remote has given up, and nothing may start behind its back.
            delay(LAUNCH_LIMIT_MS)
            launchRefused(request.station, LiveStop.NotAnswering)
        }
    }

    private fun endLaunch(): ChannelLaunch? {
        launchLimit?.cancel()
        launchLimit = null
        launchHeld = false
        return launching.also { launching = null }
    }

    /** The remote asked for another channel. The one that still opens stops, whatever becomes of the other. */
    fun holdLaunch() {
        if (launching == null) return
        if (!isOpening) {
            // It was on already, and goes on until the other one comes.
            endLaunch()
            return
        }
        launchLimit?.cancel()
        launchHeld = true
    }

    /**
     * The other channel doesn't come. With [goBack] the channel from before both is back; false when there was none
     * and the caller has to close. Without it the viewer chose here, and what was opening does so again, for them.
     */
    fun endHeldLaunch(goBack: Boolean): Boolean {
        if (!launchHeld) return true
        if (goBack) return leaveLaunch()
        endLaunch()
        return true
    }

    /** The launch under way is over, if any, and the channel from before is back. False when there was none and the caller has to close. */
    fun leaveLaunch(): Boolean {
        endLaunch()
        val back = shown ?: return false
        if (channel?.id != back.id) goBackTo(back)
        return true
    }

    /**
     * The launch under way came to nothing, if it was for [station]. The remote hears that once, so nothing may
     * start by itself later: the channel before is back, or the remote's answer closes this one.
     */
    internal fun launchRefused(station: TvChannel?, why: LiveStop) {
        if (launching == null || launchHeld || station != null && launching?.station?.id != station.id) return
        val refused = endLaunch() ?: return
        if (station != null) changeRefused(station, why)
        refused.onRefused(why)
    }

    private fun cancelLookup() {
        pending?.cancel()
        pending = null
        linkState = null
    }

    // A navigation entry can return to composition after Close, including after a font or
    // orientation change. Only an explicit new request can restart playback in that entry.
    fun openInitialChannel(id: String?, store: LiveTvStore, guide: LiveTvGuideViewModel, requestPlay: (() -> Unit) -> Unit) {
        if (initialChannelConsumed) return
        initialChannelConsumed = true
        open(id, store, guide, requestPlay)
    }

    fun open(id: String?, store: LiveTvStore, guide: LiveTvGuideViewModel, requestPlay: (() -> Unit) -> Unit) {
        if (opened || channel != null) return
        onPicked?.invoke()
        opened = true
        lookup(id, store, guide, requestPlay)
    }

    internal fun dismissMissingLink() {
        if (linkState == ChannelLinkState.Missing) linkState = null
    }

    internal fun retryLink(store: LiveTvStore, guide: LiveTvGuideViewModel, requestPlay: (() -> Unit) -> Unit) {
        val failed = linkState as? ChannelLinkState.Failed ?: return
        lookup(failed.channelId, store, guide, requestPlay)
    }

    /**
     * A link while a channel plays is a pick like any other: that channel goes on
     * until the linked one takes its place, and also when the link leads nowhere.
     */
    fun followLink(id: String, store: LiveTvStore, guide: LiveTvGuideViewModel, requestPlay: (() -> Unit) -> Unit) {
        picks++
        onPicked?.invoke()
        cancelLookup()
        lostLink = null
        channel?.takeIf { it.id == id }?.let { return route(it, requestPlay) { restore() } }
        pending = viewModelScope.launch {
            val answer = store.channel(id)
            if (!isActive) return@launch
            if (answer is ApiResult.Success) return@launch watch(answer.data, guide.state.value, requestPlay)
            refusedSwitch = null
            lostLink = if (answer.isTvNotFound()) ChannelLinkState.Missing else ChannelLinkState.Failed(id)
            restore()
        }
    }

    private fun lookup(id: String?, store: LiveTvStore, guide: LiveTvGuideViewModel, requestPlay: (() -> Unit) -> Unit) {
        linkState = ChannelLinkState.Loading
        pending = viewModelScope.launch {
            val target = id ?: store.lastChannel() ?: run {
                store.reloadLineup().join()
                store.lineup.value.first?.id
            }
            if (!isActive) return@launch
            val answer = target?.let { store.channel(it) }
            if (!isActive) return@launch
            pending = null
            when {
                store.knownUnavailable.value -> linkState = null
                answer is ApiResult.Error && answer.error == "identity_changed" -> linkState = null
                answer is ApiResult.Success -> watch(answer.data, guide.state.value, requestPlay)
                answer?.isTvNotFound() == true || (target == null && store.lineup.value.loaded) ->
                    linkState = ChannelLinkState.Missing
                else -> linkState = ChannelLinkState.Failed(target)
            }
        }
    }

    /**
     * Takes a channel the viewer picked to another device, or calls `here` to play it on this one. Every pick goes
     * through it, also one in the player here. What plays here stays until the other device has the new one. `here`
     * takes the way to start playback of the screen that is there by then.
     */
    var playElsewhere: ((TvChannel, here: (requestPlay: (() -> Unit) -> Unit) -> Unit) -> Unit)? = null

    // Both player types start as soon as channel changes. Keep every selection
    // behind the destination's Watch Party guard, including a resolved link.
    fun watch(station: TvChannel, guide: GuideUiState, requestPlay: (() -> Unit) -> Unit) {
        picks++
        onPicked?.invoke()
        cancelLookup()
        route(station, requestPlay) { play -> play { select(station, guide) } }
    }

    private fun route(station: TvChannel, requestPlay: (() -> Unit) -> Unit, here: (requestPlay: (() -> Unit) -> Unit) -> Unit) =
        playElsewhere?.invoke(station, here) ?: here(requestPlay)

    /**
     * One press of a channel key. Each press counts from the one before it, and
     * from a channel that was refused, so quick presses add up and a dead channel can be passed.
     */
    internal fun step(
        by: Int,
        guide: () -> GuideUiState,
        requestPlay: (() -> Unit) -> Unit,
        beside: suspend (channelId: String, by: Int) -> TvChannel?,
    ) {
        onPicked?.invoke()
        val earlier = stepping
        val asked = picks
        stepping = viewModelScope.launch {
            earlier?.join()
            if (asked != picks) return@launch
            val from = stepFrom ?: channel ?: return@launch
            val nearest = beside(from.id, by) ?: return@launch
            // From a refused channel, the one that still plays can be next. Landing there does nothing, so go on.
            val next = if (nearest.id == channel?.id) beside(nearest.id, by) ?: return@launch else nearest
            // The player can be closed, or another channel picked, before the answer is here or a Watch Party is left.
            if (asked == picks) route(next, requestPlay) { play -> play { if (asked == picks) select(next, guide(), settle = true) } }
        }
    }

    /** The viewer's own try of a scheduled channel that stopped. */
    fun retryScheduled() {
        pausedWhenLeft = false
        scheduledStop = null
    }

    internal fun pictureShown(station: TvChannel) {
        if (isOn(station)) onPictureShown?.invoke(station)
    }

    /** The change to [station] is done: with its picture, or because nothing is on there. False when it no longer counts. */
    internal fun isOn(station: TvChannel): Boolean {
        if (channel?.id != station.id || launchHeld) return false
        val before = shown
        if (before != null && before.id != station.id) previousChannel = before
        shown = station
        shownViewing = viewing
        onAir = viewing?.let { OnAir(station, it) }
        letGo = null
        comesBack = false
        endLaunch()?.onShown?.invoke()
        return true
    }

    /** A channel that stopped, or was refused when the viewer came back to it, is none to go back to. */
    internal fun pictureEnded(station: TvChannel) {
        if (shown?.id == station.id) shown = null
        offAir(station)
    }

    /** [station] stopped, or can't come back, with its channel still open. */
    internal fun offAir(station: TvChannel) {
        if (onAir?.station?.id == station.id) onAir = null
        if (channel?.id == station.id) comesBack = false
    }

    internal fun canGoBackFrom(station: TvChannel): Boolean = shown.let { it != null && it.id != station.id }

    /** Goes back to the channel that was playing. False when there was none, so the refusal itself shows. */
    internal fun changeRefused(station: TvChannel, why: LiveStop): Boolean {
        val back = shown?.takeIf { it.id != station.id } ?: return false
        if (channel?.id != station.id || launchHeld) return false
        goBackTo(back)
        launchRefused(station, why)
        refusedSwitch = RefusedSwitch(station, why)
        lostLink = null
        countStepsFrom(station)
        return true
    }

    private fun goBackTo(back: TvChannel) {
        settling = false
        scheduledStatus = StreamStatus()
        scheduledStop = null
        liveStopped = false
        channel = back
        viewing = shownViewing
        comesBack = true
    }

    /** Lets go of whatever plays. */
    fun stopSessions(stream: LiveStreamPlayer, scheduled: LiveTvChannelViewModel) {
        stopLive(stream)
        stopScheduled(scheduled)
    }

    internal fun stopLive(stream: LiveStreamPlayer) {
        if (stream.state.value.live != LiveSessionState.Idle) liveStops = true
        stream.stop()
    }

    internal fun stopScheduled(scheduled: LiveTvChannelViewModel) {
        if (scheduled.state.value.channelId != null) scheduledStops = true
        scheduled.session.close()
    }

    /** Before a channel starts: true once the server answered the stop of one of the other kind that played before. */
    internal suspend fun otherKindStopped(live: Boolean, awaitStopped: suspend () -> Boolean): Boolean {
        if (!(if (live) scheduledStops else liveStops)) return true
        // A change of channel during the wait leaves it to the next one.
        if (!awaitStopped()) return false
        liveStops = false
        scheduledStops = false
        return true
    }

    /** Any channel the viewer picks or steps to ends it, and so does a minute without a press. */
    private fun countStepsFrom(station: TvChannel?) {
        stepFromExpiry?.cancel()
        stepFrom = station
        if (station != null) stepFromExpiry = viewModelScope.launch {
            delay(STEP_FROM_REFUSED_MS)
            stepFrom = null
        }
    }

    internal fun dismissRefusal() {
        refusedSwitch = null
        lostLink = null
    }

    internal fun leftApp(fromWindow: Boolean, paused: Boolean) {
        // A remote's channel must not open by itself once the app is back.
        endLaunch()?.let { launch ->
            if (isOpening) shown?.let(::goBackTo) ?: close()
            launch.onCancelled()
        }
        if (channel == null) return
        away = true
        if (!gaveWay) pausedWhenLeft = paused
        leftFromWindow = fromWindow
        scheduledStatus = StreamStatus()
        onAir = null
        comesBack = false
    }

    /**
     * Another device is about to play a channel, and the account may have one stream only. The one here stops and
     * stays on the screen, until [takeBack] starts it again or the viewer closes it.
     */
    fun giveWay(stream: LiveStreamPlayer, scheduled: LiveTvChannelViewModel) {
        val station = channel ?: return
        if (gaveWay) return
        if (!away) pausedWhenLeft = (if (station.mode == "live") stream.state.value else scheduledStatus).paused
        gaveWay = true
        scheduledStatus = StreamStatus()
        stopSessions(stream, scheduled)
        releaseScheduled?.invoke()
    }

    fun takeBack() {
        gaveWay = false
    }

    internal fun returnedToApp() {
        away = false
        leftFromWindow = false
    }

    private fun select(station: TvChannel, guide: GuideUiState, settle: Boolean = false, request: ChannelLaunch? = null) {
        cancelLookup()
        endLaunch()?.onCancelled?.invoke()
        request?.let(::beginLaunch)
        settling = settle
        comesBack = false
        gaveWay = false
        pausedWhenLeft = false
        countStepsFrom(null)
        refusedSwitch = null
        lostLink = null
        scheduledStop = null
        liveStopped = false
        if (channel?.id != station.id) {
            scheduledStatus = StreamStatus()
            // The titles the viewer just saw stay until the station's own row is read.
            liveRow = directory?.state?.value?.window?.find(station.id)
                ?: guide.onNow?.find(station.id)
                ?: guide.guide?.find(station.id)?.entryAt(wallClockMillis() + guide.clockOffsetMs)
            channel = station
            // Back to the channel that is still on the screen: its session goes on, and so does its viewing.
            viewing = shownViewing?.takeIf { station.id == shown?.id && request?.viewingId == null }?.copy(requestId = request?.requestId)
                ?: ChannelViewing(request?.viewingId ?: UUID.randomUUID().toString(), request?.requestId)
                    .also { if (station.id == shown?.id) rename(shownViewing, it) }
        }
        if (docked || launchView == null) launchView = guide.view
        drawer = false
        listStart = null
        docked = false
        returnToPlayer = false
    }

    fun showGuide(guide: LiveTvGuideViewModel) {
        drawer = false
        returnToPlayer = true
        docked = true
        guide.showView(GuideView.FullGuide)
        guide.showNow()
    }

    fun minimize(guide: LiveTvGuideViewModel) {
        drawer = false
        returnToPlayer = false
        docked = true
        expanded = false
        launchView?.let { guide.showView(it) }
    }

    /**
     * Leaves the picture for the guide, which opens on the channel: in [view], or as it was. A TV has no
     * small player, so this ends the channel, with [close] where more than the viewer has to let go of it.
     */
    fun leave(guide: LiveTvGuideViewModel, view: GuideView? = null, close: () -> Unit = ::close) {
        val station = channel ?: return
        close()
        view?.let { guide.showView(it) }
        guide.goTo(station.id)
    }

    fun restore() {
        docked = false
        returnToPlayer = false
    }

    fun close() {
        picks++
        cancelLookup()
        opened = false
        channel = null
        viewing = null
        endLaunch()?.onCancelled?.invoke()
        shown = null
        shownViewing = null
        onAir = null
        comesBack = false
        // The recent channels know better once another one is opened.
        previousChannel = null
        countStepsFrom(null)
        refusedSwitch = null
        lostLink = null
        scheduledStop = null
        liveStopped = false
        away = false
        gaveWay = false
        leftFromWindow = false
        listChoice = null
        listStart = null
        launchView = null
        docked = false
        returnToPlayer = false
        drawer = false
        expanded = false
    }

    /** Reads what the live station has on again now, instead of waiting out a failed read. */
    internal fun readListingAgain() {
        refreshRequest++
    }

    fun retryDirectory() {
        readListingAgain()
        directory?.retry()
    }

    private var liveRow by mutableStateOf<OnNowEntry?>(null)

    private fun listing(station: TvChannel): OnNowEntry? = liveRow?.takeIf { it.channel.id == station.id }

    /** The live station has no guide listing for now, so there is no program to name. */
    internal fun noListing(station: TvChannel): Boolean = station.mode == "live" && listing(station)?.noListing == true

    internal fun currentProgram(station: TvChannel, schedule: ChannelSessionState, now: Long): OnNowProgram? {
        val cached = listing(station)?.now?.takeIf { now in it.startMs until it.endMs }
        // Scheduled playback already follows the server's tune, including unlisted channels.
        if (station.mode == "live" || schedule.channelId != station.id) return cached
        val program = schedule.program ?: return cached
        val start = parseRfc3339ToEpochMillis(program.startAt) ?: return cached
        val end = schedule.slotEndAtMs ?: parseRfc3339ToEpochMillis(program.endAt) ?: return cached
        // What was paused keeps its name, also once its time is over.
        if (now !in start until end && !schedule.paused) return cached
        return OnNowProgram(program, cached?.takeIf { it.program.id == program.id }?.summary, start, end)
    }

    /** What [station] shows now, by its listing. */
    fun programTitle(station: TvChannel, schedule: ChannelSessionState, now: Long): String? =
        currentProgram(station, schedule, now)?.program?.title?.takeIf { it.isNotBlank() }

    /** The tuned station can be missing from the guide the viewer is browsing. */
    internal fun nextProgram(station: TvChannel, schedule: ChannelSessionState, now: Long): OnNowProgram? {
        if (station.mode != "live" && schedule.channelId == station.id) {
            schedule.next?.asProgram()?.let { return it.takeIf { it.startMs > now } }
        }
        return listing(station)?.next?.takeIf { it.startMs > now }
    }

    // Guide cells may be clipped to the requested window.
    private fun GuideCell.asProgram(): OnNowProgram? = program?.let {
        OnNowProgram(
            it, null,
            parseRfc3339ToEpochMillis(it.startAt) ?: startMs,
            parseRfc3339ToEpochMillis(it.endAt) ?: endMs,
        )
    }

    /** Keeps what the live [station] shows current: its own row, read again when its program ends. */
    internal suspend fun refreshPrograms(store: LiveTvStore, station: TvChannel) {
        merge(store.guideReloads, store.clockSteps).onStart { emit(Unit) }.collectLatest {
            while (true) {
                val answer = store.onNow(station.id)
                currentCoroutineContext().ensureActive()
                if (channel?.id != station.id) return@collectLatest
                val entry = (answer as? ApiResult.Success)?.data?.items?.firstOrNull()
                if (entry == null) {
                    delay(60_000L) // Keep the last titles through a failed read.
                    continue
                }
                liveRow = entry
                val boundary = entry.changesAtMs ?: (store.serverNow() + GUIDE_STEP_MS)
                // As in the guide, allow for server rounding and short clips. Recheck
                // server time after sleep or a clock adjustment from another reader.
                delay(20_000L)
                while (true) {
                    val remaining = boundary + 1_000L - store.serverNow()
                    if (remaining <= 0) break
                    delay(minOf(remaining, 30_000L))
                }
            }
        }
    }

    private fun GuideRow.entryAt(now: Long): OnNowEntry? {
        if (now !in startMs until endMs) return null
        val (cell, next) = nowAndNext(this, now)
        return OnNowEntry(
            channel, cell?.asProgram(), next?.asProgram(), noListing = cell?.noListing == true,
            changesAtMs = cell?.asProgram()?.endMs ?: cell?.endMs,
        )
    }
}

/** What opened the TV's channel list. Only the button leaves the shortcut to learn. */
enum class LiveListOpener { Button, Hold, Card }

/** What the TV's channel list shows: the recent channels, or those [filter] and [search] keep. [kind] narrows any of them. */
data class LiveListChoice(
    val filter: GuideFilter,
    val search: String? = null,
    val recent: Boolean = false,
    val kind: TvProgramKind? = null,
)

/** Only the destination with a tuned channel can defer a pending profile prompt. */
@Composable
fun LiveViewer.TrackPlayback(active: MutableStateFlow<LiveViewer?>) {
    if (channel != null) {
        DisposableEffect(this, active) {
            active.value = this@TrackPlayback
            onDispose { active.compareAndSet(this@TrackPlayback, null) }
        }
    }
}

private const val INITIAL_CHANNEL_CONSUMED = "initialChannelConsumed"

/** How long a channel key rests on a channel before it is tuned. */
internal const val SETTLE_MS = 300L

/** How long a remote's launch may take to show a picture. Longer than a source may take to answer. */
private const val LAUNCH_LIMIT_MS = 80_000L

/** How long the channel keys remember a refused channel. */
private const val STEP_FROM_REFUSED_MS = 60_000L

/** Why a scheduled channel that was just picked will not play. Null while it may, or only has nothing on. */
private fun ChannelPhase.refusal(): LiveStop? = when (this) {
    ChannelPhase.ChannelGone -> LiveStop.ChannelGone
    ChannelPhase.NotAvailable -> LiveStop.Disabled
    is ChannelPhase.StartFailed -> if (noStream) LiveStop.NoStreamAccount else LiveStop.Failed.takeUnless { retrying }
    else -> null
}

/** Returns once the server could not be reached for ten minutes in a row. */
private suspend fun Flow<ChannelPhase>.awaitGivenUp() {
    do {
        first { it == ChannelPhase.Unreachable }
        val reached = withTimeoutOrNull(LiveStreamSession.GIVE_UP_MS) {
            first { it != ChannelPhase.Unreachable && it != ChannelPhase.Tuning }
        }
    } while (reached != null)
}

/**
 * [onLeft] is for a device that stops for good when the viewer goes Home: it gets the channel that
 * was on. Without it the channel stays and starts again when the app is back.
 * [inWindow] is true while the app is in its small window.
 */
@Composable
fun BindLiveViewer(
    viewer: LiveViewer,
    stream: LiveStreamPlayer,
    api: LiveTvV2Api,
    store: LiveTvStore,
    scheduled: LiveTvChannelViewModel,
    owner: LifecycleOwner,
    onLeft: ((channelId: String) -> Unit)?,
    /**
     * Between the two kinds of channel: returns once the server answered the stop of the one before, or false when
     * it didn't. An account may have one stream only.
     */
    awaitStopped: suspend () -> Boolean = { true },
    inWindow: StateFlow<Boolean>? = null,
    /** True when the login the channel plays under ends with the activity, also when that is only made anew. */
    endsOnRebuild: () -> Boolean = { false },
    /** Hears whose stream is whose. */
    releases: ChannelReleases? = null,
) {
    DisposableEffect(viewer, releases) {
        viewer.onRenamed = releases?.let { it::renamed }
        onDispose { viewer.onRenamed = null }
    }
    val station = viewer.channel
    val context = LocalContext.current
    LaunchedEffect(station?.id, viewer.away, viewer.gaveWay, viewer.scheduledStop, viewer.liveStopped, viewer.launchHeld) {
        // The picture was stopped as the app left, or after ten minutes of trying.
        if (viewer.away || viewer.gaveWay || viewer.scheduledStop != null) return@LaunchedEffect
        if (viewer.launchHeld) {
            stream.hold()
            viewer.stopScheduled(scheduled)
            return@LaunchedEffect
        }
        if (station != null && viewer.settling) delay(SETTLE_MS)
        if (station?.mode == "live") {
            viewer.stopScheduled(scheduled)
            if (!viewer.liveStopped) {
                stream.tune(
                    api, station.id, context, viewer.canGoBackFrom(station), startPaused = viewer.pausedWhenLeft,
                    viewing = { viewer.viewing?.id },
                ) {
                    // From one live channel to the next nothing is waited for: the new session replaces the old one.
                    viewer.otherKindStopped(live = true, awaitStopped)
                }
                launch {
                    snapshotFlow { viewer.relaunches }.collectLatest {
                        stream.state.first { it.live.channelId == station.id && it.live is LiveSessionState.Playing && it.started }
                        viewer.pictureShown(station)
                    }
                }
            }
            stream.state.map { it.live }.distinctUntilChanged().collectLatest { live ->
                if (live.channelId != station.id) return@collectLatest
                if (live !is LiveSessionState.Stopped) viewer.liveStopped = false
                when (live) {
                    is LiveSessionState.Playing -> {
                        // A slow or failed start must not replace the last working station.
                        delay(LAST_CHANNEL_DWELL_MS)
                        store.rememberLastChannel(station.id)
                    }
                    is LiveSessionState.Stopped -> {
                        viewer.pictureEnded(station)
                        // The viewer can have moved on since. What they went on to has not stopped.
                        if (viewer.channel?.id != station.id) return@collectLatest
                        val wentBack = !live.started && live.why.refusesChange && viewer.changeRefused(station, live.why)
                        viewer.liveStopped = !wentBack
                        viewer.launchRefused(station, live.why)
                    }
                    else -> Unit
                }
            }
        } else {
            viewer.stopLive(stream)
            if (station == null) {
                viewer.stopScheduled(scheduled)
            } else {
                if (!viewer.otherKindStopped(live = false, awaitStopped)) {
                    if (!viewer.changeRefused(station, LiveStop.ServerUnreachable)) viewer.scheduledStop = LiveStop.ServerUnreachable
                    viewer.launchRefused(station, LiveStop.ServerUnreachable)
                    return@LaunchedEffect
                }
                viewer.viewing?.let { releases?.opensScheduled(it.id) }
                scheduled.session.open(station.id, paused = viewer.pausedWhenLeft)
                launch {
                    snapshotFlow { viewer.relaunches }.collectLatest {
                        val hasPicture = merge(
                            snapshotFlow { viewer.scheduledStatus }.filter { !it.loading && !it.failed }.map { true },
                            // There is no picture to wait for.
                            scheduled.state.filter { it.channelId == station.id && it.phase == ChannelPhase.NothingPlaying }.map { false },
                        ).first()
                        if (hasPicture) viewer.pictureShown(station) else viewer.isOn(station)
                    }
                }
                launch {
                    scheduled.state.filter { it.channelId == station.id }.mapNotNull { it.phase.refusal() }
                        .collect {
                            // Another program may still start. A channel that is gone won't.
                            if (it == LiveStop.ChannelGone || it == LiveStop.Disabled) viewer.offAir(station)
                            viewer.launchRefused(station, it)
                        }
                }
                scheduled.state.map { it.phase }.awaitGivenUp()
                scheduled.session.close()
                if (viewer.channel?.id == station.id) viewer.scheduledStop = LiveStop.ServerUnreachable
                viewer.offAir(station)
            }
        }
    }
    LaunchedEffect(viewer, station != null) {
        if (station != null) viewer.whileHere {
            // The channel lists and the lineup hear of it from the store themselves.
            store.networkReturns.collect {
                stream.networkReturned()
                scheduled.session.networkReturned()
                viewer.readListingAgain()
            }
        }
    }
    LaunchedEffect(stream, store) { store.endedSessions.collect(stream::sessionEnded) }
    if (inWindow != null) LaunchedEffect(viewer, inWindow) {
        // The window is gone while the app is still away: the viewer closed it.
        inWindow.collect { if (!it && viewer.leftFromWindow) viewer.close() }
    }
    val liveRow = station?.takeIf { it.mode == "live" }
    LaunchedEffect(viewer, store, liveRow?.id, viewer.refreshRequest) {
        if (liveRow != null) viewer.whileHere { viewer.refreshPrograms(store, liveRow) }
    }
    LaunchedEffect(store) {
        store.knownUnavailable.collect {
            if (!it) return@collect
            viewer.launchRefused(station = null, LiveStop.Disabled)
            viewer.close()
        }
    }
    val left by rememberUpdatedState(onLeft)
    DisposableEffect(owner, viewer) {
        val activity = context as? android.app.Activity
        fun stopPicture() {
            stream.stop(keepReason = viewer.away)
            scheduled.session.close()
            viewer.releaseScheduled?.invoke()
        }
        var playing: TvChannel? = null
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) viewer.returnedToApp()
            if (event == Lifecycle.Event.ON_PAUSE) playing = viewer.channel
            // On a TV the library's player closes the viewer on the same ON_STOP, before this hears it.
            val station = viewer.channel ?: playing.takeIf { left != null }
            if (event != Lifecycle.Event.ON_STOP || station == null) return@LifecycleEventObserver
            if (activity?.isChangingConfigurations == true) {
                if (endsOnRebuild()) {
                    viewer.close()
                    stopPicture()
                }
                return@LifecycleEventObserver
            }
            val inFront = (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true
            val leave = left
            when {
                // Another screen of Silo opened over this one.
                inFront -> viewer.close()
                leave != null -> {
                    leave(station.id)
                    viewer.close()
                }
                else -> viewer.leftApp(
                    fromWindow = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && activity?.isInPictureInPictureMode == true,
                    paused = (if (station.mode == "live") stream.state.value else viewer.scheduledStatus).paused,
                )
            }
            stopPicture()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            if (activity?.isChangingConfigurations != true) {
                viewer.close()
                stopPicture()
            }
        }
    }
}

/** Runs [block] while the app is in front, and again when it comes back. Composition rests meanwhile, so it can't. */
private suspend fun LiveViewer.whileHere(block: suspend () -> Unit) =
    snapshotFlow { away }.collectLatest { if (!it) block() }

/**
 * A scheduled channel without a player: it tunes, says why nothing plays, or
 * waits for the viewer to press Play. [release] lets the last player go.
 */
@Composable
fun ScheduledChannelWaiting(viewer: LiveViewer, scheduled: LiveTvChannelViewModel, release: () -> Unit) {
    val state by scheduled.state.collectAsState()
    // Playing without a player: the next program's is about to come.
    val tuning = state.phase == ChannelPhase.Tuning || state.phase == ChannelPhase.Playing || state.channelId != viewer.channel?.id
    val paused = tuning && state.paused
    DisposableEffect(viewer, scheduled, paused) {
        if (paused) {
            // Without a player, Play and "Go to live" are the same.
            val play = { scheduled.session.setPaused(false) }
            viewer.scheduledToggle = play
            viewer.scheduledLive = play
        }
        onDispose {
            if (paused) {
                viewer.scheduledToggle = null
                viewer.scheduledLive = null
            }
        }
    }
    SideEffect {
        release()
        viewer.scheduledStatus =
            if (paused) StreamStatus(loading = false, paused = true) else StreamStatus(loading = tuning, failed = !tuning)
    }
}

/** Tells the channel about the viewer's pause. A player whose session is gone also stands still, and nobody asked for that. */
@Composable
fun ReportScheduledPause(scheduled: LiveTvChannelViewModel, paused: Boolean, playerSessionId: String?) {
    LaunchedEffect(scheduled, paused, playerSessionId) {
        if (!paused || playerSessionId != null) scheduled.session.setPaused(paused)
    }
}
