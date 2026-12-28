package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import org.siloserver.silo.model.companion.DialogueLines
import org.siloserver.silo.model.companion.EarlierEpisodes
import org.siloserver.silo.model.companion.RecapRequest
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.WatchCompanionCapability
import org.siloserver.silo.model.companion.WatchCompanionRead
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.requireSiloAuth
import org.siloserver.silo.network.singleAttempt

/** An answer and the wait the server asked for with it, in seconds. */
data class CompanionAnswer<out T>(val result: ApiResult<T>, val retryAfterSeconds: Int? = null)

/** Which recaps a read is for. */
data class CompanionReadQuery(
    val contentId: String,
    /** The file playing, or on a title page the version it will play; null lets the server take Play's. */
    val fileId: Int?,
    /** A title page read: the server uses the profile's resume point, and [at] must be null. */
    val titlePage: Boolean = false,
    /** Asks for the text of Last season too. */
    val openLastSeason: Boolean = false,
    /** The position So far is read for, in seconds. */
    val at: Double? = null,
    val appLanguage: String,
    /** Shows the recaps as written, untranslated. */
    val original: Boolean = false,
)

/**
 * Watch Companion (silo-server `docs/playback-api.md`, "Watch Companion").
 * Every read is free and starts nothing. [requestRecap] is the one call that
 * can spend AI money, so only an opened recap may send it.
 */
interface WatchCompanionApi {
    /** The authority the next calls run as: an answer for another profile is refused. */
    suspend fun captureOwner(): AuthScopeSnapshot?

    suspend fun capability(owner: AuthScopeSnapshot): ApiResult<WatchCompanionCapability>

    suspend fun read(owner: AuthScopeSnapshot, query: CompanionReadQuery): CompanionAnswer<WatchCompanionRead>

    /** The last lines spoken before [at]. [language] is the active subtitle track's tag. */
    suspend fun lines(
        owner: AuthScopeSnapshot,
        contentId: String,
        fileId: Int,
        at: Double,
        language: String?,
    ): CompanionAnswer<DialogueLines>

    /** The episodes before Previously on's window, or with [recapped] the ones it covers. */
    suspend fun earlier(
        owner: AuthScopeSnapshot,
        contentId: String,
        fileId: Int,
        cursor: String? = null,
        recapped: Boolean = false,
        appLanguage: String? = null,
        original: Boolean = false,
    ): CompanionAnswer<EarlierEpisodes>

    /** Asks for a recap, or the translation of a ready one. Sent once, never retried underneath. */
    suspend fun requestRecap(
        owner: AuthScopeSnapshot,
        contentId: String,
        request: RecapRequest,
    ): CompanionAnswer<RecapSection>
}

class WatchCompanionV2Api(
    private val client: HttpClient,
    private val tokens: TokenManager,
    private val gate: ApiV2Gate,
    /** Sends the paid request: one the engine never sends again after a lost connection. */
    private val nonReplayingClient: HttpClient = client,
) : WatchCompanionApi {

    override suspend fun captureOwner(): AuthScopeSnapshot? = tokens.captureProfileScope()

    override suspend fun capability(owner: AuthScopeSnapshot): ApiResult<WatchCompanionCapability> =
        call<WatchCompanionCapability>(owner) { client.get("/api/v2/capabilities/watch-companion") { owned(owner) } }.result

    override suspend fun read(owner: AuthScopeSnapshot, query: CompanionReadQuery): CompanionAnswer<WatchCompanionRead> =
        call(owner) {
            client.get("${watch(query.contentId)}/companion") {
                owned(owner)
                query.fileId?.let { parameter("file_id", it) }
                if (query.titlePage) parameter("title_page", true)
                if (query.openLastSeason) parameter("open", "last_season")
                query.at?.let { parameter("at", wireSeconds(it)) }
                parameter("app_language", query.appLanguage)
                if (query.original) parameter("original", true)
            }
        }

    override suspend fun lines(
        owner: AuthScopeSnapshot,
        contentId: String,
        fileId: Int,
        at: Double,
        language: String?,
    ): CompanionAnswer<DialogueLines> = call(owner) {
        client.get("${watch(contentId)}/dialogue/lines") {
            owned(owner)
            parameter("file_id", fileId)
            parameter("at", wireSeconds(at))
            language?.let { parameter("language", it) }
        }
    }

    override suspend fun earlier(
        owner: AuthScopeSnapshot,
        contentId: String,
        fileId: Int,
        cursor: String?,
        recapped: Boolean,
        appLanguage: String?,
        original: Boolean,
    ): CompanionAnswer<EarlierEpisodes> = call(owner) {
        client.get("${watch(contentId)}/companion/earlier") {
            owned(owner)
            parameter("file_id", fileId)
            cursor?.let { parameter("cursor", it) }
            if (recapped) parameter("recapped", true)
            appLanguage?.let { parameter("app_language", it) }
            if (original) parameter("original", true)
        }
    }

    override suspend fun requestRecap(
        owner: AuthScopeSnapshot,
        contentId: String,
        request: RecapRequest,
    ): CompanionAnswer<RecapSection> = call(owner) {
        nonReplayingClient.post("${watch(contentId)}/companion/recaps") {
            owned(owner)
            singleAttempt()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
    }

    private suspend inline fun <reified T> call(
        owner: AuthScopeSnapshot,
        crossinline send: suspend () -> HttpResponse,
    ): CompanionAnswer<T> {
        var retryAfter: Int? = null
        val result = ownedV2Call<T, T>(
            gate, tokens, owner, OwnerPolicy.PROFILE,
            block = {
                send().also { retryAfter = it.headers[HttpHeaders.RetryAfter]?.trim()?.toIntOrNull()?.takeIf { s -> s >= 0 } }
            },
            project = { it },
        )
        return CompanionAnswer(result, retryAfter)
    }

    private fun HttpRequestBuilder.owned(owner: AuthScopeSnapshot) {
        authScope(owner)
        requireSiloAuth()
    }

    private fun watch(contentId: String) = "/api/v2/watch/${contentId.encodeURLPathPart()}"
}

/** Seconds as the server reads them: plain digits with at most three decimals, never an exponent. */
internal fun wireSeconds(seconds: Double): String {
    val millis = (seconds.coerceAtLeast(0.0) * 1_000).toLong()
    val fraction = (millis % 1_000).toString().padStart(3, '0').trimEnd('0')
    return if (fraction.isEmpty()) "${millis / 1_000}" else "${millis / 1_000}.$fraction"
}
