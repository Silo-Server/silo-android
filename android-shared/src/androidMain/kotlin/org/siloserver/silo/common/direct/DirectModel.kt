package org.siloserver.silo.common.direct

import kotlinx.coroutines.flow.Flow
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.FailureReason
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaTransport
import org.siloserver.direct.PlanRoute
import org.siloserver.direct.Reading
import org.siloserver.silo.model.playback.MediaTransportBinding
import org.siloserver.silo.repository.SignOutTarget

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
    /** The OS's battery saver is on (never on a TV). */
    val lowPower: Boolean = false,
)

/** A bundle `Action`, in the app's own types. */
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

    /** A type this app does not know: skipped. */
    data class Unknown(override val id: String, override val type: String) : DirectAction
}

/** An action that belongs to an open plan; the playback side handles it. */
sealed interface DirectPlanAction : DirectAction {
    /** Replan [planId] with [mediaTransport]; [reason] is never sent to the server. */
    data class Replan(
        override val id: String,
        val planId: String,
        val mediaTransport: MediaTransport,
        val requireHttp11: Boolean,
        val reason: FailureReason,
    ) : DirectPlanAction {
        override val type get() = "replan"
    }

    /** The direct-only device lost its path: stop playing [planId] and say why. */
    data class StopDirectOnly(override val id: String, val planId: String, val reason: FailureReason) : DirectPlanAction {
        override val type get() = "stop_direct_only"
    }

    /** Fetch a short regular sample of [planId], then record it with [sampleId]. */
    data class RegularSample(
        override val id: String,
        val sampleId: String,
        val planId: String,
        val maxBytes: Long,
        val maxMs: Long,
        val requireHttp11: Boolean,
    ) : DirectPlanAction {
        override val type get() = "regular_sample"
    }

    /** Open each of [planIds] again. */
    data class ReopenPlans(override val id: String, val planIds: List<String>) : DirectPlanAction {
        override val type get() = "reopen_plans"
    }
}

/**
 * The calls the coordinator makes on one `SiloDirectClient`; tests replace it.
 * Each is one bundle call; the plan calls the playback side needs join it here.
 */
interface DirectClient {
    val statuses: Flow<DirectStatus>
    suspend fun setCapability(document: String)
    fun setConnectionPath(path: ConnectionPath)
    fun setLocalRoute(active: Boolean)
    fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long)
    suspend fun enrollFailed(enrollId: String, code: String)
    fun noteIntent(intent: Intent)
    suspend fun mediaTransport(): DirectAdvice
    suspend fun openPlan(plan: String, bearer: String): DirectRoute
    fun closePlan(route: DirectRoute)
    fun updateAuthorization(route: DirectRoute, bearer: String)
    fun dismissAction(actionId: String, planId: String? = null)
    fun sampleFailed(sampleId: String)
    fun recordReading(reading: Reading)

    /**
     * The one loopback URL of a Direct speed probe of [sizeBytes], whose
     * request the bundle sends with [bearer] and the device ID. Throws
     * `not_ready` when no direct path is ready in time.
     */
    suspend fun openProbe(sizeBytes: Long, bearer: String): DirectProbeUrl

    /** The direct and regular readings the bundle holds, side by side. */
    fun speedComparison(): DirectSpeedComparison
    /** The status now, read from the bundle rather than the last one delivered. */
    fun status(): DirectStatus
    suspend fun close()
}

/** A bundle `TransportAdvice`, in the app's own types. */
data class DirectAdvice(
    val mediaTransport: MediaTransport,
    val stop: Boolean,
    /** Why the advice is not Direct, for the log only; null when it is. */
    val reason: String? = null,
)

/**
 * A bundle `PlanRoute`, in the app's own types: [plan] is the plan JSON to
 * play. Compared by identity: each open is its own route.
 */
class DirectRoute(
    val plan: String,
    val planId: String,
    val executor: PlanRoute.Executor,
    val mediaTransport: MediaTransport,
    val requireHttp11: Boolean,
    /** The bundle's own route, which [BundleDirectClient] hands back; null in tests. */
    internal val bundle: PlanRoute? = null,
) {
    // The plan holds loopback URLs with a per-open token: no log line shows it.
    override fun toString(): String = "DirectRoute(planId=$planId, executor=$executor, mediaTransport=${mediaTransport.wire})"
}

/** A Direct probe's loopback URL. It carries a per-open token: no log line shows it. */
class DirectProbeUrl(val url: String) {
    override fun toString(): String = "DirectProbeUrl(<redacted>)"
}

/** A reading the bundle holds, [ageSeconds] old. */
data class DirectSpeedReading(val kbps: Long, val lowerBound: Boolean, val startedUnixMs: Long, val ageSeconds: Long)

/** A bundle `Comparison`, in the app's own types: a reading is null when none is held. */
data class DirectSpeedComparison(val direct: DirectSpeedReading?, val regular: DirectSpeedReading?)

