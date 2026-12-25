package org.siloserver.silo.network.api

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.*
import org.siloserver.silo.model.personal.*
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerClock
import org.siloserver.silo.network.serverTimeMs
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.singleAttempt
import org.siloserver.silo.network.requireSiloAuth
import org.siloserver.silo.network.apiv2.HistoryV2Api
import org.siloserver.silo.network.apiv2.HistoryContinuationV2
import org.siloserver.silo.network.apiv2.HistoryPageV2
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.OwnerPolicy
import org.siloserver.silo.network.apiv2.PageInfo
import org.siloserver.silo.network.apiv2.Problem
import org.siloserver.silo.network.apiv2.UserLibrariesV2
import org.siloserver.silo.network.apiv2.identityChanged
import org.siloserver.silo.network.apiv2.ownedV2Call
import org.siloserver.silo.network.apiv2.safeApiV2Call
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.util.parseRfc3339ToEpochMillis
import org.siloserver.silo.util.wallClockMillis
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.abs

class PersonalDataApi(
    private val client: HttpClient,
    private val apiV2Gate: ApiV2Gate = ApiV2Gate.Unrestricted,
    /**
     * Source of the identity a multi-request operation is pinned to. Null
     * (single-scope tests) leaves each request on the globally-active scope.
     */
    private val tokenManager: TokenManager? = null,
    private val nowMs: () -> Long = ::wallClockMillis,
    /** Learns the server's time from the answers read here. */
    private val serverClock: ServerClock? = null,
) {

    suspend fun writePersonal(handle: org.siloserver.silo.repository.port.PersonalWriteHandle): ApiResult<Unit> {
        val scope = handle.scope
        if (tokenManager == null || scope != tokenManager.snapshotCurrentScope())
            return identityChanged()
        val command = handle.command
        if (!command.valid()) return ApiResult.Error(422, "validation_failed", "Invalid personal-data command.")
        val result = safeApiV2Call<Unit>(apiV2Gate) {
            client.request(command.path) {
                method = HttpMethod.parse(command.method)
                authScope(scope)
                requireSiloAuth()
                singleAttempt()
                command.body?.let { contentType(ContentType.Application.Json); setBody(it) }
            }.also { check(!it.status.isSuccess() || it.status == HttpStatusCode.NoContent) }
        }
        if (scope != tokenManager.snapshotCurrentScope())
            return identityChanged()
        return result
    }

    // --- User Libraries ---

    suspend fun listUserLibraries(): ApiResult<List<UserLibrary>> {
        val scope = tokenManager?.snapshotCurrentScope()
        if (tokenManager != null && scope == null) return identityChanged()
        // A captured account with no profile is valid for preselection discovery.
        return ownedV2Call<UserLibrariesV2, List<UserLibrary>>(apiV2Gate, tokenManager, scope, OwnerPolicy.IDENTITY, HttpStatusCode.OK, { owner ->
            client.get("/api/v2/user/libraries") { owner?.let { authScope(it) }; requireSiloAuth() }
        }) { it.project() }
    }

    // --- Download playback progress ---

    /**
     * Sends one queued download playback position, pinned to [scope], through
     * `POST /api/v2/sync/progress` with its original event time. The server
     * applies its watched threshold and newest-write-wins, so a stale event
     * cannot overwrite newer progress from another device.
     */
    suspend fun syncDownloadProgress(
        scope: AuthScopeSnapshot,
        contentId: String,
        positionSeconds: Double,
        durationSeconds: Double?,
        updatedAt: String,
    ): ApiResult<DownloadProgressReceipt> {
        val body = ProgressSyncRequestV2(listOf(ProgressSyncItemV2(
            mediaItemId = contentId,
            positionMs = (positionSeconds * 1000).toLong(),
            durationMs = ((durationSeconds ?: 0.0) * 1000).toLong(),
            updatedAt = updatedAt,
        )))
        return ownedV2Call<ProgressSyncResponseV2, DownloadProgressReceipt>(apiV2Gate, tokenManager, scope, OwnerPolicy.PROFILE, HttpStatusCode.OK, { owner ->
            client.post("/api/v2/sync/progress") {
                authScope(owner!!); requireSiloAuth(); singleAttempt()
                contentType(ContentType.Application.Json); setBody(body)
            }
        }) { response ->
            val item = response.items.singleOrNull()
            require(item != null && item.index == 0 && item.mediaItemId == contentId) { "The server returned no result for this progress." }
            when (item.status) {
                "success" -> DownloadProgressReceipt.ACCEPTED
                // Any other failure (a storage error) is worth sending again.
                else -> if (item.failure?.status == HttpStatusCode.NotFound.value) DownloadProgressReceipt.NOT_FOUND
                    else DownloadProgressReceipt.RETRY
            }
        }
    }

    /**
     * The server's record of [contentId] when it is at least as new as
     * [sinceMs]. No single-title read says when its position was saved, but the
     * listing does and is newest first, so this reads back until it finds the
     * title or passes [sinceMs]. An error when it can't read that far.
     */
    suspend fun progressSince(contentId: String, sinceMs: Long): ApiResult<ProgressSince> {
        val scope = tokenManager?.snapshotCurrentScope()
        if (tokenManager != null && scope == null) return identityChanged()
        var cursor: String? = null
        repeat(PROGRESS_MAX_PAGES) {
            var clocksAgree = true
            val page = progressPage(scope, PROGRESS_PAGE_SIZE, cursor, onResponse = { clocksAgree = it.clocksAgree(sinceMs) }) {
                it.since(contentId, sinceMs)
            }
            when (page) {
                is ApiResult.Success -> when (val read = page.data) {
                    is ProgressRead.Settled -> return ApiResult.Success(ProgressSince(read.record, clocksAgree))
                    is ProgressRead.Older -> cursor = read.cursor
                }
                is ApiResult.Error -> return page
                is ApiResult.NetworkError -> return page
            }
        }
        return ApiResult.Error(0, "progress_too_long", "The progress listing doesn't reach back far enough.")
    }

    /** How far the server's clock is ahead of this device's, or null when its answer doesn't say. */
    suspend fun serverClockOffsetMs(scope: AuthScopeSnapshot): ApiResult<Long?> {
        var clockOffsetMs: Long? = null
        return progressPage(scope, limit = 1, cursor = null, onResponse = { clockOffsetMs = it.clockOffsetMs() }) { clockOffsetMs }
    }

    private suspend fun <R> progressPage(
        scope: AuthScopeSnapshot?,
        limit: Int,
        cursor: String?,
        onResponse: (HttpResponse) -> Unit,
        project: (ProgressListV2) -> R,
    ): ApiResult<R> = ownedV2Call<ProgressListV2, R>(apiV2Gate, tokenManager, scope, OwnerPolicy.PROFILE, HttpStatusCode.OK, { owner ->
        client.get("/api/v2/progress") {
            owner?.let { authScope(it) }; requireSiloAuth()
            parameter("limit", limit)
            cursor?.let { parameter("cursor", it) }
        }.also { response ->
            owner?.let { serverClock?.answered(it.serverId, response) }
            onResponse(response)
        }
    }) { project(it) }

    private fun HttpResponse.clockOffsetMs(): Long? = serverTimeMs()?.minus(nowMs())

    /** False when this device's clock is wrong, or was when it stamped [sampledAtMs]. */
    private fun HttpResponse.clocksAgree(sampledAtMs: Long): Boolean {
        val offsetMs = clockOffsetMs() ?: return true
        return abs(offsetMs) <= MAX_CLOCK_SKEW_MS && sampledAtMs <= nowMs() + offsetMs + MAX_CLOCK_SKEW_MS
    }

    // --- History ---

    private val historyV2 = HistoryV2Api(client, apiV2Gate, tokenManager)

    suspend fun listHistory(continuation: HistoryContinuationV2? = null, limit: Int = 40): ApiResult<HistoryPageV2> =
        historyV2.page(limit = limit, continuation = continuation)
}

