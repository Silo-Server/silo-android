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

    /**
     * Closes [route]. Called once per route; a route its client already closed
     * does nothing. [replaced]: a newer open of the same session replaced it,
     * so the player may still be reading its URLs until the newer plan mounts.
     */
    fun close(route: PlaybackRoute, replaced: Boolean = false)

    /** Dismisses the recovery action the bundle raised for [plan], which the app recovers itself. */
    suspend fun dismissPlanActions(plan: PlaybackPlanV3)

    companion object {
        /** No Silo Direct: nothing is opened, and plans play as the server sent them. */
        val None = object : PlaybackRouteOpener {
            override suspend fun open(plan: PlaybackPlanV3): RouteOpening = RouteOpening.NotOpened
            override fun close(route: PlaybackRoute, replaced: Boolean) = Unit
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

    /** The route asks for HTTP/1.1 only on the app's own stack (an `app` route the slow-UDP rule moved). */
    val requireHttp11: Boolean get() = false
}

sealed interface RouteOpening {
    /** The plan has nothing to open: its attempt did not ask Silo Direct. */
    data object NotOpened : RouteOpening

    class Opened(val route: PlaybackRoute, val plan: PlaybackPlanV3) : RouteOpening

    /**
     * [notRunnable]: the bundle's `plan_not_runnable`. [directOnly]: this
     * device's connection path is `direct_only`, so no start falls back to
     * regular. [reason] is a code or class name, for the log.
     */
    data class Failed(val notRunnable: Boolean, val reason: String, val directOnly: Boolean = false) : RouteOpening
}

/**
 * The live Silo Direct gateway routes, for the player's transport: their
 * loopback origin is the only cleartext origin it takes without the user's
 * approval, and a `401` from one is refreshed through [GatewayRoute.reauthorize].
 * A route is here from its open until its close. A route a newer open of its
 * session replaced is remembered as retired for a while, so a load error from
 * the player still reading it is told apart from a failure of a live route.
 */
object DirectGatewayRoutes {
    /** One live gateway route: requests under [prefix] are its own. */
    class GatewayRoute(
        /** `http://127.0.0.1:<port>/d/<token>/`: the token keeps it out of every log. */
        internal val prefix: String,
        internal val origin: String,
        /**
         * Hands the route the bearer of the identity it was opened for, read
         * now; true once the route has it. Never another identity's bearer.
         */
        val reauthorize: suspend () -> Boolean,
    ) {
        override fun toString(): String = "GatewayRoute(<redacted>)"
    }

    private val live = ConcurrentHashMap<Any, GatewayRoute>()

    /** Prefixes of replaced routes, oldest first; bounded, since only the latest few can still be mounted. */
    private val retired = ArrayDeque<String>()

    /**
     * Registers the route [key] opened, whose stream is at [streamUrl]. Null,
     * and nothing registered, unless that URL is on the IPv4 loopback address
     * as the gateway serves it.
     */
    fun register(key: Any, streamUrl: String, reauthorize: suspend () -> Boolean): GatewayRoute? {
        val route = gatewayRouteOf(streamUrl, reauthorize) ?: return null
        live[key] = route
        return route
    }

    /** Drops [key]'s route; [replaced] remembers it as retired (see [isRetired]). */
    fun unregister(key: Any, replaced: Boolean = false) {
        val route = live.remove(key) ?: return
        if (!replaced) return
        synchronized(retired) {
            retired.addLast(route.prefix)
            while (retired.size > RETIRED_LIMIT) retired.removeFirst()
        }
    }

    /**
     * Whether [url] belongs to a gateway route that a newer open of its session
     * replaced: the gateway answers it a local `404`, and the plan that
     * replaced it is on its way to the player, so a load error from it is not
     * a playback failure.
     */
    fun isRetired(url: String?): Boolean {
        if (url == null || live.values.any { url.startsWith(it.prefix) }) return false
        return synchronized(retired) { retired.any(url::startsWith) }
    }

    private const val RETIRED_LIMIT = 8

    /** Whether [url] is on the origin of a live gateway route. */
    fun approves(url: String): Boolean {
        val origin = canonicalHttpOrigin(url) ?: return false
        return live.values.any { it.origin == origin }
    }

    /** The live route [url] belongs to, if any. */
    fun routeFor(url: String): GatewayRoute? = live.values.firstOrNull { url.startsWith(it.prefix) }

    internal fun clearForTest() {
        live.clear()
        synchronized(retired) { retired.clear() }
    }
}

/**
 * Whether [url] is on this device's loopback, where only a Silo Direct gateway
 * serves media: nothing else (a receiver, a prewarm) is ever sent there.
 */
fun isLoopbackMediaUrl(url: String): Boolean {
    val host = runCatching { java.net.URI(url).host }.getOrNull()?.removeSurrounding("[", "]") ?: return false
    return host.startsWith("127.") || host.equals("localhost", ignoreCase = true) || host == "::1"
}

/**
 * Whether [error] is a load error from a Silo Direct route that a newer open of
 * its session replaced ([DirectGatewayRoutes.isRetired]), read from the failed
 * request's URL when the error carries one, else from [mountedStreamUrl]. The
 * player is still reading the old route only until the replacing plan mounts,
 * so such an error starts no recovery and shows nothing.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun isRetiredDirectRouteError(error: Throwable, mountedStreamUrl: String?): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is androidx.media3.datasource.HttpDataSource.HttpDataSourceException) {
            return DirectGatewayRoutes.isRetired(cause.dataSpec.uri.toString())
        }
        cause = cause.cause
    }
    return DirectGatewayRoutes.isRetired(mountedStreamUrl)
}

/** The route [streamUrl] names: `http://127.0.0.1:<port>/d/<token>/...`, else null. */
internal fun gatewayRouteOf(streamUrl: String, reauthorize: suspend () -> Boolean): DirectGatewayRoutes.GatewayRoute? {
    val origin = canonicalHttpOrigin(streamUrl) ?: return null
    if (!origin.startsWith("http://127.0.0.1:")) return null
    val path = streamUrl.removePrefix(origin)
    if (!path.startsWith("/d/")) return null
    val token = path.removePrefix("/d/").substringBefore('/')
    if (token.isEmpty() || path.length == "/d/".length + token.length) return null
    return DirectGatewayRoutes.GatewayRoute("$origin/d/$token/", origin, reauthorize)
}

/** What going back to a plan did to its session's Silo Direct route. */
sealed interface VideoRouteReturn {
    /** The plan's route had been replaced and was opened again: mount [session], whose URLs are the new ones. */
    class Reopened(
        val session: org.siloserver.silo.model.playback.PlaybackSessionResponse,
        val plan: org.siloserver.silo.model.playback.PlaybackPlanV3,
    ) : VideoRouteReturn

    /** The plan's route had been replaced and could not be opened again: its URLs are dead. */
    data object Unavailable : VideoRouteReturn
}

/**
 * A Direct plan the bundle could not open, reported as a network failure. It
 * carries no message: whatever shows a network failure's detail shows nothing
 * new for it.
 */
class DirectPlanNotOpenedException : java.io.IOException()
