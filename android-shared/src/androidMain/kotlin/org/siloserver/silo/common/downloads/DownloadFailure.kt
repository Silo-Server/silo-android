package org.siloserver.silo.common.downloads

import androidx.annotation.StringRes
import org.siloserver.silo.common.R
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.network.ApiResult

/**
 * Why a download failed for good, in words the viewer can act on. The [code] is
 * saved with the download (the same codes the Apple apps save); [message] is
 * resolved when it is shown, so it follows the app language.
 */
enum class DownloadFailure(val code: String, @StringRes val message: Int) {
    StorageFull("storage_full", R.string.downloads_failure_storageFull),
    MoveFailed("move_failed", R.string.downloads_failure_moveFailed),
    NotFound("not_found", R.string.downloads_failure_notFound),
    Forbidden("forbidden", R.string.downloads_failure_forbidden),
    Unauthorized("unauthorized", R.string.downloads_failure_unauthorized),
    ServerFailed("server_failed", R.string.downloads_failure_serverFailed),
    Generic("generic", R.string.downloads_failure_generic),
    ;

    companion object {
        /** Null and unknown codes (rows saved before codes existed, or by a newer build) are [Generic]. */
        fun fromCode(code: String?): DownloadFailure = entries.firstOrNull { it.code == code } ?: Generic

        /** What an error that ended the transfer for good means for the viewer. */
        internal fun of(cause: Throwable): DownloadFailure = when {
            isDiskFullError(cause) -> StorageFull
            cause is DownloadSaveException -> MoveFailed
            cause is DownloadRefusedException -> ofStatus(cause.status)
            else -> Generic
        }

        internal fun ofStatus(status: Int): DownloadFailure = when (status) {
            403 -> Forbidden
            404, 410 -> NotFound
            else -> Generic
        }
    }
}

/** The file route refused the transfer with a [status] that sending it again cannot change. */
internal class DownloadRefusedException(val status: Int) :
    IllegalStateException("HTTP $status while downloading")

/** This device could not create or publish the downloaded file. */
internal class DownloadSaveException(cause: RuntimeException) :
    IllegalStateException("could not save the downloaded file", cause)

/** Runs a storage step, so a failure of it is told apart from a failure of the transfer. */
internal inline fun <T> savingFile(block: () -> T): T = try {
    block()
} catch (e: RuntimeException) {
    throw DownloadSaveException(e)
}

/** True for a saved download that waits for nothing: it is finished or paused, or it offers Retry. */
internal fun DownloadStatus.hasEnded(): Boolean = when (this) {
    DownloadStatus.Completed, DownloadStatus.Failed, DownloadStatus.Cancelled, DownloadStatus.Paused -> true
    else -> false
}

/** What the server's registry says about an entry whose file it will not serve. */
internal sealed interface DownloadEntryState {
    /** Still being prepared, or it can't be told right now: ask again later. */
    data object Pending : DownloadEntryState
    data class Ended(val failure: DownloadFailure) : DownloadEntryState

    /** An administrator revoked it. The next registry refresh removes the local copy. */
    data object Revoked : DownloadEntryState
}

/**
 * Reads [DownloadsRepository.resolveTransferRecord][org.siloserver.silo.repository.DownloadsRepository.resolveTransferRecord]'s
 * answer. The file route can't tell these apart: it sends the same bare `409`
 * for a file still being prepared and for one whose preparation failed, and the
 * same `404` for a missing source file and for a cancelled preparation.
 */
internal fun downloadEntryState(result: ApiResult<DownloadRecord>): DownloadEntryState =
    when (result) {
        is ApiResult.Success -> when (result.data.statusEnum()) {
            DownloadStatus.Failed, DownloadStatus.Cancelled -> DownloadEntryState.Ended(DownloadFailure.ServerFailed)
            else -> DownloadEntryState.Pending
        }
        is ApiResult.NetworkError -> DownloadEntryState.Pending
        is ApiResult.Error -> when {
            result.error == "download_revoked" -> DownloadEntryState.Revoked
            result.error == "download_not_found" || result.error == "download_target_changed" ->
                DownloadEntryState.Ended(DownloadFailure.NotFound)
            downloadStatusReportOutcome(result) == DownloadStatusReportOutcome.RetryLater -> DownloadEntryState.Pending
            else -> DownloadEntryState.Ended(DownloadFailure.ofStatus(result.code))
        }
    }
