package org.siloserver.silo.common.direct

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.ErrorCode
import org.siloserver.direct.PlanRoute
import org.siloserver.direct.SiloDirectException
import org.siloserver.silo.common.player.DirectGatewayRoutes
import org.siloserver.silo.common.player.LiveRouteCancellation
import org.siloserver.silo.common.player.PlaybackRoute
import org.siloserver.silo.common.player.PlaybackRouteOpener
import org.siloserver.silo.common.player.RouteOpening
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.httpOrigin
import org.siloserver.silo.network.localroute.LocalRoutes
import org.siloserver.silo.repository.MediaTransportAdvice
import org.siloserver.silo.repository.PlaybackMediaTransport
import org.siloserver.silo.repository.withRoutePlan

/**
 * Silo Direct for on-device video: the transport advice
 * [org.siloserver.silo.repository.SequencedPlayback] asks for when it encodes
 * a start or replan, and the routes
 * [org.siloserver.silo.common.player.PlaybackSessionManager] opens as the
 * player adopts each plan and closes when its session ends (contract v1
 * steps 6 and 7). If the coordinator failed to start, the login's saved
 * path still decides whether playback may use the regular connection.
 *
 * A gateway route gets the bearer of the identity that sent its attempt when
 * it opens and again after every token save and every `401`, never another
 * identity's, and is listed in [DirectGatewayRoutes] while it is open, so the
 * player may reach its loopback origin and nothing else on loopback.
 */