/** How opening a Direct speed probe went ([SiloDirectCoordinator.openSpeedProbe]). */
sealed interface DirectProbeOpening {
    /** No client serves the identity, or the Local route is active: no Direct leg, and nothing was asked of the bundle. */
    data object NoLeg : DirectProbeOpening

    /**
     * The bundle found no direct path: `not_ready` again after the wait, or no
     * path within it. [clientKey] names the client that answered
     * ([SiloDirectCoordinator.speedClientKey]), and [heldStartedUnixMs] is when
     * the direct reading it holds began, null with none. [heldUnread]: what it
     * holds could not be read, so it may hold one that began at any time.
     */
    class Unavailable(
        val clientKey: String,
        val heldStartedUnixMs: Long? = null,
        val heldUnread: Boolean = false,
    ) : DirectProbeOpening {
        override fun toString(): String = "Unavailable(<redacted>)"
    }

    /**
     * Not opened for a reason that says nothing of the path: no media
     * authorization, a client replaced while it opened, or a bundle error other
     * than `not_ready`.
     */
    data object Failed : DirectProbeOpening

    /** Opened by the client [binding] and [clientKey] name: the leg's reading goes to that client alone. */
    class Opened(val probe: DirectProbeUrl, val binding: DirectBinding, val clientKey: String) : DirectProbeOpening {
        override fun toString(): String = "Opened(<redacted>)"
    }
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

    /** The server has no capability endpoint (404): it predates Silo Direct. */
    data object Unsupported : CapabilityAnswer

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

/** How a withdrawal ended. */
enum class WithdrawAnswer {
    DONE,
    REFUSED,
    /** The account's own login was not the one in use, so nothing went out. */
    NOT_SENT,
}

/** How asking a server for its `server_id` went. */
enum class IdentityAnswer {
    /** Recorded on the entry; the registry's update feeds the account again. */
    RECORDED,

    /** The server predates the identity operation. */
    UNSUPPORTED,

    /** No answer; asked again on the next foreground. */
    UNKNOWN,
}

/** The server calls the coordinator makes; tests replace it. */
interface DirectServer {
    suspend fun capability(account: DirectAccount): CapabilityAnswer
    suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer

    /** Withdraw only under the login that asked to sign out. A 204 is [WithdrawAnswer.DONE]. */
    suspend fun withdraw(account: DirectAccount, signOutTarget: SignOutTarget?): WithdrawAnswer

    /** Asks [account]'s server for its `server_id` and records it. */
    suspend fun identify(account: DirectAccount): IdentityAnswer

    /**
     * Whether the identity in use now is [account]'s own durable login: false
     * under a borrowed identity or once another account is active.
     */
    suspend fun isOwnLogin(account: DirectAccount): Boolean

    /** Whether [account] now holds a durable login that supersedes [retired]. */
    suspend fun hasReplacementLogin(account: DirectAccount, retired: SignOutTarget): Boolean = false
}

/**
 * Handles the actions that belong to an open plan. The playback side
 * registers one once it opens plans; until then the coordinator keeps them.
 *
 * Each action is handed over once, with [from], the client that raised it:
 * the coordinator's answers taking it ([SiloDirectCoordinator.dismissAction],
 * [SiloDirectCoordinator.sampleFailed], [SiloDirectCoordinator.recordReading])
 * reach that client only, never a newer one. The coordinator does not cancel
 * a handler at work, not when its action leaves the status and not when the
 * client closes, so the handler finds out from its own calls that the plan or
 * the client is gone. A handler that throws has taken its action: it is not
 * offered again.
 */
fun interface DirectPlanActionHandler {
    suspend fun handle(action: DirectPlanAction, from: DirectBinding)
}

/** What the coordinator holds now, for the settings screens and the debug broadcast. */
data class DirectState(
    val hasClient: Boolean,
    /** Why there is no client (`not_https`, `capability_unavailable`, ...); null with one. */
    val reason: String?,
    val status: DirectStatus?,
    /**
     * Whether the active account's server offers it Direct: its last
     * capability document said Direct is available and allowed. A client
     * stays open after a document that refuses, so this does not follow it.
     */
    val offered: Boolean = hasClient,
    /**
     * The problem code of the last enrollment the server refused for the
     * account served (`direct_device_limit`, ...), until a ticket is accepted
     * or the account changes. Null with none.
     */
    val enrollRefusal: String? = null,
    /** The active account's connection path is `direct_only`, as the coordinator last took it. */
    val directOnly: Boolean = false,
)

/**
 * The client a transport answer came from, at the [generation] it was served
 * in. Honored only while that client is still the one served: [isLive] asks
 * [served], the coordinator that served it.
 */
class DirectBinding internal constructor(
    internal val client: DirectClient,
    internal val generation: Long,
    private val served: (DirectBinding) -> Boolean,
) : MediaTransportBinding {
    override val isLive: Boolean get() = served(this)
    override fun toString(): String = "DirectBinding(generation=$generation)"
}

/** A plan opened through one client. Only that client ever sees [route] again. */
class DirectPlanHandle internal constructor(val route: DirectRoute, internal val binding: DirectBinding) {
    override fun toString(): String = "DirectPlanHandle($route)"
}
