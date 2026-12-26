package org.siloserver.silo.common.downloads

import org.siloserver.silo.common.R
import org.siloserver.silo.network.localroute.stayOnSavedAddress
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.siloserver.silo.common.diagnostics.DiagnosticsDownloadLogger
import org.siloserver.silo.common.i18n.AppLocales
import org.siloserver.silo.common.settings.PlayerSettingsStore
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadStatusEvent
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.network.*
import org.siloserver.silo.network.apiv2.managedDownloadAuth
import io.ktor.http.encodeURLPathPart
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.date
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URLDecoder
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.siloserver.silo.common.i18n.LocaleFormat

internal fun DownloadRecord.withWorkerStatus(
    status: String,
    bytesSent: Long? = null,
    fileSize: Long? = null,
): DownloadRecord = copy(
    status = status,
    bytesSent = bytesSent ?: this.bytesSent,
    fileSize = fileSize ?: this.fileSize,
)

/**
 * Streams `GET /api/v2/downloads/{id}/file` to the local
 * `<serverId>/acct-<accountId>/<profileId>/<fileId>/<original-name>`
 * location via [DownloadStorage], reporting progress to WorkManager at
 * most every ~200ms; the foreground notification is rebuilt only when
 * the integer percent actually changes.
 *
 * Constructed by Koin's [org.koin.androidx.workmanager.factory.KoinWorkerFactory]
 * — see the `worker { ... }` registration in `androidModule`.
 *
 * **Failure handling.** On a transient IO error we return [Result.retry] so
 * WorkManager schedules a fresh attempt; the partial bytes on disk are
 * retained with its validator so the next attempt can resume safely.
 */
