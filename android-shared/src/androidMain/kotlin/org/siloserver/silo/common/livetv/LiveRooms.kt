package org.siloserver.silo.common.livetv

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.siloserver.silo.common.remote.CHANNEL_UNAVAILABLE
import org.siloserver.silo.common.remote.RemoteChannel
import org.siloserver.silo.common.remote.RemoteChannelPlayer
import org.siloserver.silo.common.remote.RemoteChannelStart
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.STREAM_LIMIT_REACHED
import org.siloserver.silo.common.remote.activeRooms
import org.siloserver.silo.common.remote.isPlayingInGroup
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.isTvNotFound
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

/** The channel here as part of the viewer's other devices: they see it, open it, control it, and play it along. */
class LiveRooms internal constructor(
    private val devices: RemoteDevices,
    private val viewer: LiveViewer,
    private val stream: LiveStreamPlayer,
    private val scheduled: LiveTvChannelViewModel,
    private val store: LiveTvStore,
    internal val releases: ChannelReleases,
    private val launch: (ChannelLaunch, again: () -> Unit) -> Unit,
    /** Leaves the channel and has its session stopped. */
    private val close: () -> Unit,
) : RemoteChannelPlayer {
    /** Several rooms play this channel. Then there is no rewind, and Pause is for all of them. */
    var grouped by mutableStateOf(false)
        internal set

    /** Opens the rooms picker. Null where there is no other device. */
    var pick by mutableStateOf<(() -> Unit)?>(null)
        internal set

    private var opening: RemoteChannelStart? = null
    private var lookup: Job? = null

    /** The viewing [opening] was asked on. */
    private var openedFrom: String? = null

    private val session get() = viewer.onAir?.viewing?.id

    /** True when the rooms take Play or Pause. */
    fun toggle(paused: Boolean): Boolean = grouped && devices.routeGroupToggle(session, paused) != null

    /** As [toggle], for a button or remote that says which. */
    fun setRooms(playing: Boolean): Boolean = grouped && devices.transport(session, if (playing) "play" else "pause")

    override val viewing: String?
        get() {
            val here = viewer.viewing?.id
            // The viewer may have gone on to something else during the lookup.
            return opening?.viewing?.takeIf { here == openedFrom || here == it } ?: here
        }

    override fun open(start: RemoteChannelStart) {
        lookup?.cancel()
        // A phone nearby may have asked for another channel, which is still looked up.
        viewer.onPicked?.invoke()
        opening?.end(RemoteChannelStart.End.Refused(null))
        opening = start
        // What still opens for the command before shows nothing any more, whatever becomes of this one.
        viewer.holdLaunch()
        val before = viewer.viewing?.id
        openedFrom = before
        // The viewer, or the server, can go on to something else during the lookup, and while a Watch Party is asked about.
        fun isWanted() = opening === start && start.isWanted() && viewer.viewing?.id == before
        lookup = viewer.viewModelScope.launch {
            val answer = store.channel(start.channelId)
            when {
                !isWanted() -> refuse(start, null)
                answer is ApiResult.Success -> launch(launchOf(start, answer.data, ::isWanted)) { goLive() }
                else -> refuse(start, CHANNEL_UNAVAILABLE.takeIf { answer.isTvNotFound() })
            }
        }
    }

    private fun launchOf(start: RemoteChannelStart, station: TvChannel, isWanted: () -> Boolean) = ChannelLaunch(
        id = null,
        station = station,
        requestId = null,
        onOpening = { isWanted().also { if (!it) viewer.viewModelScope.launch { refuse(start, null) } } },
        onRefused = { why ->
            viewer.viewModelScope.launch {
                // Nothing may be left of a channel that had none before it.
                if (viewer.channel?.id == station.id) leave()
                refuse(start, if (why.isStreamLimit) STREAM_LIMIT_REACHED else CHANNEL_UNAVAILABLE)
            }
        },
        onCancelled = { end(start, null) },
        onShown = {
            if (opening === start) opening = null
            start.end(RemoteChannelStart.End.Shown)
        },
        viewingId = start.viewing,
    )

    /** The channel from before is back, or doesn't come back, by the time [start] ends. */
    private suspend fun refuse(start: RemoteChannelStart, reason: String?) {
        if (opening === start) {
            if (!viewer.endHeldLaunch(goBack = true)) leave()
            snapshotFlow { viewer.comesBack }.first { !it }
        }
        end(start, reason)
    }

    private fun end(start: RemoteChannelStart, reason: String?) {
        if (opening === start) opening = null
        start.end(RemoteChannelStart.End.Refused(reason))
    }

    override fun giveUp(start: RemoteChannelStart) {
        if (opening !== start) return
        lookup?.cancel()
        // Without a launch it was still being looked up, and nothing of it has opened yet.
        if (viewer.viewing?.id == start.viewing) viewer.launchRefused(viewer.channel, LiveStop.NotAnswering)
        else viewer.viewModelScope.launch { refuse(start, null) }
    }

    /** The screen is gone for good. */
    internal fun release() {
        lookup?.cancel()
        opening?.let { end(it, null) }
    }

    override fun setPlaying(playing: Boolean) {
        if (viewer.channel?.mode == "live") {
            stream.setPlaying(playing)
            return
        }
        val toggle = viewer.scheduledToggle
        when {
            // Between two programs there is no player. The next one starts, or waits.
            toggle == null -> scheduled.session.setPaused(!playing)
            viewer.scheduledStatus.paused == playing -> toggle()
        }
    }

    override fun goLive() {
        if (viewer.channel?.mode == "live") stream.goLive() else viewer.scheduledLive?.invoke() ?: scheduled.session.setPaused(false)
    }

    private fun isBehind(): Boolean {
        val live = viewer.channel?.mode == "live"
        val status = if (live) stream.state.value else viewer.scheduledStatus
        return status.hasPicture && (status.behind || live && stream.secondsBehind() > BEHIND_SECONDS)
    }

    /** Every room is at live. One that falls behind catches up, less and less often where that doesn't help. */
    internal suspend fun stayLive() {
        var wait = CATCH_UP_MS
        while (true) {
            while (!isBehind()) delay(BEHIND_CHECK_MS)
            goLive()
            delay(wait)
            // The player says it is at live as soon as it is asked to. Only its position shows that it got there.
            wait = if (isBehind()) (wait * 2).coerceAtMost(CATCH_UP_MAX_MS) else CATCH_UP_MS
        }
    }

    override suspend fun stop() {
        release()
        leave()
    }

    private suspend fun leave() {
        if (viewer.channel == null) return
        close()
        snapshotFlow { viewer.channel }.first { it == null }
    }

    private data class OnScreen(val onAir: OnAir?, val channelId: String?, val isLeaving: Boolean, val paused: Boolean)

    internal fun reports(): Flow<RemoteChannel?> = combine(
        snapshotFlow {
            val shown = viewer.onAir?.viewing?.id
            val isLeaving = viewer.gaveWay || shown != viewer.viewing?.id || shown == viewer.letGo
            OnScreen(viewer.onAir, viewer.channel?.id, isLeaving, viewer.scheduledStatus.paused)
        },
        stream.state, scheduled.state, releases.changes,
    ) { now, live, slot, _ ->
        val (station, viewing) = now.onAir ?: return@combine null
        // The next channel opens over it, and doesn't hand its stream on.
        if (now.isLeaving && (viewer.letGo == viewing.id || !releases.isInUse(viewing.id))) {
            viewer.letGo = viewing.id
            return@combine null
        }
        val paused = now.channelId == station.id &&
            if (station.mode == "live") live.live.channelId == station.id && live.paused
            // The player knows first. Between two programs there is none.
            else now.paused || slot.channelId == station.id && slot.paused
        RemoteChannel(viewing.id, station.id, paused)
    }.distinctUntilChanged()

    private companion object {
        /** More than the parts a source arrives in. */
        const val BEHIND_SECONDS = 15.0
        const val BEHIND_CHECK_MS = 1_000L
        const val CATCH_UP_MS = 20_000L
        const val CATCH_UP_MAX_MS = 5 * 60_000L
    }
}

