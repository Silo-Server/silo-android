package org.siloserver.silo.android.cast

/** Connection-local feedback. Called under the controller's state lock. */
internal class RemoteControlFeedback {
    private var lastRevision: Long? = null
    private var action: String? = null
    private var actionAt = 0L
    private var requestedDelay: Int? = null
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
        requestedDelay = value
        delayAt = now
    }

    fun rejectDelay() { requestedDelay = null }

    fun delay(reported: Int?, now: Long): Int? {
        if (reported == requestedDelay || now - delayAt >= 2_000L) rejectDelay()
        return requestedDelay ?: reported
    }

    fun reset(transportChanged: Boolean = true) {
        if (transportChanged) lastRevision = null
        rejectAction()
        rejectDelay()
    }
}