class SiloDirectPlayback(
    private val tokenManager: TokenManager,
    private val coordinator: () -> SiloDirectCoordinator? = { SiloDirect.coordinator },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) : PlaybackMediaTransport, PlaybackRouteOpener {

    /**
     * One open: its handle, the identity whose bearer it carries, the
     * coordinator that opened it, and the server's plan JSON it was opened
     * from, kept while it is open (contract v1 step 7.1).
     */
    internal class Open(
        val handle: DirectPlanHandle,
        val identity: AuthScopeSnapshot,
        val owner: SiloDirectCoordinator,
        val planJson: String,
    ) : PlaybackRoute {
        override val mediaTransport: String get() = handle.route.mediaTransport.wire
        override val executor: String get() = handle.route.executor.name.lowercase()
        override val requireHttp11: Boolean get() = handle.route.requireHttp11
        val planId: String get() = handle.route.planId
        val isGateway: Boolean get() = handle.route.executor == PlanRoute.Executor.GATEWAY

        /** Completes when this route is closed here; work done for it (a regular sample) ends then. */
        val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
        /** Serialize the lookup and update so a slower lookup cannot undo a newer rotation. */
        val authorization = Mutex()
        override fun toString(): String = "Route($handle)"
    }

    /** In the order they opened: the last of a plan ID is its newest open. */
    private val open = java.util.concurrent.CopyOnWriteArraySet<Open>()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { tokenManager.tokensSaved.collect { reauthorize() } }
    }

    override suspend fun awaitDirect(scope: AuthScopeSnapshot) {
        coordinator()?.awaitDirect(scope) ?: awaitSavedPath(scope)
    }

    override suspend fun advise(scope: AuthScopeSnapshot): MediaTransportAdvice =
        coordinator()?.adviseAfterWait(scope) ?: withoutCoordinator(scope, decided = true)

    override suspend fun adviseWithoutWait(scope: AuthScopeSnapshot, recovery: Boolean): MediaTransportAdvice =
        coordinator()?.mediaTransport(scope, waitForDirect = false, recovery = recovery) ?: withoutCoordinator(scope, decided = false)

    override suspend fun adviseWithoutDirect(scope: AuthScopeSnapshot, decided: Boolean): MediaTransportAdvice =
        coordinator()?.mediaTransportWithoutDirect(scope, decided) ?: withoutCoordinator(scope, decided)

    override suspend fun awaitRuleFive(scope: AuthScopeSnapshot): Boolean {
        coordinator()?.let { return it.awaitRuleFive(scope) }
        if (!followsRuleFive(scope)) return false
        awaitSavedPath(scope)
        return true
    }

    override fun followsRuleFive(scope: AuthScopeSnapshot): Boolean =
        coordinator()?.followsRuleFive(scope) ?: (savedPathFor(scope) != ConnectionPath.AUTOMATIC)

    /** Only a saved login owns the setting. A borrowed TV identity never asks Direct. */
    private fun savedPathFor(scope: AuthScopeSnapshot): ConnectionPath? {
        if (scope.credentialGenerationId != null) return ConnectionPath.AUTOMATIC
        return SiloDirect.savedPath.value?.takeIf { it.localAccountId == scope.accountId }?.path
    }

    private suspend fun awaitSavedPath(scope: AuthScopeSnapshot) {
        if (savedPathFor(scope) != null) return
        withTimeoutOrNull(SiloDirectCoordinator.DECISION_WAIT_MS) {
            SiloDirect.savedPath.first { savedPathFor(scope) != null }
        }
    }

    /** As with a coordinator that has no usable client, a Local route may still be coming up. */
    private suspend fun withoutCoordinator(scope: AuthScopeSnapshot, decided: Boolean): MediaTransportAdvice {
        if (!decided) awaitSavedPath(scope)
        val active = LocalRoutes.state.active
        fun hasLocal() = active.value?.let { route ->
            route.serverId == scope.serverId && route.savedOrigin == httpOrigin(scope.serverUrl)
        } == true
        if (savedPathFor(scope) == ConnectionPath.DIRECT_ONLY && !hasLocal()) {
            withTimeoutOrNull(SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS) {
                combine(SiloDirect.savedPath, active) { _, _ ->
                    savedPathFor(scope) != ConnectionPath.DIRECT_ONLY || hasLocal()
                }.first { it }
            }
        }
        // A different login may own the setting by the time the route arrives.
        return when (savedPathFor(scope)) {
            ConnectionPath.AUTOMATIC -> MediaTransportAdvice.NotEligible
            ConnectionPath.DIRECT_ONLY -> if (hasLocal()) MediaTransportAdvice.LocalOnly else MediaTransportAdvice.Stop
            null -> MediaTransportAdvice.Stop
        }
    }

    override suspend fun open(plan: PlaybackPlanV3, sessionId: String): RouteOpening {
        val source = plan.directSource ?: return RouteOpening.NotOpened
        val owner = coordinator() ?: return RouteOpening.Failed(notRunnable = false, reason = "no_coordinator")
        // The attempt's own identity, captured when its start was sent: a scope
        // that became current since never lends this route its bearer.
        val identity = source.scope
        val bearer = bearerFor(identity) ?: return RouteOpening.Failed(notRunnable = false, reason = "no_bearer")
        val handle = try {
            owner.openPlan(source.binding, source.json, bearer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SiloDirectException) {
            log("plan not opened: ${e.code.wire}")
            return RouteOpening.Failed(
                notRunnable = e.code == ErrorCode.PLAN_NOT_RUNNABLE,
                reason = e.code.wire,
                // The client closed or was replaced: every route it held is gone.
                routeLost = e.code == ErrorCode.CLOSED,
            )
        } catch (e: Throwable) {
            log("plan not opened: ${e::class.simpleName}")
            return RouteOpening.Failed(notRunnable = false, reason = e::class.simpleName ?: "error")
        }
        // Watch for rotations before reading again. A save while openPlan was
        // suspended may already have been collected without seeing this route.
        val route = Open(handle, identity, owner, source.json)
        open += route
        val mounted = if (route.isGateway) {
            val authorized = try {
                val ready = reauthorize(route, openedWith = bearer)
                currentCoroutineContext().ensureActive()
                ready
            } catch (_: CancellationException) {
                // The plan went live and retired its predecessor (contract v1 step 7.8).
                close(route)
                throw LiveRouteCancellation()
            }
            if (!authorized) {
                close(route)
                return RouteOpening.Failed(notRunnable = false, reason = "authorization_failed", routeLost = true)
            }
            val routed = runCatching { plan.withRoutePlan(handle.route.plan) }.getOrNull()
            val listed = routed?.let {
                DirectGatewayRoutes.register(
                    route, it.stream.url,
                    isLive = { handle.binding.isLive },
                    sessionId = sessionId,
                    reauthorize = { reauthorize(route) },
                )
            }
            if (routed == null || listed == null) {
                close(route)
                log("plan not opened: unreadable gateway route")
                // The bundle already retired the previous route when this one went live.
                return RouteOpening.Failed(notRunnable = false, reason = "unreadable_route", routeLost = true)
            }
            routed
        } else {
            // A regular plan plays as the server sent it, on the app's own stack.
            plan
        }
        SiloDirect.opened(route)
        log("plan opened executor=${route.executor} transport=${route.mediaTransport}")
        return RouteOpening.Opened(route, mounted)
    }

    override fun close(route: PlaybackRoute, replaced: Boolean) {
        val closing = route as? Open ?: return
        if (!open.remove(closing)) return
        closing.closed.complete(Unit)
        DirectGatewayRoutes.unregister(closing, replaced)
        SiloDirect.closed(closing)
        closing.owner.closePlan(closing.handle)
        log("plan closed executor=${closing.executor} transport=${closing.mediaTransport}")
    }

    override fun replacing(route: PlaybackRoute) {
        (route as? Open)?.let(DirectGatewayRoutes::replacing)
    }

    override fun notReplacing(route: PlaybackRoute) {
        (route as? Open)?.let(DirectGatewayRoutes::notReplacing)
    }

    override val isDirectOnly: Boolean get() = coordinator()?.isDirectOnly ?: SiloDirect.isDirectOnly

    override suspend fun dismissPlanActions(plan: PlaybackPlanV3) {
        val source = plan.directSource ?: return
        coordinator()?.dismissPlanActions(source.binding, plan.planId)
    }

    /**
     * The newest open route of [planId] that [from]'s client opened, or null: a plan
     * this process is not playing, or one a client other than the action's
     * opened.
     */
    internal fun routeFor(planId: String, from: DirectBinding): Open? =
        open.lastOrNull { it.planId == planId && it.handle.binding.client === from.client }

    /** Gives every open gateway route the bearer its identity holds now. */
    private suspend fun reauthorize() {
        for (route in open.toList()) {
            if (route.isGateway) reauthorize(route)
        }
    }

    /** Gives [route] the bearer its own identity holds now; false without one or when the bundle refused. */
    private suspend fun reauthorize(route: Open, openedWith: String? = null): Boolean =
        route.authorization.withLock {
            val bearer = bearerFor(route.identity) ?: return@withLock false
            if (route.closed.isCompleted || !route.handle.binding.isLive) return@withLock false
            bearer == openedWith || route.owner.updateAuthorization(route.handle, bearer)
        }

    internal suspend fun bearerFor(identity: AuthScopeSnapshot): String? = try {
        tokenManager.getAccessTokenForScope(identity)?.takeIf(String::isNotBlank)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val TAG = "SiloDirect"
    }
}