enum class DownloadProgressReceipt { ACCEPTED, NOT_FOUND, RETRY }

/** A title's record on the server. Its position is 0 once it counts as [completed]. */
data class ServerProgress(val positionSeconds: Double, val completed: Boolean, val savedAtSecond: Long)

/**
 * [record]: the title's record, which can be older, or null when the server has none that new.
 * [clocksAgree]: false when this device's times can't be compared with the server's.
 */
data class ProgressSince(val record: ServerProgress?, val clocksAgree: Boolean = true)

/** How far ahead a time may be before the server takes it for a wrong clock and uses its own. */
const val MAX_CLOCK_SKEW_MS = 2 * 60_000L

/** The most `GET /api/v2/progress` lists at once. */
private const val PROGRESS_PAGE_SIZE = 200

/** How far back a player that is waiting to start reads. */
private const val PROGRESS_MAX_PAGES = 10

private sealed interface ProgressRead {
    data class Settled(val record: ServerProgress?) : ProgressRead
    data class Older(val cursor: String) : ProgressRead
}

@Serializable
private data class ProgressListV2(val items: List<ProgressEntryV2>, val page: PageInfo) {
    fun since(contentId: String, sinceMs: Long): ProgressRead {
        val record = items.firstOrNull { it.mediaItemId == contentId }?.toProgress()
        if (record != null) return ProgressRead.Settled(record)
        // The server lists whole seconds, so compare those: a sample it took
        // from this device must not look newer than its own record.
        val passed = items.lastOrNull()?.let { it.toProgress().savedAtSecond < sinceMs / 1000 } ?: false
        if (passed || !page.hasMore) return ProgressRead.Settled(null)
        return ProgressRead.Older(requireNotNull(page.nextCursor) { "The progress listing names no next page." })
    }
}

@Serializable
private data class ProgressEntryV2(
    @SerialName("media_item_id") val mediaItemId: String,
    @SerialName("position_seconds") val positionSeconds: Double,
    val completed: Boolean = false,
    @SerialName("updated_at") val updatedAt: String,
) {
    fun toProgress() = ServerProgress(
        positionSeconds = positionSeconds,
        completed = completed,
        savedAtSecond = requireNotNull(parseRfc3339ToEpochMillis(updatedAt)) { "Unsupported progress time." } / 1000,
    )
}

@Serializable
private data class ProgressSyncRequestV2(val items: List<ProgressSyncItemV2>)

@Serializable
private data class ProgressSyncItemV2(
    @SerialName("media_item_id") val mediaItemId: String,
    @SerialName("position_ms") val positionMs: Long,
    @SerialName("duration_ms") val durationMs: Long,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
private data class ProgressSyncResponseV2(val items: List<ProgressSyncResultV2>)

@Serializable
private data class ProgressSyncResultV2(
    val index: Int,
    @SerialName("media_item_id") val mediaItemId: String,
    val status: String,
    val failure: Problem? = null,
)
