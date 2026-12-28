package org.siloserver.silo.network.api

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.safeApiV2Call
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.freshSiloAuth
import org.siloserver.silo.network.requireSiloAuth
import org.siloserver.silo.network.singleAttempt
import org.siloserver.silo.network.skipSiloAuth

/**
 * Phone PIN entry (`/api/v2/pin-requests`): a TV asks for a profile's PIN and
 * a phone, or a browser, answers.
 *
 * The code, the PIN and the profile token are secrets. The models that carry
 * them redact `toString`, and none of them goes into a path or a query.
 */
interface PinRequestApi {
    /** Whether [serverUrl] takes PINs from phones. A server without the feature answers 404. */
    suspend fun capability(serverUrl: String): ApiResult<PinRequestCapability>

    /** The TV asks for [profileId]'s PIN. Replaces the session's previous request. */
    suspend fun start(
        scope: AuthScopeSnapshot,
        profileId: String,
        deviceName: String,
        devicePlatform: String,
    ): ApiResult<PinRequestStarted>

    suspend fun poll(scope: AuthScopeSnapshot, id: String): ApiResult<PinRequestPoll>

    suspend fun cancel(scope: AuthScopeSnapshot, id: String): ApiResult<Unit>

    /** What request [id] is for, readable only by the account that made it. */
    suspend fun summary(scope: AuthScopeSnapshot, id: String): ApiResult<PinRequestSummary>

    suspend fun verify(scope: AuthScopeSnapshot, id: String, pin: String): ApiResult<PinRequestVerdict>

    /** What the request behind [code] is for. Needs no account. */
    suspend fun lookupCodeAt(serverUrl: String, code: String): ApiResult<PinRequestSummary>

    suspend fun verifyCodeAt(serverUrl: String, code: String, pin: String): ApiResult<PinRequestVerdict>
}

@Serializable
data class PinRequestCapability(val state: String) {
    val isAvailable: Boolean get() = state == "available"
}

@Serializable
data class PinRequestStarted(
    val id: String,
    /** Holds the code, as the link's fragment. */
    @SerialName("verification_uri") val verificationUri: String,
    @SerialName("expires_in") val expiresInSeconds: Long,
    @SerialName("poll_after") val pollAfterSeconds: Long = DEFAULT_POLL_SECONDS,
) {
    override fun toString(): String = "PinRequestStarted(<redacted>)"
}

@Serializable
data class PinRequestPoll(
    val status: String,
    @SerialName("poll_after") val pollAfterSeconds: Long = DEFAULT_POLL_SECONDS,
    @SerialName("profile_token") val profileToken: String? = null,
) {
    override fun toString(): String = "PinRequestPoll(status=$status)"
}

@Serializable
data class PinRequestSummary(
    val status: String,
    @SerialName("profile_name") val profileName: String,
    @SerialName("device_name") val deviceName: String,
) {
    override fun toString(): String = "PinRequestSummary(status=$status)"
}

@Serializable
data class PinRequestVerdict(val valid: Boolean, val status: String)

object PinRequestStatus {
    const val PENDING = "pending"
    const val APPROVED = "approved"
    const val FAILED = "failed"
}

private const val DEFAULT_POLL_SECONDS = 2L

@Serializable
private class StartBody(
    @SerialName("profile_id") val profileId: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("device_platform") val devicePlatform: String,
)

@Serializable
private class PinBody(val pin: String)

@Serializable
private class CodeBody(val code: String)

@Serializable
private class CodePinBody(val code: String, val pin: String)

/** The server's limit on the name a TV gives itself. */
private const val MAX_DEVICE_NAME = 128

class DefaultPinRequestApi(private val client: HttpClient, private val gate: ApiV2Gate) : PinRequestApi {

    override suspend fun capability(serverUrl: String): ApiResult<PinRequestCapability> =
        safeApiV2Call(ApiV2Gate.Unrestricted) {
            client.get(at(serverUrl, "/capability")) { skipSiloAuth() }.requireAuthStatus(200)
        }

    override suspend fun start(
        scope: AuthScopeSnapshot,
        profileId: String,
        deviceName: String,
        devicePlatform: String,
    ): ApiResult<PinRequestStarted> = safeApiV2Call(gate.forServer(scope.serverId)) {
        client.post(PATH) {
            asAccount(scope)
            // Sent once, so an expired token is renewed first rather than after its 401.
            freshSiloAuth()
            singleAttempt()
            json(StartBody(profileId, deviceName.take(MAX_DEVICE_NAME), devicePlatform))
        }.requireAuthStatus(201)
    }

    override suspend fun poll(scope: AuthScopeSnapshot, id: String): ApiResult<PinRequestPoll> =
        safeApiV2Call(gate.forServer(scope.serverId)) {
            client.get(request(id)) { asAccount(scope) }.requireAuthStatus(200)
        }

    override suspend fun cancel(scope: AuthScopeSnapshot, id: String): ApiResult<Unit> =
        safeApiV2Call(gate.forServer(scope.serverId)) {
            client.delete(request(id)) { asAccount(scope) }.requireAuthStatus(204)
        }

    override suspend fun summary(scope: AuthScopeSnapshot, id: String): ApiResult<PinRequestSummary> =
        safeApiV2Call(gate.forServer(scope.serverId)) {
            client.get("${request(id)}/summary") {
                asAccount(scope)
                // Renewed first, so a failed renewal isn't taken for a sign-out.
                freshSiloAuth()
            }.requireAuthStatus(200)
        }

    override suspend fun verify(scope: AuthScopeSnapshot, id: String, pin: String): ApiResult<PinRequestVerdict> =
        safeApiV2Call(gate.forServer(scope.serverId)) {
            client.post("${request(id)}/verify") {
                asAccount(scope)
                // A PIN check counts towards the lockout, so it is never sent
                // twice: an expired token is renewed first, not after its 401.
                freshSiloAuth()
                singleAttempt()
                json(PinBody(pin))
            }.requireAuthStatus(200)
        }

    override suspend fun lookupCodeAt(serverUrl: String, code: String): ApiResult<PinRequestSummary> =
        safeApiV2Call(ApiV2Gate.Unrestricted) {
            client.post(at(serverUrl, "/lookup")) {
                skipSiloAuth()
                json(CodeBody(code))
            }.requireAuthStatus(200)
        }

    override suspend fun verifyCodeAt(serverUrl: String, code: String, pin: String): ApiResult<PinRequestVerdict> =
        safeApiV2Call(ApiV2Gate.Unrestricted) {
            client.post(at(serverUrl, "/verify")) {
                skipSiloAuth()
                singleAttempt()
                json(CodePinBody(code, pin))
            }.requireAuthStatus(200)
        }

    /** The account alone: a PIN request belongs to the login session, never to the profile in use. */
    private fun HttpRequestBuilder.asAccount(scope: AuthScopeSnapshot) {
        authScope(scope.copy(profileId = null, profileToken = null))
        requireSiloAuth()
    }

    private inline fun <reified T> HttpRequestBuilder.json(body: T) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun request(id: String): String = "$PATH/${id.encodeURLPathPart()}"

    private fun at(serverUrl: String, path: String): String = "${serverUrl.trimEnd('/')}$PATH$path"

    private companion object {
        const val PATH = "/api/v2/pin-requests"
    }
}
