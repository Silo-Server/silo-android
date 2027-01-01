package org.siloserver.silo.android.ui.screens.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.SiloCastPress
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.livetv.TvChannel

/**
 * Channel up and down on the remote, through this phone's own lineup. Quick presses add up, and the TV is asked
 * only for the channel they rest on. Stop, another pick, another TV and another viewer end what was pressed before.
 */
internal class RemoteChannelSteps(
    private val scope: CoroutineScope,
    private val store: LiveTvStore,
    private val controller: SiloCastController,
) {
    private var stepping: Job? = null
    private var tuning: Job? = null

    /** Where the presses have come to, until the TV is asked for it. */
    private var reached: Pair<SiloCastPress, TvChannel>? = null

    fun step(by: Int) {
        val press = controller.press() ?: return
        tuning?.cancel()
        val earlier = stepping
        stepping = scope.launch {
            earlier?.join()
            val before = reached?.takeIf { controller.stands(it.first) }?.second
            val from = before?.id ?: controller.state.value.channelId ?: return@launch
            val next = store.channelBeside(from, by) ?: return@launch
            reached = press to next
            tuning?.cancel()
            tuning = scope.launch {
                delay(REST_MS)
                reached = null
                if (controller.stands(press)) controller.launchChannelOnConnectedTarget(next, press)
            }
        }
    }

    private companion object {
        const val REST_MS = 350L
    }
}
