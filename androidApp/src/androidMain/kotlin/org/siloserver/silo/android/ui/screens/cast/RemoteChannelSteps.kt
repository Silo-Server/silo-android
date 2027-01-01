package org.siloserver.silo.android.ui.screens.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.livetv.TvChannel

/**
 * Channel up and down on the remote, through this phone's own lineup. Quick presses add up, and the TV is asked
 * only for the channel they rest on.
 */
internal class RemoteChannelSteps(
    private val scope: CoroutineScope,
    private val store: LiveTvStore,
    private val controller: SiloCastController,
) {
    private var stepping: Job? = null
    private var tuning: Job? = null

    /** Where the presses have come to, until the TV is asked for it. */
    private var reached: TvChannel? = null

    fun step(by: Int) {
        tuning?.cancel()
        val earlier = stepping
        stepping = scope.launch {
            earlier?.join()
            val from = reached?.id ?: controller.state.value.channelId ?: return@launch
            val next = store.channelBeside(from, by) ?: return@launch
            reached = next
            tuning?.cancel()
            tuning = scope.launch {
                delay(REST_MS)
                reached = null
                controller.launchChannelOnConnectedTarget(next)
            }
        }
    }

    private companion object {
        const val REST_MS = 350L
    }
}
