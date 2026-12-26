package org.siloserver.silo.android.ui.navigation

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.siloserver.silo.android.ui.screens.player.PlaySource
import org.siloserver.silo.android.ui.screens.player.MobilePlayerRouteIntent
import org.siloserver.silo.android.ui.screens.player.MobilePlayerRouteTarget
import org.siloserver.silo.common.player.video.VideoPlayerRouteArgs

/**
 * The identity an external request is only meaningful against.
 *
 * External requests wait: a link can arrive before sign-in and sit through
 * setup, login and profile selection, and the identity it was created for may
 * not be the one active when it finally fires. Every route that means something
 * different under a different server or profile has to say so and be re-checked
 * at delivery, or it acts on whoever happens to be signed in by then.
 */
sealed interface ExternalRouteScope {
    /** Meaningful under any identity — e.g. "open the Downloads tab". */
    data object Unscoped : ExternalRouteScope

    /**
     * Valid only under this server and profile. Used by notifications (which
     * are generated for one profile's inbox) and by content links (whose ids
     * are server-local). Null components mean "was not signed in when this was
     * created", which constrains nothing.
     */
    data class Identity(
        val serverId: String?,
        val profileId: String?,
        /**
         * The identity generation this route was created under.
         *
         * Ids alone cannot tell "still the same session" from "signed out and
         * back into the same account", nor A -> B -> A. Both re-authenticate,
         * and a route authored for the earlier session should not act on the
         * later one. Null means the generation was unknown at creation and
         * constrains nothing, same as the ids.
         *
         * Set for routes captured in-process. NOT set for notifications: the
         * counter restarts at zero in every process, so persisting it into a
         * PendingIntent would refuse a legitimate notification tapped after the
         * app was killed. Notifications therefore keep only server+profile
         * pinning — see [notificationExternalRouteOrNull].
         */
        val identityGeneration: Long? = null,
        /**
         * The saved account on [serverId]: two accounts there can both have a
         * profile with the same id. Null constrains nothing, as above.
         */
        val accountId: String? = null,
        /**
         * Delivery first makes this identity active (a notification opening
         * its tile) instead of only checking it.
         */
        val switchesToTile: Boolean = false,
    ) : ExternalRouteScope {
        /**
         * Each component constrains only if it was known. A link that arrived
         * with a server but no profile yet — configured server, nobody signed
         * in — must still deliver once a profile IS chosen; requiring the
         * profile to still be null would drop exactly the link the user was
         * signing in to open.
         *
         * The generation is deliberately NOT credentialEpoch: that moves on
         * ordinary token writes, and pinning to it would kill legitimate routes
         * after a routine refresh.
         */
        fun matches(
            serverId: String?,
            profileId: String?,
            identityGeneration: Long?,
            accountId: String? = null,
        ): Boolean =
            (this.serverId == null || this.serverId == serverId) &&
                (this.accountId == null || this.accountId == accountId) &&
                (this.profileId == null || this.profileId == profileId) &&
                (this.identityGeneration == null || this.identityGeneration == identityGeneration)
    }
}

/** A single external-navigation delivery, distinct even when its route repeats. */
class ExternalRouteRequest internal constructor(
    val generation: Long,
    val route: String,
    val scope: ExternalRouteScope = ExternalRouteScope.Unscoped,
)

internal class ExternalRouteRequestFactory {
    private var latestGeneration = 0L

    fun create(
        route: String,
        scope: ExternalRouteScope = ExternalRouteScope.Unscoped,
    ): ExternalRouteRequest =
        ExternalRouteRequest(
            generation = ++latestGeneration,
            route = route,
            scope = scope,
        )
}

internal fun clearConsumedExternalRouteRequest(
    pendingRequest: ExternalRouteRequest?,
    consumedRequest: ExternalRouteRequest,
): ExternalRouteRequest? =
    if (pendingRequest?.generation == consumedRequest.generation) null else pendingRequest

