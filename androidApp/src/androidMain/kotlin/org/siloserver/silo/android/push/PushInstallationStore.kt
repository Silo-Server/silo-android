package org.siloserver.silo.android.push

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.siloserver.silo.model.notifications.PushDeviceRegisterRequest
import org.siloserver.silo.model.notifications.PushDeviceRegisterResponse
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.DefaultPushRegistrationApi.Companion.INSTALLATION_KEY_MISMATCH

private const val BINDING_CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L
/** How long a refusal that may pass is left alone: Apple's `heldGenerationRetryInterval`. */
private const val RECOVERY_HOLD_MS = 6 * 60 * 60 * 1000L

/**
 * [PushInstallation.refusal] for a reason that is not known and may be the lost
 * installation key this app can recover from: every refusal an older app version
 * recorded, and a 403 from a server that predates the installation reset.
 */
internal const val REFUSED_UNKNOWN = "push_registration_refused"
/** [PushInstallation.refusal] for a 401, which may only be a token that expired meanwhile. */
internal const val REFUSED_UNAUTHORIZED = "http_401"
/** [PushInstallation.refusal] for a lost installation key once a reset may have been sent, so it may no longer stand. */
internal const val REFUSED_BEFORE_RESET = "push_installation_reset_sent"

@Serializable
internal data class PushInstallation(
    val serverUrl: String,
    val deviceId: String,
    val key: String,
    val generation: Long,
    val intent: PushInstallationIntent,
    val acknowledged: Boolean = false,
    val receipt: PushDeviceRegisterResponse? = null,
    /**
     * Why the server refused this intent: its problem code (`http_<status>` without
     * one), [REFUSED_UNAUTHORIZED], [REFUSED_BEFORE_RESET] or [REFUSED_UNKNOWN]. It stands unless [recoveryDue].
     */
    val refusal: String? = null,
    /** When a refusal that may pass was last given; it is not sent again for [RECOVERY_HOLD_MS]. 0 for no wait. */
    val recoveryHeldAtMs: Long = 0,
    /**
     * This registration is uncertain and its login is being signed out (or its
     * server removed), so nobody will be left to replay it exactly: the next
     * registration supersedes it instead.
     */
    val ownerLeaving: Boolean = false,
    /**
     * The removal intent at this record's generation still has to reach the
     * server as a retirement, which needs only [key]: it is sent again after
     * the login that registered is gone, until the server answers for good.
     * Any newer generation supersedes it.
     */
    val retirement: PushRetirement? = null,
    /**
     * This record's generation was allocated for a server that advertises recording
     * the caller's login session, which it does only when it applies a new generation,
     * never on a replay. False on a record an older app version wrote or one allocated
     * for a server that does not advertise it: its registration may have no login
     * session there, so it gets one newer generation once the server advertises it.
     */
    val loginSessionBound: Boolean = false,
    /** When a saved server that is not active was last asked about binding, or about recovering from a refusal. */
    val bindingCheckedAtMs: Long = 0,
    /**
     * The server refused this record's rebinding for good. A first rebinding went back
     * to the registration it held; a replay of one stays pending and is not sent again
     * ([rebindReplayRefused]). The next ordinary registration binds it instead.
     */
    val rebindRefused: Boolean = false,
) {
    /**
     * A settled registration still without [loginSessionBound]. Never one the server
     * refused, one whose rebinding it refused, one being removed, or one whose login
     * is on its way out.
     */
    val needsLoginSessionBinding: Boolean
        get() = !loginSessionBound && !rebindRefused && acknowledged && refusal == null && !ownerLeaving && intent.registration != null

    /** At most daily, whatever the last answer was; a clock set back only asks sooner. */
    fun bindingCheckDue(nowMs: Long): Boolean = needsLoginSessionBinding && notCheckedToday(nowMs)

    private fun notCheckedToday(nowMs: Long) = bindingCheckedAtMs !in (nowMs - BINDING_CHECK_INTERVAL_MS + 1)..nowMs

    /**
     * A refusal that a server offering the installation reset may lift: the
     * installation is under a lost key, the login's token had expired, or the
     * reason is not known. The answer to the next registration records
     * the reason, so a refusal for anything else is asked about once, then stands.
     */
    fun recoveryDue(nowMs: Long): Boolean = when (refusal) {
        REFUSED_UNKNOWN, REFUSED_BEFORE_RESET -> true
        INSTALLATION_KEY_MISMATCH, REFUSED_UNAUTHORIZED -> recoveryHeldAtMs !in (nowMs - RECOVERY_HOLD_MS + 1)..nowMs
        else -> false
    }

    /** [recoveryDue] for a saved server that is not active, at most daily: it may never offer the reset. */
    fun recoveryCheckDue(nowMs: Long): Boolean =
        recoveryDue(nowMs) && intent.registration != null && notCheckedToday(nowMs)

    /**
     * A rebinding not yet confirmed, the only pending intent that keeps a [receipt]:
     * the server confirmed the same registration before it, so it changes nothing the
     * server delivers whether or not it landed.
     */
    val rebindingUnconfirmed: Boolean
        get() = !acknowledged && receipt != null && intent.registration != null

    /** A rebinding whose replay the server refused for good: kept, but never sent again. */
    val rebindReplayRefused: Boolean
        get() = rebindingUnconfirmed && rebindRefused

    /** The server delivers to this registration: it confirmed it, or the same one before a rebinding. */
    val deliversPushes: Boolean
        get() = refusal == null && intent.registration != null && (acknowledged || rebindingUnconfirmed)

    override fun toString() = "PushInstallation(<redacted>)"
}

