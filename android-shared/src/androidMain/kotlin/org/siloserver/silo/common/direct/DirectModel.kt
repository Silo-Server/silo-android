package org.siloserver.silo.common.direct

import kotlinx.coroutines.flow.Flow
import org.siloserver.direct.Action
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.Intent

/**
 * The active server and its durable signed-in account, as Silo Direct needs
 * them. Built from the registry, so a phone's borrowed identity on a TV never
 * appears here.
 */
data class DirectAccount(
    /** `ServerEntry.id`. */
    val entryId: String,
    /** `AccountEntry.localAccountId`. */
    val localAccountId: String?,
    /** `ServerEntry.url` as saved, path included. */
    val baseUrl: String,
    /** The `X-Silo-Device-Id` value. */
    val deviceId: String?,
    /** `ServerEntry.verifiedServerId`. */
    val serverId: String?,
    /** `AccountEntry.serverUserId`. */
    val userId: String?,
    val profileId: String?,
    /** A durable login is saved for the account and the server has not refused it. */
    val signedIn: Boolean,
) {
    // The address and IDs stay out of the logs.
    override fun toString(): String = "DirectAccount(signedIn=$signedIn, profile=${profileId != null})"
}

/** What a client is made from. A change to any of these makes a new client. */
data class DirectClientKey(val baseUrl: String, val deviceId: String, val storageKey: String) {
    override fun toString(): String = "DirectClientKey(<redacted>)"
}

/** A bundle `Status`, in the app's own types so tests can build one. */
data class DirectStatus(
    val engine: String,
    val path: String,
    val advice: String,
    val adviceReason: String,
    val facts: List<String>,
    val actions: List<DirectAction>,
)

/** A bundle `Action`. */
sealed interface DirectAction {
    val id: String
    val type: String

    data class Enroll(
        override val id: String,
        val enrollId: String,
        /** For the log only. */
        val reason: String,
        val nodeKey: String,
        val connectionPath: ConnectionPath,
    ) : DirectAction {
        override val type get() = "enroll"
        override fun toString(): String = "Enroll(id=$id, enrollId=$enrollId, reason=$reason, path=${connectionPath.wire})"
    }

    data class RefreshCapability(override val id: String, val operation: String, val status: Int) : DirectAction {
        override val type get() = "refresh_capability"
    }

    /**
     * `replan`, `stop_direct_only`, `regular_sample` or `reopen_plans`: each
     * belongs to an open plan, which the playback side handles. [action] is
     * the bundle's own, null only in tests.
     */
    data class PlanBound(override val id: String, override val type: String, val action: Action?) : DirectAction

    /** A type this app does not know: skipped. */
    data class Unknown(override val id: String, override val type: String) : DirectAction
}

/** The calls the coordinator makes on one `SiloDirectClient`; tests replace it. */
interface DirectClient {
    val statuses: Flow<DirectStatus>
    suspend fun setCapability(document: String)
    fun setConnectionPath(path: ConnectionPath)
    fun setLocalRoute(active: Boolean)
    fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long)
    suspend fun enrollFailed(enrollId: String, code: String)
    fun noteIntent(intent: Intent)
    suspend fun close()
}

fun interface DirectClientFactory {
    suspend fun create(key: DirectClientKey): DirectClient
}

/** How the capability fetch went. */
sealed interface CapabilityAnswer {
    class Document(val body: String) : CapabilityAnswer {
        override fun toString(): String = "Document(<redacted>)"
    }

    /** The server asked to try again after [afterSeconds] (503 with `Retry-After`). */
    data class RetryAfter(val afterSeconds: Long) : CapabilityAnswer

    /** [reason] is a problem code or status, for the log. */
    data class Failed(val reason: String) : CapabilityAnswer

    /** The account's own login is not available now (a TV playing under a phone's identity). */
    data object NoLogin : CapabilityAnswer
}

/** How an enrollment went. */
sealed interface EnrollAnswer {
    class Ticket(val ticket: String, val expiresAtUnixMs: Long) : EnrollAnswer {
        override fun toString(): String = "Ticket(<redacted>, expiresAtUnixMs=$expiresAtUnixMs)"
    }

    /** A problem response; [code] is the last path segment of its `type`, empty when unreadable. */
    data class Problem(val code: String) : EnrollAnswer

    /** No response reached the app. */
    data object NoResponse : EnrollAnswer

    data object NoLogin : EnrollAnswer
}

/** The server calls the coordinator makes; tests replace it. */
interface DirectServer {
    suspend fun capability(account: DirectAccount): CapabilityAnswer
    suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer

    /** Whether the server answered 204. */
    suspend fun withdraw(account: DirectAccount): Boolean
}

/**
 * Handles the actions that belong to an open plan. The playback side
 * registers one once it opens plans; until then the coordinator logs and
 * leaves them.
 */
fun interface DirectPlanActionHandler {
    fun handle(action: Action)
}

/** What the coordinator holds now, for later slices and the debug broadcast. */
data class DirectState(
    val hasClient: Boolean,
    /** Why there is no client (`missing_server_id`, `signed_out`, ...); null with one. */
    val reason: String?,
    val status: DirectStatus?,
)
