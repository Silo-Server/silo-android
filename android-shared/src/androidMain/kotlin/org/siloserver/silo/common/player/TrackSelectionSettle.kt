package org.siloserver.silo.common.player

import android.os.SystemClock

/**
 * Paces the player screens' track-selection presets effect.
 *
 * A reselection seeks the current media period, and while an audio route
 * change rebuilds the sink there is none, so a change to the route or another
 * selection input waits [settleMs] for the reports to stop. A playback speed
 * change moves no route and applies at once, but it still waits out a settle
 * that another change started: the effect restarts on every key change, and
 * the restart must not cut that wait short.
 */
class TrackSelectionSettle(
    private val settleMs: Long,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private var settledAtMs = 0L
    private var lastRouteInputs: Any? = null

    /**
     * How long to wait before applying presets. [routeInputs] holds every key
     * of the effect except the speed requirement. Until presets have been
     * [applied] once, nothing waits, because startup track selection must not
     * be deferred.
     */
    fun waitMs(routeInputs: Any, applied: Boolean): Long {
        val now = nowMs()
        if (applied && routeInputs != lastRouteInputs) settledAtMs = now + settleMs
        lastRouteInputs = routeInputs
        return (settledAtMs - now).coerceAtLeast(0L)
    }
}