/** Keeps the Live TV destination among the viewer's devices for as long as it is there. */
@Composable
fun rememberLiveRooms(
    devices: RemoteDevices,
    viewer: LiveViewer,
    stream: LiveStreamPlayer,
    scheduled: LiveTvChannelViewModel,
    guide: LiveTvGuideViewModel,
    store: LiveTvStore,
    activity: Activity?,
    requestPlay: (() -> Unit) -> Unit,
    releases: ChannelReleases,
    close: () -> Unit,
): LiveRooms {
    val play by rememberUpdatedState(requestPlay)
    val leave by rememberUpdatedState(close)
    val rooms = remember(devices, viewer, stream, scheduled, store, releases) {
        LiveRooms(
            devices, viewer, stream, scheduled, store, releases,
            launch = { launch, again -> viewer.launch(launch, guide, { play(it) }, again) }, close = { leave() },
        )
    }
    DisposableEffect(devices, rooms) {
        devices.attach(rooms)
        // Headsets and the lock screen reach the players, not the buttons here.
        stream.rooms = rooms
        viewer.rooms = rooms
        onDispose {
            val returns = activity?.isChangingConfigurations == true
            if (!returns) rooms.release()
            devices.detach(rooms, returns)
            if (stream.rooms === rooms) stream.rooms = null
            if (viewer.rooms === rooms) viewer.rooms = null
        }
    }
    LaunchedEffect(devices, viewer) { snapshotFlow { viewer.viewing?.id }.collect { if (it != null) devices.opens(it) } }
    LaunchedEffect(devices, rooms) { rooms.reports().collect { devices.report(rooms, it) } }
    val start by devices.channelStart.collectAsState()
    LaunchedEffect(devices, rooms, start) {
        start?.let {
            devices.takeChannelStart(it)
            rooms.open(it)
        }
    }
    val session = viewer.onAir?.viewing?.id
    val grouped = devices.isPlayingInGroup(session)
    val offered = session != null && devices.activeRooms(session).isNotEmpty()
    SideEffect {
        rooms.grouped = grouped
        rooms.pick = if (offered) ({ devices.openPicker(session) }) else null
    }
    val live by stream.state.collectAsState()
    val paused = (if (viewer.channel?.mode == "live") live else viewer.scheduledStatus).paused
    LaunchedEffect(rooms, session, grouped, paused) { if (grouped && !paused) rooms.stayLive() }
    return rooms
}

/** No stream was free for it. */
val LiveStop.isStreamLimit: Boolean
    get() = this in setOf(
        LiveStop.NoStreamSource, LiveStop.NoStreamServer, LiveStop.NoStreamAccount, LiveStop.NoStream, LiveStop.ConversionLimit,
    )
