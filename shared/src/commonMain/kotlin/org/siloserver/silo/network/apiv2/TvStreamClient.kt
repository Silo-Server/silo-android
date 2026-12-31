package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.requireSiloAuth
import org.siloserver.silo.network.singleAttempt

@Serializable
class TvStreamSession(
    val id: String,
    @SerialName("channel_id") val channelId: String,
    val state: String,
    @SerialName("heartbeat_interval_seconds") val heartbeatSeconds: Int,
    @SerialName("timeshift_window_seconds") val timeshiftSeconds: Int = 0,
    @SerialName("master_url") private val masterUrl: String? = null,
    val inventory: Inventory? = null,
    /** The playlist lists media in parts, and the picture can start close to live with little loaded. */
    @SerialName("quick_start") val quickStart: Boolean = false,
    /** Why an `ended` session is over. */
    @SerialName("end_reason") val endReason: String? = null,
    /** An `ended` session that never ran: what its start would have been refused with. */
    val refusal: Refusal? = null,
) {
    @Serializable
    class Inventory(val captions: List<String> = emptyList())

    @Serializable
    class Refusal(
        val type: String,
        val code: String? = null,
        @SerialName("retry_after_seconds") val retryAfterSeconds: Int = 0,
    )

    // Delivery is anonymous. Only the server's own master path belongs in the player.
    fun playlist(server: String): String? {
        val path = masterUrl?.takeIf { masterPath.matches(it) && !it.contains("..") } ?: return null
        val origin = Url(server)
        if (origin.protocol.name !in listOf("http", "https")) return null
        val host = if (':' in origin.host) "[${origin.host.removeSurrounding("[", "]")}]" else origin.host
        return "${origin.protocol.name}://$host:${origin.port}$path"
    }
}

private val masterPath = Regex("/api/v2/tv/live/s/[a-zA-Z0-9._~-]+/master[.]m3u8")

/** What a live session call came back with. The server's own words stay out of it: they are for logs. */
sealed interface TvStreamAnswer {
    class Session(val session: TvStreamSession) : TvStreamAnswer

    /** [type] is the problem's type. [reason] is its first entry's code, which tells several causes of one type apart. */
    data class Refused(
        val status: Int,
        val type: String,
        val reason: String? = null,
        val retryAfterSeconds: Int = 0,
    ) : TvStreamAnswer {
        /** A start answered `starting` can still be refused. It has no status of its own then. */
        constructor(late: TvStreamSession.Refusal) : this(0, late.type, late.code, late.retryAfterSeconds)
    }

    /** Nothing came back. A start may still have landed; the same attempt id asks what it made. */
    data object NoAnswer : TvStreamAnswer
}

/** How often the picture stalled and for how long, since the session began: a beat sent twice counts nothing twice. */
data class TvStreamStalls(val count: Int, val stalledMs: Long)

data class TvHevc(val width: Int, val height: Int, val ranges: List<String>, val bitrate: Long?) {
    fun payload() = buildJsonObject {
        putJsonArray("video_codecs") { add("hevc") }
        put("max_width", width)
        put("max_height", height)
        putJsonArray("dynamic_ranges") { ranges.forEach { add(it) } }
        bitrate?.let { put("max_bitrate", it) }
    }
}

/** The calls of one player's live sessions; [TvStreamClient] is the transport. */
interface TvStreamApi {
    fun playlist(session: TvStreamSession): String?

    suspend fun takesHevc(): Boolean

    /** [wanted] is asked before each request that could open a session: the viewer may have moved on meanwhile. */
    suspend fun start(
        channel: String,
        player: String,
        attempt: String,
        replacing: String?,
        hevc: TvHevc? = null,
        wanted: () -> Boolean,
    ): TvStreamAnswer
    /** The server may hold the answer up to [waitSeconds] while the session is starting. */
    suspend fun read(id: String, waitSeconds: Int = 0): TvStreamAnswer
    /** [stalls] reach only a server that takes them. */
    suspend fun heartbeat(id: String, paused: Boolean, stalls: TvStreamStalls? = null): TvStreamAnswer
    suspend fun stop(id: String): ApiResult<Unit>
}

