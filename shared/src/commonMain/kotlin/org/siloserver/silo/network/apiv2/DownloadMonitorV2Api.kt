package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.date
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.siloserver.silo.model.download.SeriesMonitor
import org.siloserver.silo.model.download.SeriesMonitorEdit
import org.siloserver.silo.model.download.SeriesMonitorOptions
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.localroute.stayOnSavedAddress
import org.siloserver.silo.network.requireSiloAuth
import org.siloserver.silo.network.singleAttempt
import kotlin.time.Instant

@Serializable
private data class SeriesMonitorV2(
    val id: String,
    @SerialName("series_id") val seriesId: String,
    val mode: String,
    @SerialName("season_numbers") val seasonNumbers: List<Int> = emptyList(),
    @SerialName("target_season") val targetSeason: Int? = null,
    @SerialName("delete_watched") val deleteWatched: Boolean = false,
    @SerialName("max_storage_bytes") val maxStorageBytes: Long,
    /** Absent from servers without `monitor_quality`, whose monitors download originals. */
    val quality: String? = null,
    val active: Boolean,
    val etag: String,
) {
    fun project(): SeriesMonitor {
        require(id.isNotBlank() && seriesId.isNotBlank() && etag.isNotBlank()) { "Incomplete series monitor." }
        return SeriesMonitor(id, seriesId, mode, targetSeason, seasonNumbers, deleteWatched, maxStorageBytes, quality, active, etag)
    }
}

@Serializable private data class SeriesMonitorPageV2(val items: List<SeriesMonitorV2>, val page: PageInfo)

@Serializable
private data class SeriesMonitorSyncV2(
    @SerialName("subscription_id") val subscriptionId: String,
    val registered: Int,
    val page: PageInfo,
)

@Serializable
private data class ProgressEntryV2(
    @SerialName("media_item_id") val mediaItemId: String,
    @SerialName("position_seconds") val positionSeconds: Double,
    val completed: Boolean,
    @SerialName("updated_at") private val updatedAt: String,
) {
    @Transient val changedAt: Instant = Instant.parse(updatedAt)
}

@Serializable private data class ProgressPageV2(val items: List<ProgressEntryV2>, val page: PageInfo)

/**
 * What a profile finished, and when, by the server's clock. [answeredAtMs] is what
 * that clock said for the answer, up to a second later but never earlier.
 */
data class FinishedItems(val finishedAt: Map<String, Instant>, val answeredAtMs: Long)

/** What one [DownloadMonitorV2Api.sync] did. */
data class SeriesMonitorSync(
    /** Episodes the server newly registered for this device. */
    val registered: Int,
    /** The monitor as last read, when the sync had to read it again. */
    val reloaded: SeriesMonitor? = null,
    /** The server no longer has the monitor. */
    val removed: Boolean = false,
)

/**
 * The server's series monitors (`/api/v2/downloads/subscriptions`) for this
 * device. Monitors run on request: nothing registers new episodes until [sync]
 * is called. Writes name the monitor's validator in `If-Match`.
 */
