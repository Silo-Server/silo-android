package org.siloserver.silo.common.player

/**
 * The phone and TV players' rule for a replan the server answers
 * `replacement_required` (a replayed decision the device may no longer
 * use): the session stops and a new attempt starts where it was, once per
 * failure. A new attempt that fails the same way before it plays shows the
 * error; once one has played, a later failure gets its own restart.
 * Main thread only.
 */
class ReplacementRestartGate {
    private var restarted: String? = null

    /** Whether [contentId]'s `replacement_required` may start a new attempt; takes that restart when it may. */
    fun take(contentId: String): Boolean {
        if (restarted == contentId) return false
        restarted = contentId
        return true
    }

    /** The video played (its first frame): a later failure gets its own restart. */
    fun played() {
        restarted = null
    }
}