/** The owner is captured once for the entire lifetime of the player, including late cleanup. */
class TvStreamClient internal constructor(
    private val client: HttpClient,
    private val gate: ApiV2Gate,
    private val tokens: TokenManager,
    private val owner: AuthScopeSnapshot,
) : TvStreamApi {
    /** Which server installation this is. Read before the first start, and again once a start says it changed. */
    private var installation: String? = null

    override fun playlist(session: TvStreamSession) = session.playlist(owner.serverUrl)

    private var capabilities: TvCapabilities? = null

    /** Asked once: every change of channel would wait for it. */
    private suspend fun capabilities(): TvCapabilities? = capabilities ?: when (
        val answer = call<TvCapabilities>(HttpMethod.Get, "/api/v2/tv/capabilities") {}
    ) {
        is ApiResult.Success -> answer.data.also { capabilities = it }
        else -> null
    }

    override suspend fun takesHevc(): Boolean = capabilities()?.liveHevc == true

    /** A server of the cluster refused a member that belongs to quick starts: it is older than the one that offered them. */
    private var refusedQuickStart = false

    /** The attempt that was refused for it. The server repeats a refusal to the same one, so it goes on as another. */
    private var refusedAttempt: String? = null

    /** The channel does not wait long for the answer: it starts without this too. */
    private suspend fun startsQuickly(): Boolean =
        !refusedQuickStart && withTimeoutOrNull(CAPABILITY_MS) { capabilities() }?.liveQuickStart == true

    override suspend fun start(
        channel: String,
        player: String,
        attempt: String,
        replacing: String?,
        hevc: TvHevc?,
        wanted: () -> Boolean,
    ): TvStreamAnswer {
        val known = installation ?: when (val read = call<PlaybackCapabilitiesV2>(HttpMethod.Get, "/api/v2/playback/capabilities") {}) {
            is ApiResult.Success -> read.data.takeIf { it.allowed }?.installationId
                ?: return TvStreamAnswer.Refused(0, "playback_not_allowed")
            is ApiResult.Error -> return TvStreamAnswer.Refused(read.code, read.error)
            is ApiResult.NetworkError -> return TvStreamAnswer.NoAnswer
        }.also { installation = it }
        fun body(quickly: Boolean) = buildJsonObject {
            put("installation_id", known)
            put("player_instance_id", player)
            put("attempt_id", if (attempt == refusedAttempt) "$attempt-whole" else attempt)
            put("client_capabilities", buildJsonObject {
                hevc?.payload()?.forEach { (name, value) -> put(name, value) }
                if (quickly) put("quick_start", true)
            })
            replacing?.let { put("replace_session_id", it) }
        }
        var quickly = wanted() && startsQuickly()
        val path = "/api/v2/tv/channels/${channel.encodeURLPathPart()}/session"
        // The second request is for a lost answer. It repeats the attempt, so it opens nothing twice.
        repeat(2) {
            if (!wanted()) return TvStreamAnswer.NoAnswer
            var answer = session(HttpMethod.Post, path, body(quickly), HttpStatusCode.Created)
            if (quickly && answer.isInvalid) {
                refusedQuickStart = true
                quickly = false
                refusedAttempt = attempt
                if (!wanted()) return TvStreamAnswer.NoAnswer
                answer = session(HttpMethod.Post, path, body(quickly), HttpStatusCode.Created)
            }
            if (answer is TvStreamAnswer.Refused && answer.type == "installation_changed") {
                // What the server before could do says nothing about this one.
                installation = null
                capabilities = null
            }
            if (answer != TvStreamAnswer.NoAnswer) return answer
        }
        return TvStreamAnswer.NoAnswer
    }

    private fun path(id: String) = "/api/v2/tv/sessions/${id.encodeURLPathPart()}"

    private val TvStreamAnswer.isInvalid get() = this is TvStreamAnswer.Refused && type == "validation_failed"

    override suspend fun read(id: String, waitSeconds: Int): TvStreamAnswer {
        if (waitSeconds > 0 && !refusedQuickStart && capabilities?.liveQuickStart == true) {
            val answer = session(HttpMethod.Get, path(id) + "?wait_seconds=$waitSeconds")
            if (!answer.isInvalid) return answer
            refusedQuickStart = true
        }
        return session(HttpMethod.Get, path(id))
    }

    override suspend fun heartbeat(id: String, paused: Boolean, stalls: TvStreamStalls?): TvStreamAnswer {
        val report = stalls?.takeIf { takesStalls(id) }
        return session(HttpMethod.Post, path(id) + "/heartbeat", buildJsonObject {
            put("is_paused", paused)
            report?.let {
                put("stall_count", it.count.coerceIn(0, MAX_STALLS))
                put("stalled_ms", it.stalledMs.coerceIn(0, MAX_STALLED_MS))
            }
        })
    }

    private var stallReports: Pair<String, Boolean>? = null

    /**
     * An older server refuses members it does not know, and a refused heartbeat ends the session. So it is asked
     * once for each session. While it does not say, the beat goes without: that one has to arrive.
     */
    private suspend fun takesStalls(session: String): Boolean {
        stallReports?.let { (asked, takes) -> if (asked == session) return takes }
        val answer = withTimeoutOrNull(CAPABILITY_MS) {
            call<TvCapabilities>(HttpMethod.Get, "/api/v2/tv/capabilities") {}
        }
        return when (answer) {
            is ApiResult.Success -> answer.data.liveStallReports.also { stallReports = session to it }
            else -> false
        }
    }

    /** DELETE is idempotent, including an already ended session. Retry a lost reply under the original owner. */
    override suspend fun stop(id: String): ApiResult<Unit> {
        suspend fun release() = call<Unit>(HttpMethod.Delete, path(id), expected = HttpStatusCode.NoContent) {}
        val result = release()
        return if (result is ApiResult.NetworkError || (result is ApiResult.Error && result.code in 500..599)) {
            release()
        } else result
    }

    private suspend fun session(
        method: HttpMethod,
        path: String,
        body: JsonObject? = null,
        expected: HttpStatusCode = HttpStatusCode.OK,
    ): TvStreamAnswer {
        var reason: String? = null
        var retryAfter = 0
        val result = call<TvStreamSession>(method, path, body, expected) {
            if (!it.status.isSuccess()) {
                // Non-streaming requests keep their body, so the call still reads it as a problem.
                reason = runCatching { SiloJson.decodeFromString(Problem.serializer(), it.bodyAsText()) }
                    .getOrNull()?.errors?.firstOrNull()?.code
                retryAfter = it.headers[HttpHeaders.RetryAfter]?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            }
        }
        return when (result) {
            is ApiResult.Success -> TvStreamAnswer.Session(result.data)
            is ApiResult.Error -> TvStreamAnswer.Refused(result.code, result.error, reason, retryAfter)
            is ApiResult.NetworkError -> TvStreamAnswer.NoAnswer
        }
    }

    private suspend inline fun <reified T> call(
        method: HttpMethod,
        path: String,
        body: JsonObject? = null,
        expected: HttpStatusCode = HttpStatusCode.OK,
        crossinline onResponse: suspend (HttpResponse) -> Unit,
    ) = ownedV2Call<T, T>(gate, tokens, owner, OwnerPolicy.FULL, expected, { scope ->
        client.request(path) {
            this.method = method
            authScope(requireNotNull(scope))
            requireSiloAuth()
            if (method != HttpMethod.Get) singleAttempt()
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }.also { onResponse(it) }
    }) { it }

    private companion object {
        const val CAPABILITY_MS = 2_000L

        // The server's own limits.
        const val MAX_STALLS = 100_000
        const val MAX_STALLED_MS = 86_400_000L
    }
}
