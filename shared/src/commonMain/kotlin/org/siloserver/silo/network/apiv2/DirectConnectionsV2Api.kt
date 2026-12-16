package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.localroute.stayOnSavedAddress
import org.siloserver.silo.network.requireSiloAuth

/** `POST /api/v2/direct-connections/enrollment` on success. RFC 3339 [expiresAt]. */
@Serializable
data class DirectEnrollmentV2(
    val ticket: String,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("coordination_url") val coordinationUrl: String? = null,
) {
    // The ticket is a credential.
    override fun toString(): String = "DirectEnrollmentV2(ticket=<redacted>, expiresAt=$expiresAt)"
}

/** How `GET /api/v2/capabilities/direct-connections` answered. */
sealed interface DirectCapabilityReadV2 {
    /** HTTP 200: the document exactly as the server sent it, for the Silo Direct client. */
    class Document(val body: String) : DirectCapabilityReadV2 {
        override fun toString(): String = "Document(<${body.length} chars>)"
    }

    /** Any other status, with the problem code and the `Retry-After` seconds when present. */
    data class Refused(val status: Int, val code: String, val retryAfterSeconds: Long?) : DirectCapabilityReadV2

    /** No response: a failed connection, or a request this build must not send. */
    data object Unreachable : DirectCapabilityReadV2
}

/**
 * The Direct connections operations a signed-in app calls itself (the server's
 * `docs/direct-connections-api.md`). The Silo Direct bundle makes the
 * registration, netmap and signal calls on its own ticket.
 *
 * Every call stays on the saved address: control stays on the HTTPS address
 * the app saved, never on the local route.
 */
class DirectConnectionsV2Api(
    private val client: HttpClient,
    private val gate: ApiV2Gate,
) {
    /**
     * The capability document as fetched: the bundle takes it unchanged, so it
     * is returned as text, not re-encoded.
     */
    suspend fun capability(scope: AuthScopeSnapshot): DirectCapabilityReadV2 {
        gate.blocked()?.let { return DirectCapabilityReadV2.Refused(it.code, it.error, null) }
        return try {
            val response = client.get(CAPABILITY_PATH) {
                authScope(scope); requireSiloAuth(); stayOnSavedAddress()
            }
            if (response.status == HttpStatusCode.OK) {
                DirectCapabilityReadV2.Document(response.bodyAsText())
            } else {
                DirectCapabilityReadV2.Refused(
                    status = response.status.value,
                    code = response.toApiV2Error().error,
                    retryAfterSeconds = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull(),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DirectCapabilityReadV2.Unreachable
        }
    }

    /**
     * HTTP 200 [DirectEnrollmentV2] for this device (the auth plugin sends
     * `X-Silo-Device-Id`) under the login session of [scope].
     */
    suspend fun enroll(scope: AuthScopeSnapshot, nodeKey: String, connectionPath: String): ApiResult<DirectEnrollmentV2> =
        ownedV2Call<DirectEnrollmentV2, DirectEnrollmentV2>(gate, null, null, OwnerPolicy.FULL, HttpStatusCode.OK, {
            client.post(ENROLLMENT_PATH) {
                authScope(scope); requireSiloAuth(); stayOnSavedAddress()
                contentType(ContentType.Application.Json)
                setBody(JsonObject(mapOf("node_key" to JsonPrimitive(nodeKey), "connection_path" to JsonPrimitive(connectionPath))))
            }
        }) { it }

    /** HTTP 204: withdraws this device's enrollment. A device with none also gets 204. */
    suspend fun withdraw(scope: AuthScopeSnapshot): ApiResult<Unit> =
        ownedV2Call<Unit, Unit>(gate, null, null, OwnerPolicy.FULL, HttpStatusCode.NoContent, {
            client.delete(ENROLLMENT_PATH) { authScope(scope); requireSiloAuth(); stayOnSavedAddress() }
        }) { it }

    private companion object {
        const val CAPABILITY_PATH = "/api/v2/capabilities/direct-connections"
        const val ENROLLMENT_PATH = "/api/v2/direct-connections/enrollment"
    }
}