/** A queued retirement of [generation], first queued at [queuedAtMs] (epoch milliseconds). */
@Serializable
internal data class PushRetirement(val generation: Long, val queuedAtMs: Long)

@Serializable
internal data class PushInstallationIntent(
    val serverId: String,
    val loginId: String,
    val profileId: String,
    val profileToken: String?,
    /** null is the ordered removal verb. */
    val registration: PushDeviceRegisterRequest?,
    /**
     * The saved account on [serverId] that holds this installation; null on
     * records written before accounts, which the next registration replaces.
     */
    val accountId: String? = null,
) { override fun toString() = "PushInstallationIntent(<redacted>)" }

internal interface PushInstallationStore {
    suspend fun read(): List<PushInstallation>
    suspend fun write(records: List<PushInstallation>)
}

/** Private, non-backed-up installation proof and exact pending intent. Never reset on read errors. */
internal class FilePushInstallationStore(private val root: File) : PushInstallationStore {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "push-installations-v2"))
    private val lockFile by lazy {
        check(root.mkdirs() || root.isDirectory)
        RandomAccessFile(File(root, "owner.lock"), "rw")
    }
    private val ownerLock by lazy { requireNotNull(lockFile.channel.tryLock()) { "Push persistence already owned" } }
    private val marker = File(root, "initialized")
    private val file = AtomicFile(File(root, "installations.json"))
    override suspend fun read(): List<PushInstallation> = withContext(Dispatchers.IO) {
        check(ownerLock.isValid)
        if (!file.baseFile.exists() && !File(root, "installations.json.bak").exists()) {
            check(!marker.exists()) { "Push installation proof is missing" }
            emptyList()
        } else file.openRead().use { SiloJson.decodeFromString(it.readBytes().decodeToString()) }
    }
    override suspend fun write(records: List<PushInstallation>) = withContext(Dispatchers.IO + NonCancellable) {
        check(ownerLock.isValid)
        if (!marker.exists()) java.io.FileOutputStream(marker).use { it.write(1); it.fd.sync() }
        val output = file.startWrite()
        try {
            output.write(SiloJson.encodeToString(records).encodeToByteArray())
            output.fd.sync()
            file.finishWrite(output)
        } catch (failure: Throwable) {
            file.failWrite(output)
            throw failure
        }
    }
}
