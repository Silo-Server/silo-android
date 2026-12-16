package org.siloserver.silo.tv.cast

/** Called under the receiver lock. A disconnected phone may miss the TV's goodbye. */
internal class TvControlHandBack(private val nowMs: () -> Long) {
    var generation = 0L
        private set

    private val lostAt = mutableMapOf<String, Long>()
    private val refusedAt = mutableMapOf<String, Long>()

    fun lost(deviceId: String) {
        val now = prune()
        if (deviceId.isNotBlank()) lostAt[deviceId] = now
    }

    fun takeControl(active: List<String>) {
        generation++
        val now = prune()
        for (id in lostAt.keys + active) {
            if (id.isNotBlank()) refusedAt[id] = now
        }
        lostAt.clear()
    }

    fun reject(deviceId: String, passive: Boolean, acceptedAt: Long): Boolean {
        prune()
        if (passive) return false
        lostAt.remove(deviceId)
        // A retry and a deliberate reopen look identical on the wire. Refuse
        // only once so the viewer can immediately reconnect on a second try.
        return refusedAt.remove(deviceId) != null || acceptedAt != generation
    }

    fun reset() {
        lostAt.clear()
        refusedAt.clear()
    }

    private fun prune(): Long {
        val now = nowMs()
        lostAt.values.removeAll { now - it >= WINDOW_MS }
        refusedAt.values.removeAll { now - it >= WINDOW_MS }
        return now
    }

    private companion object {
        const val WINDOW_MS = 20_000L
    }
}
