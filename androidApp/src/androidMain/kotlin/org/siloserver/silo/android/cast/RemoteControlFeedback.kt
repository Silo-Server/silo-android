package org.siloserver.silo.android.cast

/** Connection-local feedback. Called under the controller's state lock. */
internal class RemoteControlFeedback {
    private var lastRevision: Long? = null
    private var action: String? = null
    private var actionAt = 0L
    private val requestedDelays = ArrayDeque<Int>()
    private var delayAt = 0L

    fun accept(revision: Long?): Boolean {
        if (revision == null) return true
        if (revision <= (lastRevision ?: Long.MIN_VALUE)) return false
        lastRevision = revision
        return true
    }

    fun beginAction(id: String, now: Long): Boolean {
        if (action == id && now - actionAt < 2_000L) return false
        action = id
        actionAt = now
        return true
    }

    fun rejectAction() { action = null }

    fun requestDelay(value: Int, now: Long) {
        if (requestedDelays.size >= 64) requestedDelays.removeFirst()
        requestedDelays.addLast(value)
        delayAt = now
    }

    fun rejectDelay() { requestedDelays.clear() }

    fun delay(reported: Int?, now: Long): Int? {
        // A stale zero may arrive after +50, Reset and before either echo.
        // Only the oldest outstanding write may be acknowledged by this frame.
        if (now - delayAt >= 2_000L) rejectDelay()
        if (reported != null && requestedDelays.firstOrNull() == reported) requestedDelays.removeFirst()
        return requestedDelays.lastOrNull() ?: reported
    }

    fun reset(transportChanged: Boolean = true) {
        if (transportChanged) lastRevision = null
        rejectAction()
        rejectDelay()
    }
}
