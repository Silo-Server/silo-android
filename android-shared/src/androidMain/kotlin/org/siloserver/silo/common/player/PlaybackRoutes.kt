package org.siloserver.silo.common.player

import java.util.concurrent.ConcurrentHashMap
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.siloserver.silo.model.playback.MEDIA_TRANSPORT_DIRECT
import org.siloserver.silo.model.playback.MEDIA_TRANSPORT_REGULAR
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.canonicalHttpOrigin
import org.siloserver.silo.network.httpOrigin
import org.siloserver.silo.network.localroute.LocalRoute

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
     * [sessionId] is the session the plan plays for: a gateway route is
     * listed under it ([DirectGatewayRoutes]).
     *
     * A cancelled open throws [LiveRouteCancellation] when its plan had gone
     * live and was closed again, which closed the route it replaced too;
     * any other cancellation left the session's playing route open.
     */
    suspend fun open(plan: PlaybackPlanV3, sessionId: String): RouteOpening

    /**
     * Closes [route]. Called once per route; a route its client already closed
     * does nothing. [replaced]: a newer open of the same session replaced it,
     * so the player may still be reading its URLs until the newer plan mounts.
     */
    fun close(route: PlaybackRoute, replaced: Boolean = false)

    /** Dismisses the recovery action the bundle raised for [plan], which the app recovers itself. */
    suspend fun dismissPlanActions(plan: PlaybackPlanV3)

    /**
     * [route] is about to be replaced by an open of its session: the bundle
     * closes it inside that open, and its successor's mount is on its way, so
     * its errors are not playback failures until then ([DirectGatewayRoutes.isRetired]).
     */
    fun replacing(route: PlaybackRoute) = Unit

    /** The open that was to replace [route] did not: its errors count again. */
    fun notReplacing(route: PlaybackRoute) = Unit

    /** This device's connection path is `direct_only`: a Direct plan that cannot open never falls back to regular. */
    val isDirectOnly: Boolean get() = false

    companion object {
        /** No Silo Direct: nothing is opened, and plans play as the server sent them. */
        val None = object : PlaybackRouteOpener {
            override suspend fun open(plan: PlaybackPlanV3, sessionId: String): RouteOpening = RouteOpening.NotOpened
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

/**
 * An open whose caller was cancelled after its plan went live: the open
 * closed that route again, and the bundle had closed the route it replaced
 * when it went live, so the session has no live route. A cancellation
 * before the plan went live is an ordinary [CancellationException] and
 * leaves the playing route open (contract v1 step 7 item 8).
 */
class LiveRouteCancellation : kotlinx.coroutines.CancellationException("the caller was cancelled as its plan went live")

sealed interface RouteOpening {
    /** The plan has nothing to open: its attempt did not ask Silo Direct. */
    data object NotOpened : RouteOpening

    class Opened(val route: PlaybackRoute, val plan: PlaybackPlanV3) : RouteOpening

    /**
     * [notRunnable]: the bundle's `plan_not_runnable`. [reason] is a code or
     * class name, for the log. [routeLost]: the open may have gone live and
     * been closed again (its client closed, or its caller was cancelled), so
     * the route it was to replace is closed too. What follows is decided by
     * the session manager alone, from [PlaybackRouteOpener.isDirectOnly].
     * [refused]: never opened, because a Direct-only device may not play the
     * plan ([directOnlyRefuses]).
     */
    data class Failed(
        val notRunnable: Boolean,
        val reason: String,
        val routeLost: Boolean = false,
        val refused: Boolean = false,
    ) : RouteOpening
}

/**
 * Whether a Direct-only device ([directOnly]) refuses [plan] (contract v1
 * step 7 item 5, Silo rule 5): a plan whose attempt asked Silo Direct, or that
 * a Direct-only device sent with no answer from Silo Direct
 * ([PlaybackPlanV3.localOnlyScope]), or that an Automatic device sent as a
 * regular start Silo Direct gave no answer to ([PlaybackPlanV3.unansweredScope]),
 * that is not Direct, and whose stream the active Local route ([localRoute])
 * does not carry. A plan whose attempt never reached Silo Direct otherwise
 * (Cast, a borrowed identity) is not refused.
 */
fun directOnlyRefuses(directOnly: Boolean, plan: PlaybackPlanV3, localRoute: LocalRoute?): Boolean {
    val identity = directOnlyIdentity(directOnly, plan) ?: return false
    // A relative stream URL is on the saved address of the identity that sent the attempt.
    return !localRouteCarries(localRoute, resolvePlaybackStreamUrl(identity.serverUrl, plan.stream.url))
}

/**
 * Whether [plan]'s mounted stream has left the Local route on a Direct-only
 * device ([directOnly]), for a plan [directOnlyRefuses] lets play on
 * [localRoute]. The player keeps a mount on the route generation it started
 * on ([mountedGeneration], null when it started on none) and sends the
 * stream's requests to the saved address once another generation is the
 * active one, so a route that fails and comes back under the same address
 * still carries the plan's URL and no longer carries its stream.
 */
fun directOnlyStreamLeftLocalRoute(directOnly: Boolean, plan: PlaybackPlanV3, mountedGeneration: Long?, localRoute: LocalRoute?): Boolean =
    directOnlyIdentity(directOnly, plan) != null && (mountedGeneration == null || mountedGeneration != localRoute?.generation)

/** The identity that sent [plan]'s attempt when Silo rule 5 judges the plan on this device, else null. */
private fun directOnlyIdentity(directOnly: Boolean, plan: PlaybackPlanV3): AuthScopeSnapshot? =
    (plan.directSource?.scope ?: plan.localOnlyScope ?: plan.unansweredScope)
        ?.takeIf { directOnly && plan.mediaTransport != MEDIA_TRANSPORT_DIRECT }

/**
 * Whether the player sends a stream at [streamUrl] over [route], as
 * [SiloPlayerFactory] decides when it mounts one: video on the saved
 * address under `/api/`, of a stream that may take the route
 * ([streamMayTakeLocalRoute]).
 */
fun localRouteCarries(route: LocalRoute?, streamUrl: String): Boolean {
    route ?: return false
    val path = streamUrl.toHttpUrlOrNull()?.encodedPath ?: return false
    return path.startsWith("/api/") && httpOrigin(streamUrl) == route.savedOrigin
}

/**
 * The live Silo Direct gateway routes, for the player's transport: their
 * loopback origin is the only cleartext origin it takes without the user's
 * approval, and a `401` from one is refreshed through [GatewayRoute.reauthorize].
 * A route is here from its open until its close, or until the client that
 * opened it is gone. A route being replaced by a newer open of its session is
 * retired while the replacement's mount is on its way, so a load error from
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
        /** False once the client that opened it is gone: its listener is too. */
        internal val isLive: () -> Boolean = { true },
        /** The session the route plays for; a mount of that session's stream ends its replaced routes' grace. */
        internal val sessionId: String? = null,
    ) {
        override fun toString(): String = "GatewayRoute(<redacted>)"
    }

    private val live = ConcurrentHashMap<Any, GatewayRoute>()

    /** A route of [sessionId] being replaced, ignored until [until] (elapsed ms) or that session's next mount. */
    private class Retired(val prefix: String, val sessionId: String?, val until: Long)

    /** Routes whose replacement's mount is on its way, oldest first; bounded. */
    private val retired = ArrayDeque<Retired>()

    /** Elapsed milliseconds; tests replace it. */
    @Volatile
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    /**
     * Registers the route [key] opened, whose stream is at [streamUrl]. Null,
     * and nothing registered, unless that URL is on the IPv4 loopback address
     * as the gateway serves it.
     */
    fun register(
        key: Any,
        streamUrl: String,
        isLive: () -> Boolean = { true },
        sessionId: String? = null,
        reauthorize: suspend () -> Boolean,
    ): GatewayRoute? {
        val route = gatewayRouteOf(streamUrl, isLive, reauthorize, sessionId) ?: return null
        live[key] = route
        return route
    }

    /**
     * [key]'s route is being replaced by an open of its session, and the
     * replacement's mount is on its way: its errors are ignored until a mount
     * of its session arrives ([mounted]) or [RETIRED_GRACE_MS] pass. Marked before the open,
     * which closes it inside the bundle.
     */
    fun replacing(key: Any) {
        live[key]?.let(::retire)
    }

    /** No replacement for [key]'s route is coming after all: its errors count again. */
    fun notReplacing(key: Any) {
        live[key]?.let { route -> synchronized(retired) { retired.removeAll { it.prefix == route.prefix } } }
    }

    /**
     * Drops [key]'s route. [replaced]: a newer open of its session replaced it
     * and its mount is on its way ([replacing]); a close with no successor
     * leaves nothing ignored. Retired before it leaves the live set, so no
     * moment counts its errors as a live route's.
     */
    fun unregister(key: Any, replaced: Boolean = false) {
        val route = live[key] ?: return
        if (replaced) retire(route) else synchronized(retired) { retired.removeAll { it.prefix == route.prefix } }
        live.remove(key)
    }

    /**
     * The player mounted a stream of [sessionId]: the mount its replaced
     * routes waited for has come. Another session's stay retired.
     */
    fun mounted(sessionId: String) {
        synchronized(retired) { retired.removeAll { it.sessionId == sessionId } }
    }

    private fun retire(route: GatewayRoute) = synchronized(retired) {
        retired.removeAll { it.prefix == route.prefix }
        retired.addLast(Retired(route.prefix, route.sessionId, clock() + RETIRED_GRACE_MS))
        while (retired.size > RETIRED_LIMIT) retired.removeFirst()
    }

    /**
     * Whether [url] belongs to a gateway route being replaced while its
     * replacement's mount is on its way: the gateway answers it a local
     * `404`, so a load error from it is not a playback failure. Once a mount
     * arrives, or none does in time, its errors count like any other.
     */
    fun isRetired(url: String?): Boolean {
        if (url == null) return false
        val now = clock()
        return synchronized(retired) {
            retired.removeAll { it.until <= now }
            retired.any { url.startsWith(it.prefix) }
        }
    }

    private const val RETIRED_LIMIT = 8

    /** How long a replaced route's errors are ignored when no mount comes. */
    internal const val RETIRED_GRACE_MS = 10_000L

    /** The live routes whose client is still there; the others leave the set, not marked replaced. */
    private fun liveRoutes(): Collection<GatewayRoute> {
        live.entries.removeIf { !it.value.isLive() }
        return live.values
    }

    /** Whether [url] is on the origin of a live gateway route. */
    fun approves(url: String): Boolean {
        val origin = canonicalHttpOrigin(url) ?: return false
        return liveRoutes().any { it.origin == origin }
    }

    /** The live route [url] belongs to, if any. */
    fun routeFor(url: String): GatewayRoute? = liveRoutes().firstOrNull { url.startsWith(it.prefix) }

    internal fun clearForTest() {
        live.clear()
        synchronized(retired) { retired.clear() }
        clock = { System.nanoTime() / 1_000_000 }
    }
}