/**
 * True when [targetRoute] is the item detail already on top.
 *
 * launchSingleTop matches the destination NODE, not its arguments, so an
 * external link to item B while item A's detail is showing reuses A's entry —
 * and its ViewModelStore — leaving Back to skip A entirely. Single-top is only
 * correct here when the arguments say it really is the same screen.
 */
internal fun isSameItemDetail(
    currentDestinationRoute: String?,
    currentContentId: String?,
    targetRoute: String,
): Boolean {
    if (currentDestinationRoute != Route.ItemDetail.ROUTE) return false
    if (!targetRoute.startsWith("item/")) return false
    val targetContentId = targetRoute
        .substringAfter("item/")
        .substringBefore('?')
        .takeIf { it.isNotBlank() }
        // Same decode as the player intent: the route percent-encodes the id,
        // and an encoded id never equals the decoded one held by the entry.
        ?.let {
            runCatching {
                URLDecoder.decode(it.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            }.getOrNull()
        }
        ?.takeIf { it.isNotBlank() }
        ?: return false
    return targetContentId == currentContentId
}

/** Both Live TV destinations stay mounted when the dock closes. Only playback defers a prompt. */
internal fun profilePromptRoute(route: String?, livePlayback: Boolean): String? =
    route?.takeUnless { livePlayback && (it == Route.LiveTv.route || it == Route.LiveTvChannel.ROUTE) }

internal fun requiresSoloPlaybackGuard(route: String): Boolean =
    route.substringBefore('?') == Route.LiveTvChannel(null).route ||
        (route.startsWith("player/") && !route.contains("roomId="))

/** A link to a Live TV channel while one is on screen replaces it. */
internal fun shouldReplaceCurrentChannel(
    currentDestinationRoute: String?,
    targetRoute: String,
): Boolean =
    currentDestinationRoute == Route.LiveTvChannel.ROUTE && targetRoute.startsWith("live_tv/watch")

/** The channel of a link that the viewer on screen takes itself, because one plays there. Null when the link opens its page. */
internal fun channelForOpenViewer(currentDestinationRoute: String?, targetRoute: String, livePlayback: Boolean): String? {
    val onLiveTv = currentDestinationRoute == Route.LiveTv.route || currentDestinationRoute == Route.LiveTvChannel.ROUTE
    if (!livePlayback || !onLiveTv || !targetRoute.startsWith("live_tv/watch?")) return null
    return URI(targetRoute).queryParameter("channelId")
}

/**
 * Whether an external tab switch may remove the player without also removing
 * newer history above it. An inclusive route pop removes the target and every
 * entry above it, so only the current player is a safe target.
 */
internal fun shouldPopPlayerBeforeExternalTab(currentDestinationRoute: String?): Boolean =
    currentDestinationRoute == Route.Player.ROUTE

/**
 * Whether AndroidX may reuse the current destination node for [targetRoute].
 *
 * External requests currently produce only Inbox, item detail, player,
 * pairing, invitation, the Watch Party hub, and the Downloads tab (handled
 * before this function). Inbox has no arguments. Item detail is reusable only
 * for the same decoded content id. A player opens in its own window and never
 * gets here. Pairing, invitation, and Watch Party hub routes carry
 * one-shot arguments, so each delivery must retain its own entry.
 */
internal fun shouldLaunchExternalRouteSingleTop(
    currentDestinationRoute: String?,
    currentContentId: String?,
    targetRoute: String,
): Boolean =
    isSameItemDetail(currentDestinationRoute, currentContentId, targetRoute) ||
        (currentDestinationRoute == Route.Inbox.route && targetRoute == Route.Inbox.route)

/** Parses the canonical in-app player route carried by an external request. */
internal fun playerRouteIntentOrNull(route: String): MobilePlayerRouteIntent? {
    if (!route.startsWith("player/")) return null
    // Route.Player percent-encodes the content id, so decode it back here —
    // this value is compared against the live player's target, and an encoded
    // id would never match a decoded one, making an already-showing player look
    // like a different request and restart it.
    val contentId = route
        .substringAfter("player/")
        .substringBefore('?')
        .takeIf { it.isNotBlank() }
        ?.let { runCatching { URLDecoder.decode(it.replace("+", "%2B"), StandardCharsets.UTF_8.name()) }.getOrNull() }
        ?.takeIf { it.isNotBlank() }
        ?: return null
    val query = route
        .substringAfter('?', "")
        .split('&')
        .filter(String::isNotBlank)
        .associate { part -> part.substringBefore('=') to part.substringAfter('=', "") }
    // This provider describes solo playback only. A room-scoped target must be
    // handled by Watch Party even if every media choice happens to match.
    if ("roomId" in query) return null

    val fileId = query["fileId"]?.toIntOrNull()
    if ("fileId" in query && (fileId == null || fileId <= 0)) return null
    val quality = query[VideoPlayerRouteArgs.QUALITY]
        ?.let(VideoPlayerRouteArgs::normalizeQuality)
    if (VideoPlayerRouteArgs.QUALITY in query && quality == null) return null
    val audioTrackIndex = query["audioTrackIndex"]?.toIntOrNull()
    if ("audioTrackIndex" in query && (audioTrackIndex == null || audioTrackIndex < 0)) return null
    val subtitleTrackIndex = query["subtitleTrackIndex"]?.toIntOrNull()
    if ("subtitleTrackIndex" in query && (subtitleTrackIndex == null || subtitleTrackIndex < -1)) return null
    val resumePositionSeconds = query[VideoPlayerRouteArgs.RESUME_POSITION]
        ?.let(VideoPlayerRouteArgs::parseResumePosition)
    if (VideoPlayerRouteArgs.RESUME_POSITION in query && resumePositionSeconds == null) return null

    return MobilePlayerRouteIntent(
        contentId = contentId,
        fileId = fileId,
        quality = quality,
        audioTrackIndex = audioTrackIndex,
        subtitleTrackIndex = subtitleTrackIndex,
        resumePositionSeconds = resumePositionSeconds,
        source = PlaySource.fromWire(query["playSource"]),
        fileIsExplicit = "fileId" in query,
        qualityIsExplicit = VideoPlayerRouteArgs.QUALITY in query,
        audioTrackIsExplicit = "audioTrackIndex" in query,
        subtitleTrackIsExplicit = "subtitleTrackIndex" in query,
    )
}

/**
 * Tests an incoming route against both the current route intent and live
 * playback values. An omitted parameter remains exact only while the player is
 * still using automatic selection; an explicit parameter compares to the live
 * resolved value.
 */
internal fun MobilePlayerRouteIntent.matches(target: MobilePlayerRouteTarget): Boolean =
    contentId == target.contentId &&
        resumePositionSeconds == target.resumePositionSeconds &&
        // A page that didn't ask has no say in it: what plays goes on.
        (source == null || source == target.source) &&
        optionalTargetMatches(
            requestedIsExplicit = fileIsExplicit,
            requestedValue = fileId,
            currentIsExplicit = target.intent.fileIsExplicit,
            liveValue = target.fileId,
        ) &&
        optionalTargetMatches(
            requestedIsExplicit = qualityIsExplicit,
            requestedValue = quality,
            currentIsExplicit = target.intent.qualityIsExplicit,
            liveValue = target.quality,
        ) &&
        optionalTargetMatches(
            requestedIsExplicit = audioTrackIsExplicit,
            requestedValue = audioTrackIndex,
            currentIsExplicit = target.intent.audioTrackIsExplicit,
            liveValue = target.audioTrackIndex,
        ) &&
        optionalTargetMatches(
            requestedIsExplicit = subtitleTrackIsExplicit,
            requestedValue = subtitleTrackIndex,
            currentIsExplicit = target.intent.subtitleTrackIsExplicit,
            liveValue = target.subtitleTrackIndex,
        )

/**
 * Whether opening [route] should carry on with [target], the title already
 * playing. Where a page offers to resume from is older than where the video is
 * now, so it doesn't count. Starting over is a command: it carries on only
 * with a video that is itself just starting over, as after a double tap.
 */
internal fun continuesPlaying(route: String, target: MobilePlayerRouteTarget): Boolean {
    val requested = playerRouteIntentOrNull(route) ?: return false
    if (requested.resumePositionSeconds == 0.0) {
        return (target.positionSeconds ?: 0.0) < JUST_STARTED_SECONDS && requested.matches(target)
    }
    return requested.copy(resumePositionSeconds = target.resumePositionSeconds).matches(target)
}

private const val JUST_STARTED_SECONDS = 3.0

/**
 * [route] as it opens over [playing] when it can't carry on with it, such as
 * Resume with another audio track. For the same title it resumes where the
 * video is now, not at the older place the page read. Starting over stays so.
 */
internal fun resumingFrom(playing: MobilePlayerRouteTarget, route: String): String {
    val requested = playerRouteIntentOrNull(route) ?: return route
    val offered = requested.resumePositionSeconds ?: return route
    val now = playing.positionSeconds ?: return route
    if (requested.contentId != playing.contentId || offered <= 0.0) return route
    fun argument(seconds: Double) =
        "${VideoPlayerRouteArgs.RESUME_POSITION}=${VideoPlayerRouteArgs.encodeResumePosition(seconds)}"
    return route.replace(argument(offered), argument(now))
}

private fun <T> optionalTargetMatches(
    requestedIsExplicit: Boolean,
    requestedValue: T?,
    currentIsExplicit: Boolean,
    liveValue: T?,
): Boolean = if (requestedIsExplicit) {
    requestedValue != null && requestedValue == liveValue
} else {
    !currentIsExplicit
}

private val preAuthenticationDestinationRoutes = setOf(
    Route.Login.route,
    Route.ServerSetup.route,
    Route.ServerSetupPrefilled.ROUTE,
    Route.ServerList.route,
    Route.AccountDetail.ROUTE,
    // Stands in for the picker when Profile Selection asks with several
    // accounts saved, and is the root while no account is open.
    Route.ChangeAccount.ROUTE,
    Route.Setup.route,
    Route.Signup.route,
    Route.ForgotPassword.ROUTE,
    Route.ServerRecovery.ROUTE,
    Route.ProfileSelection.route,
    Route.PasswordChange.route,
    Route.CreateProfile.route,
    Route.EditProfile.ROUTE,
    Route.PairDevice.ROUTE,
    Route.InviteClaim.ROUTE,
    Route.OnboardingTour.route,
)

/**
 * Waits until [pendingExternalRoute] is allowed from the current graph, then
 * delivers it exactly once. [first] ends the back-stack subscription before
 * [navigate] can emit the destination it just added; navigating from inside a
 * long-lived collector otherwise feeds that new entry back into the same route.
 */
internal suspend fun consumeExternalRouteOnce(
    pendingExternalRoute: ExternalRouteRequest?,
    currentDestinationRoutes: Flow<String?>,
    /**
     * Whether the request's [ExternalRouteScope] still matches the live
     * identity. Evaluated AFTER the wait, not before it.
     */
    isStillValidForScope: suspend (ExternalRouteScope) -> Boolean = { true },
    navigate: (String) -> Unit,
    onConsumed: (ExternalRouteRequest) -> Unit,
) {
    val request = pendingExternalRoute ?: return
    val route = request.route.takeIf { it.isNotBlank() } ?: return
    val isPreAuthenticationTarget = route.startsWith("invite_claim")

    currentDestinationRoutes.first { currentRoute ->
        isPreAuthenticationTarget || currentRoute !in preAuthenticationDestinationRoutes
    }
    val scopeStillValid = isStillValidForScope(request.scope)
    if (scopeStillValid) {
        navigate(route)
    }
    // Consumed either way: a request whose identity no longer matches must not
    // sit in the queue waiting to fire at some later, equally wrong moment.
    onConsumed(request)
}
