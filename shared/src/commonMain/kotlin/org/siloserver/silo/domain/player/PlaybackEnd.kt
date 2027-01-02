package org.siloserver.silo.domain.player

import org.siloserver.silo.model.playback.PlaybackDelivery
import kotlin.math.abs

/**
 * Tells the end of a title from a stream or file that stops before it, by the
 * rule iOS and tvOS use. A short file reports its own short length, so compare
 * with the length the server or the download's record gives. Stopping in the end
 * credits finishes a title, as it does for its saved progress.
 */
class PlaybackEnd {
    enum class Outcome {
        /** The title is over, or its length isn't known. */
        FINISHED,

        /** The stream stopped early: open it again there. */
        REOPEN,

        /** There is no more to play, although the title is longer. */
        STOPPED_EARLY,
    }

    private var reopenedAt: Double? = null

    /** What playback that ended at [position] means. [canReopen]: opening it again there can go on past it. */
    fun outcome(position: Double, duration: Double, endCreditsStart: Double?, canReopen: Boolean): Outcome {
        val early = duration > 0 && duration - position > TAIL_SECONDS && position < duration * PLAYED_SHARE &&
            (endCreditsStart == null || position < endCreditsStart)
        if (!early) return Outcome.FINISHED
        // Ending again where it was reopened, it has nothing after that.
        val endedHereBefore = reopenedAt?.let { abs(position - it) <= SAME_PLACE_SECONDS } == true
        if (!canReopen || endedHereBefore) return Outcome.STOPPED_EARLY
        reopenedAt = position
        return Outcome.REOPEN
    }

    /** Another load. */
    fun reset() {
        reopenedAt = null
    }

    private companion object {
        const val TAIL_SECONDS = 8.0
        const val PLAYED_SHARE = 0.985
        const val SAME_PLACE_SECONDS = 2.0
    }
}

/** A stream the server makes as it plays, unlike the original file. Opening it again can go on past its end. */
fun PlaybackDelivery?.isMadeByServer(): Boolean =
    this == PlaybackDelivery.SERVER_REMUX_HLS || this == PlaybackDelivery.SERVER_REMUX_PROGRESSIVE ||
        this == PlaybackDelivery.SERVER_TRANSCODE_HLS
