package org.siloserver.silo.common.downloads

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.managedDownloadAuth
import java.util.concurrent.TimeUnit

/**
 * Keeps saved subtitle sidecars in step with the server's timing corrections.
 *
 * A completed video download keeps the subtitle sidecars it fetched when it
 * finished. When the server later retimes one of its subtitles, stored or a
 * file next to the media (an automatic or manual sync, or a timing set or
 * reset), the download's manifest lists that subtitle at a new `revision`;
 * this worker re-fetches those sidecars and replaces the saved copies, so the
 * next offline playback uses the corrected timing. The same manifest updates
 * the skip markers, which downloads made by older versions were saved without.
 *
 * It runs periodically while the device has a network, for the downloads of
 * the login and profile that are active when it fires, like
 * [DownloadSubscriptionWorker]. Every failure is left for the next run.
 */
class OfflineSubtitleRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
    private val metadataStore: DownloadMetadataStore,
    storage: DownloadStorage,
    httpClient: HttpClient,
    private val authorities: DurableLoginAuthorityProvider,
    private val transitions: IdentityTransitionBarrier,
    private val gate: ApiV2Gate,
) : CoroutineWorker(appContext, params) {

    private val fetcher = OfflineTrackAssetFetcher(httpClient, storage)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) { refresh() }

    private suspend fun refresh(): Result {
        // A server this client must not speak v2 to is left alone until the next period.
        if (gate.blocked() != null) return Result.success()
        val authority = authorities.snapshotDurableLoginAuthority() ?: return Result.success()
        val scope = authority.scope
        val profileId = scope.profileId ?: return Result.success()
        val accountId = scope.accountId.orEmpty()
        for (sidecar in metadataStore.listSidecars(scope.serverId, accountId, profileId)) {
            if (sidecar.record.statusEnum() != DownloadStatus.Completed) continue
            val tracks = sidecar.offlineTracks ?: continue
            val downloadId = sidecar.record.id
            val fileId = sidecar.record.mediaFileId
            val staged = try {
                fetcher.stageSubtitleRefresh(downloadId, fileId, tracks) { managedDownloadAuth(scope) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "subtitle refresh failed id=$downloadId", e)
                null
            } ?: continue
            try {
                // Read before the identity lock: sign-out holds the login's lock
                // while it waits for the identity lock, so reading the login
                // inside it could stop both for good. The generation check below
                // still refuses a login that changes after this.
                if (authorities.snapshotDurableLoginAuthority() != authority) return Result.success()
                // Replace the saved files and record their revisions only while
                // the owner and the download are the ones the refresh read: a
                // replaced or deleted download keeps whatever it has now. The
                // slot lock keeps a capture or a delete from landing between
                // the check and the writes, and the conditional update keeps a
                // replacement download enqueued meanwhile from being overwritten.
                DownloadSlotLocks.of(scope.serverId, accountId, profileId, fileId).withLock {
                    transitions.withCurrentGeneration(scope.identityGeneration) {
                        metadataStore.updateSidecarIf(
                            scope.serverId,
                            accountId,
                            profileId,
                            fileId,
                            matches = { it.record.id == downloadId && it.offlineTracks == tracks },
                        ) { current ->
                            staged.publish()?.let { refreshed ->
                                current.copy(offlineTracks = refreshed, updatedAtMs = System.currentTimeMillis())
                            }
                        }
                    }
                }
            } finally {
                staged.discard()
            }
        }
        return Result.success()
    }

    companion object {
        private const val TAG = "OfflineSubtitleRefresh"
        private const val PERIODIC_UNIQUE_NAME = "offline-subtitle-refresh-periodic"
        private const val PERIODIC_INTERVAL_HOURS = 12L

        fun enqueuePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<OfflineSubtitleRefreshWorker>(
                PERIODIC_INTERVAL_HOURS, TimeUnit.HOURS,
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