class DownloadWorker(
    private val appContext: Context,
    params: androidx.work.WorkerParameters,
    private val repository: DownloadsRepository,
    private val storage: DownloadStorage,
    private val metadataStore: DownloadMetadataStore,
    private val httpClient: HttpClient,
    // Scope guard for the in-memory UI pushes: `repository` only mirrors the
    // ACTIVE scope's records, and record lookup is by mediaFileId alone — a
    // worker running for a background scope with a colliding fileId would
    // paint progress/Failed onto the wrong scope's card. Null = legacy call
    // sites keep the old (unguarded) behavior.
    private val activeScope: (suspend () -> Pair<String?, String?>)? = null,
    private val activeAccount: (suspend () -> String?)? = null,
    private val authorities: DurableLoginAuthorityProvider? = null,
    private val transitions: IdentityTransitionBarrier? = null,
    private val devices: DeviceMetadataProvider? = null,
    private val gate: org.siloserver.silo.network.apiv2.ApiV2Gate,
    private val settings: PlayerSettingsStore,
    /** Whether a notification may name this owner's downloads ([mayNameDownloads]). */
    private val mayName: (DownloadEnqueuer.CancelScope) -> Boolean = { false },
    /** Tells its owner that a download finished, or why it failed. */
    private val onEnded: (DownloadEnqueuer.CancelScope, DownloadSidecar, DownloadFailure?) -> Unit = { _, _, _ -> },
) : CoroutineWorker(appContext, params) {

    /**
     * Context for notification text. The application context keeps the
     * device language before Android 13 and skips the English stand-in for a
     * language without a catalog (D64); [AppLocales.wrap] applies both, as
     * the activities do.
     */
    private val text: Context by lazy { AppLocales.wrap(appContext) }

    private var transferAuthority: DurableLoginAuthority? = null

    /**
     * The account the download is filed under (its Room row and files), read
     * from the work input. Work queued before accounts existed has none; its
     * row belongs to whichever account adopted the server's old data.
     */
    private var accountId: String = ""
    private val offlineTrackFetcher = OfflineTrackAssetFetcher(httpClient, storage)
    private suspend fun requireOwner() {
        if (authorities != null && (transferAuthority == null || transferAuthority != authorities.snapshotDurableLoginAuthority() || inputData.getString(KEY_DEVICE_ID) != devices?.current()?.id)) throw DownloadOwnerChanged()
    }
    private suspend fun <T : Any> ownedWrite(block: suspend () -> T): T {
        requireOwner()
        val authority = transferAuthority ?: return block()
        return transitions?.withCurrentGeneration(authority.scope.identityGeneration) { block() } ?: throw DownloadOwnerChanged()
    }

    /**
     * Runs [transfer], and ends it like a lost connection once the owner allows
     * Wi-Fi only. WorkManager holds a run to the rule it started with, so only
     * one that started on any network has to watch the setting. The next run
     * waits for Wi-Fi: [updateNetworkRule] gives the job its new rule.
     */
    private suspend fun untilWifiOnly(transfer: suspend () -> Result): Result {
        // A job queued by an older version doesn't say, and keeps its rule.
        if (inputData.getBoolean(KEY_WIFI_ONLY, true)) return transfer()
        val wifiOnly = settings.downloadsWifiOnlyFlow
        fun stop(): Nothing = throw IOException("waiting for Wi-Fi")
        if (wifiOnly.first()) stop()
        return coroutineScope {
            val watch = launch {
                wifiOnly.first { it }
                stop()
            }
            transfer().also { watch.cancel() }
        }
    }

    private suspend fun uiPushAllowed(serverId: String, profileId: String): Boolean {
        if (authorities != null && transferAuthority != authorities.snapshotDurableLoginAuthority()) return false
        // Another account of this server may share the profile id.
        val account = activeAccount
        if (account != null && runCatching { account() }.getOrNull().orEmpty() != accountId) return false
        val scope = activeScope ?: return true
        // Resolving the active scope must never abort an otherwise-healthy
        // download — this is called inside doWork()'s own catch block, where a
        // throw would escape uncaught. A failure means "can't confirm this is
        // the active scope", so skip the UI push (safe: the record just isn't
        // repainted; the download itself is unaffected).
        val (activeServer, activeProfile) = runCatching { scope() }.getOrNull() ?: return false
        return activeServer == serverId && activeProfile == profileId
    }

    /**
     * Before Android 12, WorkManager runs expedited work as a foreground service and asks
     * for its notification before [doWork]. [enqueue] no longer expedites there, but a
     * request an older build queued still does; CoroutineWorker's default throws.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo = buildForegroundInfo(
        inputData.getString(KEY_DOWNLOAD_ID).orEmpty(),
        progress = 0,
        indeterminate = true,
    )

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val downloadId = inputData.getString(KEY_DOWNLOAD_ID)
            ?: return@withContext Result.failure()
        val fileId = inputData.getInt(KEY_FILE_ID, -1)
        val serverId = inputData.getString(KEY_SERVER_ID)
            ?: return@withContext Result.failure()
        val profileId = inputData.getString(KEY_PROFILE_ID)
            ?: return@withContext Result.failure()
        // Work queued before accounts existed names none: it belongs to the
        // server's adopting account once the startup adoption pass has run
        // (until then the marker may not exist yet). Unadopted rows stay ''.
        // A pass still running means adoption may be moving this job's row:
        // retry rather than file the download under the empty account.
        accountId = inputData.getString(KEY_ACCOUNT_ID)
            ?: run {
                if (!AccountDataAdoption.awaitFirstPassFinished()) return@withContext Result.retry()
                storage.legacyFilesOwner(serverId).orEmpty()
            }
        val fileName = inputData.getString(KEY_FILE_NAME)
        val container = inputData.getString(KEY_CONTAINER)
        val mediaType = inputData.getString(KEY_MEDIA_TYPE)
        if (fileId < 0) return@withContext Result.failure()
        if (authorities != null) {
            val captured = authorities.snapshotDurableLoginAuthority() ?: return@withContext Result.retry()
            if (!downloadWorkMatchesOwner(inputData.getString(KEY_LOGIN_ID), inputData.getString(KEY_ORIGIN),
                inputData.getString(KEY_DEVICE_ID), serverId, profileId, captured, devices?.current()?.id,
                accountId = inputData.getString(KEY_ACCOUNT_ID))) {
                val settled = failForItsOwner(downloadId, serverId, profileId, fileId, captured)
                return@withContext if (settled) Result.failure() else Result.retry()
            }
            transferAuthority = captured
        }
        if (gate.blocked() != null) return@withContext Result.retry()
        val lifetimeLease = DownloadWorkerLifetime.acquire(downloadId)
            ?: return@withContext Result.failure()

        val budget = deviceBudget.Transfer()
        try {
        Log.i(TAG, "doWork start id=$downloadId fileId=$fileId title=${inputData.getString(KEY_DISPLAY_TITLE)}")
        DiagnosticsDownloadLogger.event("download started")
        promoteToForeground {
            setForeground(buildForegroundInfo(downloadId, progress = 0, indeterminate = true))
        }

        val limit = DownloadStorageLimit(appContext)
        fun checkSpace(total: Long, written: Long, next: Int) {
            val fits = budget.allows(limit.bytes, total, written, next) {
                try {
                    storage.totalBytesUsed()
                } catch (e: RuntimeException) {
                    // An unavailable media provider must not trigger permanent failure cleanup.
                    throw IOException("Unable to measure download storage", e)
                }
            }
            if (!fits) throw StorageLimitReached()
        }
        var activeUri: String? = null
        // Capture can outlive media publication. A stop then preserves the
        // completed file and its queued completion report.
        var mediaPublished = false

        try { untilWifiOnly {
            var existing = runCatching { metadataStore.readSidecar(serverId, accountId, profileId, fileId) }.getOrNull()
            // The process ended between saving the pause and stopping this job. Ask again
            // under the lock: a resume holds it from before its job is saved until the
            // pause is cleared.
            if (existing.isPaused(downloadId) &&
                ownedWrite { metadataStore.readSidecar(serverId, accountId, profileId, fileId).isPaused(downloadId) }
            ) return@untilWifiOnly Result.failure()
            // A stopped capture resumes from the completed local file, including
            // legacy rows whose original transfer revision is unknown.
            if (existing != null && existing.record.id == downloadId &&
                existing.record.statusEnum() == DownloadStatus.Completed &&
                storage.locateLocalMedia(serverId, accountId, profileId, fileId) != null
            ) {
                mediaPublished = true
                requireOwner()
                // Publication and status enqueue are separate durable writes.
                // Recover a stop between them using the revision of these bytes.
                reportStatus(
                    downloadId, DownloadStatus.Completed,
                    maxOf(System.currentTimeMillis(), existing.updatedAtMs + 1),
                    existing.record.revision?.takeIf { it > 0 }, serverId, profileId,
                )
                if (existing.offlineTracks == null) {
                    captureOfflineTracks(downloadId, serverId, profileId, fileId, mediaType)
                }
                notifyEnded(downloadId, serverId, profileId, fileId, failure = null)
                return@untilWifiOnly Result.success()
            }
            // Old WorkManager jobs have no revision input. Resolve it as their owner
            // and save it in Room so another attempt does not depend on a UI cache.
            val revision = inputData.getInt(KEY_REVISION, 0).takeIf { it > 0 }
                ?: existing?.record?.takeIf { it.id == downloadId }?.revision?.takeIf { it > 0 }
                ?: when (val result = repository.resolveTransferRecord(downloadId, fileId, transferAuthority)) {
                    is ApiResult.Success -> {
                        val row = result.data
                        val sidecar = existing?.takeIf { it.record.id == downloadId }
                            ?: return@untilWifiOnly Result.failure()
                        // Unversioned partial bytes cannot prove which registry target
                        // they came from. Start fresh before adopting this revision.
                        val restarted = sidecar.copy(
                            record = row.withWorkerStatus(
                                if (row.statusEnum() == DownloadStatus.Preparing) row.status else DownloadStatus.Ready.wire,
                                bytesSent = 0,
                            ),
                            localUri = null,
                            resumeValidator = null,
                        )
                        ownedWrite {
                            storage.delete(serverId, accountId, profileId, fileId)
                            metadataStore.writeSidecar(serverId, accountId, profileId, restarted)
                            true
                        }
                        existing = restarted
                        checkNotNull(row.revision)
                    }
                    is ApiResult.NetworkError -> return@untilWifiOnly Result.retry()
                    is ApiResult.Error -> return@untilWifiOnly endOrRetry(
                        downloadEntryState(result), downloadId, serverId, profileId, fileId, activeUri,
                    )
                }
            var transferStartedAtMs = 0L
            // Resume state (survives process death + WorkManager retries): the partial's
            // uri + the validator captured at download start. Resume offset is the REAL
            // on-disk size (fd stat), never the metadata SIZE column (stale while pending).
            val resumeUri = existing?.localUri
            val resumeFrom = resumeUri?.let { storage.partialSize(it) } ?: 0L
            val resumeValidator = existing?.resumeValidator
            // Resume ONLY with a validator: an unvalidated Range append would silently
            // corrupt the file if the source changed (the server can't tell us). No
            // validator → behave as a fresh download (no Range header).
            val canResume = existing?.record?.let { it.id == downloadId && it.revision == revision } == true &&
                resumeFrom > 0 && resumeUri != null && !resumeValidator.isNullOrBlank()

            // What the server's clock showed when this device had been up for so long.
            var serverClock: Pair<Long, Long>? = null
            requireOwner()
            httpClient.prepareGet("/api/v2/downloads/${downloadId.encodeURLPathPart()}/file") {
                transferAuthority?.let { managedDownloadAuth(it.scope) }
                // Downloads stay on the saved address: a transfer outlives the
                // network it started on.
                stayOnSavedAddress()
                // Streaming download: drop the global 60s TOTAL-request timeout (it
                // guillotines large files mid-transfer) and keep only a socket/idle
                // timeout so a genuinely stalled connection still fails → retry.
                timeout {
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    socketTimeoutMillis = IDLE_TIMEOUT_MS
                }
                // Byte ranges index the identity-coded entity; refuse transfer
                // re-encoding so written bytes line up with requested offsets.
                header(HttpHeaders.AcceptEncoding, "identity")
                if (canResume) {
                    header(HttpHeaders.Range, "bytes=$resumeFrom-")
                    // If-Range: server returns 206 only if the source is unchanged;
                    // a changed file yields a 200 (full) → we restart cleanly.
                    header(HttpHeaders.IfRange, resumeValidator!!)
                }
            }.execute { response ->
                requireOwner()
                serverClock = runCatching { response.date() }.getOrNull()?.let { it.time to SystemClock.elapsedRealtime() }
                // 416 = the server's file has nothing after our last byte.
                if (canResume && response.status == HttpStatusCode.RequestedRangeNotSatisfiable) {
                    // If it has the size of ours, ours is complete and only has to be
                    // published: for a changed file, If-Range gets a 200 instead.
                    if (unsatisfiedRangeTotal(response.headers[HttpHeaders.ContentRange]) == resumeFrom) {
                        activeUri = resumeUri
                        DownloadStorageLimit.markWaiting(downloadId, false)
                        return@execute
                    }
                    // Drop the partial; partialSize→0 makes the retry a fresh GET.
                    ownedWrite { storage.delete(serverId, accountId, profileId, fileId); true }
                    throw IOException("range not satisfiable — restarting fresh")
                }
                // The v2 file route answers one bare `conflict` problem for every
                // non-active state: still preparing, cancelled, failed, revoked,
                // or an artifact that is not ready yet. The handler below asks
                // the registry which of them it is.
                if (response.status == HttpStatusCode.Conflict) throw DownloadPreparingException()
                downloadHttpStatusFailure(response.status)?.let { throw it }

                val rangeInfo = parseContentRange(response.headers[HttpHeaders.ContentRange])
                val resuming = canResume &&
                    response.status == HttpStatusCode.PartialContent &&
                    rangeInfo != null && rangeInfo.start == resumeFrom

                if (response.status == HttpStatusCode.PartialContent && !resuming) throw IOException("unusable partial download response")
                // A file sent from its start replaces the partial, whose bytes must not
                // take the room it needs under the storage limit.
                if (!resuming && resumeFrom > 0) ownedWrite { storage.deleteUri(resumeUri!!) }
                val size = if (resuming) rangeInfo!!.total else response.headers["Content-Length"]?.toLongOrNull()
                checkSpace(size ?: -1L, if (resuming) resumeFrom else 0L, if (size == null) 1 else 0)
                DownloadStorageLimit.markWaiting(downloadId, false)
                val total: Long
                var written: Long
                val out: java.io.OutputStream
                if (resuming) {
                    // 206 with a matching range → append to the existing partial.
                    val append = ownedWrite { storage.openAppend(resumeUri!!) ?: throw IOException("could not open partial for append") }
                    activeUri = resumeUri
                    total = rangeInfo!!.total ?: -1L
                    written = resumeFrom
                    Log.i(TAG, "doWork resume id=$downloadId from=$resumeFrom total=$total")
                    DiagnosticsDownloadLogger.event("download resumed")
                    out = append
                } else {
                    // Fresh (200, or no usable partial): (re)create the target and
                    // persist its uri + validator NOW so a later attempt can resume.
                    val resolvedFileName = downloadFileNameForTarget(
                        catalogFileName = fileName,
                        contentDisposition = response.headers["Content-Disposition"],
                    )
                    val fresh = ownedWrite { savingFile { storage.prepareWrite(serverId, accountId, profileId, fileId, resolvedFileName, container, mediaType) } }
                    activeUri = fresh.uriString
                    total = response.headers["Content-Length"]?.toLongOrNull() ?: -1L
                    written = 0L
                    persistResumeStart(serverId, profileId, fileId, fresh.uriString, captureValidator(response))
                    out = fresh.openOutputStream()
                }

                transferStartedAtMs = System.currentTimeMillis()
                reportStatus(downloadId, DownloadStatus.Downloading, transferStartedAtMs, revision, serverId, profileId)

                val channel = response.bodyAsChannel()
                val throttle = DownloadProgressThrottle()

                val buf = ByteArray(BUFFER_BYTES)
                // Ktor 3.x ByteReadChannel → java.io.InputStream bridge.
                // Avoids version-fragile ByteReadChannel read APIs and keeps
                // the streaming copy + progress reporting on the same thread.
                channel.toInputStream().use { input ->
                    out.use { out ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            checkSpace(total, written, n)
                            ownedWrite { out.write(buf, 0, n); true }
                            budget.didWrite(written + n)
                            written += n

                            val decision = throttle.onBytes(System.currentTimeMillis(), written, total)
                            if (decision.report) {
                                setProgress(workDataOf(KEY_BYTES_WRITTEN to written, KEY_TOTAL_BYTES to total))
                                // Rebuilding the notification (and its cancel
                                // PendingIntent) is the expensive part — only
                                // do it when the visible percent changed.
                                // A refusal only means no notification yet; the
                                // next percent change asks again.
                                if (decision.updateForeground) promoteToForeground {
                                    setForeground(buildForegroundInfo(downloadId, progress = decision.percent, indeterminate = total <= 0))
                                }
                                // Push progress into the shared repo so any
                                // currently-foregrounded UI re-renders without
                                // a round-trip GET /downloads.
                                if (uiPushAllowed(serverId, profileId)) repository.record(downloadId)?.let { existing ->
                                    repository.upsertLocal(
                                        existing.copy(
                                            bytesSent = written,
                                            fileSize = if (total > 0) total else existing.fileSize,
                                            status = DownloadStatus.Downloading.wire,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }

                // A stream that ends cleanly short of the declared length is a
                // truncated transfer, not a completed download — throw the
                // retriable IOException so the resume logic fetches the rest
                // instead of committing a short file as Completed. Unknown
                // length (total <= 0) can't be verified; keep current behavior.
                if (total > 0 && written != total) {
                    throw IOException("truncated download: $written of $total bytes")
                }
            }

            // From here a delete that spares finished downloads lets this run end, so the
            // file, its completion report and its tracks all make it. A stop asked for
            // before this must not leave a finished file behind.
            if (!DownloadWorkerLifetime.beginFinishing(downloadId)) throw CancellationException("stopped before the file was saved")
            val pendingUri = activeUri ?: error("download target was not created")
            val finalBytes = storage.partialSize(pendingUri)
            // Publish the file and flip the sidecar to completed under one
            // ownership check: an identity change between the two would leave
            // the owner's sidecar at `downloading` with a staged URI that no
            // longer exists, and WorkManager would not retry a terminal result.
            // The enqueuer wrote title + poster; only status, size, final URI
            // and the (now moot) resume validator change here.
            // A stop waits for both, or the row would keep the staged URI too.
            withContext(NonCancellable) { ownedWrite {
                val finalUri = savingFile { storage.completeWrite(pendingUri) }
                writeSidecarStatus(
                    serverId, profileId, fileId,
                    status = org.siloserver.silo.model.download.DownloadStatus.Completed.wire,
                    bytesSent = finalBytes,
                    fileSize = finalBytes,
                    localUri = finalUri,
                    resumeValidator = "",
                    revision = revision,
                    // The header has whole seconds: a second more, so it is never too early.
                    savedAtMs = serverClock?.let { (serverMs, upMs) -> serverMs + 1_000 + SystemClock.elapsedRealtime() - upMs },
                )
                true
            } }
            mediaPublished = true
            Log.i(TAG, "doWork success id=$downloadId bytes=$finalBytes")
            DiagnosticsDownloadLogger.event("download completed")
            // Strictly after the `downloading` event: the server ignores an event
            // that is not newer than the one it holds.
            val completedAtMs = maxOf(System.currentTimeMillis(), transferStartedAtMs + 1)
            // Only while the cached row still describes the bytes just fetched: a
            // refresh may already hold a replacement revision, which stays as-is.
            if (uiPushAllowed(serverId, profileId)) {
                repository.record(downloadId)
                    ?.takeIf { it.revision == null || it.revision == revision }
                    ?.let { existing ->
                        repository.upsertLocal(
                            existing.withWorkerStatus(DownloadStatus.Completed.wire, bytesSent = finalBytes, fileSize = finalBytes)
                                .copy(completedAt = existing.completedAt ?: Instant.ofEpochMilli(completedAtMs).toString(),
                                    revision = revision),
                        )
                    }
            }
            // The v2 file route never marks the entry completed; this report does.
            reportStatus(downloadId, DownloadStatus.Completed, completedAtMs, revision, serverId, profileId)
            captureOfflineTracks(downloadId, serverId, profileId, fileId, mediaType)
            notifyEnded(downloadId, serverId, profileId, fileId, failure = null)
            Result.success(workDataOf(KEY_BYTES_WRITTEN to finalBytes, KEY_TOTAL_BYTES to finalBytes))
        } } catch (_: StorageLimitReached) {
            // Keep the validator and the partial, just like a recoverable connection loss.
            DownloadStorageLimit.markWaiting(downloadId, true)
            Result.retry()
        } catch (e: DownloadOwnerChanged) {
            throw e // Caught below, with those the handlers here throw.
        } catch (e: CancellationException) {
            // Worker stopped — user cancel (notification action /
            // DownloadEnqueuer.cancel → cancelAllWorkByTag) or a
            // constraint / quota / time-limit stop. Not a failure: leave the
            // repo record + sidecar status alone. A system stop keeps
            // "downloading" state and the partial so the WorkManager retry
            // resumes it (a refused foreground promotion leaves the transfer
            // subject to the background time limit), and a pause keeps it for
            // DownloadEnqueuer.resume; a user cancel drops the
            // bytes and is finalized by the record-delete path. Writing
            // Failed here is what used to paint cancelled / paused
            // downloads with a red badge and delete-then-fail them.
            // WorkManager records the stop reason itself on every API level;
            // @RequiresApi(31) only covers the JobScheduler values it relays.
            @SuppressLint("NewApi")
            val reason = stopReason
            val paused = withContext(NonCancellable) {
                runCatching { metadataStore.readSidecar(serverId, accountId, profileId, fileId) }.getOrNull().isPaused(downloadId)
            }
            val keepPartial = downloadStopKeepsPartial(reason, paused)
            Log.i(TAG, "doWork cancelled id=$downloadId stopReason=$reason keepPartial=$keepPartial")
            DiagnosticsDownloadLogger.event("download cancelled")
            if (!mediaPublished && !keepPartial) withContext(NonCancellable) {
                // Its separate status job must stop before we remove the bytes.
                runCatching { DownloadStatusWorker.cancel(appContext, downloadId) }
                // Delete by scope+fileId (not just activeUri): a cancel before the
                // response is classified leaves activeUri null but a prior attempt's
                // partial may still be on disk.
                runCatching { ownedWrite { storage.delete(serverId, accountId, profileId, fileId); true } }
            }
            throw e
        } catch (e: DownloadPreparingException) {
            // No bytes reached disk (we never got past the range GET), so there
            // is nothing to clean up and the sidecar stays as-is while the server
            // builds the remux/transcode artifact.
            awaitPreparation(downloadId, serverId, profileId, fileId, activeUri)
        } catch (e: IOException) {
            if (isDiskFullError(e)) {
                // Disk full — retrying can never succeed while the partial
                // itself squats on the remaining space. Fail permanently so
                // the bytes are released and the user sees the failure.
                Log.e(TAG, "doWork fatal id=$downloadId", e)
                failPermanently(DownloadFailure.of(e), downloadId, serverId, profileId, fileId, activeUri)
            } else {
                // Transient — let WorkManager retry. KEEP the partial bytes + the
                // persisted localUri/validator so the retry RESUMES via HTTP Range
                // instead of re-downloading from zero. Sidecar stays "downloading".
                Log.w(TAG, "doWork IO error id=$downloadId → retry (resume from partial)", e)
                DiagnosticsDownloadLogger.warning("download retry scheduled")
                Result.retry()
            }
        } catch (e: Throwable) {
            if (authorities != null && transferAuthority != authorities.snapshotDurableLoginAuthority()) throw DownloadOwnerChanged()
            if (downloadAuthFailureIsRetriable(e)) {
                Log.i(TAG, "doWork auth unavailable id=$downloadId")
                DiagnosticsDownloadLogger.event("download auth unavailable")
                Result.retry()
            } else {
                Log.e(TAG, "doWork fatal id=$downloadId", e)
                failPermanently(failureReason(e, downloadId, fileId), downloadId, serverId, profileId, fileId, activeUri)
            }
        }
        } catch (_: DownloadOwnerChanged) {
            // Someone else is using the app now. The partial stays, and the next
            // attempt either continues for the same owner or fails the row for them.
            Result.retry()
        } finally {
            budget.close()
            lifetimeLease.close()
        }
    }

    /**
     * Queue a status event for the server registry ([DownloadStatusWorker]).
     * Skipped without a captured owner or a known revision: the server would
     * refuse the event, and there is no owner to send it as.
     */
    private fun reportStatus(downloadId: String, status: DownloadStatus, atMs: Long, revision: Int?, serverId: String, profileId: String) {
        if (transferAuthority == null || revision == null) {
            Log.w(TAG, "status report skipped id=$downloadId status=${status.wire} revision=$revision")
            return
        }
        runCatching {
            DownloadStatusWorker.enqueue(
                context = appContext,
                downloadId = downloadId,
                event = DownloadStatusEvent(status.wire, Instant.ofEpochMilli(atMs).toString(), revision),
                serverId = serverId,
                profileId = profileId,
                deviceId = inputData.getString(KEY_DEVICE_ID),
                loginId = inputData.getString(KEY_LOGIN_ID),
                origin = inputData.getString(KEY_ORIGIN),
            )
        }.onFailure { Log.w(TAG, "status report enqueue failed id=$downloadId status=${status.wire}", it) }
    }

    /**
     * Fetches the offline manifest's audio tracks, subtitle sidecars and
     * artwork for a published video download and stores them on its metadata
     * row. Best effort: every failure leaves the download playable the legacy
     * way, and a failed artwork fetch only leaves that image's path empty.
     */
    private suspend fun captureOfflineTracks(
        downloadId: String,
        serverId: String,
        profileId: String,
        fileId: Int,
        mediaType: String?,
    ) {
        if (!OfflineTrackAssetFetcher.appliesTo(mediaType)) return
        try {
            requireOwner()
            // Held until the new tracks are on the row, so a subtitle refresh
            // never publishes over the sidecars this capture writes.
            DownloadSlotLocks.of(serverId, accountId, profileId, fileId).withLock {
                val assets = offlineTrackFetcher.fetch(downloadId, serverId, accountId, profileId, fileId) {
                    transferAuthority?.let { managedDownloadAuth(it.scope) }
                } ?: return
                val tracks = assets.tracks
                val artwork = assets.artwork
                // A stopped capture is incomplete: leave the row for the next run.
                currentCoroutineContext().ensureActive()
                ownedWrite {
                    val existing = metadataStore.readSidecar(serverId, accountId, profileId, fileId)
                        ?.takeIf { it.record.id == downloadId }
                    if (existing != null) {
                        metadataStore.writeSidecar(
                            serverId, accountId, profileId,
                            existing.copy(
                                offlineTracks = tracks,
                                offlinePosterPath = artwork.posterPath,
                                offlineSeriesPosterPath = artwork.seriesPosterPath,
                                // A movie queued without a thumbhash takes the
                                // manifest's. An episode's poster_thumbhash hashes
                                // its 16:9 still, not the series poster its tile shows.
                                posterThumbhash = existing.posterThumbhash
                                    ?: artwork.posterThumbhash.takeUnless { existing.isEpisodeDownload() },
                                seriesPosterThumbhash = artwork.seriesPosterThumbhash ?: existing.seriesPosterThumbhash,
                                updatedAtMs = System.currentTimeMillis(),
                            ),
                        )
                    }
                    true
                }
                Log.i(
                    TAG,
                    "offline tracks captured id=$downloadId audio=${tracks.audioTracks.size} " +
                        "subtitles=${tracks.subtitles.size} poster=${artwork.posterPath != null} " +
                        "seriesPoster=${artwork.seriesPosterPath != null}",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "offline track capture skipped id=$downloadId", e)
        }
    }

    /**
     * What to do about a file the server isn't serving yet. An entry it gave up
     * on (its preparation failed, or an administrator cancelled it) ends here
     * instead of being asked for until the cap.
     */
    private suspend fun awaitPreparation(downloadId: String, serverId: String, profileId: String, fileId: Int, activeUri: String?): Result {
        val state = downloadEntryState(repository.resolveTransferRecord(downloadId, fileId, transferAuthority))
        if (state == DownloadEntryState.Pending && runAttemptCount >= MAX_PREPARE_ATTEMPTS) {
            // Bound the wait for an entry that never resolves. The server keeps any
            // finished artifact, so a retry after this cap finds it `ready` and
            // downloads at once.
            Log.w(TAG, "doWork prepare gave up id=$downloadId after $runAttemptCount attempts")
            DiagnosticsDownloadLogger.error("download preparation failed")
            return failPermanently(DownloadFailure.ServerFailed, downloadId, serverId, profileId, fileId, activeUri)
        }
        Log.i(TAG, "doWork preparing id=$downloadId attempt=$runAttemptCount state=$state")
        if (state == DownloadEntryState.Pending) DiagnosticsDownloadLogger.event("download waiting for preparation")
        return endOrRetry(state, downloadId, serverId, profileId, fileId, activeUri)
    }

    private suspend fun endOrRetry(
        state: DownloadEntryState,
        downloadId: String,
        serverId: String,
        profileId: String,
        fileId: Int,
        activeUri: String?,
    ): Result = when (state) {
        DownloadEntryState.Pending -> Result.retry()
        DownloadEntryState.Revoked -> Result.failure()
        is DownloadEntryState.Ended -> failPermanently(state.failure, downloadId, serverId, profileId, fileId, activeUri)
    }

    /** Why [e] ended the transfer. A file is also missing when its preparation was cancelled, which only the registry says. */
    private suspend fun failureReason(e: Throwable, downloadId: String, fileId: Int): DownloadFailure {
        val failure = DownloadFailure.of(e)
        if (failure != DownloadFailure.NotFound) return failure
        val state = downloadEntryState(repository.resolveTransferRecord(downloadId, fileId, transferAuthority))
        return (state as? DownloadEntryState.Ended)?.failure ?: failure
    }

    /**
     * Ends a job whose owner is not the one using the app ([current]): someone
     * switched the profile or the account, or the owner signed in again. This
     * transfer can't send the owner's credentials, and nothing else starts it, so
     * the row it was queued for fails and offers them Retry. Its partial stays for
     * that Retry. False when the user changed again meanwhile: look again later.
     */
    private suspend fun failForItsOwner(
        downloadId: String,
        serverId: String,
        profileId: String,
        fileId: Int,
        current: DurableLoginAuthority,
    ): Boolean {
        val signedInAgain = downloadBelongsToScope(serverId, accountId, profileId, current)
        val failure = if (signedInAgain) DownloadFailure.Unauthorized else DownloadFailure.Generic
        val jobRevision = inputData.getInt(KEY_REVISION, 0)
        Log.w(TAG, "doWork owner left id=$downloadId signedInAgain=$signedInAgain")
        var marked = false
        val markFailed: suspend () -> Boolean = {
            marked = metadataStore.updateSidecarIf(
                serverId, accountId, profileId, fileId,
                matches = {
                    it.record.id == downloadId && !it.record.statusEnum().hasEnded() &&
                        (jobRevision == 0 || it.record.revision == null || it.record.revision == jobRevision)
                },
            ) {
                it.copy(
                    record = it.record.withWorkerStatus(DownloadStatus.Failed.wire),
                    failureCode = failure.code,
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
            true
        }
        return try {
            val settled = if (transitions == null) markFailed()
                else transitions.withCurrentGeneration(current.scope.identityGeneration) { markFailed() } ?: false
            if (marked) notifyEnded(downloadId, serverId, profileId, fileId, failure)
            settled
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not fail the row id=$downloadId", e)
            false
        }
    }

    /** Permanent failure — clean up the local file, save why, and let the user retry. */
    private suspend fun failPermanently(
        failure: DownloadFailure,
        downloadId: String,
        serverId: String,
        profileId: String,
        fileId: Int,
        activeUri: String?,
    ): Result {
        DiagnosticsDownloadLogger.error("download failed")
        // Delete by scope+fileId so a partial from any attempt is cleaned up
        // even if this attempt failed before activeUri was assigned.
        runCatching { ownedWrite { storage.delete(serverId, accountId, profileId, fileId); true } }
        runCatching { DownloadStatusWorker.cancel(appContext, downloadId) }
        // Best-effort: publish failed state into the repo + sidecar.
        val record = if (uiPushAllowed(serverId, profileId)) repository.record(downloadId) else null
        if (record != null) {
            repository.upsertLocal(
                record.withWorkerStatus(
                    status = DownloadStatus.Failed.wire,
                    bytesSent = 0,
                    fileSize = 0,
                ),
            )
        }
        updateSidecarStatus(
            serverId, profileId, fileId,
            status = DownloadStatus.Failed.wire,
            bytesSent = 0,
            fileSize = 0,
            localUri = activeUri,
            failure = failure,
        )
        notifyEnded(downloadId, serverId, profileId, fileId, failure)
        return Result.failure()
    }

    /** A download removed or replaced meanwhile has no saved row, and says nothing. */
    private suspend fun notifyEnded(downloadId: String, serverId: String, profileId: String, fileId: Int, failure: DownloadFailure?) {
        try {
            val saved = metadataStore.readSidecar(serverId, accountId, profileId, fileId)?.takeIf { it.record.id == downloadId } ?: return
            onEnded(DownloadEnqueuer.CancelScope(serverId, profileId, accountId), saved, failure)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "result notification failed", e)
        }
    }

    /**
     * Read-modify-write the sidecar on disk so its status / bytesSent /
     * fileSize match the worker's current view. No-op if the sidecar
     * doesn't exist yet (Enqueuer always writes it at download start, so
     * this should only happen for legacy / corrupted state).
     */
    private suspend fun updateSidecarStatus(
        serverId: String,
        profileId: String,
        fileId: Int,
        status: String,
        bytesSent: Long? = null,
        fileSize: Long? = null,
        localUri: String? = null,
        fileName: String? = null,
        // null = keep existing; "" = clear (download finished/failed); else set.
        resumeValidator: String? = null,
        failure: DownloadFailure? = null,
    ) {
        ownedWrite {
            writeSidecarStatus(
                serverId, profileId, fileId, status, bytesSent, fileSize, localUri, fileName, resumeValidator, failure = failure,
            )
            true
        }
    }

    /** The sidecar write itself; callers wrap it in [ownedWrite]. */
    private suspend fun writeSidecarStatus(
        serverId: String,
        profileId: String,
        fileId: Int,
        status: String,
        bytesSent: Long? = null,
        fileSize: Long? = null,
        localUri: String? = null,
        fileName: String? = null,
        resumeValidator: String? = null,
        revision: Int? = null,
        failure: DownloadFailure? = null,
        savedAtMs: Long? = null,
    ) {
        val existing = metadataStore.readSidecar(serverId, accountId, profileId, fileId) ?: return
        // A pause saved while this job was starting stands: the job is about to be stopped.
        val pausedMeanwhile = existing.record.statusEnum() == DownloadStatus.Paused && status == DownloadStatus.Downloading.wire
        metadataStore.writeSidecar(
            serverId, accountId, profileId,
            existing.copy(
                record = existing.record.withWorkerStatus(
                    status = if (pausedMeanwhile) existing.record.status else status,
                    bytesSent = bytesSent,
                    fileSize = fileSize,
                ).copy(revision = revision ?: existing.record.revision),
                localUri = localUri ?: existing.localUri,
                fileName = fileName?.takeIf { it.isNotBlank() } ?: existing.fileName,
                resumeValidator = when {
                    resumeValidator == null -> existing.resumeValidator
                    resumeValidator.isBlank() -> null
                    else -> resumeValidator
                },
                // Any other status is a new attempt, which clears the old reason and time.
                failureCode = failure?.code,
                // One already watched before it was complete is here to be watched again. The server can't
                // tell when that happened, so Delete after watching never takes it.
                savedAtMs = savedAtMs.takeUnless { existing.episodeUserData?.played == true },
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    /**
     * Persist the partial's uri + resume validator the moment a fresh download
     * starts, so a WorkManager retry — or a relaunch after process death — can
     * resume via HTTP Range instead of re-downloading from zero.
     */
    private suspend fun persistResumeStart(
        serverId: String,
        profileId: String,
        fileId: Int,
        localUri: String,
        validator: String?,
    ) {
        updateSidecarStatus(
            serverId, profileId, fileId,
            status = DownloadStatus.Downloading.wire,
            localUri = localUri,
            resumeValidator = validator?.takeIf { it.isNotBlank() } ?: "",
        )
    }

    /** Asked for every notification: the profile can get a PIN while the job waits or runs. */
    private fun notificationTitle(): String {
        val general = text.getString(R.string.downloads_notification_defaultTitle)
        // A job from before accounts existed doesn't say whose it is.
        val account = inputData.getString(KEY_ACCOUNT_ID) ?: return general
        val owner = DownloadEnqueuer.CancelScope(
            inputData.getString(KEY_SERVER_ID).orEmpty(), inputData.getString(KEY_PROFILE_ID).orEmpty(), account,
        )
        return inputData.getString(KEY_DISPLAY_TITLE)?.takeIf { mayName(owner) } ?: general
    }

    private fun buildForegroundInfo(
        downloadId: String,
        progress: Int,
        indeterminate: Boolean,
    ): ForegroundInfo {
        val notification = NotificationCompat.Builder(appContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(notificationTitle())
            .setContentText(if (indeterminate) text.getString(R.string.downloads_notification_starting) else LocaleFormat.percent(progress))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, indeterminate)
            .addAction(android.R.drawable.ic_delete, text.getString(R.string.common_cancel), DownloadCancelReceiver.intent(appContext, downloadId))
            .build()

        val notificationId = notificationIdFor(downloadId)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    companion object {
        private const val TAG = "DownloadWorker"
        const val NOTIFICATION_CHANNEL_ID = "silo_downloads"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_LOGIN_ID = "login_id"
        const val KEY_ORIGIN = "origin"
        const val KEY_DOWNLOAD_ID = "download_id"
        const val KEY_FILE_ID = "file_id"
        const val KEY_SERVER_ID = "server_id"
        const val KEY_ACCOUNT_ID = "account_id"
        const val KEY_PROFILE_ID = "profile_id"
        const val KEY_FILE_NAME = "file_name"
        const val KEY_CONTAINER = "container"
        const val KEY_MEDIA_TYPE = "media_type"
        const val KEY_DISPLAY_TITLE = "display_title"
        const val KEY_REVISION = "revision"
        const val KEY_WIFI_ONLY = "wifi_only"
        const val KEY_BYTES_WRITTEN = "bytes"
        const val KEY_TOTAL_BYTES = "total"

        private const val TAG_PREFIX = "download_"
        private const val BUFFER_BYTES = 64 * 1024

        /** Idle (socket) timeout for the streaming download. The total-request
         *  timeout is disabled per-request; this still fails a stalled connection. */
        private const val IDLE_TIMEOUT_MS = 60_000L

        /**
         * Max WorkManager attempts to spend waiting on a `preparing` artifact
         * (409 from the file route) before failing. WorkManager's linear backoff
         * grows by [PREPARE_BACKOFF_SECONDS] with each attempt, so this is close
         * to four hours in all, bounded so a stuck prepare doesn't retry forever.
         */
        private const val MAX_PREPARE_ATTEMPTS = 30
        private const val PREPARE_BACKOFF_SECONDS = 30L

        private val deviceBudget = DownloadBudget()

        fun tagFor(downloadId: String): String = "$TAG_PREFIX$downloadId"

        /** The download a transfer job's [tag] names, or null for any other tag. */
        internal fun downloadIdFromTag(tag: String): String? =
            tag.takeIf { it.startsWith(TAG_PREFIX) }?.removePrefix(TAG_PREFIX)

        /**
         * Says who a job was queued as. Its input can't be read back, so this is how
         * [updateNetworkRule] knows that rebuilding it keeps the owner [doWork] checks.
         * Hashed, because WorkManager writes tags to the log.
         */
        fun ownerTag(loginId: String?, origin: String?, deviceId: String?): String =
            "owner_" + UUID.nameUUIDFromBytes("$loginId|$origin|$deviceId".toByteArray())

        private fun notificationIdFor(downloadId: String): Int =
            // Stable per download, avoids collisions across concurrent workers.
            ("dl_$downloadId").hashCode() and 0x7FFFFFFF

        /**
         * The job for [downloadId]. Caller supplies the
         * `(serverId, accountId, profileId, fileId)` slot + a display title for
         * the notification. The [wifiOnly] flag drives the work constraint.
         * [workId] names an existing job for [updateNetworkRule].
         */
        fun request(
            downloadId: String,
            fileId: Int,
            serverId: String,
            accountId: String,
            profileId: String,
            fileName: String?,
            container: String?,
            mediaType: String?,
            displayTitle: String,
            wifiOnly: Boolean,
            deviceId: String? = null,
            loginId: String? = null,
            origin: String? = null,
            revision: Int? = null,
            workId: UUID? = null,
        ): OneTimeWorkRequest {
            val data = workDataOf(
                KEY_REVISION to (revision ?: 0),
                KEY_WIFI_ONLY to wifiOnly,
                KEY_DEVICE_ID to deviceId,
                KEY_LOGIN_ID to loginId,
                KEY_ORIGIN to origin,
                KEY_DOWNLOAD_ID to downloadId,
                KEY_FILE_ID to fileId,
                KEY_SERVER_ID to serverId,
                KEY_ACCOUNT_ID to accountId,
                KEY_PROFILE_ID to profileId,
                KEY_FILE_NAME to fileName,
                KEY_CONTAINER to container,
                KEY_MEDIA_TYPE to mediaType,
                KEY_DISPLAY_TITLE to displayTitle,
            )
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(networkRule(wifiOnly))
                .build()
            return OneTimeWorkRequestBuilder<DownloadWorker>()
                .apply { workId?.let(::setId) }
                .setInputData(data)
                .setConstraints(constraints)
                .apply {
                    // Before Android 12, expedited work starts as a foreground service before
                    // doWork checks it can run, so an attempt that retries or fails at once
                    // would still flash the notification. doWork promotes itself instead.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    }
                }
                // Linear backoff so a `preparing` transcode is re-probed on a
                // predictable cadence (see MAX_PREPARE_ATTEMPTS) rather than the
                // exponentially-widening default that would over-wait a ready row.
                .setBackoffCriteria(BackoffPolicy.LINEAR, PREPARE_BACKOFF_SECONDS, TimeUnit.SECONDS)
                .addTag(tagFor(downloadId))
                .addTag(ownerTag(loginId, origin, deviceId))
                .build()
        }

        fun networkRule(wifiOnly: Boolean): NetworkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED

        /**
         * Enqueues [request] as the one job for [downloadId].
         * Cancel via `WorkManager.cancelAllWorkByTag(tagFor(downloadId))`.
         */
        fun enqueue(context: Context, downloadId: String, request: OneTimeWorkRequest): Operation {
            Log.i(TAG, "enqueue id=$downloadId")
            return WorkManager.getInstance(context)
                .enqueueUniqueWork(tagFor(downloadId), ExistingWorkPolicy.KEEP, request)
        }

        /**
         * Replaces an unfinished job with [request], which carries its id and the
         * new rule. It keeps its place, its attempts and its partial. A job that is
         * running gets the rule from its next run on.
         */
        suspend fun updateNetworkRule(context: Context, downloadId: String, request: OneTimeWorkRequest) = withContext(Dispatchers.IO) {
            val result = WorkManager.getInstance(context).updateWork(request).get(CANCEL_ACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            Log.i(TAG, "network rule id=$downloadId result=$result")
        }

        fun cancel(context: Context, downloadId: String) {
            DownloadStorageLimit.markWaiting(downloadId, false)
            DownloadWorkerLifetime.beginCancellation(downloadId)
            WorkManager.getInstance(context).cancelAllWorkByTag(tagFor(downloadId))
            DownloadStatusWorker.cancel(context, downloadId)
        }

        /**
         * Stops the job of a download that is about to start again and waits for
         * its cleanup. Unlike [cancel], it leaves the id usable: a cancelled id is
         * refused for the rest of the process ([DownloadWorkerLifetime]).
         */
        suspend fun stopForRestart(context: Context, downloadId: String) {
            WorkManager.getInstance(context).cancelUniqueWork(tagFor(downloadId)).awaitCommit()
            DownloadWorkerLifetime.awaitIdle(downloadId)
        }

        /**
         * Cancellation barrier for destructive identity cleanup. The normal UI
         * API remains fire-and-forget, but a server purge must know the worker
         * has stopped before deleting the Room rows it can otherwise recreate.
         */
        suspend fun cancelAndAwait(context: Context, downloadId: String) {
            DownloadStatusWorker.cancel(context, downloadId)
            cancelTransferAndAwait(context, downloadId)
        }

        /**
         * [cancelAndAwait] without dropping a queued status report. A registry
         * read made by that report's own worker can reach a revoked-download
         * cleanup, which must not cancel the worker running it.
         */
        suspend fun cancelTransferAndAwait(context: Context, downloadId: String) {
            DownloadStorageLimit.markWaiting(downloadId, false)
            DownloadWorkerLifetime.beginCancellation(downloadId)
            withContext(Dispatchers.IO) {
                WorkManager.getInstance(context)
                    .cancelUniqueWork(tagFor(downloadId))
                    .result
                    .get(CANCEL_ACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
            DownloadWorkerLifetime.awaitIdle(downloadId)
        }

        /** [cancelTransferAndAwait], unless the worker is already saving its finished file. Returns whether it was stopped. */
        suspend fun cancelTransferUnlessFinishing(context: Context, downloadId: String): Boolean {
            if (!DownloadWorkerLifetime.beginCancellationUnlessFinishing(downloadId)) return false
            cancelTransferAndAwait(context, downloadId)
            return true
        }

        internal const val CANCEL_ACK_TIMEOUT_SECONDS = 30L
    }
}

/** Waits until WorkManager has saved this change. Throws when it couldn't. */
internal suspend fun Operation.awaitCommit() {
    withContext(Dispatchers.IO) { result.get(DownloadWorker.CANCEL_ACK_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
}

/**
 * Runs one foreground promotion. Android 12+
 * refuses the foreground service start for a worker that WorkManager restarts
 * while the app is in the background (`BackgroundServiceStartNotAllowedException`);
 * the transfer keeps running as ordinary work, so a refusal must not reach
 * doWork's permanent-failure branch. A stop still propagates.
 */
internal suspend fun promoteToForeground(promote: suspend () -> Unit) {
    try {
        promote()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("DownloadWorker", "setForeground refused; continuing in the background", e)
    }
}

/**
 * True when WorkManager stopped the transfer for a reason it retries (time
 * limit, lost constraint, quota, or a JobScheduler stop that carries no reason
 * before Android 12), so the partial and its validator stay for a Range resume.
 * A cancel by the app (the notification action, removal, an identity purge),
 * reported as [WorkInfo.STOP_REASON_CANCELLED_BY_APP] on every API level, drops
 * it, as does a cancellation that was not a WorkManager stop. A download that
 * was [paused] keeps it whatever the reason. A kept partial that is never
 * resumed is removed with its slot when the download is removed.
 */
internal fun downloadStopKeepsPartial(stopReason: Int, paused: Boolean = false): Boolean =
    paused || (stopReason != WorkInfo.STOP_REASON_CANCELLED_BY_APP &&
        stopReason != WorkInfo.STOP_REASON_NOT_STOPPED)

private fun DownloadSidecar?.isPaused(downloadId: String): Boolean =
    this != null && record.id == downloadId && record.statusEnum() == DownloadStatus.Paused

/**
 * A 409 from the v2 file route: the download is not servable right now,
 * most often because a remux/transcode artifact is still preparing.
 * Retriable with a bounded cap. Subclasses [IOException] so it flows
 * through the retry-friendly plumbing, but doWork catches it FIRST to apply
 * the preparing-retry cap instead of resuming/deleting a partial.
 */
private class DownloadPreparingException : IOException("download artifact still preparing")

internal fun downloadHttpStatusFailure(status: HttpStatusCode): Throwable? = when {
    status == HttpStatusCode.OK || status == HttpStatusCode.PartialContent -> null
    status.value >= 500 -> IOException("HTTP ${status.value} while downloading")
    // Transient client statuses — matches SyncEngine's classification
    // (401 auth refresh, 408 request timeout, 429 rate limit): retry
    // instead of deleting the partial and marking the download Failed.
    status.value == 401 || status.value == 408 || status.value == 429 ->
        IOException("HTTP ${status.value} while downloading")
    else -> DownloadRefusedException(status.value)
}

/**
 * True when [e] (or anything in its cause chain) is a disk-full error.
 * Android surfaces ENOSPC as an IOException whose message contains either
 * the errno name or the strerror text — there is no typed exception for it.
 * Depth-capped so a pathological self-referential cause chain can't spin.
 */
internal fun isDiskFullError(e: Throwable): Boolean {
    var cause: Throwable? = e
    var depth = 0
    while (cause != null && depth++ < 16) {
        val message = cause.message.orEmpty()
        if (message.contains("ENOSPC", ignoreCase = true) ||
            message.contains("No space left", ignoreCase = true)
        ) {
            return true
        }
        cause = cause.cause
    }
    return false
}

/** Parsed `Content-Range: bytes start-end/total` (total null for `*`). Returns
 *  null when malformed or inconsistent (end<start, or total<=end). */
internal data class ContentRangeInfo(val start: Long, val end: Long, val total: Long?)

internal fun parseContentRange(header: String?): ContentRangeInfo? {
    val match = contentRangeRegex.find(header?.trim().orEmpty()) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    if (end < start) return null
    val totalToken = match.groupValues[3]
    val total = if (totalToken == "*") null else (totalToken.toLongOrNull() ?: return null)
    if (total != null && total <= end) return null
    return ContentRangeInfo(start, end, total)
}

private val contentRangeRegex = Regex("""(?i)^bytes\s+(\d+)-(\d+)/(\d+|\*)$""")

// The file's size in a 416 answer: `Content-Range: bytes */total`.
private fun unsatisfiedRangeTotal(header: String?): Long? =
    unsatisfiedRangeRegex.find(header?.trim().orEmpty())?.groupValues?.get(1)?.toLongOrNull()

private val unsatisfiedRangeRegex = Regex("""(?i)^bytes\s+\*/(\d+)$""")

/** Strong HTTP validator for `If-Range`: a strong ETag, else `Last-Modified`.
 *  Weak ETags (`W/"…"`) are skipped — they're invalid for byte-range If-Range. */
internal fun captureValidator(response: HttpResponse): String? {
    val etag = response.headers[HttpHeaders.ETag]?.trim()?.takeIf { it.isNotEmpty() }
    if (etag != null && !etag.startsWith("W/")) return etag
    return response.headers[HttpHeaders.LastModified]?.trim()?.takeIf { it.isNotEmpty() }
}

internal fun downloadFileNameForTarget(
    catalogFileName: String?,
    contentDisposition: String?,
): String? =
    catalogFileName?.trim()?.takeIf { it.isNotBlank() }
        ?: contentDispositionFileName(contentDisposition)

private fun contentDispositionFileName(value: String?): String? {
    val header = value?.takeIf { it.isNotBlank() } ?: return null
    encodedFileNameRegex.find(header)?.groupValues?.getOrNull(1)
        ?.trim()
        ?.unquoteHttpValue()
        ?.decodeRfc5987()
        ?.takeIf { it.isNotBlank() }
        ?.let { return it }
    return plainFileNameRegex.find(header)?.groupValues?.getOrNull(1)
        ?.trim()
        ?.unquoteHttpValue()
        ?.takeIf { it.isNotBlank() }
}

private val encodedFileNameRegex = Regex("""(?i)(?:^|;)\s*filename\*\s*=\s*("[^"]*"|[^;]*)""")
private val plainFileNameRegex = Regex("""(?i)(?:^|;)\s*filename\s*=\s*("(?:\\.|[^"])*"|[^;]*)""")

private fun String.unquoteHttpValue(): String {
    val trimmed = trim()
    if (trimmed.length < 2 || trimmed.first() != '"' || trimmed.last() != '"') return trimmed
    return trimmed.substring(1, trimmed.length - 1).replace("\\\"", "\"")
}

private fun String.decodeRfc5987(): String {
    val encoded = substringAfter("''", missingDelimiterValue = this)
    return runCatching { URLDecoder.decode(encoded, Charsets.UTF_8.name()) }.getOrDefault(encoded)
}

/**
 * A request the auth plugin refused to send because there were no usable
 * credentials — the session was repudiated mid-download, or the token for this
 * scope is gone.
 *
 * Retriable, matching how a 401 response is already classified: the user can
 * sign back in and a part-downloaded file of several gigabytes is worth
 * keeping. Treating it as permanent deletes that partial and paints the
 * download Failed.
 *
 * Deliberately narrow rather than `is IllegalStateException`, which
 * [SiloAuthUnavailableException] extends — widening it that far would also make
 * a genuine 404 look retriable.
 */
internal fun downloadAuthFailureIsRetriable(e: Throwable): Boolean =
    e is SiloAuthUnavailableException

private class DownloadOwnerChanged : IllegalStateException("The download owner changed")

internal fun downloadWorkMatchesOwner(loginId: String?, origin: String?, deviceId: String?, serverId: String,
    profileId: String, authority: DurableLoginAuthority, currentDevice: String?, accountId: String? = null): Boolean =
    !deviceId.isNullOrBlank() && deviceId == currentDevice && loginId == authority.loginId &&
        origin == authority.scope.serverUrl && serverId == authority.scope.serverId && profileId == authority.scope.profileId &&
        // Work queued before accounts existed names none; its login id still pins the owner.
        (accountId == null || accountId == authority.scope.accountId.orEmpty())

/** True when the download is filed under the server, account and profile [authority] is signed in to. */
internal fun downloadBelongsToScope(serverId: String, accountId: String, profileId: String, authority: DurableLoginAuthority): Boolean =
    serverId == authority.scope.serverId && profileId == authority.scope.profileId &&
        accountId == authority.scope.accountId.orEmpty()

private class StorageLimitReached : Exception()
