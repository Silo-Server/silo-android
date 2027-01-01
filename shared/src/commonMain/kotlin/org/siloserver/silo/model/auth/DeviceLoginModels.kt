package org.siloserver.silo.model.auth

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DeviceLoginStartRequest(
    @SerialName("device_name") val deviceName: String? = null,
    @SerialName("device_platform") val devicePlatform: String? = null,
    @SerialName("client_purpose") val clientPurpose: String? = null,
    val temporary: Boolean? = null,
    /**
     * Session binding: base64url (no padding) of SHA-256 of the pairing
     * session's secret. Sent only to servers whose capability reports
     * `session_binding`; omitted otherwise.
     */
    val binding: String? = null,
)

/**
 * `deviceCode` is the TV-only secret used for polling; never display it.
 * `verificationUriComplete` is the URL encoded into the QR — scanning it
 * deep-links into the web app's activation page.
 */
@Serializable
data class DeviceLoginStartResponse(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("user_code") val userCode: String,
    @SerialName("match_code") val matchCode: String,
    @SerialName("verification_uri") val verificationUri: String,
    @SerialName("verification_uri_complete") val verificationUriComplete: String,
    @SerialName("expires_at") val expiresAt: String,  // ISO-8601 string; UI parses lazily
    @SerialName("expires_in") val expiresIn: Int,
    val interval: Int,
    @SerialName("device_name") val deviceName: String,
    @SerialName("device_platform") val devicePlatform: String,
    @SerialName("client_purpose") val clientPurpose: String? = null,
    val temporary: Boolean? = null,
)

@Serializable
data class DeviceLoginPollRequest(
    @SerialName("device_code") val deviceCode: String,
    /** The session secret behind the start request's `binding`, base64url without padding. */
    @SerialName("binding_secret") val bindingSecret: String? = null,
)

/**
 * Token fields are only populated on the first `approved` response — the
 * server marks the record consumed atomically, so the client must capture
 * them immediately on that single reply.
 *
 * `user` reuses the existing [User] type from [AuthModels.kt] (same wire
 * shape as `LoginResponse.user`).
 */
@Serializable
data class DeviceLoginPollResponse(
    val status: String,
    @SerialName("poll_after") val pollAfter: Int? = null,
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
    val user: User? = null,
    @SerialName("profile_id") val profileId: String? = null,
    @SerialName("profile_token") val profileToken: String? = null,
    val temporary: Boolean? = null,
    @SerialName("session_expires_at") val sessionExpiresAt: String? = null,
    /**
     * A pending request an approver has looked up. Servers that predate the
     * opened signal never send it, so absent reads as not opened.
     */
    val opened: Boolean = false,
    /**
     * The request's current expiry on a pending answer. A lookup on the
     * approving device extends it, so the device moves its local deadline to
     * it rather than replacing a code someone is approving.
     */
    @SerialName("expires_at") val expiresAt: String? = null,
)

@Serializable
data class DeviceLoginLookupResponse(
    val status: String,
    @SerialName("user_code") val userCode: String? = null,
    @SerialName("match_code") val matchCode: String? = null,
    @SerialName("device_name") val deviceName: String? = null,
    @SerialName("device_platform") val devicePlatform: String? = null,
    @SerialName("ip_address_hint") val ipAddressHint: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    /** When the TV asked, for the approval card's "just now". */
    @SerialName("requested_at") val requestedAt: String? = null,
    @SerialName("client_purpose") val clientPurpose: String? = null,
    val temporary: Boolean? = null,
    /** Deployment identity of the issuing server, when it knows one. */
    @SerialName("server_id") val serverId: String? = null,
    /** Display name of the issuing server, for the approval card. */
    @SerialName("server_name") val serverName: String? = null,
    /**
     * The request's session binding, when the device started it with one.
     * A phone approving several requests from one TV session trusts a
     * binding only from a request the person compared.
     */
    val binding: String? = null,
)

/**
 * `GET /auth/device/capability`. [deviceLoginAvailable] is false when the
 * server reports device sign-in is not configured; [cancel] and
 * [openedSignal] report the two Phase 1 additions and read false on servers
 * that predate them.
 */
@Serializable
data class DeviceLoginCapabilityResponse(
    @SerialName("remote_playback_handoff") val remotePlaybackHandoff: Boolean = false,
    @SerialName("protocol_versions") val protocolVersions: List<Int> = emptyList(),
    val deviceLoginAvailable: Boolean = true,
    val cancel: Boolean = false,
    val openedSignal: Boolean = false,
    /** The server checks a session binding on start and poll. */
    val sessionBinding: Boolean = false,
    /** Approving takes [DeviceLoginDecisionRequest.nearby]. */
    val nearbyApproval: Boolean = false,
)

@Serializable
data class DeviceLoginCancelResponse(
    val status: String,
)

/** The `error` of an approval whose server refuses [DeviceLoginDecisionRequest.nearby] as an unknown member; nothing was decided. */
const val NEARBY_NOT_KNOWN = "nearby_not_known"

@Serializable
data class DeviceLoginDecisionRequest(
    val token: String? = null,
    val code: String? = null,
    /**
     * Approving only: this phone found the device on its own network and the
     * person confirmed it there. Older servers refuse the member.
     */
    val nearby: Boolean? = null,
)

@Serializable
data class DeviceLoginDecisionResponse(
    val status: String,
)

enum class DeviceLoginStatus {
    Pending, Approved, Denied, Expired, Consumed, Canceled, Unknown;

    companion object {
        fun fromWire(raw: String): DeviceLoginStatus = when (raw) {
            "pending" -> Pending
            "approved" -> Approved
            "denied" -> Denied
            "expired" -> Expired
            "consumed" -> Consumed
            "canceled" -> Canceled
            else -> Unknown
        }
    }
}
