package org.siloserver.silo.common.downloads

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A local choice shared by all servers, accounts and profiles. */
class DownloadStorageLimit(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("download-storage", Context.MODE_PRIVATE)
    var gigabytes: Int
        get() = prefs.getInt("limitGB", 0).coerceIn(0, 1000)
        set(value) { prefs.edit().putInt("limitGB", value.coerceIn(0, 1000)).apply() }

    internal val bytes get() = gigabytes * 1_073_741_824L

    companion object {
        private val waitingIds = MutableStateFlow(emptySet<String>())
        val waiting = waitingIds.asStateFlow()

        /** Episodes that don't fit under their series' own limit; [SeriesMonitors] decides which. */
        internal val waitingForSeries = MutableStateFlow(emptySet<String>())

        internal fun markWaiting(id: String, blocked: Boolean) {
            waitingIds.update { if (blocked) it + id else it - id }
        }
    }
}

/**
 * The storage scan includes partial files. Reserve only the remaining bytes
 * of concurrent workers, including transfers that resumed from a Range request.
 * All workers run in the application process. Never hold the lock over network IO.
 */
internal class DownloadBudget {
    private val reservations = mutableSetOf<Transfer>()

    inner class Transfer : AutoCloseable {
        private var approved = 0L
        private var checkedLimit = -1L
        @Volatile private var written = 0L

        fun allows(limit: Long, total: Long, alreadyWritten: Long, next: Int, used: () -> Long): Boolean {
            if (limit == 0L && checkedLimit <= 0L) return true
            if (checkedLimit == limit && approved - alreadyWritten >= next) return true
            synchronized(reservations) {
                reservations.remove(this)
                checkedLimit = -1
                if (limit == 0L) return true
                // Read the outstanding commitments before scanning. Bytes written
                // during the scan can only make this estimate more conservative.
                var available = limit
                for (other in reservations) {
                    available -= (other.approved - other.written).coerceAtLeast(0)
                    if (available < 0) return false
                }
                available -= used()
                val required = maxOf(total - alreadyWritten, next.toLong())
                if (required > available) return false
                // For chunked responses, reserve a window and renew before crossing it.
                val allowance = if (total > 0) required else minOf(available, maxOf(required, 32L * 1024 * 1024))
                approved = alreadyWritten + allowance
                written = alreadyWritten
                checkedLimit = limit
                reservations.add(this)
                return true
            }
        }

        fun didWrite(bytes: Long) { written = bytes }

        override fun close() {
            synchronized(reservations) { reservations.remove(this) }
        }
    }
}
