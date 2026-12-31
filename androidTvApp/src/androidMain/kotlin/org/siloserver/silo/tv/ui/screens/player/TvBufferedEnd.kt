package org.siloserver.silo.tv.ui.screens.player

/**
 * Where the buffered part of the timeline ends. After a skip the player starts
 * counting anew, though what it had loaded is mostly still there, and the bar
 * would lose its gray part and grow it back with each press. So the end stays
 * where it was for a moment. It goes at once for a jump past it, or so far back
 * that what played there is likely gone. Apple TV's `bufferedAhead`.
 */
internal class TvBufferedEnd {
    private var end = 0.0
    private var from = 0.0
    private var droppedAt: Long? = null

    /** [reported] is what the player says now, for a viewer at [position]. All in seconds of the title. */
    fun shown(reported: Double, position: Double, nowMs: Long): Double {
        if (reported < end) {
            val since = droppedAt ?: nowMs.also { droppedAt = it }
            if (position < end && position >= from - BACK_SECONDS && nowMs - since < HOLD_MS) return end
        }
        end = reported
        from = position
        droppedAt = null
        return end
    }

    private companion object {
        const val BACK_SECONDS = 60.0
        const val HOLD_MS = 10_000L
    }
}
