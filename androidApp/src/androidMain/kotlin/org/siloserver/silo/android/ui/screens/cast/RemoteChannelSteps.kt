package org.siloserver.silo.android.ui.screens.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.SiloCastPress
import org.siloserver.silo.model.livetv.TvChannel

/**
 * Channel up and down on the remote, through this phone's own lineup. Quick presses add up, and the TV is asked
 * only for the channel they rest on. Stop, another pick, another TV and another viewer end what was pressed before.
 */
internal class RemoteChannelSteps(
    private val scope: CoroutineScope,
    /** The channel so many places from one. */
    private val channelBeside: suspend (String, Int) -> TvChannel?,
    private val controller: SiloCastController,
) {
    private var presses = 0
    private var stepping: Job? = null
    private var tuning: Job? = null

    /** Where the presses have come to, until the TV is asked for it. */
    private var reached: Pair<SiloCastPress, TvChannel>? = null

    fun step(by: Int) {
        val press = controller.press() ?: return
        val count = ++presses
        tuning?.cancel()
        val earlier = stepping
        stepping = scope.launch {
            earlier?.join()
            val before = reached?.takeIf { controller.stands(it.first) }?.second
            val from = before?.id ?: controller.state.value.channelId
            from?.let { channelBeside(it, by) }?.let { reached = press to it }
            // A later press goes on from here.
            if (count == presses) tuning = scope.launch { tuneWhenAtRest() }
        }
    }

    private suspend fun tuneWhenAtRest() {
        delay(REST_MS)
        val (press, channel) = reached ?: return
        reached = null
        if (controller.stands(press)) controller.launchChannelOnConnectedTarget(channel, press)
    }

    private companion object {
        const val REST_MS = 350L
    }
}