/**
 * The server's key identifies a delivery. A Direct fallback can use that same
 * delivery on another transport, so the local loop check needs both values.
 */
internal data class PlanAttempt(val key: String, val mediaTransport: String)

internal val PlaybackPlanV3.transportAttempt: PlanAttempt
    get() = PlanAttempt(planAttemptKey, mediaTransport ?: MEDIA_TRANSPORT_REGULAR)

/** The API still expects each opaque delivery key just once, in attempt order. */
internal fun Set<PlanAttempt>.keysForServer(): List<String> = map { it.key }.distinct()

/**
 * Whether [url] is on this device's loopback, where only a Silo Direct gateway
 * serves media: nothing else (a receiver, a prewarm) is ever sent there.
 */
fun isLoopbackMediaUrl(url: String): Boolean {
    val host = url.toHttpUrlOrNull()?.host?.removeSuffix(".") ?: return false
    if (host == "localhost" || host == "::1") return true
    // A DNS name can start with a numeric label. Never resolve it to decide
    // whether this URL names the on-device gateway.
    return host.startsWith("127.") && host.all { it == '.' || it in '0'..'9' }
}

/**
 * Whether [error] is a load error from a Silo Direct route that a newer open of
 * its session replaced ([DirectGatewayRoutes.isRetired]), read from the failed
 * request's URL when the error carries one, else from [mountedStreamUrl],
 * while the replacing plan's mount is on its way. Such an error starts no
 * recovery and shows nothing; once that mount has come, or has not in time,
 * it is acted on like any other.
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
internal fun gatewayRouteOf(
    streamUrl: String,
    isLive: () -> Boolean = { true },
    reauthorize: suspend () -> Boolean,
    sessionId: String? = null,
): DirectGatewayRoutes.GatewayRoute? {
    val origin = canonicalHttpOrigin(streamUrl) ?: return null
    if (!origin.startsWith("http://127.0.0.1:")) return null
    val path = streamUrl.removePrefix(origin)
    if (!path.startsWith("/d/")) return null
    val token = path.removePrefix("/d/").substringBefore('/')
    if (token.isEmpty() || path.length == "/d/".length + token.length) return null
    return DirectGatewayRoutes.GatewayRoute("$origin/d/$token/", origin, reauthorize, isLive, sessionId)
}

/**
 * A session's Silo Direct route changed where no call's result carries it
 * (a rollback's return to a plan, `reopen_plans`): the one signal from the
 * session manager to the player ([PlaybackSessionManager.routeChanges]).
 */