class DownloadMonitorV2Api(
    private val client: HttpClient,
    private val tokens: TokenManager,
    private val devices: DeviceMetadataProvider,
    private val gate: ApiV2Gate,
) {
    private fun incomplete() = ApiResult.Error(0, "invalid_series_monitors", "The server returned an incomplete list.")

    /** Every monitor of this device, or an error: a partial list would look like stopped monitors. */
    suspend fun list(scope: AuthScopeSnapshot): ApiResult<List<SeriesMonitor>> {
        val monitors = linkedMapOf<String, SeriesMonitor>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val page = when (val result = call<SeriesMonitorPageV2, Pair<List<SeriesMonitor>, PageInfo>>(scope, HttpMethod.Get, PATH, {
                parameter("limit", PAGE_LIMIT); cursor?.let { parameter("cursor", it) }
            }) { it.items.map(SeriesMonitorV2::project) to it.page }) {
                is ApiResult.Success -> result.data
                is ApiResult.Error -> return result
                is ApiResult.NetworkError -> return result
            }
            for (monitor in page.first) if (monitors.put(monitor.id, monitor) != null) return incomplete()
            val next = page.second.nextCursor
            if (!page.second.hasMore) return if (next.isNullOrBlank()) ApiResult.Success(monitors.values.toList()) else incomplete()
            if (next.isNullOrBlank() || page.first.isEmpty() || !cursors.add(next)) return incomplete()
            cursor = next
        }
        return incomplete()
    }

    suspend fun get(id: String, scope: AuthScopeSnapshot): ApiResult<SeriesMonitor> =
        call<SeriesMonitorV2, SeriesMonitor>(scope, HttpMethod.Get, path(id)) { it.project() }

    /**
     * Sends one create, exactly once. The answer is the new monitor, or the one
     * this device already has for the series, unchanged. After an uncertain
     * outcome read [list] instead of sending it again.
     */
    suspend fun create(seriesId: String, options: SeriesMonitorOptions, scope: AuthScopeSnapshot): ApiResult<SeriesMonitor> =
        call<SeriesMonitorV2, SeriesMonitor>(scope, HttpMethod.Post, PATH, {
            singleAttempt()
            json(
                buildJsonObject {
                    put("series_id", seriesId)
                    put("mode", options.mode)
                    put("delete_watched", options.deleteWatched)
                    put("max_storage_bytes", options.maxStorageBytes)
                    options.quality?.let { put("quality", it) }
                },
            )
        }) { monitor -> monitor.project().also { require(it.seriesId == seriesId) { "The server answered for another series." } } }

    /**
     * Applies [edit]. When the monitor changed since it was read, it is read
     * again and the same fields are applied once more under its new validator.
     */
    suspend fun update(monitor: SeriesMonitor, edit: SeriesMonitorEdit, scope: AuthScopeSnapshot): ApiResult<SeriesMonitor> =
        withFreshValidator(monitor.id, monitor.etag, scope) { etag ->
            call<SeriesMonitorV2, SeriesMonitor>(scope, HttpMethod.Patch, path(monitor.id), {
                singleAttempt(); header(HttpHeaders.IfMatch, etag)
                json(
                    buildJsonObject {
                        // An absent field stays as stored; the server refuses null.
                        edit.mode?.let { put("mode", it) }
                        edit.deleteWatched?.let { put("delete_watched", it) }
                        edit.maxStorageBytes?.let { put("max_storage_bytes", it) }
                        edit.quality?.let { put("quality", it) }
                        edit.active?.let { put("active", it) }
                    },
                )
            }) { it.project() }
        }

    /** Stops a monitor. One that is already gone counts as stopped. */
    suspend fun delete(id: String, etag: String, scope: AuthScopeSnapshot): ApiResult<Unit> {
        val result = withFreshValidator(id, etag, scope) { current ->
            call<Unit, Unit>(scope, HttpMethod.Delete, path(id), {
                singleAttempt(); header(HttpHeaders.IfMatch, current)
            }, HttpStatusCode.NoContent) { }
        }
        return if (result is ApiResult.Error && result.code == 404) ApiResult.Success(Unit) else result
    }

    /**
     * Registers the episodes [monitor] puts in scope, one bounded page at a time.
     * A `409` means the monitor changed: it is read again and the sync starts
     * over once under its new validator. A page without an answer fails the run;
     * pages already registered stay, and the next run skips them.
     */
    suspend fun sync(monitor: SeriesMonitor, scope: AuthScopeSnapshot): ApiResult<SeriesMonitorSync> {
        var current = monitor
        var reloaded: SeriesMonitor? = null
        var registered = 0
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            if (!current.active) return ApiResult.Success(SeriesMonitorSync(registered, reloaded))
            when (val result = syncPage(current, cursor, scope)) {
                is ApiResult.Success -> {
                    registered += result.data.registered
                    if (!result.data.page.hasMore) return ApiResult.Success(SeriesMonitorSync(registered, reloaded))
                    val next = result.data.page.nextCursor
                    if (next.isNullOrBlank() || !cursors.add(next)) return incomplete()
                    cursor = next // a page that registers nothing is still progress
                }
                is ApiResult.NetworkError -> return result
                is ApiResult.Error -> {
                    // A series this profile can no longer open answers 404 too, so only a read tells which.
                    if (result.code != 404 && (result.code != 409 || reloaded != null)) return result
                    when (val read = get(monitor.id, scope)) {
                        is ApiResult.Success -> {
                            if (result.code == 404) return result
                            current = read.data
                            reloaded = read.data
                            cursor = null
                            cursors.clear()
                        }
                        is ApiResult.Error -> return if (read.code == 404) {
                            ApiResult.Success(SeriesMonitorSync(registered, removed = true))
                        } else {
                            read
                        }
                        is ApiResult.NetworkError -> return read
                    }
                }
            }
        }
        return ApiResult.Error(0, SYNC_TOO_LONG, "The series has more episodes than one sync looks through.")
    }

    /**
     * When this profile finished each item it finished after [since]. A watched
     * item stays `completed` while it is watched again and has a position then,
     * so one of those is not finished.
     */
    suspend fun finishedSince(since: Instant, scope: AuthScopeSnapshot): ApiResult<FinishedItems> {
        val finished = mutableMapOf<String, Instant>()
        var answeredAtMs: Long? = null
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val (entries, page) = when (val result = call<ProgressPageV2, ProgressPageV2>(scope, HttpMethod.Get, "/api/v2/progress", {
                parameter("status", "completed"); parameter("limit", PAGE_LIMIT); cursor?.let { parameter("cursor", it) }
            }, onAnswer = { answer ->
                // The header has whole seconds: a second more, so it is never too early.
                runCatching { answer.date() }.getOrNull()?.let { answeredAtMs = it.time + 1_000 }
            }) { it }) {
                is ApiResult.Success -> result.data
                is ApiResult.Error -> return result
                is ApiResult.NetworkError -> return result
            }
            // Newest change first, so the first older entry ends the search.
            val recent = entries.takeWhile { it.changedAt > since }
            recent.filter { it.completed && it.positionSeconds == 0.0 }.forEach { finished[it.mediaItemId] = it.changedAt }
            if (recent.size < entries.size || !page.hasMore) {
                return answeredAtMs?.let { ApiResult.Success(FinishedItems(finished, it)) } ?: incomplete()
            }
            val next = page.nextCursor
            if (next.isNullOrBlank() || !cursors.add(next)) return incomplete()
            cursor = next
        }
        return incomplete()
    }

    private suspend fun syncPage(monitor: SeriesMonitor, cursor: String?, scope: AuthScopeSnapshot): ApiResult<SeriesMonitorSyncV2> =
        call<SeriesMonitorSyncV2, SeriesMonitorSyncV2>(scope, HttpMethod.Post, "$PATH/sync", {
            parameter("limit", PAGE_LIMIT); cursor?.let { parameter("cursor", it) }
            json(buildJsonObject { put("subscription_id", monitor.id); put("etag", monitor.etag) })
        }) { page ->
            require(page.subscriptionId == monitor.id && page.registered >= 0) { "The server answered for another monitor." }
            page
        }

    private suspend fun <R> withFreshValidator(
        id: String,
        etag: String,
        scope: AuthScopeSnapshot,
        send: suspend (String) -> ApiResult<R>,
    ): ApiResult<R> {
        val first = send(etag)
        if (first !is ApiResult.Error || first.code != 412 && first.code != 409) return first
        return when (val read = get(id, scope)) {
            is ApiResult.Success -> send(read.data.etag)
            is ApiResult.Error -> read
            is ApiResult.NetworkError -> read
        }
    }

    private fun path(id: String) = "$PATH/${id.encodeURLPathPart()}"

    private fun HttpRequestBuilder.json(body: JsonObject) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend inline fun <reified T, R> call(
        scope: AuthScopeSnapshot,
        method: HttpMethod,
        path: String,
        noinline configure: HttpRequestBuilder.() -> Unit = {},
        expected: HttpStatusCode = HttpStatusCode.OK,
        noinline onAnswer: (HttpResponse) -> Unit = {},
        crossinline project: (T) -> R,
    ): ApiResult<R> {
        // Monitors belong to this installation; the auth plugin names it on the request.
        val device = devices.current()?.id?.takeIf { it.isNotBlank() } ?: return identityChanged()
        val result = ownedV2Call<T, R>(gate, tokens, scope, OwnerPolicy.IDENTITY, expected, { owner ->
            client.request(path) {
                this.method = method; authScope(owner!!); requireSiloAuth()
                // Downloads stay on the saved address, end to end.
                stayOnSavedAddress()
                configure()
            }.also(onAnswer)
        }, project)
        return if (devices.current()?.id == device) result else identityChanged()
    }

    companion object {
        /** The error of a [sync] that stopped after [MAX_PAGES]. */
        const val SYNC_TOO_LONG = "series_monitor_too_long"

        private const val PATH = "/api/v2/downloads/subscriptions"
        private const val PAGE_LIMIT = 100
        private const val MAX_PAGES = 100
    }
}
