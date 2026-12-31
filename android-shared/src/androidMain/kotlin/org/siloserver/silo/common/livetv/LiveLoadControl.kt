package org.siloserver.silo.common.livetv

import android.os.SystemClock
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId

/**
 * A live channel that keeps stalling waits for more. A stall that begins within
 * [AGAIN_MS] of an earlier one goes on with [HOLD_MS] loaded, or [HOLD_MS] after
 * the picture stopped with what there is. The rest is Media3's own, the first
 * stall too: a source that paused once needs no more, and holding would only make
 * its one second five.
 *
 * Media3 cannot be told this by configuration: near live it cuts the amount to
 * half the distance from live, so five seconds would be three on most channels.
 * It says itself which waits are stalls: a start, a seek and a pause are none, so
 * whatever the viewer does ends the wait.
 *
 * Media3 asks on its playback thread, and [lastStallAt] is asked there.
 * [standsStillSince] and [rewinds] are for the main thread.
 */
@UnstableApi
internal class LiveLoadControl(
    private val now: () -> Long = SystemClock::elapsedRealtime,
    /** When the last stall that is over began, if this session had one. */
    private val lastStallAt: () -> Long?,
) : DefaultLoadControl() {
    /** A channel without rewind has only its newest 24 seconds, and each wait takes some of them. */
    @Volatile var rewinds = false

    /** When the picture would have run out had it not been held. Null when nothing was held since media last arrived. */
    @Volatile private var dryAtMs: Long? = null

    private var holding = false
    private var heldUpToUs = 0L
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    /**
     * What gives up on a stall that began at [fromMs] counts from here, so holding neither sets it off nor puts it
     * off: this is ahead while a held picture has something to play, and earlier than the stall when nothing came
     * during the hold before it. A pause can leave older times behind, which say nothing.
     */
    fun standsStillSince(fromMs: Long): Long = dryAtMs?.takeIf { it > fromMs - HOLD_MS } ?: fromMs

    override fun onPrepared(playerId: PlayerId) {
        super.onPrepared(playerId)
        holding = false
        dryAtMs = null
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!holding && parameters.loadedUpToUs > heldUpToUs) dryAtMs = null
        return super.shouldContinueLoading(parameters)
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        val enoughForMedia3 = super.shouldStartPlayback(parameters)
        holding = false
        if (!parameters.rebuffering) {
            dryAtMs = null
            return enoughForMedia3
        }
        val stalledAt = parameters.lastRebufferRealtimeMs
        val again = lastStallAt()?.let { stalledAt - it <= AGAIN_MS } == true
        if (!again || (!rewinds && parameters.behindEndMs() > FAR_BEHIND_MS)) return enoughForMedia3
        val at = now()
        val loadedMs = Util.usToMs(parameters.bufferedDurationUs)
        if (loadedMs >= HOLD_MS || (loadedMs >= LEAST_MS && at - stalledAt >= HOLD_MS)) return true
        if (enoughForMedia3) {
            holding = true
            if (dryAtMs == null || parameters.loadedUpToUs > heldUpToUs) {
                heldUpToUs = parameters.loadedUpToUs
                dryAtMs = at + loadedMs
            }
        }
        return false
    }

    private val LoadControl.Parameters.loadedUpToUs get() = playbackPositionUs + bufferedDurationUs

    /** By the playlist, not the clock: a device's clock can be wrong, and only what the playlist drops is lost. */
    private fun LoadControl.Parameters.behindEndMs(): Long {
        val uid = mediaPeriodId?.periodUid?.takeIf { timeline.getIndexOfPeriod(it) >= 0 } ?: return 0
        timeline.getPeriodByUid(uid, period)
        return timeline.getWindow(period.windowIndex, window).durationMs -
            Util.usToMs(period.positionInWindowUs + playbackPositionUs)
    }

    internal companion object {
        const val AGAIN_MS = 5 * 60_000L
        const val HOLD_MS = 5_000L
        const val LEAST_MS = 1_000L
        const val FAR_BEHIND_MS = 14_000L
    }
}
