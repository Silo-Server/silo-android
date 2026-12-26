package org.siloserver.silo.common.downloads

/**
 * How fast each running transfer is, averaged over the last seconds so the
 * number can be read. A transfer whose bytes stopped arriving has no rate.
 */
class DownloadTransferRates {
    private class Sample(val atMs: Long, val bytes: Long)

    private val samples = mutableMapOf<String, ArrayDeque<Sample>>()

    /** [bytes] is everything the transfer has saved so far, not what is new. */
    @Synchronized
    fun record(downloadId: String, bytes: Long, nowMs: Long) {
        val window = samples.getOrPut(downloadId) { ArrayDeque() }
        window.lastOrNull()?.let { last ->
            // Every running transfer's news records them all: unchanged bytes must not keep a stalled one's speed alive.
            if (bytes == last.bytes) return
            // Started over.
            if (bytes < last.bytes) window.clear()
        }
        window.addLast(Sample(nowMs, bytes))
        while (nowMs - window.first().atMs > WINDOW_MS) window.removeFirst()
    }

    @Synchronized
    fun bytesPerSecond(downloadId: String, nowMs: Long): Long {
        val window = samples[downloadId] ?: return 0
        val first = window.first()
        val last = window.last()
        val spanMs = last.atMs - first.atMs
        if (nowMs - last.atMs > STALLED_MS || spanMs < MIN_SPAN_MS) return 0
        return (last.bytes - first.bytes) * 1000 / spanMs
    }

    private companion object {
        const val WINDOW_MS = 5_000L
        const val MIN_SPAN_MS = 1_000L
        const val STALLED_MS = 3_000L
    }
}
