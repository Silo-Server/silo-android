package org.siloserver.silo.common.player

import java.util.concurrent.ConcurrentHashMap
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.network.canonicalHttpOrigin

/**
 * Opens the plans the player adopts through Silo Direct and closes them
 * (contract v1 step 7). [PlaybackSessionManager] calls it where a plan becomes
 * the one the player mounts, and once when that plan's session ends.
 */
interface PlaybackRouteOpener {
    /**
     * Opens [plan], whose [PlaybackPlanV3.directSource] is set. [RouteOpening.Opened]
     * carries the plan to mount from then on: a gateway plan's loopback URLs,
     * or the server's plan unchanged for one the app fetches itself.
     */
    suspend fun open(plan: PlaybackPlanV3): RouteOpening

    /** Closes [route]. Called once per route; a route its client already closed does nothing. */
    fun close(route: PlaybackRoute)

    /** Dismisses the recovery action the bundle raised for [plan], which the app recovers itself. */
    suspend fun dismissPlanActions(plan: PlaybackPlanV3)

    companion object {
        /** No Silo Direct: nothing is opened, and plans play as the server sent them. */
        val None = object : PlaybackRouteOpener {
            override suspend fun open(plan: PlaybackPlanV3): RouteOpening = RouteOpening.NotOpened
            override fun close(route: PlaybackRoute) = Unit
            override suspend fun dismissPlanActions(plan: PlaybackPlanV3) = Unit
        }
    }
}

/** One open of one plan. */
interface PlaybackRoute {
    /** The plan's own `media_transport`, for labeling what plays. */
    val mediaTransport: String

    /** `gateway` or `app`. */
    val executor: String
}

sealed interface RouteOpening {
    /** The plan has nothing to open: its attempt did not ask Silo Direct. */
    data object NotOpened : RouteOpening

    class Opened(val route: PlaybackRoute, val plan: PlaybackPlanV3) : RouteOpening

    /** [notRunnable]: the bundle's `plan_not_runnable`. [reason] is a code or class name, for the log. */
    data class Failed(val notRunnable: Boolean, val reason: String) : RouteOpening
}

/**
 * The live Silo Direct gateway routes, for the player's transport: their
 * loopback origin is the only cleartext origin it takes without the user's
 * approval, and a `401` from one is refreshed through [GatewayRoute.authorize].
 * A route is here from its open until its close.
 */
object DirectGatewayRoutes {
    /** One live gateway route: requests under [prefix] are its own. */
    class GatewayRoute(
        /** `http://127.0.0.1:<port>/d/<token>/`: the token keeps it out of every log. */
        internal val prefix: String,
        internal val origin: String,
        /** Hands the route a fresh bearer; true once the route has it. */
        val authorize: suspend (bearer: String) -> Boolean,
    ) {
        override fun toString(): String = "GatewayRoute(<redacted>)"
    }

    private val live = ConcurrentHashMap<Any, GatewayRoute>()

    /**
     * Registers the route [key] opened, whose stream is at [streamUrl]. Null,
     * and nothing registered, unless that URL is on the IPv4 loopback address
     * as the gateway serves it.
     */
    fun register(key: Any, streamUrl: String, authorize: suspend (bearer: String) -> Boolean): GatewayRoute? {
        val route = gatewayRouteOf(streamUrl, authorize) ?: return null
        live[key] = route
        return route
    }

    fun unregister(key: Any) {
        live.remove(key)
    }

    /** Whether [url] is on the origin of a live gateway route. */
    fun approves(url: String): Boolean {
        val origin = canonicalHttpOrigin(url) ?: return false
        return live.values.any { it.origin == origin }
    }

    /** The live route [url] belongs to, if any. */
    fun routeFor(url: String): GatewayRoute? = live.values.firstOrNull { url.startsWith(it.prefix) }

    internal fun clearForTest() = live.clear()
}

/** The route [streamUrl] names: `http://127.0.0.1:<port>/d/<token>/...`, else null. */
internal fun gatewayRouteOf(streamUrl: String, authorize: suspend (bearer: String) -> Boolean): DirectGatewayRoutes.GatewayRoute? {
    val origin = canonicalHttpOrigin(streamUrl) ?: return null
    if (!origin.startsWith("http://127.0.0.1:")) return null
    val path = streamUrl.removePrefix(origin)
    if (!path.startsWith("/d/")) return null
    val token = path.removePrefix("/d/").substringBefore('/')
    if (token.isEmpty() || path.length == "/d/".length + token.length) return null
    return DirectGatewayRoutes.GatewayRoute("$origin/d/$token/", origin, authorize)
}
