package org.siloserver.silo.android.ui.screens.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.model.livetv.TvChannel

/**
 * Channel up and down for other screens, through this phone's own lineup. Quick presses add up, and the screens are
 * asked only for the channel they rest on. A press counts for what it was made for, [P], and for nothing after that.
 */
internal class RemoteChannelSteps<P : Any>(
    private val scope: CoroutineScope,
    /** The channel so many places from one. */
    private val channelBeside: suspend (String, Int) -> TvChannel?,
    /** What a press now is for. Null when there is nothing. */
    private val press: () -> P?,
    private val stands: suspend (P) -> Boolean,
    /** The channel that plays, or comes next. */
    private val current: () -> String?,
    private val tune: (TvChannel, P) -> Unit,
) {
    private var presses = 0
    private var stepping: Job? = null
    private var tuning: Job? = null

    /** Where the presses have come to, until the screens are asked for it. */
    private var reached: Pair<P, TvChannel>? = null

    fun step(by: Int) {
        val press = press() ?: return
        val count = ++presses
        tuning?.cancel()
        val earlier = stepping
        stepping = scope.launch {
            earlier?.join()
            val before = reached?.takeIf { stands(it.first) }?.second
            val from = before?.id ?: current()
            from?.let { channelBeside(it, by) }?.let { reached = press to it }
            // A later press goes on from here.
            if (count == presses) tuning = scope.launch { tuneWhenAtRest() }
        }
    }

    private suspend fun tuneWhenAtRest() {
        delay(REST_MS)
        val (press, channel) = reached ?: return
        reached = null
        if (stands(press)) tune(channel, press)
    }

    private companion object {
        const val REST_MS = 350L
    }
}
