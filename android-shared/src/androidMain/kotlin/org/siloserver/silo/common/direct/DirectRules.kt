package org.siloserver.silo.common.direct

import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.siloserver.direct.ConnectionPath
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.DirectCapabilityReadV2
import org.siloserver.silo.network.apiv2.DirectEnrollmentV2

/**
 * The Silo Direct storage key for one server and one account:
 * `silo-direct-v1:`, then for [serverId] and then [userId] its length in UTF-8
 * bytes, a colon and the value. Lengths make it impossible to read two ways.
 */
fun directStorageKey(serverId: String, userId: String): String =
    "silo-direct-v1:" + listOf(serverId, userId).joinToString("") { "${it.encodeToByteArray().size}:$it" }

/** The client [account] should have, or why it has none. */
internal fun clientKeyOf(account: DirectAccount?): Pair<DirectClientKey?, String> {
    if (account == null) return null to "no_server"
    if (!account.signedIn) return null to "signed_out"
    // Silo rule 8: a plain-HTTP address never enrolls, so it gets no client.
    if (!isHttps(account.baseUrl)) return null to "not_https"
    val deviceId = account.deviceId?.takeIf { it.isNotBlank() } ?: return null to "missing_device_id"
    val serverId = account.serverId?.takeIf { it.isNotBlank() } ?: return null to "missing_server_id"
    val userId = account.userId?.takeIf { it.isNotBlank() } ?: return null to "missing_account_id"
    return DirectClientKey(account.baseUrl, deviceId, directStorageKey(serverId, userId)) to ""
}

internal fun isHttps(url: String): Boolean = url.trim().startsWith("https://", ignoreCase = true)

/**
 * Whether [scope] is [account]'s own durable login: the same saved server and
 * the same saved account, and no borrowed (temporary) credential.
 */
internal fun isAccountLogin(scope: AuthScopeSnapshot?, account: DirectAccount): Boolean =
    scope != null &&
        scope.credentialGenerationId == null &&
        scope.serverId == account.entryId &&
        account.localAccountId != null &&
        scope.accountId == account.localAccountId

/**
 * Null when the capability [document] lets this account use Direct (`state`
 * is `available` and `allowed` is true), else why not. Decides only whether a
 * client is made; the client reads the rest of the document itself.
 */
internal fun capabilityRefusal(document: String): String? {
    val head = try {
        Json.parseToJsonElement(document) as? JsonObject
    } catch (e: Exception) {
        null
    } ?: return "capability_unreadable"
    val state = (head["state"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val allowed = (head["allowed"] as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true"
    return when {
        state != "available" -> "capability_unavailable"
        !allowed -> "capability_not_allowed"
        else -> null
    }
}

/**
 * Whether [document] offers Direct to this account while the API host takes no
 * connections yet. The client reads such a document as no host, and nothing
 * announces that the host became ready.
 */
internal fun directHostNotReady(document: String): Boolean {
    if (capabilityRefusal(document) != null) return false
    val hosts = (Json.parseToJsonElement(document) as? JsonObject)?.get("hosts") as? JsonArray ?: return false
    val api = hosts.filterIsInstance<JsonObject>()
        .firstOrNull { (it["host_id"] as? JsonPrimitive)?.content == "api" } ?: return false
    return (api["state"] as? JsonPrimitive)?.content != "available"
}

/** The `playback.connection_path` setting's value; anything but `direct_only` is automatic. */
fun connectionPathOf(setting: String?): ConnectionPath =
    if (setting == ConnectionPath.DIRECT_ONLY.wire) ConnectionPath.DIRECT_ONLY else ConnectionPath.AUTOMATIC

/** An RFC 3339 UTC time, with or without fractional seconds, as Unix milliseconds. Null when unreadable. */
fun rfc3339UtcMillis(text: String): Long? = try {
    Instant.parse(text.trim()).toEpochMilli()
} catch (e: Exception) {
    null
}

/** How an enrollment call's [result] answers the `enroll` action. */
fun enrollAnswerOf(result: ApiResult<DirectEnrollmentV2>): EnrollAnswer = when (result) {
    is ApiResult.Success -> rfc3339UtcMillis(result.data.expiresAt)
        ?.let { EnrollAnswer.Ticket(result.data.ticket, it) }
        // A 200 whose expiry can't be read is no ticket; the bundle backs off and asks again.
        ?: EnrollAnswer.NoResponse
    // A status 0 is the app's own refusal (an owner change, an unreadable
    // body, an outdated server): the server never answered with a problem.
    is ApiResult.Error -> if (result.code > 0) EnrollAnswer.Problem(result.error) else EnrollAnswer.NoResponse
    is ApiResult.NetworkError -> EnrollAnswer.NoResponse
}

/** How a capability read answers. Only a 503 with `Retry-After` asks for the one retry. */
fun capabilityAnswerOf(read: DirectCapabilityReadV2): CapabilityAnswer = when (read) {
    is DirectCapabilityReadV2.Document -> CapabilityAnswer.Document(read.body)
    is DirectCapabilityReadV2.Refused -> {
        val after = read.retryAfterSeconds
        if (read.status == 503 && after != null && after >= 0) {
            CapabilityAnswer.RetryAfter(after)
        } else if (read.status == 404) {
            CapabilityAnswer.Unsupported
        } else {
            CapabilityAnswer.Failed(read.code.ifEmpty { "status_${read.status}" })
        }
    }
    DirectCapabilityReadV2.Unreachable -> CapabilityAnswer.Failed("unreachable")
}
