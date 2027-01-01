package org.siloserver.silo.android.ui.screens.livetv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.android.cast.SiloCastChannelOutcome
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.SiloCastFailure
import org.siloserver.silo.android.cast.SiloCastPlay
import org.siloserver.silo.android.cast.SiloCastPress
import org.siloserver.silo.android.cast.SiloCastText
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.livetv.ChannelViewing
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.remote.RemoteState
import org.siloserver.silo.model.livetv.TvChannel

/**
 * Takes channels picked on this phone to the TV. The channel that plays here stops for the TV's and comes back when
 * the TV doesn't open it, which can outlast the activity.
 */
internal class ChannelHandover(
    private val silocast: SiloCastController,
    private val viewer: LiveViewer,
    private val rooms: StateFlow<RemoteState>,
    /** Changes the channel in every room the TV plays with. False when it plays alone. */
    private val tuneRooms: (TvChannel) -> Boolean,
    /** Stops the channel here, which stays on the screen. */
    private val giveWay: () -> Unit,
    /** Waits for the stops on their way. False when the server didn't answer one. */
    private val settled: suspend () -> Boolean,
) : ViewModel() {
    /** What the screen has to do next. */
    sealed interface Next {
        /** The TV can't play channels, so the pick is for this phone after all. */
        class Here(val play: (requestPlay: (() -> Unit) -> Unit) -> Unit) : Next

        data object Remote : Next

        data class Say(val why: SiloCastText) : Next
    }

    var next by mutableStateOf<Next?>(null)
        private set
    private var sending: Job? = null
    private var followed: SiloCastPlay.Channel? = null

    /** What stopped here, and for which pick. */
    private var stopped: Pair<ChannelViewing?, SiloCastPlay.Channel>? = null

    private val freeStream: suspend (SiloCastPlay.Channel) -> Unit = { play ->
        withContext(Dispatchers.Main.immediate) {
            // Its end may have come in the meantime, and would not bring the channel here back.
            if (viewer.channel != null && !play.outcome.isCompleted) {
                if (!viewer.gaveWay) {
                    giveWay()
                    stopped = viewer.viewing to play
                }
                follow(play)
            }
        }
        if (withTimeoutOrNull(STOP_TIMEOUT_MS) { settled() } != true) throw SiloCastFailure(CommonR.string.cast_remote_error_unableToCast)
    }

    init { silocast.freeStreamHere += freeStream }

    override fun onCleared() { silocast.freeStreamHere -= freeStream }

    fun taken(done: Next) { if (next === done) next = null }

    /** A newer pick, wherever it goes. */
    fun cancel() {
        sending?.cancel()
        next = null
    }

    fun send(station: TvChannel, press: SiloCastPress, here: (requestPlay: (() -> Unit) -> Unit) -> Unit) {
        cancel()
        sending = viewModelScope.launch {
            val onTv = silocast.takesChannels(press)
            // That can take a while, and the viewer may have pressed Stop or picked something else since.
            if (onTv != null && !silocast.stands(press)) return@launch
            if (onTv == false) {
                next = Next.Here(here)
                return@launch
            }
            if (onTv == true) {
                // This phone can be one of the rooms that change channel.
                val playsAlong = rooms.value.isGrouped(viewer.viewing?.id)
                if (tuneRooms(station)) {
                    if (!playsAlong) followRooms(station)
                    return@launch
                }
            }
            val play = if (onTv == true) silocast.launchChannelOnConnectedTarget(station, press) else null
            if (play == null) next = silocast.state.value.error?.let(Next::Say) else sent(play)
        }
    }

    /** [play] is on its way to a TV. */
    fun sent(play: SiloCastPlay.Channel) {
        // Until the TV is ready the channel here plays on.
        if (viewer.channel == null) next = Next.Remote else follow(play)
    }

    /** The rooms change to [station] together, and every screen of the app says so when they can't. */
    private suspend fun followRooms(station: TvChannel) {
        if (viewer.channel != null) {
            val settled = rooms.first { it.tuning?.channel?.id != station.id }
            if (settled.tuning != null || settled.failure != null) return
            viewer.close()
        }
        next = Next.Remote
    }

    private fun follow(play: SiloCastPlay.Channel) {
        if (followed === play) return
        followed = play
        viewModelScope.launch {
            var last = play
            var end = play.outcome.await()
            while (end is SiloCastChannelOutcome.Replaced) {
                // A newer pick, which somebody else may be following already.
                if (followed === end.by) return@launch
                last = end.by
                followed = last
                end = last.outcome.await()
            }
            val isForViewer = silocast.isOfTheViewerHere(last)
            val comesBack = end is SiloCastChannelOutcome.Refused && isStoppedForViewer()
            // A pick made since takes care of what stopped here.
            if (followed !== last) return@launch
            followed = null
            // The viewer closed it meanwhile.
            if (viewer.channel == null) return@launch
            if (viewer.gaveWay) {
                stopped = null
                if (comesBack) viewer.takeBack() else viewer.close()
            }
            if (!isForViewer) return@launch
            when (end) {
                SiloCastChannelOutcome.Playing -> next = Next.Remote
                is SiloCastChannelOutcome.Refused -> next = end.why?.let(Next::Say)
                is SiloCastChannelOutcome.Lost -> next = end.why?.let(Next::Say)
                else -> Unit
            }
        }
    }

    /** The channel that stopped here is still the one on the screen, and its viewer still there. */
    private suspend fun isStoppedForViewer(): Boolean {
        val (viewing, play) = stopped ?: return false
        return silocast.isOfTheViewerHere(play) && viewer.viewing === viewing
    }

    private companion object {
        /** How long the server may take to answer a stop, as on a TV. */
        const val STOP_TIMEOUT_MS = 15_000L
    }
}
