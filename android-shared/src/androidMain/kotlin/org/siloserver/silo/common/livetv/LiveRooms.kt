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
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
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
    /** Waits for every session stop under way. False when the server answered one of them with nothing. */
    private val settled: suspend () -> Boolean,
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

    private val session get() = viewer.onAir?.viewing?.id

    /** True when the rooms take Play or Pause. */
    fun toggle(paused: Boolean): Boolean = grouped && devices.routeGroupToggle(session, paused) != null

    /** As [toggle], for a button or remote that says which. */
    fun setRooms(playing: Boolean): Boolean = grouped && devices.transport(session, if (playing) "play" else "pause")

    override val viewing get() = opening?.viewing ?: viewer.viewing?.id

    override fun open(start: RemoteChannelStart) {
        lookup?.cancel()
        // A phone nearby may have asked for another channel, which is still looked up.
        viewer.onPicked?.invoke()
        opening = start
        val before = viewer.viewing?.id
        // The viewer, or the server, can go on to something else during the lookup, and while a Watch Party is asked about.
        fun isWanted() = opening === start && start.isWanted() && viewer.viewing?.id == before
        lookup = viewer.viewModelScope.launch {
            val answer = store.channel(start.channelId)
            when {
                !isWanted() -> end(start, null)
                answer is ApiResult.Success -> launch(launchOf(start, answer.data, ::isWanted)) { goLive() }
                else -> end(start, CHANNEL_UNAVAILABLE.takeIf { answer.isTvNotFound() })
            }
        }
    }

    private fun launchOf(start: RemoteChannelStart, station: TvChannel, isWanted: () -> Boolean) = ChannelLaunch(
        id = null,
        station = station,
        requestId = null,
        onOpening = { isWanted().also { if (!it) end(start, null) } },
        onRefused = { why ->
            viewer.viewModelScope.launch {
                // Nothing may be left of a channel that had none before it.
                if (viewer.channel?.id == station.id) leave() else snapshotFlow { viewer.comesBack }.first { !it }
                end(start, if (why.isStreamLimit) STREAM_LIMIT_REACHED else CHANNEL_UNAVAILABLE)
            }
        },
        onCancelled = { end(start, null) },
        onShown = {
            if (opening === start) opening = null
            start.end(RemoteChannelStart.End.Shown)
        },
        viewingId = start.viewing,
    )

    private fun end(start: RemoteChannelStart, reason: String?) {
        if (opening === start) opening = null
        start.end(RemoteChannelStart.End.Refused(reason))
    }

    override fun giveUp(start: RemoteChannelStart) {
        if (opening !== start) return
        lookup?.cancel()
        // Without a launch it was still being looked up, and nothing has changed here yet.
        if (viewer.viewing?.id == start.viewing) viewer.launchRefused(viewer.channel, LiveStop.NotAnswering) else end(start, null)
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

    override suspend fun stop(): Boolean {
        release()
        return leave()
    }

    private suspend fun leave(): Boolean {
        if (viewer.channel != null) {
            close()
            snapshotFlow { viewer.channel }.first { it == null }
        }
        return stopped()
    }

    override suspend fun stopped(): Boolean {
        // A player's screen ends its session as it goes, a moment after the channel is left.
        delay(PLAYER_LEAVES_MS)
        return settled()
    }

    internal fun reports(): Flow<RemoteChannel?> = combine(
        snapshotFlow { viewer.onAir to (viewer.channel?.id to viewer.scheduledStatus.paused) }, stream.state, scheduled.state,
    ) { (onAir, now), live, slot ->
        val station = onAir?.station ?: return@combine null
        val paused = now.first == station.id &&
            if (station.mode == "live") live.live.channelId == station.id && live.paused
            // The player knows first. Between two programs there is none.
            else now.second || slot.channelId == station.id && slot.paused
        RemoteChannel(onAir.viewing.id, station.id, paused)
    }.distinctUntilChanged()

    private companion object {
        const val PLAYER_LEAVES_MS = 200L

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
    settled: suspend () -> Boolean,
    close: () -> Unit,
): LiveRooms {
    val wait by rememberUpdatedState(settled)
    val play by rememberUpdatedState(requestPlay)
    val leave by rememberUpdatedState(close)
    val rooms = remember(devices, viewer, stream, scheduled, store) {
        LiveRooms(
            devices, viewer, stream, scheduled, store, settled = { wait() },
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

/** Waits for the session stops of both kinds of channel. False when the server didn't answer one. */
suspend fun LiveStreamCleanup.settledWith(programs: PlaybackSessionLifecycle): Boolean {
    programs.awaitStops()
    return settled() && !programs.stopUnanswered
}

/** No stream was free for it. */
val LiveStop.isStreamLimit: Boolean
    get() = this in setOf(
        LiveStop.NoStreamSource, LiveStop.NoStreamServer, LiveStop.NoStreamAccount, LiveStop.NoStream, LiveStop.ConversionLimit,
    )
