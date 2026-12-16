package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonPrimitive

/** A login can be renewed without forgetting its account or local downloads. */
class EnrollmentLogin internal constructor(
    internal val server: String,
    internal val account: String,
    internal val user: String,
    internal val verifiedServer: String?,
    internal val login: String,
    val name: String,
    val serverName: String,
    val restored: SyncAccount? = null,
    internal val restoredJoin: String? = null,
    internal val origin: String? = null,
    internal val enableSync: Boolean = false,
    internal val resume: SyncEnrollmentCoordinator? = null,
) {
    internal fun forRenewal(enableSync: Boolean, coordinator: SyncEnrollmentCoordinator?) =
        EnrollmentLogin(server, account, user, verifiedServer, login, name, serverName,
            origin = origin, enableSync = enableSync, resume = coordinator)

    internal fun forRestoredAccount(member: SyncAccount, join: String) =
        EnrollmentLogin(server, account, user, verifiedServer, login, name, serverName, member, join, origin)

    internal fun matches(current: EnrollmentLogin, renewed: Boolean = false): Boolean =
        server == current.server && account == current.account && user == current.user && origin == current.origin &&
            (verifiedServer == null || verifiedServer == current.verifiedServer) &&
            (login != current.login) == renewed
}

class EnrollmentRefused internal constructor(val signInAgain: Boolean, val disabled: Boolean = false, internal val passwordOnly: Boolean = false) : Exception()
class EnrollmentPinRequired internal constructor(val profile: String, val wrong: Boolean = false) : Exception()

/** Check the login before asking for a PIN, creating a key or spending a challenge. */
internal suspend fun SyncRoute.enrollmentHeaders(
    headers: Map<String, String>,
    pinProfile: String?,
    pin: String?,
): Map<String, String> {
    val api = "$base/api/v2"
    val bearer = mapOf("Authorization" to headers.getValue("Authorization"))
    var checkHeaders = headers
    val access = try {
        request("$api/auth/keys/session", headers = headers).body
    } catch (e: SyncProblem) {
        if (e.problem != "profile_verification_required" || "X-Profile-Token" !in headers) throw e
        checkHeaders = bearer
        request("$api/auth/keys/session", headers = checkHeaders).body
    }
    if (access["manage"] != JsonPrimitive(true)) {
        throw EnrollmentRefused(access["manage"] == JsonPrimitive(false) && access["sign_in_again"] == JsonPrimitive(true))
    }
    if (access["approve"] == JsonPrimitive(true) && "X-Profile-Id" in checkHeaders) return checkHeaders

    val main = request("$api/profiles", headers = bearer).body.objects("items").single { it["is_primary"] == JsonPrimitive(true) }
    val id = main.str("id").also { require(it.matches(Regex("[A-Za-z0-9_-]+"))) }
    val owner = bearer + ("X-Profile-Id" to id)
    if (main["has_pin"] == JsonPrimitive(false)) return owner
    require(main["has_pin"] == JsonPrimitive(true))
    if (pinProfile != id || pin.isNullOrEmpty()) throw EnrollmentPinRequired(id)
    require(pin.matches(Regex("[0-9]{4}")))
    val result = request("$api/profiles/$id/verify-pin", "POST", emptyBody.set("pin", pin), bearer).body
    if (result["valid"] != JsonPrimitive(true)) throw EnrollmentPinRequired(id, wrong = true)
    return owner + ("X-Profile-Token" to result.str("profile_token").also { require(it.isNotBlank()) })
}
