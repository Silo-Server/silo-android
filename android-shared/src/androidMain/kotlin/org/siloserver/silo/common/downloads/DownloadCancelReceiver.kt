package org.siloserver.silo.common.downloads

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.Koin
import org.koin.core.context.GlobalContext
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.network.ApiResult

/**
 * Cancel in a download's notification. It ends the download as Cancel in the app
 * does: with only its job gone, a monitored episode would start again at the next sync.
 */
class DownloadCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val downloadId = intent.action ?: return
        val koin = GlobalContext.getOrNull() ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            val removal = launch { remove(context, koin, downloadId) }
            // A slow server can take longer to answer than a receiver may run.
            withTimeoutOrNull(RECEIVER_LIMIT_MS) { removal.join() }
            pending.finish()
        }
    }

    private suspend fun remove(context: Context, koin: Koin, downloadId: String) {
        try {
            // Leaves the report of a finished file alone: its job can still be saving subtitles.
            DownloadWorker.cancelTransferAndAwait(context, downloadId)
            val saved = koin.get<DownloadMetadataStore>().locateSidecar(downloadId) ?: return
            if (saved.sidecar.record.statusEnum() == DownloadStatus.Completed) return
            // Refused when another profile is in use by now: the owner's row stays, without its job.
            val removed = koin.get<DownloadEnqueuer>().delete(
                downloadId, saved.sidecar.record.mediaFileId,
                DownloadEnqueuer.CancelScope(serverId = saved.serverId, profileId = saved.profileId, accountId = saved.accountId),
            )
            if (removed is ApiResult.Error) Log.w(TAG, "a download wasn't removed: ${removed.error}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "a download wasn't removed", e)
        }
    }

    companion object {
        private const val TAG = "DownloadCancel"
        private const val RECEIVER_LIMIT_MS = 9_000L

        fun intent(context: Context, downloadId: String): PendingIntent = PendingIntent.getBroadcast(
            context, 0, Intent(context, DownloadCancelReceiver::class.java).setAction(downloadId), PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
