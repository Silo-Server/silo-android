package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.siloserver.silo.issues.*
import org.siloserver.silo.network.*

class IssuesApi(
    private val client: HttpClient,
    private val gate: ApiV2Gate,
    private val tokens: TokenManager,
    private val commentClient: HttpClient = client,
) {
    private suspend inline fun <reified T> call(
        owner: AuthScopeSnapshot,
        path: String = "",
        method: HttpMethod = HttpMethod.Get,
        expected: HttpStatusCode = HttpStatusCode.OK,
        transport: HttpClient = client,
        crossinline requestBody: HttpRequestBuilder.() -> Unit = {},
        crossinline project: (T) -> T = { it },
    ): ApiResult<T> {
        var retryAfter = false
        val result = ownedV2Call(gate, tokens, owner, expected = expected, block = {
            transport.request("/api/v2/issues$path") {
                authScope(owner)
                requireSiloAuth()
                this.method = method
                requestBody()
            }.also { retryAfter = it.headers[HttpHeaders.RetryAfter] != null }
        }, project = project)
        // A 429 without Retry-After can be the open report quota. Daily and
        // request limits carry a delay, even when its value isn't parseable.
        return if (result is ApiResult.Error && result.code == 429 && retryAfter) {
            result.copy(error = "issue_retry_later")
        } else result
    }

    internal suspend fun status(owner: AuthScopeSnapshot) = call<IssueStatus>(owner, "/status")

    internal suspend fun list(owner: AuthScopeSnapshot, filter: String?, cursor: String?) =
        call<IssuePage>(owner, requestBody = {
            filter?.let { parameter("status", it) }
            cursor?.let { parameter("cursor", it) }
        }) { page -> page.copy(items = page.items.map { it.visible() }) }

    internal suspend fun create(owner: AuthScopeSnapshot, body: IssueSubmission) =
        call<IssueReport>(owner, method = HttpMethod.Post, expected = HttpStatusCode.Created, requestBody = {
            contentType(ContentType.Application.Json)
            setBody(body)
        }) { it.visible() }

    private fun path(id: String): String {
        require(safeReportId(id))
        return "/$id"
    }

    internal suspend fun report(owner: AuthScopeSnapshot, id: String) =
        call<IssueReport>(owner, path(id)) { require(it.id == id); it.visible() }

    internal suspend fun change(owner: AuthScopeSnapshot, id: String, reopen: Boolean) =
        call<IssueReport>(owner, path(id) + if (reopen) "/reopen" else "/resolve", HttpMethod.Post) {
            require(it.id == id)
            it.visible()
        }

    internal suspend fun withdraw(owner: AuthScopeSnapshot, id: String) =
        call<Unit>(owner, path(id), HttpMethod.Delete, HttpStatusCode.NoContent)

    internal suspend fun comment(owner: AuthScopeSnapshot, id: String, text: String, disclosed: Boolean) =
        call<IssueActivity>(owner, path(id) + "/comments", HttpMethod.Post, HttpStatusCode.Created, commentClient, requestBody = {
            freshSiloAuth()
            singleAttempt()
            val json = buildJsonObject {
                put("body", text)
                if (disclosed) put("tracker_disclosure_shown", true)
            }.toString().encodeToByteArray()
            // An OkHttp 503 follow-up can replay even with connection retries off.
            // Ktor marks a channel body one-shot at the engine boundary.
            setBody(object : OutgoingContent.ReadChannelContent() {
                override val contentType = ContentType.Application.Json
                override val contentLength = json.size.toLong()
                override fun readFrom() = ByteReadChannel(json)
            })
        })
}
