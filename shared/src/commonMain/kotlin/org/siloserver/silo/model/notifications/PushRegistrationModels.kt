package org.siloserver.silo.model.notifications

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PushDeviceRegisterRequest(
    val platform: String,
    val token: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("push_mode") val pushMode: String = "private_push",
) { override fun toString() = "PushDeviceRegisterRequest(<redacted>)" }

/** What a server's push registration capabilities report for this client. */
data class PushRegistrationCapability(
    val registrationAvailable: Boolean,
    /** A registration at a new generation records the calling login session. False on servers that predate it. */
    val bindsLoginSession: Boolean,
    /** The account that owns this device's installation can reset it after losing its key. False on servers that predate it. */
    val installationResetAvailable: Boolean = false,
)

@Serializable
data class PushDeviceRegisterResponse(
    val id: String,
    @SerialName("push_mode") val pushMode: String,
    val generation: String,
    @SerialName("server_device_id") val serverDeviceId: String,
    /**
     * The registering server's deployment identity (`GET /api/v2/system/identity`),
     * which its pushes name as `silo_server_id`. Null from servers that predate it.
     */
    @SerialName("server_id") val serverId: String? = null,
)