sealed interface VideoRouteReturn {
    /**
     * The plan's route was opened again: mount [session], whose URLs are the
     * new ones. [commitStood]: a rollback could not go back to its
     * predecessor, so [plan] is the committed replacement that plays on, and
     * the screen describes it, not the predecessor it meant to restore.
     */
    class Reopened(
        val session: org.siloserver.silo.model.playback.PlaybackSessionResponse,
        val plan: org.siloserver.silo.model.playback.PlaybackPlanV3,
        val commitStood: Boolean = false,
    ) : VideoRouteReturn

    /** The plan's route could not be opened again: its URLs are dead, so recover as a failed plan would. */
    data object Unavailable : VideoRouteReturn
}

/**
 * A Direct plan the bundle could not open, reported as a network failure. It
 * carries no message: whatever shows a network failure's detail shows nothing
 * new for it.
 */
class DirectPlanNotOpenedException : java.io.IOException()

/**
 * Whether a stream of [plan] may take the active Local route: any stream
 * outside a Watch Party ([inWatchParty]). In a room the stream stays on the
 * saved address, as its socket and sign-in do, unless its attempt asked Silo
 * Direct and kept the answer, or went out Local-only
 * ([PlaybackPlanV3.localOnlyScope]), which a Watch Party start does on a
 * device that follows rule 5 before the advice and after it alone. There a
 * regular plan plays only on that route ([directOnlyRefuses]), so a
 * Direct-only member at home can play at all. An Automatic member's plan
 * ([PlaybackPlanV3.unansweredScope]) stays on the saved address even once the
 * device is Direct only: rule 5 has its session started again instead.
 */
fun streamMayTakeLocalRoute(inWatchParty: Boolean, plan: org.siloserver.silo.model.playback.PlaybackExecutionPlan?): Boolean =
    !inWatchParty || plan?.askedSiloDirect == true
