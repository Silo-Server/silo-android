package org.siloserver.silo.common.direct

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.siloserver.direct.ErrorCode
import org.siloserver.direct.PlanRoute
import org.siloserver.direct.SiloDirectException
import org.siloserver.silo.common.player.DirectGatewayRoutes
import org.siloserver.silo.common.player.PlaybackRoute
import org.siloserver.silo.common.player.PlaybackRouteOpener
import org.siloserver.silo.common.player.RouteOpening
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.repository.MediaTransportAdvice
import org.siloserver.silo.repository.PlaybackMediaTransport
import org.siloserver.silo.repository.withRoutePlan

/**
 * Silo Direct for on-device video: the transport advice
 * [org.siloserver.silo.repository.SequencedPlayback] asks for when it encodes
 * a start or replan, and the routes
 * [org.siloserver.silo.common.player.PlaybackSessionManager] opens as the
 * player adopts each plan and closes when its session ends (contract v1
 * steps 6 and 7). Every call goes to the process's coordinator; without one
 * nothing is eligible and nothing opens.
 *
 * A gateway route gets the account's bearer when it opens and again after
 * every token save, and is listed in [DirectGatewayRoutes] while it is open,
 * so the player may reach its loopback origin and nothing else on loopback.
 */
class SiloDirectPlayback(
    private val tokenManager: TokenManager,
    private val coordinator: () -> SiloDirectCoordinator? = { SiloDirect.coordinator },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) : PlaybackMediaTransport, PlaybackRouteOpener {

    /** One open: its handle, the identity whose bearer it carries, and the coordinator that opened it. */
    private class Open(
        val handle: DirectPlanHandle,
        val identity: AuthScopeSnapshot,
        val owner: SiloDirectCoordinator,
    ) : PlaybackRoute {
        override val mediaTransport: String get() = handle.route.mediaTransport.wire
        override val executor: String get() = handle.route.executor.name.lowercase()
        val isGateway: Boolean get() = handle.route.executor == PlanRoute.Executor.GATEWAY
        override fun toString(): String = "Route($handle)"
    }

    private val open = ConcurrentHashMap.newKeySet<Open>()

    init {
        scope.launch { tokenManager.tokensSaved.collect { reauthorize() } }
    }

    override suspend fun advise(scope: AuthScopeSnapshot): MediaTransportAdvice =
        coordinator()?.mediaTransport(scope) ?: MediaTransportAdvice.NotEligible

    override suspend fun open(plan: PlaybackPlanV3): RouteOpening {
        val source = plan.directSource ?: return RouteOpening.NotOpened
        val owner = coordinator() ?: return RouteOpening.Failed(notRunnable = false, reason = "no_coordinator")
        val identity = tokenManager.snapshotCurrentScope()
            ?: return RouteOpening.Failed(notRunnable = false, reason = "no_identity")
        val bearer = tokenManager.getAccessTokenForScope(identity)?.takeIf(String::isNotBlank)
            ?: return RouteOpening.Failed(notRunnable = false, reason = "no_bearer")
        val handle = try {
            owner.openPlan(source.binding, source.json, bearer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SiloDirectException) {
            log("plan not opened: ${e.code.wire}")
            return RouteOpening.Failed(notRunnable = e.code == ErrorCode.PLAN_NOT_RUNNABLE, reason = e.code.wire)
        } catch (e: Throwable) {
            log("plan not opened: ${e::class.simpleName}")
            return RouteOpening.Failed(notRunnable = false, reason = e::class.simpleName ?: "error")
        }
        val route = Open(handle, identity, owner)
        val mounted = if (route.isGateway) {
            val routed = runCatching { plan.withRoutePlan(handle.route.plan) }.getOrNull()
            val listed = routed?.let {
                DirectGatewayRoutes.register(route, it.stream.url) { fresh -> owner.updateAuthorization(handle, fresh) }
            }
            if (routed == null || listed == null) {
                owner.closePlan(handle)
                log("plan not opened: unreadable gateway route")
                return RouteOpening.Failed(notRunnable = false, reason = "unreadable_route")
            }
            routed
        } else {
            // A regular plan plays as the server sent it, on the app's own stack.
            plan
        }
        open += route
        SiloDirect.playing = route
        log("plan opened executor=${route.executor} transport=${route.mediaTransport}")
        return RouteOpening.Opened(route, mounted)
    }

    override fun close(route: PlaybackRoute) {
        val closing = route as? Open ?: return
        if (!open.remove(closing)) return
        DirectGatewayRoutes.unregister(closing)
        SiloDirect.clearPlaying(closing)
        closing.owner.closePlan(closing.handle)
    }

    override suspend fun dismissPlanActions(plan: PlaybackPlanV3) {
        val source = plan.directSource ?: return
        coordinator()?.dismissPlanActions(source.binding, plan.planId)
    }

    /** Gives every open gateway route the bearer its identity holds now. */
    private suspend fun reauthorize() {
        for (route in open.toList()) {
            if (!route.isGateway) continue
            val bearer = try {
                tokenManager.getAccessTokenForScope(route.identity)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (!bearer.isNullOrBlank()) route.owner.updateAuthorization(route.handle, bearer)
        }
    }

    private companion object {
        const val TAG = "SiloDirect"
    }
}
