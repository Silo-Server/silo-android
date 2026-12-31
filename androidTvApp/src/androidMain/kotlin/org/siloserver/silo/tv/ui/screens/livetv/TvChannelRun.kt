package org.siloserver.silo.tv.ui.screens.livetv

import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.tv.ui.screens.player.TvSeekRateLadder

/**
 * A held Left or Right over the bare picture. It runs along the channel until OK, and more presses change
 * its speed. Apple TV's `LiveTVScrubber`, and its hold seek for a scheduled channel.
 */
@Stable
internal class TvChannelRun(
    private val scope: CoroutineScope,
    private val span: () -> LiveSpan?,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    /** Forward or back at this speed. 0 while nothing runs. */
    var rate by mutableIntStateOf(0)
        private set

    /** Where it is, on the player's time line. */
    var at by mutableDoubleStateOf(0.0)
        private set
    private var ticks: Job? = null
    private var ramp: Job? = null

    val isRunning: Boolean get() = rate != 0

    /** [speedsUp] climbs by itself for a while, as over a film. */
    fun start(forward: Boolean, speedsUp: Boolean) {
        val from = span() ?: return
        // Held again, it goes on from where it is.
        if (!isRunning) at = from.position
        rate = if (forward) TvSeekRateLadder.BASE_RATE else -TvSeekRateLadder.BASE_RATE
        ramp?.cancel()
        if (speedsUp) ramp = scope.launch {
            for (next in TvSeekRateLadder.rampRates) {
                delay(TvSeekRateLadder.RAMP_STEP_MILLIS)
                rate = if (forward) next else -next
            }
        }
        ticks?.cancel()
        ticks = scope.launch {
            var last = now()
            while (true) {
                delay(TvSeekRateLadder.TICK_MILLIS)
                val within = span() ?: break
                val time = now()
                at = within.clamped(at + TvSeekRateLadder.elapsedSeconds(rate, time - last))
                last = time
            }
            // The channel can't be rewound any more.
            stop()
        }
    }

    fun changeSpeed(forward: Boolean) {
        ramp?.cancel()
        rate = TvSeekRateLadder.bumped(rate, if (forward) 1 else -1)
    }

    fun stop() {
        rate = 0
        ramp?.cancel()
        ticks?.cancel()
    }
}
