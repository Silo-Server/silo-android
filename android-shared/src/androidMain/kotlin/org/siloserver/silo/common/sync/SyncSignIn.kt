package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.siloserver.silo.model.auth.LoginResponse

internal class SyncSession(
    val serverId: String,
    val accountId: String,
    val login: LoginResponse?,
    val personKeyId: String?,
    val createdAt: String?,
    val tlsPin: String?,
    val pinned: Boolean,
)

internal fun signSyncEnvelope(
    purpose: String,
    challenge: JsonObject,
    fields: JsonObject,
    signer: SyncKey,
    device: SyncKey? = null,
): JsonObject {
    val payload = buildJsonObject {
        put("purpose", purpose)
        put("server_id", challenge.str("server_id"))
        put("challenge", challenge.str("challenge").also { it.raw(32) })
        val now = challenge.number("server_time")
        put("iat", now)
        put("exp", now + 120)
        fields.forEach { (key, value) -> put(key, value) }
    }.toString().encodeToByteArray().b64()
    val message = "silo-sync-v1.$purpose.$payload"
    return buildJsonObject {
        put("kid", signer.kid)
        put("payload", payload)
        put("sig", signer.sign(message))
        if (device != null) put("device_sig", device.sign(message))
    }
}

internal class SyncSignIn(private val transport: SyncTransport, private val name: String) {
    suspend fun identity(address: String): String =
        transport.request("${httpsAddress(address)}/api/v2/system/identity").body.str("server_id")

    suspend fun enrollmentCapability(address: String, serverId: String): JsonObject {
        val body = try {
            transport.request("${serverAddress(address)}/api/v2/auth/keys/capability").body
        } catch (failure: SyncProblem) {
            if (failure.status != 404) throw failure
            throw EnrollmentRefused(signInAgain = false, disabled = true, passwordOnly = true)
        }
        require(body.str("server_id") == serverId)
        val passwordOnly = body.str("state") in setOf("disabled", "unsupported", "not_configured")
        if (passwordOnly || body["enroll"] == JsonPrimitive(false)) {
            throw EnrollmentRefused(signInAgain = false, disabled = true, passwordOnly = passwordOnly)
        }
        require(body.str("state") == "available" && body["enroll"] == JsonPrimitive(true))
        return body
    }

    suspend fun authenticate(
        address: String,
        serverId: String,
        device: SyncKey,
        person: SyncKey?,
        code: String? = null,
        headers: Map<String, String> = emptyMap(),
        expectedAccount: String? = null,
        expectedPin: String? = null,
        requirePinned: Boolean = false,
        enrollmentCapability: JsonObject? = null,
    ): SyncSession {
        val url = serverAddress(address)
        // An invitation is transferable. The sealed reply cannot protect the code in the request.
        if (code != null && (transport !is SyncRoute || !transport.permitsCredential(url, expectedPin))) {
            throw SyncPinMismatch()
        }
        val base = "$url/api/v2/auth"
        val purpose = when {
            code != null -> "redeem"
            headers.containsKey("Authorization") -> "enroll"
            person != null -> "introduce"
            else -> "sign-in"
        }
        val c = enrollmentCapability ?: transport.request("$base/keys/capability").body
        if (requirePinned && (expectedPin == null || (transport as? SyncRoute)?.presented != expectedPin)) throw SyncPinMismatch()
        require(c.str("server_id") == serverId && c.str("state") == "available" && c.str("protocol") == "silo-sync-v1")
        require(JsonPrimitive("ES256") in c.getValue("signature_suites").jsonArray)
        require(JsonPrimitive("P256-HKDF-SHA256-AES256GCM") in c.getValue("sealed_reply_suites").jsonArray)
        val enabled = when (purpose) { "redeem" -> "app_codes"; "sign-in" -> "sign_in"; else -> purpose }
        require(c[enabled]?.jsonPrimitive?.booleanOrNull == true)
        val challenge = transport.request("$base/keys/challenge", "POST", emptyBody).body
        require(challenge.str("server_id") == serverId)
        val reply = SyncKey.fromScalar(SyncKey.scalar())
        val fields = buildJsonObject {
            put("origin", url.toHttpUrl().newBuilder().encodedPath("/").build().toString().removeSuffix("/"))
            put("reply_key", reply.point.b64())
            if (purpose != "sign-in") {
                put("device_key", device.point.b64())
                put("device_name", name.take(128))
                put("device_platform", "android")
                if (code != null) put("code", code.also { it.raw(32) })
            }
        }
        val envelope = signSyncEnvelope(purpose, challenge, fields, person ?: device, device.takeIf { purpose != "sign-in" })
        val payload = if (purpose == "redeem" || purpose == "enroll") buildJsonObject {
            put("person_key", requireNotNull(person).point.b64())
            put("message", envelope)
        } else envelope
        val path = if (purpose == "redeem") "app-codes/redeem" else "keys/$purpose"
        val response = transport.request("$base/$path", "POST", payload, headers)
        val opened = reply.reply(challenge.str("challenge").raw(32), response.body)
        val accountId = opened.str("account_id")
        if (expectedAccount != null) require(accountId == expectedAccount)
        if (opened.str("status") == "approval_required") {
            require(purpose == "introduce" || purpose == "sign-in")
            return SyncSession(serverId, accountId, null, null, null, expectedPin, false)
        }
        require(opened.str("status") == "signed_in")
        val tokens = opened.getValue("tokens").jsonObject
        val login = wireJson.decodeFromJsonElement<LoginResponse>(tokens)
        require(login.user.id == accountId && login.expiresIn > 0 && login.accessToken.isNotBlank() && login.refreshToken.isNotBlank())
        val pin = opened.getValue("local_route").jsonObject.str("spki_sha256").routePin()
        val route = transport as? SyncRoute
        if (expectedPin != null && pin != expectedPin || route?.presented != null && route.presented != pin) throw SyncPinMismatch()
        val accepted = if (route != null && !route.reached && route.presented == null) expectedPin else pin
        return SyncSession(serverId, accountId, login, opened.optional("person_key_id"), tokens.optional("account_created_at"),
            accepted, route?.presented == pin || response.peer == pin)
    }
}
