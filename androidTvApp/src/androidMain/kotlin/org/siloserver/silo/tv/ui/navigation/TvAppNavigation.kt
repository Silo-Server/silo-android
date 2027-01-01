package org.siloserver.silo.tv.ui.navigation

import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.whileRemoteAppVisible
import org.siloserver.silo.common.remote.IncomingRemotePlayback
import org.siloserver.silo.common.remote.RemotePlaybackStatus

import androidx.activity.compose.BackHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.recovery.sessionEnds
import org.siloserver.silo.repository.SavedServerCheck
import org.siloserver.silo.repository.SavedServerValidator
import org.siloserver.silo.tv.profiles.anotherAccountSignedIn
import org.siloserver.silo.tv.ui.screens.auth.TvServerRecoveryScreen
import org.siloserver.silo.tv.ui.screens.boxset.TvBoxSetScreen
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import org.siloserver.silo.common.ui.marquee.MarqueeBackdrop
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import org.siloserver.silo.common.player.video.VideoPlayerRouteArgs
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.tv.profiles.noAccountOpenButAnotherSignedIn
import org.siloserver.silo.tv.profiles.onlyOpenTileIsActive
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.unlessSwitched
import org.siloserver.silo.repository.ProfilePromptAction
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.ProfileVerificationRecovery
import org.siloserver.silo.tv.MainTvActivity
import org.siloserver.silo.tv.ui.components.LocalTvCardPlay
import org.siloserver.silo.tv.ui.components.TvCardPlay
import org.siloserver.silo.tv.ui.components.TvSelectToShowImeHost
import org.siloserver.silo.tv.ui.shell.TvMainShell
import org.siloserver.silo.tv.ui.shell.TvLiveMenuStore
import org.siloserver.silo.tv.ui.shell.TvLiveNavigation
import org.siloserver.silo.tv.ui.shell.liveMenuOwner
import org.siloserver.silo.tv.ui.screens.audiobook.TvAudiobookPlayerScreen
import org.siloserver.silo.tv.ui.screens.auth.TvLoginScreen
import org.siloserver.silo.tv.ui.screens.auth.TvPairDeviceScreen
import org.siloserver.silo.tv.ui.screens.auth.TvServerSetupScreen
import org.siloserver.silo.tv.ui.screens.auth.TvPairedSessionDestination
import org.siloserver.silo.tv.ui.screens.auth.pairedSessionDestination
import org.siloserver.silo.tv.ui.screens.auth.TvSetupScreen
import org.siloserver.silo.tv.ui.screens.auth.TvSignupScreen
import org.siloserver.silo.tv.ui.screens.profiles.TvCreateProfileScreen
import org.siloserver.silo.tv.ui.screens.profiles.TvEditProfileScreen
import org.siloserver.silo.tv.ui.screens.collections.TvCollectionDetailScreen
import org.siloserver.silo.tv.ui.screens.detail.TvItemDetailScreen
import org.siloserver.silo.tv.ui.screens.people.TvPersonDetailScreen
import org.siloserver.silo.tv.ui.screens.library.TvLibraryCollectionDetailScreen
import org.siloserver.silo.tv.ui.screens.library.TvSectionBrowseScreen
import org.siloserver.silo.viewmodel.SectionBrowseArgs
import org.siloserver.silo.tv.ui.screens.player.TvPlayerScreen
import org.siloserver.silo.tv.ui.screens.profiles.TvProfileSelectionScreen
import org.siloserver.silo.tv.ui.screens.profiles.asProfile
import org.siloserver.silo.model.profile.householdPrimary
import org.siloserver.silo.viewmodel.MenuAddProfileSession
import org.siloserver.silo.tv.ui.screens.servers.TvAccountsScreen
import org.siloserver.silo.tv.ui.screens.servers.TvChangeAccountScreen
import org.siloserver.silo.tv.ui.screens.servers.TvServerSwitchDestination
import org.siloserver.silo.tv.ui.screens.settings.diagnostics.TvDiagnosticsPromptScreen
import org.siloserver.silo.tv.ui.screens.settings.diagnostics.TvDiagnosticsReportScreen
import org.siloserver.silo.tv.ui.screens.settings.diagnostics.TvDiagnosticsSurfacePresence
import org.siloserver.silo.tv.ui.screens.settings.diagnostics.TvDiagnosticsViewModel
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyHubScreen
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyLobbyScreen
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyPlayGuardDialog
import org.siloserver.silo.tv.ui.screens.watchparty.rememberTvWatchPartyPlayGuard
import org.siloserver.silo.repository.WatchTogetherRepository
import org.siloserver.silo.watchtogether.WatchPartyDestination
import org.siloserver.silo.common.cards.ProvideCardPresentation
import org.siloserver.silo.common.cards.ProvideEpisodeSpoilerPrefs
import org.siloserver.silo.common.settings.AdvisoryAgeStore
import org.siloserver.silo.common.settings.ProvideAdvisoryAge
import org.siloserver.silo.common.settings.ProvideTitleArt
import org.siloserver.silo.common.settings.TitleArtStore
import org.siloserver.silo.common.overlays.ProvideCardOverlays
import org.siloserver.silo.common.diagnostics.DiagnosticsLifecycleLogger
import org.siloserver.silo.common.settings.CardPresentationStore
import org.siloserver.silo.common.settings.LibraryPlaybackPrefsStore
import org.siloserver.silo.common.settings.OverlayPrefsStore
import org.siloserver.silo.tv.watchnext.WatchNextSeeder
import org.siloserver.silo.tv.cast.RemotePlaybackIdentityManager
import org.siloserver.silo.tv.auth.TvSignOut
import org.siloserver.silo.tv.auth.TvSignOutResult
import org.siloserver.silo.tv.cast.TakeBackForLaunches
import org.siloserver.silo.tv.cast.TvSiloCastReceiver
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.common.profiles.ProfileSelectionPrompt
import org.siloserver.silo.common.profiles.profileSelectionPrompt
import org.siloserver.silo.tv.profiles.TvActiveProfileReset
import org.siloserver.silo.common.profiles.ProfileAwayTracker
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import org.siloserver.silo.tv.ui.screens.cast.TvSiloCastStandbyView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.common.player.playbackDisplayId
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.qualifier.named

private const val RETURN_TO_MANAGE_SERVERS_KEY = "return_to_manage_servers"

/**
 * The crash prompt must never cover a diagnostics surface — the viewer is
 * already looking at the thing it is asking about, and it would sit on top of
 * its own Review target.
 *
 * The report detail is still a route, so it is matched by name. The settings
 * surface is no longer a route (it is a pane inside `Main`), so it reports its
 * own presence instead: see [TvDiagnosticsSurfacePresence].
 */
internal fun tvShouldShowDiagnosticsPrompt(
    currentRoute: String?,
    diagnosticsSurfaceVisible: Boolean = false,
): Boolean = currentRoute != null && currentRoute !in preMainAuthRoutes &&
    currentRoute !in TvProfilePromptPickerRoutes &&
    currentRoute != TvRoute.DiagnosticsReport.ROUTE && !diagnosticsSurfaceVisible

/**
 * True when item detail for exactly [contentId]/[seasonNumber] is already the
 * top of the stack.
 *
 * `launchSingleTop` cannot answer this: it matches on the destination NODE, and
 * every item-detail route shares one node. Using it here meant navigating from
 * detail A to related item B reused A's entry instead of pushing, so Back from
 * B skipped A entirely. Comparing the concrete arguments keeps the double-Select
 * protection that was actually wanted while letting a different item push.
 *
 * Navigation decodes path arguments, so these compare against the decoded id the
 * callers pass — not the percent-encoded form in the route string.
 */
internal fun tvIsAlreadyShowingItemDetail(
    currentRoute: String?,
    currentContentId: String?,
    currentSeasonNumber: Int?,
    contentId: String,
    seasonNumber: Int?,
    currentEpisodeContentId: String? = null,
    episodeContentId: String? = null,
): Boolean =
    currentRoute == TvRoute.ItemDetail.ROUTE &&
        currentContentId == contentId &&
        currentSeasonNumber == seasonNumber &&
        currentEpisodeContentId == episodeContentId

/** Destinations that own an active playback session. */
private val tvPlayerRoutes = setOf(TvRoute.Player.ROUTE, TvRoute.AudiobookPlayer.ROUTE)

// A channel has the screen for as long as it is open. No media player is registered for a source channel,
// nor between the programs of a scheduled one.
internal fun TvSiloCastReceiver.StandbyState.shouldShowOn(route: String?, viewer: LiveViewer?): Boolean =
    preparing != null || route != TvRoute.LiveTv.route || viewer?.channel == null

/**
 * What to do with a playback request given what is already on top.
 *
 * `launchSingleTop` is the wrong tool here for the same reason it was wrong for
 * item detail — it matches the destination node, not its arguments — and it is
 * worse for a player: AndroidX implements single-top by reusing the existing
 * back-stack entry with new arguments, so the entry's ViewModelStore survives
 * and the previous title's player ViewModel (and its session) can live on beside
 * the new one.
 *
 * Suppression means: *the entry this exact request created is still the top
 * one*. [TvPlaybackNavigation] records the requested route together with the id
 * of the entry it produced, and both must still hold. Note this identifies the
 * entry, not its current arguments — see below for why nothing is allowed to
 * rewrite a player entry in place.
 *
 * Weaker keys were tried and are wrong. The route alone ignores what is
 * actually on top — cast launches and auto-advance navigate to players without
 * coming through here, so it can name a player that is long gone. Route plus
 * content id still collides when one of those puts up the SAME title with
 * different arguments (an auto-advance handoff), suppressing a real request.
 *
 * The entry id closes both, because those paths pop and push. It is NOT
 * self-sufficient: a `launchSingleTop` navigation mutates an entry's arguments
 * while keeping its id, which would leave a stale record looking current. That
 * is why Watch Together — the one player-bound path that did this — now routes
 * through here too, and why no playback navigation uses `launchSingleTop`.
 *
 * It is recorded only when the navigation actually produced a NEW entry, so a
 * navigation dropped during teardown leaves nothing behind to suppress its own
 * retry — including when the player already up happens to be the same title.
 */
internal data class TvPlaybackNavigation(val destination: String, val entryId: String)

internal enum class TvPlaybackNavAction { Push, ReplaceCurrentPlayer, Suppress }

internal fun tvPlaybackNavAction(
    currentRoute: String?,
    currentEntryId: String?,
    lastPlaybackNavigation: TvPlaybackNavigation?,
    destination: String,
): TvPlaybackNavAction = when {
    currentRoute !in tvPlayerRoutes -> TvPlaybackNavAction.Push
    // A double Select whose second press landed while the first navigation was
    // still animating: same request, same entry, nothing to do.
    lastPlaybackNavigation != null &&
        lastPlaybackNavigation.destination == destination &&
        lastPlaybackNavigation.entryId == currentEntryId -> TvPlaybackNavAction.Suppress
    // A genuinely different playback request while a player is up: take over
    // the entry rather than stacking players Back would walk back through.
    else -> TvPlaybackNavAction.ReplaceCurrentPlayer
}

/**
 * The navigation to remember after a playback request, or null if nothing
 * usable arrived.
 *
 * [entryIdBefore] is what was on top before navigating. Requiring a different
 * id afterwards is what distinguishes "our request landed" from "the navigation
 * was dropped and the player already there happens to match" — the latter would
 * otherwise be recorded as ours and suppress the retry.
 */
internal fun tvRecordedPlaybackNavigation(
    destination: String,
    contentId: String,
    entryIdBefore: String?,
    arrivedEntryId: String?,
    arrivedContentId: String?,
): TvPlaybackNavigation? =
    if (arrivedEntryId != null && arrivedEntryId != entryIdBefore && arrivedContentId == contentId) {
        TvPlaybackNavigation(destination = destination, entryId = arrivedEntryId)
    } else {
        null
    }

/**
 * Goes back from [entry] while it is on top. A player also leaves when it is stopped, and one that is being
 * replaced is stopped in the middle of that navigation. Going back then would take away what is behind it.
 * A profile form's save can also succeed while the form fades out.
 */
internal fun NavHostController.leave(entry: NavBackStackEntry) {
    if (isOnTop(entry)) popBackStack()
}

/** The content id argument for whichever player destination [route] is. */
private fun tvPlayerContentIdArg(route: String?): String? = when (route) {
    TvRoute.Player.ROUTE -> TvRoute.Player.ARG_CONTENT_ID
    TvRoute.AudiobookPlayer.ROUTE -> TvRoute.AudiobookPlayer.ARG_CONTENT_ID
    else -> null
}

/** Navigates to a playback destination, collapsing an identical repeat. */
private fun NavHostController.navigateToTvPlayback(
    destination: String,
    contentId: String,
    lastPlaybackNavigation: MutableState<TvPlaybackNavigation?>,
) {
    val top = currentBackStackEntry
    val topRoute = top?.destination?.route
    when (
        tvPlaybackNavAction(
            currentRoute = topRoute,
            currentEntryId = top?.id,
            lastPlaybackNavigation = lastPlaybackNavigation.value,
            destination = destination,
        )
    ) {
        TvPlaybackNavAction.Suppress -> return
        TvPlaybackNavAction.Push -> navigate(destination)
        TvPlaybackNavAction.ReplaceCurrentPlayer ->
            navigate(destination) { topRoute?.let { popUpTo(it) { inclusive = true } } }
    }
    // Record only what actually arrived. `navigate` can be dropped (see the
    // deep-link collector), and remembering a request that never landed would
    // let it suppress its own retry.
    //
    // A NEW entry id is the load-bearing part. Checking only the destination and
    // content id would accept the player that was already there — replacing
    // `A?roomId=x` with solo `A` and having the navigation dropped would record
    // the untouched Watch Together entry as if it were ours, and the retry would
    // then suppress.
    val arrived = currentBackStackEntry
    lastPlaybackNavigation.value = tvRecordedPlaybackNavigation(
        destination = destination,
        contentId = contentId,
        entryIdBefore = top?.id,
        arrivedEntryId = arrived?.id,
        arrivedContentId = tvPlayerContentIdArg(arrived?.destination?.route)
            ?.let { arg -> arrived?.arguments?.getString(arg) },
    )
}

/** Whether [entry] is the party screen for [destination]. */
private fun tvIsWatchPartyEntry(entry: NavBackStackEntry, destination: WatchPartyDestination): Boolean =
    when (destination) {
        is WatchPartyDestination.Lobby ->
            entry.destination.route == TvRoute.WatchPartyLobby.ROUTE &&
                entry.arguments?.getString(TvRoute.WatchPartyLobby.ARG_ROOM_ID) == destination.roomId
        is WatchPartyDestination.Player ->
            entry.destination.route == TvRoute.Player.ROUTE &&
                entry.arguments?.getString(TvRoute.Player.ARG_ROOM_ID) == destination.roomId
    }

/** Plays a shuffle's first pick, from the beginning like every pick. */
private fun NavHostController.navigateToTvShufflePlayback(
    shuffle: org.siloserver.silo.model.shuffle.Shuffle,
    libraryId: Int?,
    lastPlaybackNavigation: MutableState<TvPlaybackNavigation?>,
) {
    navigateToTvPlayback(
        destination = TvRoute.Player(
            contentId = shuffle.current.contentId,
            resumePositionSeconds = 0.0,
            libraryId = libraryId,
            shuffleId = shuffle.id,
        ).route,
        contentId = shuffle.current.contentId,
        lastPlaybackNavigation = lastPlaybackNavigation,
    )
}

/**
 * Shows a Watch Party screen: the hub (null), the room's lobby, or its
 * player. A party screen already on the back stack is returned to instead of
 * stacked again, so Back never walks through stale party screens. The player
 * goes through [navigateToTvPlayback] like every other playback request.
 */
private fun NavHostController.navigateToWatchParty(
    destination: WatchPartyDestination?,
    repository: WatchTogetherRepository,
    lastPlaybackNavigation: MutableState<TvPlaybackNavigation?>,
) {
    // The topmost entry of the party screen's destination, if it is this
    // room's. (One party at a time, and D5 keeps solo players off a party's
    // stack, so the topmost entry is the only candidate.)
    val existing = destination?.let { target ->
        val pattern = when (target) {
            is WatchPartyDestination.Lobby -> TvRoute.WatchPartyLobby.ROUTE
            is WatchPartyDestination.Player -> TvRoute.Player.ROUTE
        }
        runCatching { getBackStackEntry(pattern) }.getOrNull()?.takeIf { tvIsWatchPartyEntry(it, target) }
    }
    if (existing != null) {
        popBackStack(existing.destination.id, inclusive = false)
        return
    }
    val fromHub = currentBackStackEntry?.destination?.route == TvRoute.WatchPartyHub.ROUTE
    when (destination) {
        null -> navigate(TvRoute.WatchPartyHub().route) { launchSingleTop = true }
        is WatchPartyDestination.Lobby -> navigate(TvRoute.WatchPartyLobby(destination.roomId).route) {
            // Back from the lobby returns to where the viewer came from, not the hub.
            if (fromHub) popUpTo(TvRoute.WatchPartyHub.ROUTE) { inclusive = true }
        }
        is WatchPartyDestination.Player -> {
            val room = repository.roomSnapshot.value?.takeIf { it.roomId == destination.roomId }
            val contentId = room?.selectedContentId?.takeIf { it.isNotBlank() } ?: destination.roomId
            // The player replaces the hub, as the lobby does, so leaving the
            // party returns to where the viewer came from.
            if (fromHub) popBackStack()
            navigateToTvPlayback(
                destination = TvRoute.Player(
                    contentId = contentId,
                    fileId = room?.selectedFileId,
                    libraryId = room?.selectedLibraryId,
                    roomId = destination.roomId,
                ).route,
                contentId = contentId,
                lastPlaybackNavigation = lastPlaybackNavigation,
            )
        }
    }
}

/**
 * Whether a party route for [roomId] is backed by a live membership. The
 * room token lives only in memory, so after process death a restored lobby or
 * player route has nothing behind it and must not silently re-adopt.
 */
private fun tvHasLiveWatchParty(repository: WatchTogetherRepository, roomId: String?): Boolean =
    roomId != null && repository.roomSnapshot.value?.roomId == roomId

/** Set on a detail entry that a title's Related Movies or Recommended Series rail opened. */
private const val OPENED_FROM_RELATED_RAIL_KEY = "openedFromRelatedRail"

/**
 * Opens a title picked from another title's Related Movies or Recommended
 * Series rail. The first hop from a title pushes, so Back returns to that
 * title. A hop from a page such a rail opened replaces that page, so however
 * many recommendations someone follows, two Backs leave the chain: one to the
 * title it started from, one to wherever that title was opened. Picking the
 * starting title again goes back to it instead of opening a second copy.
 */
private fun NavHostController.navigateToTvRelatedItemDetail(contentId: String) {
    val current = currentBackStackEntry
    // A second Select on the same card, or on the title just returned to,
    // can arrive while the page is still changing; it opens nothing.
    if (current?.destination?.route == TvRoute.ItemDetail.ROUTE &&
        current.arguments?.getString(TvRoute.ItemDetail.ARG_CONTENT_ID) == contentId
    ) {
        return
    }
    if (current?.savedStateHandle?.get<Boolean>(OPENED_FROM_RELATED_RAIL_KEY) == true) {
        val start = previousBackStackEntry?.takeIf { it.destination.route == TvRoute.ItemDetail.ROUTE }
        if (start?.arguments?.getString(TvRoute.ItemDetail.ARG_CONTENT_ID) == contentId) {
            popBackStack()
            return
        }
        // No launchSingleTop: popUpTo removes the current page first, so
        // single-top would have nothing left to match.
        navigate(TvRoute.ItemDetail(contentId).route) {
            popUpTo(TvRoute.ItemDetail.ROUTE) { inclusive = true }
        }
    } else {
        navigateToTvItemDetail(contentId)
    }
    currentBackStackEntry?.takeIf { it !== current }?.savedStateHandle?.set(OPENED_FROM_RELATED_RAIL_KEY, true)
}

/** Pushes item detail, collapsing only an exact repeat of the current page. */
private fun NavHostController.navigateToTvItemDetail(
    contentId: String,
    seasonNumber: Int? = null,
    episodeContentId: String? = null,
    libraryId: Int? = null,
) {
    val top = currentBackStackEntry
    if (
        top?.arguments?.getString("libraryId")?.toIntOrNull() == libraryId &&
        tvIsAlreadyShowingItemDetail(
            currentRoute = top?.destination?.route,
            currentContentId = top?.arguments?.getString(TvRoute.ItemDetail.ARG_CONTENT_ID),
            currentSeasonNumber = top?.arguments
                ?.getString(TvRoute.ItemDetail.ARG_SEASON_NUMBER)
                ?.toIntOrNull(),
            currentEpisodeContentId = top?.arguments
                ?.getString(TvRoute.ItemDetail.ARG_EPISODE_CONTENT_ID),
            contentId = contentId,
            seasonNumber = seasonNumber,
            episodeContentId = episodeContentId,
        )
    ) {
        return
    }
    navigate(TvRoute.ItemDetail(contentId, seasonNumber, episodeContentId, libraryId).route)
}

/**
 * Top-level TV navigation graph.
 *
 * ServerSetup → Login → ProfileSelection → Main (drawer). Item detail, player,
 * and collection detail are pushed on top of Main when the user drills down.
 * Settings-reachable grids (favorites, watchlist, history, collections) are
 * also top-level routes so they can cover the full screen.
 */
// The unauthenticated chain where content deep links stay queued: routes the
// graph passes through BEFORE the authenticated Main shell. A queued content
// deep link stays queued while the current destination is one of these (an
// unauthenticated/mid-auth launch, consumed once auth completes and lands on
// Main); any other route means the session is authenticated and the link is
// consumed immediately (see the deep-link collector in [TvAppNavigation]).
private val preMainAuthRoutes: Set<String> = setOf(
    TvRoute.ServerSetup.route,
    TvRoute.Setup.route,
    TvRoute.Signup.route,
    TvRoute.ServerRecovery.ROUTE,
    TvRoute.Login.ROUTE,
    TvRoute.ServerList.route,
    TvRoute.ProfileSelection.route,
    TvRoute.CreateProfile.route,
    TvRoute.EditProfile.ROUTE,
)

/** First-run routes, drawn transparent over the shared [MarqueeBackdrop]. */
private val tvMarqueeRoutes: Set<String> = setOf(
    TvRoute.ServerSetup.route,
    TvRoute.Setup.route,
    TvRoute.Signup.route,
    TvRoute.ServerRecovery.ROUTE,
    TvRoute.Login.ROUTE,
    TvRoute.ProfileSelection.route,
    TvRoute.ChangeAccount.ROUTE,
)

/** The profile picker and its screens, where a prompt has nothing to add. */
private val TvProfilePromptPickerRoutes: Set<String> = setOf(
    TvRoute.ProfileSelection.route,
    TvRoute.ChangeAccount.ROUTE,
    TvRoute.CreateProfile.route,
    TvRoute.EditProfile.ROUTE,
)

/**
 * Whether a return that asks who's watching, while no profile is open, puts a
 * fresh picker in place of [route]: manage mode and the profile forms act with
 * the primary profile's rights, which the person who left had unlocked. The
 * plain picker and the other screens stay.
 */
private fun returnShowsFreshPicker(route: String?, managing: Boolean): Boolean = when (route) {
    TvRoute.CreateProfile.route, TvRoute.EditProfile.ROUTE -> true
    TvRoute.ProfileSelection.route -> managing
    else -> false
}

/**
 * Destinations a profile-verification prompt waits behind: playback keeps
 * going on the session it started with, and the sign-in and server screens
 * have no profile in use.
 */
private val TvProfilePromptDeferredRoutes: Set<String> = setOf(
    TvRoute.Player.ROUTE,
    TvRoute.AudiobookPlayer.ROUTE,
    TvRoute.ServerSetup.route,
    TvRoute.Setup.route,
    TvRoute.Signup.route,
    TvRoute.ServerRecovery.ROUTE,
    TvRoute.Login.ROUTE,
    TvRoute.ServerList.route,
    TvRoute.PairDevice.ROUTE,
)

/**
 * Page-to-page cross-fade duration (ms). A middle ground between Compose Nav's
 * sluggish 700ms default and a phone-snappy 200ms — a touch more deliberate for
 * the 10-foot view so focus settles, without the old drag (Jim, TV feel).
 */
private const val TvPageFadeDurationMs = 500

@Composable
fun TvAppNavigation(
    startDestination: String,
    modifier: Modifier = Modifier,
    /** What this launch learned about its server. Null until then, and when Android only recreated the screen. */
    serverCheck: SavedServerCheck? = null,
    /** Whether the launch splash still hides these screens. */
    coveredBySplash: () -> Boolean = { false },
    /** Where a launch would open now, once a server that couldn't be used works again. */
    resolveLaunchRoute: suspend () -> String = { startDestination },
) {
    val navController = rememberNavController()
    val currentServerCheck by rememberUpdatedState(serverCheck)
    LaunchedEffect(navController) {
        navController.currentBackStackEntryFlow.first()
        // A restored page about the server says what was wrong last time.
        val oldWarning = runCatching { navController.getBackStackEntry(TvRoute.ServerRecovery.ROUTE).id }.getOrNull()
        val check = snapshotFlow { currentServerCheck }.filterNotNull().first()
        fun replaceAll(route: String) = navController.navigate(route) {
            popUpTo(0) { inclusive = true }
            launchSingleTop = true
        }
        if (check is SavedServerCheck.Recovery) {
            // Once the splash is gone, someone who has moved on stays where they are.
            val showing = navController.currentBackStackEntry ?: return@LaunchedEffect
            val onLaunchScreen = showing.id == oldWarning || showing.destination == navController.graph.findNode(startDestination)
            if (coveredBySplash() || onLaunchScreen) replaceAll(TvRoute.ServerRecovery(check).route)
        } else if (oldWarning != null) {
            // At once, or when Back leads to it from Manage servers. By then
            // [startDestination] can be out of date, as after a long time away.
            navController.currentBackStackEntryFlow.collectLatest { showing ->
                if (showing.id == oldWarning) replaceAll(resolveLaunchRoute())
            }
        }
    }
    val scope = rememberCoroutineScope()
    // The playback request [navigateToTvPlayback] last put on the stack, and
    // the entry it produced. Only used to collapse an immediate repeat.
    val lastPlaybackNavigation = remember { mutableStateOf<TvPlaybackNavigation?>(null) }
    val tokenManager: TokenManager = koinInject()
    val serverRegistry: ServerRegistry = koinInject()
    val profileRepository: ProfileRepository = koinInject()
    val savedServerValidator: SavedServerValidator = koinInject()
    val overlayPrefsStore: OverlayPrefsStore = koinInject()
    val cardPresentationStore: CardPresentationStore = koinInject()
    val episodeSpoilerStore: org.siloserver.silo.common.settings.EpisodeSpoilerStore = koinInject()
    val seekIntervalStore: org.siloserver.silo.common.settings.SeekIntervalStore = koinInject()
    val titleArtStore: TitleArtStore = koinInject()
    val advisoryAgeStore: AdvisoryAgeStore = koinInject()
    val libraryPlaybackPrefsStore: LibraryPlaybackPrefsStore = koinInject()
    val watchNextSeeder: WatchNextSeeder = koinInject()
    val siloCastReceiver: TvSiloCastReceiver = koinInject()
    val watchPartyRepository: WatchTogetherRepository = koinInject()
    val diagnosticsViewModel = koinViewModel<TvDiagnosticsViewModel>()
    val diagnosticsState by diagnosticsViewModel.state.collectAsState()
    val pendingDeepLink: MutableStateFlow<Uri?> =
        koinInject(qualifier = named("pendingDeepLink"))
    val siloCastStandby by siloCastReceiver.standbyState.collectAsState()
    val profileAwayTracker: ProfileAwayTracker = koinInject()
    val profileLaunchPreferences: ProfileLaunchPreferences = koinInject()
    val activeProfileReset: TvActiveProfileReset = koinInject()
    val authRepository: org.siloserver.silo.repository.AuthRepository = koinInject()
    val remotePlaybackIdentityManager: RemotePlaybackIdentityManager = koinInject()
    val tvSignOut: TvSignOut = koinInject()
    val profileVerificationRecovery: ProfileVerificationRecovery = koinInject()
    /** The profile menu's Add Profile in progress; a second press waits for it. */
    val addProfileJob = remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    // Android can restore Silo's previous back stack over the start route
    // MainTvActivity chose: after a configuration change while Silo was away,
    // or after its process was killed in the background. When Profile
    // Selection has already cleared the profile, that brings back Home with
    // no profile behind it, so go to Who's Watching instead, or to Change
    // Account when that is the start route MainTvActivity chose.
    //
    // Then keep looking. A move to another account closes its profile in the
    // same save, and the step that would have opened the picker can be
    // cancelled while the server is still being checked. Ask who's watching
    // instead of leaving Home up with no profile open. Leave the screen to
    // Profile Selection, a sign-out or the PIN prompt below while one of them
    // chooses it.
    LaunchedEffect(navController) {
        navController.currentBackStackEntryFlow.first()
        val restoredMain = runCatching { navController.getBackStackEntry(TvRoute.Main.route) }.isSuccess
        if (restoredMain &&
            !tokenManager.getAccessToken().isNullOrBlank() &&
            tokenManager.getProfileId().isNullOrBlank()
        ) {
            val changeAccount = TvRoute.ChangeAccount().route
            val target = if (startDestination == changeAccount) changeAccount else TvRoute.ProfileSelection.route
            navController.navigate(target) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
        merge(
            navController.currentBackStackEntryFlow,
            serverRegistry.activeAccount,
            profileAwayTracker.selectionRequired,
            tvSignOut.running,
            // Also looks again when a cast ends: until then its profile is the open one.
            profileVerificationRecovery.promptChecks,
        ).collect {
            if (tokenManager.getAccessToken().isNullOrBlank() || !tokenManager.getProfileId().isNullOrBlank()) {
                return@collect
            }
            val chosenElsewhere = profileAwayTracker.selectionRequired.value ||
                tvSignOut.running.value || profileVerificationRecovery.pending.value != null
            val signedIn = serverRegistry.activeAccount.value?.needsSignIn == false
            if (chosenElsewhere || !signedIn ||
                navController.currentBackStackEntry?.destination?.route != TvRoute.Main.route
            ) {
                return@collect
            }
            navController.navigate(TvRoute.ProfileSelection.route) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
            activeProfileReset.clearProfileCaches()
        }
    }

    // Profile Selection's return rule (silo-apple `applyProfileReturnPolicy`):
    // when Silo comes back from the background and the setting asks, Who's
    // Watching replaces whatever was on screen, as Switch Profile does. With
    // several accounts saved, Change Account replaces it instead.
    LaunchedEffect(profileAwayTracker) {
        kotlinx.coroutines.flow.combine(
            profileAwayTracker.selectionRequired,
            navController.currentBackStackEntryFlow,
        ) { required, entry -> required to entry.destination.route }.collect { (required, route) ->
            if (!required) return@collect
            // The server can't open the picker either. The interval stays
            // recorded, and the launch route it goes on to asks.
            if (route == TvRoute.ServerRecovery.ROUTE) {
                profileAwayTracker.onSelectionHandled()
                return@collect
            }
            // Nothing to replace when signed out, or when neither a profile
            // nor its screens are left (already choosing a profile, or adding
            // a server). Judge by the profile and the back stack, not the
            // route: Manage Servers and the add-server screens can sit on top
            // of Main, and an Activity recreated during the return (a
            // configuration change while Silo was away) restores Main after
            // MainTvActivity has already cleared the profile.
            val mainOnBackStack = runCatching { navController.getBackStackEntry(TvRoute.Main.route) }.isSuccess
            val showsProfileScreens = !tokenManager.getAccessToken().isNullOrBlank() &&
                (!tokenManager.getProfileId().isNullOrBlank() || mainOnBackStack)
            if (route == null || !showsProfileScreens) {
                // Whoever left may have unlocked Manage Profiles, though.
                val management = profileRepository.householdManagement
                val showsFreshPicker = returnShowsFreshPicker(route, managing = management.isActive.value)
                management.end()
                if (showsFreshPicker) {
                    navController.navigate(TvRoute.ProfileSelection.route) { popUpTo(0) { inclusive = true } }
                    navController.awaitReplacedScreensGone()
                }
                profileAwayTracker.onSelectionHandled()
                return@collect
            }
            // A phone-launched title's temporary identity is not this TV's
            // profile to clear. End it first, as tvOS does, but in
            // TvSiloCastReceiver.stop()'s order and with its guard: the
            // player's queued final report and stopSession ride on that
            // identity, so let them land (bounded) first, and leave it alone
            // if a newer receiver run installed or reused it meanwhile. That
            // is a phone's live title, and its viewer is the one watching.
            if (tokenManager.hasTemporaryScope()) {
                val claimedByRun = remotePlaybackIdentityManager.activeIdentity?.receiverRun
                siloCastReceiver.awaitStopsBeforeLogout()
                if (claimedByRun != null) remotePlaybackIdentityManager.endIfNotClaimedSince(claimedByRun)
                if (tokenManager.hasTemporaryScope()) {
                    profileAwayTracker.onSelectionHandled()
                    return@collect
                }
            }
            // Re-check after the wait, as silo-apple's return policy does.
            if (!profileLaunchPreferences.requiresSelectionAfterBackground()) {
                profileAwayTracker.onSelectionHandled()
                return@collect
            }
            val prompt = profileSelectionPrompt(
                selectionRequired = true,
                savedAccounts = serverRegistry.accounts.value.size,
                onlyProfileNeedsNoChoice = serverRegistry.onlyOpenTileIsActive(tokenManager),
            )
            // With one account saved, its only profile, with no PIN, is never
            // asked for (multi-account spec §4.2): it is still the one open.
            if (prompt == ProfileSelectionPrompt.None) {
                profileLaunchPreferences.clearBackgroundedAt()
                profileAwayTracker.onSelectionHandled()
                return@collect
            }
            // Closes the PIN prompt the menu's Add Profile may have open, too.
            profileRepository.householdManagement.end()
            // Leave the profile's screens before clearing its state (see
            // onSwitchProfile). MainTvActivity.onStop already flushed pending
            // device-setting writes under this profile. Several accounts are
            // saved: Change Account asks whose account first.
            val target = if (prompt == ProfileSelectionPrompt.ChangeAccount) {
                TvRoute.ChangeAccount().route
            } else {
                TvRoute.ProfileSelection.route
            }
            navController.navigate(target) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
            activeProfileReset.clearActiveProfile()
            // MainTvActivity covers the screen while the request is up; lift
            // it once the previous profile's screens have faded out.
            navController.awaitReplacedScreensGone()
            profileAwayTracker.onSelectionHandled()
        }
    }

    var channelLaunch by remember { mutableStateOf<TvSiloCastReceiver.Launch?>(null) }
    LaunchedEffect(siloCastReceiver) {
        siloCastReceiver.launchRequests.collect { launch ->
            // An expired launch, or one whose identity changed, never opens.
            if (!siloCastReceiver.confirmLaunch(launch.id)) return@collect
            val playback = when (val target = launch.target) {
                is TvSiloCastReceiver.Launch.Target.Title -> target.request.playback
                is TvSiloCastReceiver.Launch.Target.Channel -> {
                    channelLaunch = launch
                    val onTop = navController.currentDestination?.route
                    // An open channel changes in place. A player over Live TV makes way for it.
                    if (onTop != TvRoute.LiveTv.route && !navController.popBackStack(TvRoute.LiveTv.route, inclusive = false)) {
                        navController.navigate(TvRoute.LiveTv.route) {
                            onTop?.takeIf { it in tvPlayerRoutes }?.let { popUpTo(it) { inclusive = true } }
                        }
                    }
                    return@collect
                }
            }
            val destination = TvRoute.Player(
                contentId = playback.contentId,
                libraryId = playback.libraryId,
                fileId = playback.fileId,
                versionChosen = playback.pinsVersion == true,
                resumePositionSeconds = if (playback.startFromBeginning) 0.0 else playback.resumePosition,
                audioTrackIndex = playback.audioTrackIndex,
                subtitleTrackIndex = playback.subtitleTrackIndex,
                castLaunchId = launch.id,
            ).route
            // Replace whichever player is on top, not just the video one. This
            // only knew about TvRoute.Player, so a cast launch during an
            // audiobook stacked over it and Back resurrected the audiobook
            // player — restoring a session the viewer thought they had left.
            val replacedPlayerRoute = navController.currentDestination?.route
                ?.takeIf { it == TvRoute.Player.ROUTE || it == TvRoute.AudiobookPlayer.ROUTE }
            // No launchSingleTop: popUpTo is evaluated first, so once the
            // player entry is popped there is nothing left for single-top to
            // match. Every Launch request deliberately (re)starts playback.
            navController.navigate(destination) {
                replacedPlayerRoute?.let { popUpTo(it) { inclusive = true } }
            }
        }
    }

    // Watch Next launcher deep links. [MainTvActivity] publishes the launching
    // (or warm-launch) URI into the shared flow; we consume it here once and
    // route to ItemDetail / Player. For unauthenticated launches the URI just
    // sits in the flow until the auth chain lands the user on Main, at which
    // point the existing destination is rendered and this collector fires.
    // No special queueing path — the flow IS the queue.
    LaunchedEffect(Unit) {
        // Consume-on-arrival bookkeeping: a content link is only cleared once
        // the nav graph actually shows its target. Clearing at navigate() time
        // lost the link whenever the call was silently dropped by an in-flight
        // teardown (observed on TV: player exit racing an immediate launcher
        // deep link) — with arrival-gating the still-queued link re-navigates
        // when the graph settles. The attempt cap keeps a link whose
        // navigation can never stick (e.g. a route that instantly pops) from
        // looping forever.
        val attempts = DeepLinkAttempts()
        kotlinx.coroutines.flow.combine(
            pendingDeepLink,
            navController.currentBackStackEntryFlow,
            // Re-runs a held link once a chosen profile ends the away interval.
            profileLaunchPreferences.state,
        ) { uri, entry, _ -> uri to entry }.collect { (uri, entry) ->
            attempts.onQueueChanged(uri)
            if (uri == null) return@collect
            // Device-pairing links (`silo://device?token=…` / `?code=…`) carry no
            // path segment — route on the query params instead of a contentId.
            if (uri.host.equals("device", ignoreCase = true)) {
                val token = uri.getQueryParameter("token")?.takeIf { it.isNotBlank() }
                val code = uri.getQueryParameter("code")?.takeIf { it.isNotBlank() }
                if (token != null || code != null) {
                    navController.navigate(
                        // Prefer token (precise); only fall back to code when no token.
                        TvRoute.PairDevice(token = token, code = if (token == null) code else null).route,
                    ) {
                        // Repeated intent deliveries shouldn't stack duplicate
                        // pairing screens on the back stack.
                        launchSingleTop = true
                    }
                }
                pendingDeepLink.value = null
                return@collect
            }
            // Content links need an authenticated session: consuming them
            // while the auth chain is still on Login/ProfileSelection pushes
            // a 401 detail screen over the auth flow (launcher Watch-Next
            // tiles after session expiry hit exactly this). Leave the link
            // queued — this collector re-runs when the value is still set and
            // the graph reaches Main. Pairing links above stay ungated: they
            // ARE the sign-in path.
            // The combine with currentBackStackEntryFlow makes this re-fire
            // when the graph lands on Main with the link still queued.
            // Any authenticated route consumes the link right away: ItemDetail,
            // Player, and AudiobookPlayer are root-NavHost destinations, so the
            // navigate calls below work from anywhere (a warm launcher click
            // while the user sits on a detail/player screen navigates
            // immediately). Immediate consumption also means a queued link can
            // never go stale on an authenticated session.
            val route = entry.destination.route
            if (route == null || route in preMainAuthRoutes) return@collect // unauthenticated flow: keep queued until Main
            // Change Account with no profile open stands in for Who's
            // Watching (a launch or return with several accounts saved): keep
            // the link queued until a profile is chosen, as the picker does.
            if (route == TvRoute.ChangeAccount.ROUTE && tokenManager.getProfileId().isNullOrBlank()) return@collect
            // Profile Selection (silo-apple `handleDeepLink`): a link that
            // arrives while Silo is returning must not open the previous
            // profile's data before Who's Watching replaces it. Keep it queued
            // until a profile is chosen.
            if (profileLaunchPreferences.requiresSelectionAfterBackground()) return@collect
            val contentId = uri.pathSegments.lastOrNull() ?: run {
                pendingDeepLink.value = null
                return@collect
            }
            // D5: a launcher play link while this TV is in a Watch Party opens
            // the title's page instead, where Play asks to leave the party
            // first. Playing it outright would hide the departure.
            if (uri.host == "play" && watchPartyRepository.roomSnapshot.value != null) {
                pendingDeepLink.value = uri.buildUpon().authority("item").clearQuery().build()
                return@collect
            }
            // Arrived: the current destination is this link's target, so the
            // link is spent. This is the only place a successful content link
            // is cleared — see the bookkeeping comment above.
            val itemType = uri.getQueryParameter("type")
            val playbackArgs = if (uri.host == "play") {
                parseTvPlaybackDeepLinkArgs(uri::getQueryParameter)
            } else {
                null
            }
            val arrived = entry.arguments?.getString("libraryId") == null && when (uri.host) {
                "item" ->
                    route == TvRoute.ItemDetail.ROUTE &&
                        entry.arguments?.getString(TvRoute.ItemDetail.ARG_CONTENT_ID) == contentId
                "play" -> tvPlaybackDeepLinkArrived(
                    currentRoute = route,
                    currentContentId = entry.arguments?.getString(TvRoute.Player.ARG_CONTENT_ID),
                    currentFileId = entry.arguments
                        ?.getString(TvRoute.Player.ARG_FILE_ID)
                        ?.toIntOrNull(),
                    currentQuality = entry.arguments?.getString(TvRoute.Player.ARG_QUALITY),
                    currentAudioTrackIndex = entry.arguments
                        ?.getString(TvRoute.Player.ARG_AUDIO_TRACK_INDEX)
                        ?.toIntOrNull(),
                    currentSubtitleTrackIndex = entry.arguments
                        ?.getString(TvRoute.Player.ARG_SUBTITLE_TRACK_INDEX)
                        ?.toIntOrNull(),
                    itemType = itemType,
                    contentId = contentId,
                    requested = checkNotNull(playbackArgs),
                )
                else -> false
            }
            if (arrived) {
                Log.i(MainTvActivity.DEEP_LINK_TAG, "deep link arrived: ${uri.host}/$contentId")
                pendingDeepLink.value = null
                return@collect
            }
            val attempt = attempts.next()
            if (attempt == null) {
                Log.w(
                    MainTvActivity.DEEP_LINK_TAG,
                    "deep link dropped, it never arrived: ${uri.host}/$contentId",
                )
                pendingDeepLink.value = null
                return@collect
            }
            Log.i(
                MainTvActivity.DEEP_LINK_TAG,
                "deep link navigating (attempt $attempt): ${uri.host}/$contentId from $route",
            )
            when (uri.host) {
                "item" -> navController.navigateToTvItemDetail(contentId)
                "play" -> {
                    // The Watch Next mapper tags play intents with the item type
                    // (`silo://play/<contentId>?type=<type>`) so audiobook tiles
                    // route to [TvRoute.AudiobookPlayer] instead of the video
                    // player. Older already-published tiles carry no type param —
                    // [tvPlayDestinationFor] treats a null type as non-audiobook
                    // and falls through to [TvRoute.Player], preserving today's
                    // behavior for movie/episode tiles.
                    val requested = checkNotNull(playbackArgs)
                    // A retried link (arrival-gated above) must not stack a
                    // second player over one already being created.
                    navController.navigateToTvPlayback(
                        destination = tvPlayDestinationFor(
                            itemType = itemType,
                            contentId = contentId,
                            fileId = requested.fileId,
                            resumePositionSeconds = null,
                            audioTrackIndex = requested.audioTrackIndex,
                            subtitleTrackIndex = requested.subtitleTrackIndex,
                            quality = requested.quality,
                        ),
                        contentId = contentId,
                        lastPlaybackNavigation = lastPlaybackNavigation,
                    )
                }
            }
        }
    }

    // Graceful handling of server-side session invalidation (refresh 401'd).
    // The TokenManager has already cleared the active server's tokens by the
    // time this fires; we just route the user back to Login so they can
    // re-authenticate against the same server (the [ServerRegistry] entry is
    // preserved so they don't have to re-enter the URL).
    //
    // The expired account stays saved (multi-account spec §4.4). With another
    // account's session to go to, Change Account is the root and shows it
    // with "Sign in again" (owner decision 2026-11-02); otherwise its sign-in
    // opens with its username filled in and refreshes that account.
    LaunchedEffect(Unit) {
        val startedSignedIn = startDestination == TvRoute.Main.route || startDestination == TvRoute.ProfileSelection.route
        tokenManager.sessionEnds(startedSignedIn).collect {
            val expired = serverRegistry.activeAccount.value
            // Someone adding a server can be on its pages by the time this is
            // known. They have nothing to do with the session that ended.
            val target = serverRegistry.unlessSwitched {
                if (serverRegistry.anotherAccountSignedIn()) {
                    TvRoute.ChangeAccount().route
                } else {
                    // A server that was reset refuses every session, and signing
                    // in again can't work on it: say what is wrong instead.
                    savedServerValidator.quickRecovery()?.let { TvRoute.ServerRecovery(it).route }
                        ?: TvRoute.Login(sessionExpired = true, username = expired?.username).route
                }
            } ?: return@collect
            navController.navigate(target) {
                // Clear the entire back stack so the user can't press Back
                // to return to a screen that has no credentials to render.
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    val liveAccount by serverRegistry.activeAccount.collectAsState()
    val menuOwner = liveAccount.liveMenuOwner()
    val liveMenus = androidx.lifecycle.viewmodel.compose.viewModel { TvLiveMenuStore() }
    val liveNavigation = remember(liveMenus, menuOwner) { liveMenus.navigationFor(menuOwner) }
    val leaveGuide: (TvLiveNavigation.Target) -> Unit = { target ->
        liveNavigation.pending = target
        if (!navController.popBackStack(TvRoute.Main.route, inclusive = false)) {
            navController.navigate(TvRoute.Main.route) {
                popUpTo(navController.graph.id)
                launchSingleTop = true
            }
        }
    }

    // The server stopped accepting the active profile's PIN proof (an admin
    // changed the account's access). The recovery has already cleared the
    // stale profile selection, but not the sign-in; send the viewer to the
    // profile picker to choose a profile and enter its PIN again. Playback and
    // the sign-in screens are not interrupted: the prompt waits until the
    // viewer leaves them (or a remote-playback overlay ends), and is dropped
    // after a sign-out, a server switch, or a profile pick.
    val livePlayback = remember { MutableStateFlow<LiveViewer?>(null) }
    LaunchedEffect(Unit) {
        // promptChecks re-emits when a remote-playback overlay ends, so a
        // prompt deferred behind it does not wait for the next navigation.
        kotlinx.coroutines.flow.combine(
            profileVerificationRecovery.promptChecks,
            navController.currentBackStackEntryFlow,
            livePlayback,
        ) { prompt, entry, viewer ->
            val route = entry.destination.route
            // A channel plays without a route of its own. Closing it rechecks the prompt.
            val watching = viewer != null && route == TvRoute.LiveTv.route
            prompt to route.takeUnless { watching }
        }
            .collect { (prompt, route) ->
                if (prompt == null) return@collect
                when (
                    profileVerificationRecovery.actionFor(
                        prompt = prompt,
                        currentRoute = route,
                        deferRoutes = TvProfilePromptDeferredRoutes,
                        pickerRoutes = TvProfilePromptPickerRoutes,
                    )
                ) {
                    ProfilePromptAction.Defer -> Unit
                    // Already on the picker: it reloads itself, and a PIN
                    // being typed is kept.
                    ProfilePromptAction.AlreadyThere,
                    ProfilePromptAction.Drop,
                    -> profileVerificationRecovery.consume(prompt)
                    ProfilePromptAction.Navigate -> {
                        profileVerificationRecovery.consume(prompt)
                        navController.navigate(TvRoute.ProfileSelection.route) {
                            popUpTo(0) { inclusive = true }
                            launchSingleTop = true
                        }
                        // Same per-profile teardown as Switch Profile; the
                        // picked profile re-seeds Watch Next on selection.
                        libraryPlaybackPrefsStore.clear()
                        overlayPrefsStore.clear()
                        cardPresentationStore.clear()
                        seekIntervalStore.clear()
                        episodeSpoilerStore.clear()
                        titleArtStore.clear()
                        advisoryAgeStore.clear()
                        watchNextSeeder.clear()
                    }
                }
            }
    }

    // Re-read the authenticated profile id whenever the destination changes
    // (Login → ProfileSelection → Main). Drives card-overlay hydration off the
    // authenticated identity instead of a one-shot at app start, where the user
    // is still on Login and the settings calls would 401.
    val currentEntry by navController.currentBackStackEntryAsState()
    LaunchedEffect(currentEntry?.destination?.route) {
        DiagnosticsLifecycleLogger.route(currentEntry?.destination?.route)
    }
    val overlaySessionKey by produceState<String?>(
        initialValue = null,
        currentEntry?.destination?.route,
    ) {
        value = tokenManager.getProfileId()
    }

    val remoteDevices: RemoteDevices = koinInject()
    val remoteContext = androidx.compose.ui.platform.LocalContext.current
    val remoteLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    // A dialog has a window of its own, and waits for somebody at this TV. The rooms picker is where
    // they ask for this TV to start.
    val remoteWindow = androidx.compose.ui.platform.LocalWindowInfo.current
    LaunchedEffect(remoteDevices, remoteLifecycle) {
        remoteLifecycle.whileRemoteAppVisible(remoteDevices.unfinished) { canReceive ->
            remoteDevices.foreground(
                tv = true,
                // Phones find this TV by the same name, and people know it by that one.
                name = org.siloserver.silo.common.pairing.TvDeviceName.current(remoteContext),
                canOpen = {
                    canReceive() && livePlayback.value == null && (remoteWindow.isWindowFocused || remoteDevices.picker.value) && navController.currentDestination?.route?.let {
                        it !in preMainAuthRoutes && it !in TvProfilePromptPickerRoutes &&
                            it != TvRoute.Player.ROUTE && it != TvRoute.AudiobookPlayer.ROUTE &&
                            it != TvRoute.WatchPartyLobby.ROUTE && it != TvRoute.WatchPartyHub.ROUTE
                    } == true
                },
                isVisible = { remoteLifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) },
                open = { start ->
                    navController.navigate(
                        TvRoute.Player(
                            contentId = start.contentId,
                            fileId = start.fileId,
                            versionChosen = true,
                            resumePositionSeconds = start.position,
                            audioTrackIndex = start.audio,
                            subtitleTrackIndex = start.subtitle,
                        ).route,
                    )
                    navController.currentBackStackEntry?.savedStateHandle?.set("remote_command", start.commandId)
                },
                openChannels = {
                    if (navController.currentDestination?.route != TvRoute.LiveTv.route &&
                        !navController.popBackStack(TvRoute.LiveTv.route, inclusive = false)
                    ) navController.navigate(TvRoute.LiveTv.route)
                },
            )
        }
    }
    IncomingRemotePlayback(remoteDevices)

    ProvideCardOverlays(store = overlayPrefsStore, sessionKey = overlaySessionKey) {
    ProvideCardPresentation(store = cardPresentationStore, sessionKey = overlaySessionKey) {
    ProvideEpisodeSpoilerPrefs(store = episodeSpoilerStore, sessionKey = overlaySessionKey) {
    val launcherSpoilerState by episodeSpoilerStore.state.collectAsState()
    LaunchedEffect(overlaySessionKey, launcherSpoilerState.support, launcherSpoilerState.prefs.hideImages) {
        // The launcher row belongs to this TV's own profile: a phone's
        // temporary cast identity must not reseed it with its titles.
        if (overlaySessionKey != null && !tokenManager.hasTemporaryScope() &&
            tokenManager.getProfileId() == overlaySessionKey &&
            launcherSpoilerState.support != org.siloserver.silo.common.settings.EpisodeSpoilerSupport.Unknown) {
            watchNextSeeder.updateImageProtection(launcherSpoilerState.prefs.hideImages)
        }
    }
    // The root while no profile is open: the open account's picker; with no
    // account open, Change Account while another account has a session
    // (owner decision 2026-11-02); otherwise none, and sign-in is the root.
    fun accountRootRoute(): String? = when {
        serverRegistry.activeAccount.value?.needsSignIn == false -> TvRoute.ProfileSelection.route
        serverRegistry.noAccountOpenButAnotherSignedIn() -> TvRoute.ChangeAccount().route
        else -> null
    }

    // The active server's sign-in, for no account or for an expired one.
    fun activeSignInRoute(username: String? = null): String {
        val active = serverRegistry.activeAccount.value
        return TvRoute.Login(
            sessionExpired = active?.needsSignIn == true && username == null,
            username = username ?: active?.takeIf { it.needsSignIn }?.username,
        ).route
    }

    // A sign-in for the active server started from Settings › Accounts. The
    // account root sits under it, so Back returns there; a finished sign-in
    // replaces both (see onLoginSuccess).
    fun navigateToSignIn(username: String?) {
        val root = accountRootRoute()
        if (root == null) {
            navController.navigate(activeSignInRoute(username)) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
            return
        }
        navController.navigate(root) {
            popUpTo(0) { inclusive = true }
            launchSingleTop = true
        }
        navController.navigate(TvRoute.Login(username = username).route)
    }

    // The picker found no account open: Change Account, or the sign-in.
    fun navigateToAccountRoot() {
        navController.navigate(accountRootRoute() ?: activeSignInRoute()) {
            popUpTo(0) { inclusive = true }
            launchSingleTop = true
        }
    }

    // Where the TV goes once the active server changed or was signed out of:
    // one landing for Manage Servers and Sign Out, so both do the same cleanup.
    fun navigateToServerDestination(destination: TvServerSwitchDestination) {
        val target = when (destination) {
            TvServerSwitchDestination.Home -> TvRoute.Main.route
            TvServerSwitchDestination.ProfileSelection -> TvRoute.ProfileSelection.route
            TvServerSwitchDestination.ChangeAccount -> TvRoute.ChangeAccount().route
            TvServerSwitchDestination.Login -> activeSignInRoute()
            TvServerSwitchDestination.ServerSetup -> TvRoute.ServerSetup.route
        }
        // Landing straight on Home means the target server is already
        // authenticated, so no Login/ProfileSelection callback fires to
        // refresh state. Do the hygiene here: drop the previous
        // server's per-profile caches and re-seed Watch Next so its
        // launcher tiles and cached prefs don't ghost. The
        // Login/ProfileSelection destinations re-seed via their own
        // callbacks — only the already-authed path needs this.
        if (destination == TvServerSwitchDestination.Home) {
            libraryPlaybackPrefsStore.clear()
            // Not the overlay, card presentation, seek interval or spoiler
            // stores: their identity flow already reset them for the new
            // server and is hydrating; clearing would drop that.
            watchNextSeeder.clear()
            watchNextSeeder.seedNow()
            watchNextSeeder.enqueuePeriodic()
        }
        navController.navigate(target) {
            popUpTo(0) { inclusive = true }
            launchSingleTop = true
        }
    }

    // A sign-out runs in TvSignOut, past this screen's lifetime; its outcome
    // is handled here once, including after the Activity is recreated.
    val signOutContext = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(tvSignOut) {
        tvSignOut.result.filterNotNull().collect { result ->
            tvSignOut.consume(result)
            when (result) {
                is TvSignOutResult.SignedOut -> {
                    result.notice?.let { Toast.makeText(signOutContext, it, Toast.LENGTH_LONG).show() }
                    navigateToServerDestination(result.destination)
                }
                is TvSignOutResult.Refused ->
                    Toast.makeText(signOutContext, result.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    ProvideTitleArt(store = titleArtStore, sessionKey = overlaySessionKey) {
    ProvideAdvisoryAge(store = advisoryAgeStore, sessionKey = overlaySessionKey) {
    Box(modifier = Modifier.fillMaxSize()) {
    // The first-run screens draw over one shared brand-light backdrop that
    // lives outside the destinations, so it keeps moving while they fade.
    // Mirrored: TV copy sits at the start, so the light pools behind the card.
    AnimatedVisibility(
        visible = currentEntry?.destination?.route in tvMarqueeRoutes,
        enter = fadeIn(tween(TvPageFadeDurationMs)),
        exit = fadeOut(tween(TvPageFadeDurationMs)),
    ) {
        MarqueeBackdrop(mirrored = true)
    }
    // One guard for every card, on whichever page it is.
    val cardPlayGuard = rememberTvWatchPartyPlayGuard()
    TvWatchPartyPlayGuardDialog(cardPlayGuard)
    val playCard = remember(navController, cardPlayGuard) {
        TvCardPlay { contentId, type, resumePositionSeconds, libraryId ->
            // A fast double press otherwise stacks a second player,
            // starting two sessions and leaving Back on a duplicate.
            cardPlayGuard.requestPlay {
                navController.navigateToTvPlayback(
                    destination = tvPlayDestinationFor(
                        itemType = type,
                        contentId = contentId,
                        fileId = null,
                        // A card's position can predate listening done on this
                        // TV; the audiobook player picks the newest one itself.
                        resumePositionSeconds = resumePositionSeconds.takeUnless { isAudiobookItemType(type) },
                        libraryId = libraryId,
                    ),
                    contentId = contentId,
                    lastPlaybackNavigation = lastPlaybackNavigation,
                )
            }
        }
    }
    CompositionLocalProvider(LocalTvCardPlay provides playCard) {
    NavHost(
        navController = navController,
        startDestination = startDestination,
        modifier = modifier,
        // Replace Compose Nav's sluggish 700ms default cross-fade with a snappy one.
        enterTransition = { fadeIn(tween(TvPageFadeDurationMs)) },
        exitTransition = { fadeOut(tween(TvPageFadeDurationMs)) },
        popEnterTransition = { fadeIn(tween(TvPageFadeDurationMs)) },
        popExitTransition = { fadeOut(tween(TvPageFadeDurationMs)) },
    ) {
        // The four auth screens are the select-to-show-IME flow: their fields
        // must not raise the stock keyboard on focus, only on SELECT. The host
        // wraps them here rather than around the whole NavHost because every
        // other text surface (search, the text-entry dialogs) does want the
        // keyboard the moment it is focused.
        composable(TvRoute.ServerSetup.route) {
            TvSelectToShowImeHost {
                TvServerSetupScreen(
                    onContinueToLogin = { signupEnabled ->
                        navController.navigate(TvRoute.Login(signupEnabled).route) {
                            popUpTo(TvRoute.ServerSetup.route) { inclusive = true }
                        }
                    },
                    onNeedsSetup = { navController.navigate(TvRoute.Setup.route) },
                    // A saved server this TV is still signed in to.
                    onSignedIn = {
                        navController.navigate(TvRoute.ProfileSelection.route) {
                            popUpTo(0) { inclusive = true }
                        }
                    },
                    // Companion pairing pushed a server AND completed device-login,
                    // so the TV is already authenticated — skip the login screen and
                    // go straight to profile selection (same as a successful sign-in).
                    // Every account the phone signed in is saved. One opens its
                    // picker; several open Change Account on the first, made
                    // the open account first so Back opens its picker.
                    onPairedAccounts = { accounts ->
                        scope.launch {
                            val destination = pairedSessionDestination(accounts)
                            if (destination is TvPairedSessionDestination.ChangeAccount) {
                                val first = destination.first
                                // Opening the first is only the ordering: every
                                // account is signed in either way, and Change
                                // Account lets the person choose. So a failed
                                // switch still goes on, on whichever is open.
                                try {
                                    if (serverRegistry.activeServerId.value != first.serverId ||
                                        serverRegistry.activeAccountId.value != first.accountId
                                    ) {
                                        activeProfileReset.clearProfileCaches()
                                        authRepository.switchToAccount(first.serverId, first.accountId, keepsProfile = true)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Log.w("TvPairing", "Couldn't open the first paired account", e)
                                }
                            }
                            navController.navigate(TvRoute.ProfileSelection.route) {
                                popUpTo(0) { inclusive = true }
                            }
                            if (destination is TvPairedSessionDestination.ChangeAccount) {
                                navController.navigate(TvRoute.ChangeAccount().route) { launchSingleTop = true }
                            }
                        }
                    },
                )
            }
        }

        composable(
            route = TvRoute.ServerRecovery.ROUTE,
            arguments = listOf("server", "reason").map { navArgument(it) { type = NavType.StringType } },
        ) { backStack ->
            TvServerRecoveryScreen(
                problem = TvRoute.ServerRecovery.of(backStack.arguments).problem,
                onContinue = {
                    scope.launch {
                        navController.navigate(resolveLaunchRoute()) { popUpTo(0) { inclusive = true } }
                    }
                },
                onManageServers = { navController.navigate(TvRoute.ServerList.route) { launchSingleTop = true } },
                onChangeAccount = if (serverRegistry.anotherAccountSignedIn()) {
                    { navController.navigate(TvRoute.ChangeAccount().route) { launchSingleTop = true } }
                } else {
                    null
                },
                onForgotten = ::navigateToServerDestination,
            )
        }

        composable(TvRoute.Setup.route) {
            TvSelectToShowImeHost {
                TvSetupScreen(
                    onSetupComplete = {
                        navController.navigate(TvRoute.ProfileSelection.route) {
                            popUpTo(0) { inclusive = true }
                        }
                    },
                )
            }
        }

        composable(TvRoute.Signup.route) {
            TvSelectToShowImeHost {
                TvSignupScreen(
                    onSignupComplete = {
                        navController.navigate(TvRoute.ProfileSelection.route) {
                            popUpTo(0) { inclusive = true }
                        }
                    },
                    onBackToLogin = { navController.popBackStack() },
                )
            }
        }

        // Settings › Accounts (multi-account spec §4.5), where the server list was.
        composable(TvRoute.ServerList.route) {
            TvAccountsScreen(
                onAddServer = {
                    navController.navigate(TvRoute.ServerSetup.route)
                },
                onSignIn = ::navigateToSignIn,
                onSwitched = ::navigateToServerDestination,
                onBack = {
                    // An account change here that didn't end on another
                    // screen (a refused sign-out) leaves no profile for the
                    // screens behind: choose a tile instead.
                    scope.launch {
                        val fromRecovery =
                            navController.previousBackStackEntry?.destination?.route == TvRoute.ServerRecovery.ROUTE
                        if (tokenManager.getProfileId().isNullOrBlank() && !fromRecovery) {
                            navController.navigate(TvRoute.ProfileSelection.route) {
                                popUpTo(0) { inclusive = true }
                                launchSingleTop = true
                            }
                        } else {
                            navController.popBackStack()
                        }
                    }
                },
            )
        }

        composable(
            route = TvRoute.Login.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.Login.ARG_SIGNUP_ENABLED) {
                    type = NavType.BoolType
                    defaultValue = false
                },
                navArgument(TvRoute.Login.ARG_SESSION_EXPIRED) {
                    type = NavType.BoolType
                    defaultValue = false
                },
                navArgument(TvRoute.Login.ARG_USERNAME) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStack ->
            val signupEnabled = backStack.arguments?.getBoolean(TvRoute.Login.ARG_SIGNUP_ENABLED) ?: false
            val sessionExpired = backStack.arguments?.getBoolean(TvRoute.Login.ARG_SESSION_EXPIRED) ?: false
            val prefillUsername = backStack.arguments?.getString(TvRoute.Login.ARG_USERNAME)
            TvSelectToShowImeHost {
                TvLoginScreen(
                    signupEnabled = signupEnabled,
                    sessionExpired = sessionExpired,
                    prefillUsername = prefillUsername,
                    onCreateAccount = { navController.navigate(TvRoute.Signup.route) },
                    // Point this TV at a different server — drop Login so Back from
                    // setup can't return to a credential form with no server bound.
                    onChangeServer = {
                        navController.navigate(TvRoute.ServerSetup.route) {
                            popUpTo(TvRoute.Login.ROUTE) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                    onLoginSuccess = {
                        // Replaces a picker the sign-in started from too: the
                        // new one opens on the account just signed in.
                        navController.navigate(TvRoute.ProfileSelection.route) {
                            popUpTo(0) { inclusive = true }
                        }
                        // Seed Watch Next now and schedule periodic refresh; the user has
                        // just authenticated so /api/v1/home/sections will return their
                        // actual continue-watching / next-up.
                        watchNextSeeder.seedNow()
                        watchNextSeeder.enqueuePeriodic()
                    },
                )
            }
        }

        composable(TvRoute.ProfileSelection.route) { entry ->
            TvProfileSelectionScreen(
                onProfileSelected = onProfileSelected@{
                    // A tile whose session the server already revoked expires
                    // while it is being chosen: the expiry routes to sign-in,
                    // and the selection finishing afterwards must not push Home
                    // over it with no session.
                    if (navController.currentBackStackEntry?.destination?.route != TvRoute.ProfileSelection.route) {
                        return@onProfileSelected
                    }
                    // A chosen profile ends any away interval (silo-apple
                    // `remember`), which lets Watch Next and held links through.
                    profileLaunchPreferences.clearBackgroundedAt()
                    navController.navigate(TvRoute.Main.route) {
                        popUpTo(TvRoute.ProfileSelection.route) { inclusive = true }
                    }
                    // Re-seed for the newly selected profile so the launcher row
                    // reflects this profile's continue-watching / next-up rather
                    // than whatever was last synced.
                    watchNextSeeder.seedNow()
                    watchNextSeeder.enqueuePeriodic()
                    // The switch-profile paths cleared the seek intervals; the
                    // identity flow only reloads when the profile id changes, so
                    // re-selecting the same profile needs this.
                    scope.launch {
                        seekIntervalStore.hydrateIfNeeded()
                        // Same for spoiler protection, which must be back on
                        // before the new session's rows show episode stills.
                        episodeSpoilerStore.hydrateIfNeeded()
                        titleArtStore.hydrateIfNeeded()
                        advisoryAgeStore.hydrateIfNeeded()
                    }
                },
                onAddProfile = {
                    // A picker that a return replaced must not open it over the new one.
                    if (navController.isOnTop(entry)) {
                        navController.navigate(TvRoute.CreateProfile.route) { launchSingleTop = true }
                    }
                },
                onEditProfile = { profileId ->
                    navController.navigate(TvRoute.EditProfile(profileId).route) {
                        launchSingleTop = true
                    }
                },
                onChangeAccount = { addAccountOn ->
                    navController.navigate(TvRoute.ChangeAccount(addAccountOn).route) { launchSingleTop = true }
                },
                onAddServer = {
                    navController.navigate(TvRoute.ServerSetup.route) { launchSingleTop = true }
                },
                onNoAccountOpen = ::navigateToAccountRoot,
                onSignOut = { removeServer -> tvSignOut.start(removeServer) },
            )
        }

        // Change Account (owner decision 2026-11-02, Roku spec §7.5): pushed
        // from the picker and the profile menu, and the root while no account
        // is open but another has a session, or while Profile Selection asks
        // with several accounts saved (no profile is open then).
        composable(
            route = TvRoute.ChangeAccount.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.ChangeAccount.ARG_ADD) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStack ->
            val isRoot = remember(backStack) { navController.previousBackStackEntry == null }
            TvChangeAccountScreen(
                addAccountOn = backStack.arguments?.getString(TvRoute.ChangeAccount.ARG_ADD),
                isRoot = isRoot,
                onOpenPicker = { switched ->
                    val behind = navController.previousBackStackEntry?.destination?.route
                    when {
                        // Another account: the screens behind belong to the old one.
                        // As the root, nothing is behind and no profile is open.
                        switched || isRoot -> navController.navigate(TvRoute.ProfileSelection.route) {
                            popUpTo(0) { inclusive = true }
                        }
                        behind == TvRoute.ProfileSelection.route -> navController.popBackStack()
                        // The open account from the profile menu: as Switch Profile.
                        else -> scope.launch {
                            navController.navigate(TvRoute.ProfileSelection.route) {
                                popUpTo(0) { inclusive = true }
                            }
                            activeProfileReset.clearActiveProfile()
                        }
                    }
                },
                onSignIn = { username, switched ->
                    if (switched) {
                        // Everything behind belonged to the old account; Back
                        // from the sign-in returns to Change Account.
                        navController.navigate(TvRoute.ChangeAccount().route) {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                    navController.navigate(TvRoute.Login(username = username).route)
                },
                onAddServer = {
                    navController.navigate(TvRoute.ServerSetup.route) { launchSingleTop = true }
                },
            )
        }

        composable(TvRoute.CreateProfile.route) { entry ->
            // Opened from the picker, or by the profile menu's Add Profile
            // over Home. From the menu, a new profile leads to the picker as
            // Switch Profile opens it, Back returns to the screen the menu
            // was on, and the management session the menu started ends once
            // this entry leaves the back stack.
            val fromPicker = remember {
                navController.previousBackStackEntry?.destination?.route == TvRoute.ProfileSelection.route
            }
            if (!fromPicker) {
                androidx.lifecycle.viewmodel.compose.viewModel { MenuAddProfileSession(profileRepository) }
            }
            TvCreateProfileScreen(
                onNavigateBack = { navController.leave(entry) },
                onProfileCreated = {
                    if (fromPicker) {
                        navController.leave(entry)
                    } else {
                        scope.launch {
                            if (!navController.isOnTop(entry)) return@launch
                            navController.navigate(TvRoute.ProfileSelection.route) {
                                popUpTo(TvRoute.Main.route) { inclusive = true }
                            }
                            activeProfileReset.clearActiveProfile()
                        }
                    }
                },
            )
        }

        composable(
            route = TvRoute.EditProfile.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.EditProfile.ARG_PROFILE_ID) { type = NavType.StringType },
            ),
        ) { backStack ->
            val profileId = backStack.arguments?.getString(TvRoute.EditProfile.ARG_PROFILE_ID)
                ?: return@composable
            TvEditProfileScreen(
                profileId = profileId,
                onSaved = { navController.leave(backStack) },
            )
        }

        composable(TvRoute.Main.route) { mainEntry ->
            val returnToManageServers =
                mainEntry.savedStateHandle.get<Boolean>(RETURN_TO_MANAGE_SERVERS_KEY) == true
            TvMainShell(
                liveNavigation = liveNavigation,
                returnToManageServers = returnToManageServers,
                onManageServersReturnFocusConsumed = {
                    mainEntry.savedStateHandle.remove<Boolean>(RETURN_TO_MANAGE_SERVERS_KEY)
                },
                onManageServers = {
                    mainEntry.savedStateHandle[RETURN_TO_MANAGE_SERVERS_KEY] = true
                    navController.navigate(TvRoute.ServerList.route) { launchSingleTop = true }
                },
                onOpenDiagnosticsReport = { reportId ->
                    navController.navigate(TvRoute.DiagnosticsReport(reportId).route) {
                        launchSingleTop = true
                    }
                },
                onOpenLibraryItemDetail = { contentId, libraryId ->
                    navController.navigateToTvItemDetail(contentId, libraryId = libraryId)
                },
                onOpenItemDetail = { contentId ->
                    navController.navigateToTvItemDetail(contentId)
                },
                onOpenBoxSet = { boxSet ->
                    navController.navigate(TvRoute.BoxSet(boxSet.id, boxSet.libraryId).route) { launchSingleTop = true }
                },
                onOpenItemDetailSelection = { contentId, seasonNumber, episodeContentId, libraryId ->
                    navController.navigateToTvItemDetail(
                        contentId = contentId,
                        seasonNumber = seasonNumber,
                        episodeContentId = episodeContentId,
                        libraryId = libraryId,
                    )
                },
                onOpenWatchParty = {
                    navController.navigateToWatchParty(null, watchPartyRepository, lastPlaybackNavigation)
                },
                onOpenLiveTv = { navController.navigate(TvRoute.LiveTv.route) { launchSingleTop = true } },
                onOpenLibraryCollectionDetail = { libraryId, collectionId, title, libraryType, source, scope ->
                    navController.navigate(
                        TvRoute.LibraryCollectionDetail(libraryId, collectionId, title, libraryType, source, scope).route,
                    )
                },
                onOpenCollectionDetail = { collectionId, title ->
                    navController.navigate(TvRoute.CollectionDetail(collectionId, title).route) {
                        launchSingleTop = true
                    }
                },
                onOpenSectionBrowse = { sectionId, title, libraryId, mediaScope, isCollection ->
                    navController.navigate(TvRoute.SectionBrowse(sectionId, title, libraryId, mediaScope, isCollection).route) {
                        launchSingleTop = true
                    }
                },
                onSignOut = { removeServer -> tvSignOut.start(removeServer) },
                // Where Switch Server was: other accounts and servers.
                onChangeAccount = {
                    navController.navigate(TvRoute.ChangeAccount().route) { launchSingleTop = true }
                },
                // The profile menu's Add Profile, offered while the open
                // account has one profile. Household management acts as the
                // account's primary profile, as the picker's Add does, and
                // asks for its PIN first when it has one
                // (TvHouseholdReverifyHost shows the prompt). With no primary
                // known, the picker opens instead, where Add runs the same
                // steps.
                onAddProfile = {
                    if (addProfileJob.value?.isActive != true) {
                        addProfileJob.value = scope.launch {
                            val primary = serverRegistry.activeAccount.value?.cachedProfiles.orEmpty()
                                .map { it.asProfile() }
                                .householdPrimary()
                            if (primary == null) {
                                navController.navigate(TvRoute.ProfileSelection.route) {
                                    popUpTo(TvRoute.Main.route) { inclusive = true }
                                }
                                activeProfileReset.clearActiveProfile()
                                return@launch
                            }
                            val identity = profileRepository.captureIdentityScope()
                            if (profileRepository.householdManagement.beginVerified(primary, identity)) {
                                navController.navigate(TvRoute.CreateProfile.route) { launchSingleTop = true }
                            }
                        }
                    }
                },
                onSwitchProfile = {
                    scope.launch {
                        // Leave the main shell before clearing profile-scoped
                        // state. Clearing first briefly recomposed Home with
                        // default overlay pills behind Settings before the
                        // profile picker appeared.
                        navController.navigate(TvRoute.ProfileSelection.route) {
                            popUpTo(TvRoute.Main.route) { inclusive = true }
                        }
                        activeProfileReset.clearActiveProfile()
                    }
                },
                onPairDevice = {
                    navController.navigate(TvRoute.PairDevice().route) {
                        launchSingleTop = true
                    }
                },
                onPlayShuffle = { shuffle, libraryId ->
                    navController.navigateToTvShufflePlayback(shuffle, libraryId, lastPlaybackNavigation)
                },
                onPlayItem = { contentId, type, position, libraryId ->
                    playCard.play(contentId, type.orEmpty(), position, libraryId)
                },
                onOpenPersonDetail = { personId ->
                    navController.navigate(TvRoute.PersonDetail(personId).route) {
                        launchSingleTop = true
                    }
                },
            )
        }

        // ---- Removed route aliases (defensive) ---- see [TvRemovedRoutes].
        for (removedRoute in TvRemovedRoutes) {
            composable(removedRoute) {
                LaunchedEffect(Unit) {
                    navController.navigate(TvRoute.Main.route) {
                        popUpTo(removedRoute) { inclusive = true }
                        // A restored stack already holds Main below the alias;
                        // without this the redirect would stack a second one.
                        launchSingleTop = true
                    }
                }
            }
        }

        composable(
            route = TvRoute.DiagnosticsReport.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.DiagnosticsReport.ARG_REPORT_ID) { type = NavType.StringType },
            ),
        ) { backStack ->
            TvDiagnosticsReportScreen(
                reportId = backStack.arguments
                    ?.getString(TvRoute.DiagnosticsReport.ARG_REPORT_ID)
                    .orEmpty(),
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = TvRoute.ItemDetail.ROUTE,
            arguments = listOf(
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.ItemDetail.ARG_CONTENT_ID) { type = NavType.StringType },
                navArgument(TvRoute.ItemDetail.ARG_SEASON_NUMBER) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.ItemDetail.ARG_EPISODE_CONTENT_ID) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStack ->
            val libraryId = backStack.arguments?.getString("libraryId")?.toIntOrNull()
            val contentId = backStack.arguments
                ?.getString(TvRoute.ItemDetail.ARG_CONTENT_ID)
                .orEmpty()
            val seasonNumber = backStack.arguments
                ?.getString(TvRoute.ItemDetail.ARG_SEASON_NUMBER)
                ?.toIntOrNull()
            val episodeContentId = backStack.arguments
                ?.getString(TvRoute.ItemDetail.ARG_EPISODE_CONTENT_ID)
            TvItemDetailScreen(
                libraryId = libraryId,
                contentId = contentId,
                seasonNumber = seasonNumber,
                initialEpisodeContentId = episodeContentId,
                // The detail screen's playback selector row writes the chosen
                // version's fileId into [TvItemDetailViewModel.selectedFileId];
                // we forward it through the route so the player session
                // actually binds to that version instead of always defaulting
                // to the server's first listed file (which for multi-version
                // titles is often the lower-resolution encode).
                onShuffleStarted = { shuffle ->
                    navController.navigateToTvShufflePlayback(shuffle, libraryId, lastPlaybackNavigation)
                },
                onPlay = {
                        playContentId, fileId, versionChosen, audioTrackIndex, audioPicked, subtitleSelection, itemType,
                        resumePositionSeconds,
                    ->
                    // A fast Select after entering detail can overlap the route
                    // transition. Collapse an identical second Play request
                    // instead of creating two player ViewModels and two
                    // concurrent playback-session starts.
                    navController.navigateToTvPlayback(
                        destination = tvPlayDestinationFor(
                            itemType = itemType,
                            contentId = playContentId,
                            fileId = fileId,
                            resumePositionSeconds = resumePositionSeconds,
                            audioTrackIndex = audioTrackIndex,
                            audioPickedThisSession = audioPicked,
                            subtitleSelection = subtitleSelection,
                            libraryId = libraryId,
                            versionChosen = versionChosen,
                        ),
                        contentId = playContentId,
                        lastPlaybackNavigation = lastPlaybackNavigation,
                    )
                },
                onItemDetail = { itemContentId ->
                    // Global recommendations can belong to another library, so
                    // open them unscoped. The helper pushes different items and
                    // collapses exact repeats, preserving Back restoration.
                    navController.navigateToTvItemDetail(itemContentId)
                },
                // Recommendations are global too, so they also open unscoped.
                onSimilarItemDetail = { itemContentId ->
                    navController.navigateToTvRelatedItemDetail(itemContentId)
                },
                // Season switching replaces the current detail entry so paging
                // through seasons never stacks pages — one Back returns to the
                // screen the user arrived from.
                onItemDetailReplace = { itemContentId ->
                    val current = navController.currentBackStackEntry?.destination?.route
                    // No launchSingleTop: popUpTo is evaluated first, so once
                    // the current page is popped there is nothing left for
                    // single-top to match.
                    navController.navigate(TvRoute.ItemDetail(itemContentId, libraryId = libraryId).route) {
                        current?.let { popUpTo(it) { inclusive = true } }
                    }
                },
                onSeriesDetailReplace = canonicalizeSeries@{ seriesContentId, selectedSeason, episodeContentId ->
                    // Parent resolution is asynchronous. If the viewer backed
                    // out (or another destination won) while it was running,
                    // this exiting detail must not replace the new top entry.
                    if (navController.currentBackStackEntry?.id != backStack.id) {
                        return@canonicalizeSeries
                    }
                    val current = backStack.destination.route
                    navController.navigate(
                        TvRoute.ItemDetail(
                            contentId = seriesContentId,
                            seasonNumber = selectedSeason,
                            libraryId = libraryId,
                            episodeContentId = episodeContentId,
                        ).route,
                    ) {
                        current?.let { popUpTo(it) { inclusive = true } }
                    }
                },
                onSeriesClick = { seriesId ->
                    navController.navigateToTvItemDetail(seriesId, libraryId = libraryId)
                },
                onSeasonClick = { seriesId, selectedSeason ->
                    navController.navigateToTvItemDetail(seriesId, selectedSeason, libraryId = libraryId)
                },
                onWatchParty = { destination ->
                    navController.navigateToWatchParty(destination, watchPartyRepository, lastPlaybackNavigation)
                },
                onOpenPerson = { personId ->
                    navController.navigate(TvRoute.PersonDetail(personId).route) {
                        launchSingleTop = true
                    }
                },
                onBack = { navController.popBackStack() },
                onOpenBoxSet = { boxSetId, boxSetLibraryId ->
                    navController.navigate(TvRoute.BoxSet(boxSetId, boxSetLibraryId).route) { launchSingleTop = true }
                },
                onBoxSetMovie = { movieContentId, boxSetLibraryId ->
                    navController.navigateToTvItemDetail(movieContentId, libraryId = boxSetLibraryId.toIntOrNull())
                },
                onOpenCollection = { card, libraryType ->
                    val collectionLibraryId = card.libraryIdInt
                    if (card.isUserCollection) {
                        navController.navigate(TvRoute.CollectionDetail(card.id, card.title).route) { launchSingleTop = true }
                    } else if (collectionLibraryId != null) {
                        // The library's type picks the page's sorts and
                        // filters, as a Home collection card does.
                        navController.navigate(
                            TvRoute.LibraryCollectionDetail(
                                collectionLibraryId, card.id, card.title, libraryType, "library_collection", null,
                            ).route,
                        ) { launchSingleTop = true }
                    }
                },
                onCollectionItem = { itemContentId ->
                    navController.navigateToTvItemDetail(itemContentId)
                },
            )
        }

        composable(
            route = TvRoute.BoxSet.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.BoxSet.ARG_BOX_SET_ID) { type = NavType.StringType },
                navArgument(TvRoute.BoxSet.ARG_LIBRARY_ID) { type = NavType.StringType },
            ),
        ) { backStack ->
            val boxSetId = backStack.arguments?.getString(TvRoute.BoxSet.ARG_BOX_SET_ID).orEmpty()
            val boxSetLibraryId = backStack.arguments?.getString(TvRoute.BoxSet.ARG_LIBRARY_ID).orEmpty()
            val libraryId = boxSetLibraryId.toIntOrNull()
            TvBoxSetScreen(
                boxSetId = boxSetId,
                libraryId = boxSetLibraryId,
                onBack = { navController.popBackStack() },
                onPlayMovie = { contentId, resumePositionSeconds ->
                    navController.navigateToTvPlayback(
                        destination = tvPlayDestinationFor(
                            itemType = "movie",
                            contentId = contentId,
                            fileId = null,
                            resumePositionSeconds = resumePositionSeconds,
                            libraryId = libraryId,
                        ),
                        contentId = contentId,
                        lastPlaybackNavigation = lastPlaybackNavigation,
                    )
                },
                onOpenMovie = { contentId ->
                    navController.navigateToTvItemDetail(contentId, libraryId = libraryId)
                },
            )
        }

        composable(
            route = TvRoute.PersonDetail.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.PersonDetail.ARG_PERSON_ID) { type = NavType.LongType },
            ),
        ) { backStack ->
            val personId = backStack.arguments?.getLong(TvRoute.PersonDetail.ARG_PERSON_ID) ?: 0L
            TvPersonDetailScreen(
                personId = personId,
                onOpenItemDetail = { itemContentId ->
                    navController.navigateToTvItemDetail(itemContentId)
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = TvRoute.PairDevice.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.PairDevice.ARG_TOKEN) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.PairDevice.ARG_CODE) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStack ->
            val token = backStack.arguments?.getString(TvRoute.PairDevice.ARG_TOKEN)
            val code = backStack.arguments?.getString(TvRoute.PairDevice.ARG_CODE)
            TvPairDeviceScreen(
                token = token,
                code = code,
                onDone = {
                    if (!navController.popBackStack()) {
                        navController.navigate(TvRoute.Main.route) {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                },
                onSignIn = { navController.navigate(TvRoute.Login().route) },
            )
        }

        composable(
            route = TvRoute.Player.ROUTE,
            arguments = listOf(
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_CONTENT_ID) { type = NavType.StringType },
                navArgument(TvRoute.Player.ARG_FILE_ID) {
                    // Keep StringType because the query param is serialized as
                    // a string in [TvRoute.Player] and may be absent; NavType
                    // IntType can't represent "missing". We parse at the edge.
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_VERSION_CHOSEN) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_QUALITY) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_ROOM_ID) {
                    // Watch Party room binding; null for solo play.
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_AUDIO_TRACK_INDEX) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                // Declared rather than left to inference so a restored back
                // stack has a defined value: it decides whether the choice
                // carries to the next episode.
                navArgument(TvRoute.Player.ARG_AUDIO_PICKED) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_SUBTITLE_TRACK_INDEX) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                // Declared for the same reason as ARG_AUDIO_PICKED: it decides
                // whether the carried subtitle counts as the viewer's choice.
                navArgument(TvRoute.Player.ARG_SUBTITLE_AUTO_RESOLVED) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_AUTO_ADVANCE_COUNT) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_RESUME_POSITION) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_EPISODE_SELECTION_HANDOFF_NONCE) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_SHUFFLE_ID) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.Player.ARG_CAST_LAUNCH) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStack ->
            val commandId = backStack.savedStateHandle.get<String>("remote_command")
            val remoteStart = remember(backStack.id) { commandId?.let(remoteDevices::pendingStart) }
            if (commandId != null && remoteStart == null) {
                LaunchedEffect(backStack.id) {
                    if (navController.currentBackStackEntry?.id == backStack.id) navController.popBackStack()
                }
                return@composable
            }
            val castLaunchId = backStack.arguments?.getString(TvRoute.Player.ARG_CAST_LAUNCH)
            // Acts only while this entry is on top: once a newer launch has
            // replaced it, that navigation already tears this player down.
            val leaveStaleCastLaunch: (stopPlayback: () -> Unit) -> Unit = { stopPlayback ->
                if (navController.currentBackStackEntry?.id == backStack.id) {
                    stopPlayback()
                    navController.popBackStack()
                }
            }
            // A phone's launch that went stale after navigation took it never
            // creates its player, so nothing starts loading under another identity.
            val castLaunchCurrent = remember(backStack.id) {
                castLaunchId == null || siloCastReceiver.confirmLaunch(castLaunchId)
            }
            if (!castLaunchCurrent) {
                LaunchedEffect(backStack.id) { leaveStaleCastLaunch {} }
                return@composable
            }
            val contentId = backStack.arguments
                ?.getString(TvRoute.Player.ARG_CONTENT_ID)
                .orEmpty()
            val preferredFileId = backStack.arguments
                ?.getString(TvRoute.Player.ARG_FILE_ID)
                ?.toIntOrNull()
            val versionChosen = backStack.arguments
                ?.getString(TvRoute.Player.ARG_VERSION_CHOSEN) == "true"
            val preferredQuality = backStack.arguments
                ?.getString(TvRoute.Player.ARG_QUALITY)
            val roomId = backStack.arguments
                ?.getString(TvRoute.Player.ARG_ROOM_ID)
            val audioTrackIndex = backStack.arguments
                ?.getString(TvRoute.Player.ARG_AUDIO_TRACK_INDEX)
                ?.toIntOrNull()
            val audioPickedThisSession = backStack.arguments
                ?.getString(TvRoute.Player.ARG_AUDIO_PICKED) == "true"
            val subtitleTrackIndex = backStack.arguments
                ?.getString(TvRoute.Player.ARG_SUBTITLE_TRACK_INDEX)
                ?.toIntOrNull()
            val subtitleAutoResolved = backStack.arguments
                ?.getString(TvRoute.Player.ARG_SUBTITLE_AUTO_RESOLVED) == "true"
            val resumePositionOverride = VideoPlayerRouteArgs.parseResumePosition(
                backStack.arguments?.getString(TvRoute.Player.ARG_RESUME_POSITION),
            )
            val autoAdvanceCount = backStack.arguments
                ?.getString(TvRoute.Player.ARG_AUTO_ADVANCE_COUNT)
                ?.toIntOrNull() ?: 0
            val episodeSelectionHandoffNonce = backStack.arguments
                ?.getString(TvRoute.Player.ARG_EPISODE_SELECTION_HANDOFF_NONCE)
                ?.takeIf(::isValidTvEpisodeSelectionHandoffNonce)
            val episodeSelectionHandoff = remember(
                backStack,
                contentId,
                episodeSelectionHandoffNonce,
            ) {
                processTvEpisodeSelectionHandoffRegistry.claim(
                    nonce = episodeSelectionHandoffNonce,
                    targetContentId = contentId,
                )
            }
            // A party player restored with no live membership (process death)
            // opens the hub, which offers Rejoin, instead of re-adopting.
            val livePartyRoute = remember(backStack.id) {
                roomId == null || tvHasLiveWatchParty(watchPartyRepository, roomId)
            }
            if (!livePartyRoute) {
                LaunchedEffect(backStack.id) {
                    navController.navigate(TvRoute.WatchPartyHub().route) {
                        popUpTo(TvRoute.Player.ROUTE) { inclusive = true }
                    }
                }
                return@composable
            }
            // TvPlayerViewModel starts loading in its initializer, which runs
            // while TvPlayerScreen's default parameters are evaluated. Bind
            // the playback display first so the very first capability probe
            // describes the panel that will show the video.
            val playerContext = androidx.compose.ui.platform.LocalContext.current
            val capabilityDetector = koinInject<org.siloserver.silo.common.player.PlaybackCapabilityDetector>()
            // This early binding is superseded when TvPlayerScreen binds its
            // own during composition. The binding is a RememberObserver, so
            // Compose releases it on ordinary disposal and on an abandoned
            // composition alike; the owned release is a no-op once the
            // screen's binding has taken over.
            val earlyPlaybackDisplayId = playerContext.playbackDisplayId()
            remember(earlyPlaybackDisplayId, capabilityDetector) {
                capabilityDetector.bindPlaybackDisplay(earlyPlaybackDisplayId)
            }
            TvPlayerScreen(
                remotePlayback = remoteStart,
                libraryId = backStack.arguments?.getString("libraryId")?.toIntOrNull(),
                contentId = contentId,
                preferredFileId = preferredFileId,
                versionChosen = versionChosen,
                preferredQuality = preferredQuality,
                roomId = roomId,
                resumePositionOverride = resumePositionOverride,
                initialAudioTrackIndex = audioTrackIndex,
                initialAudioPickedThisSession = audioPickedThisSession,
                initialSubtitleTrackIndex = subtitleTrackIndex,
                initialSubtitleAutoResolved = subtitleAutoResolved,
                autoAdvanceCount = autoAdvanceCount,
                episodeSelectionHandoff = episodeSelectionHandoff,
                navigationSettled = !transition.isRunning,
                shuffleId = backStack.arguments?.getString(TvRoute.Player.ARG_SHUFFLE_ID),
                castLaunchId = castLaunchId,
                onStaleCastLaunch = leaveStaleCastLaunch,
                onExit = { navController.leave(backStack) },
                // Up Next On Deck pick: replace this player with the pick's.
                // No resume override: the On Deck snapshot dates from when
                // this item started, so the player reads the saved position.
                onPlayOnDeckItem = { pickContentId, pickType, pickLibraryId ->
                    navController.navigateToTvPlayback(
                        destination = tvPlayDestinationFor(
                            itemType = pickType,
                            contentId = pickContentId,
                            fileId = null,
                            resumePositionSeconds = null,
                            libraryId = pickLibraryId,
                        ),
                        contentId = pickContentId,
                        lastPlaybackNavigation = lastPlaybackNavigation,
                    )
                },
                onReturnToTitle = { left ->
                    navController.navigateToTvPlayback(
                        destination = tvPlayDestinationFor(
                            itemType = left.itemType,
                            contentId = left.contentId,
                            fileId = left.fileId,
                            resumePositionSeconds = left.position,
                            libraryId = left.libraryId,
                        ),
                        contentId = left.contentId,
                        lastPlaybackNavigation = lastPlaybackNavigation,
                    )
                },
                // Host Stop: back to the room's lobby in place of the player.
                // The membership is kept, so the lobby follows the next Start.
                onReturnToWatchPartyLobby = { id ->
                    navController.navigate(TvRoute.WatchPartyLobby(id, hostStopped = true).route) {
                        popUpTo(TvRoute.Player.ROUTE) { inclusive = true }
                    }
                },
                // The party ended under the player: the hub says why and
                // offers Rejoin when the room may still be going.
                onWatchPartyEnded = {
                    navController.navigate(TvRoute.WatchPartyHub(showEnded = true).route) {
                        popUpTo(TvRoute.Player.ROUTE) { inclusive = true }
                    }
                },
            )
        }

        composable(TvRoute.LiveTv.route) {
            org.siloserver.silo.tv.ui.screens.livetv.LiveTvDestination(
                activePlayback = livePlayback,
                channelLaunch = channelLaunch,
                onChannelLaunchTaken = { channelLaunch = null },
                liveNavigation = liveNavigation,
                onNavigate = leaveGuide,
                onExit = { navController.popBackStack() },
                onOpenInLibrary = { contentId -> navController.navigateToTvItemDetail(contentId) },
            )
        }
        composable(
            route = TvRoute.AudiobookPlayer.ROUTE,
            arguments = listOf(
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.AudiobookPlayer.ARG_CONTENT_ID) { type = NavType.StringType },
                navArgument(TvRoute.AudiobookPlayer.ARG_FILE_ID) {
                    // Query param serialized as a string and may be absent; the
                    // shared VM parses it off SavedStateHandle ("fileId").
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(TvRoute.AudiobookPlayer.ARG_START_POSITION) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) {
            // contentId/fileId/startPosition reach AudiobookPlayerViewModel via
            // SavedStateHandle, so the screen needs no explicit args here.
            TvAudiobookPlayerScreen(
                onExit = { navController.popBackStack() },
            )
        }

        composable(
            route = TvRoute.WatchPartyHub.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.WatchPartyHub.ARG_SHOW_ENDED) {
                    type = NavType.BoolType
                    defaultValue = false
                },
            ),
        ) { backStack ->
            TvWatchPartyHubScreen(
                showEnded = backStack.arguments?.getBoolean(TvRoute.WatchPartyHub.ARG_SHOW_ENDED) == true,
                onDestination = { destination ->
                    if (navController.currentBackStackEntry?.id == backStack.id) {
                        navController.navigateToWatchParty(destination, watchPartyRepository, lastPlaybackNavigation)
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = TvRoute.WatchPartyLobby.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.WatchPartyLobby.ARG_ROOM_ID) { type = NavType.StringType },
                navArgument(TvRoute.WatchPartyLobby.ARG_HOST_STOPPED) {
                    type = NavType.BoolType
                    defaultValue = false
                },
            ),
        ) { backStack ->
            val roomId = backStack.arguments
                ?.getString(TvRoute.WatchPartyLobby.ARG_ROOM_ID)
                ?: return@composable
            // A lobby restored with no live membership (process death) opens
            // the hub, which offers Rejoin, instead of re-adopting silently.
            val live = remember(backStack.id) { tvHasLiveWatchParty(watchPartyRepository, roomId) }
            if (!live) {
                LaunchedEffect(backStack.id) {
                    navController.navigate(TvRoute.WatchPartyHub().route) {
                        popUpTo(TvRoute.WatchPartyLobby.ROUTE) { inclusive = true }
                    }
                }
                return@composable
            }
            // Only the entry on top may navigate: an exiting lobby still
            // composed during its fade must not act on a late snapshot.
            val isTop = { navController.currentBackStackEntry?.id == backStack.id }
            TvWatchPartyLobbyScreen(
                roomId = roomId,
                hostStopped = backStack.arguments?.getBoolean(TvRoute.WatchPartyLobby.ARG_HOST_STOPPED) == true,
                // The lobby is replaced by the player, so Back from the
                // player never returns to a stale lobby.
                onOpenPlayer = { destination ->
                    if (isTop()) {
                        val room = watchPartyRepository.roomSnapshot.value?.takeIf { it.roomId == destination.roomId }
                        val contentId = room?.selectedContentId?.takeIf { it.isNotBlank() } ?: destination.roomId
                        navController.navigate(
                            TvRoute.Player(
                                contentId = contentId,
                                fileId = room?.selectedFileId,
                                libraryId = room?.selectedLibraryId,
                                roomId = destination.roomId,
                            ).route,
                        ) {
                            popUpTo(TvRoute.WatchPartyLobby.ROUTE) { inclusive = true }
                        }
                    }
                },
                onEnded = {
                    if (isTop()) {
                        navController.navigate(TvRoute.WatchPartyHub(showEnded = true).route) {
                            popUpTo(TvRoute.WatchPartyLobby.ROUTE) { inclusive = true }
                        }
                    }
                },
                onLeft = { if (isTop()) navController.popBackStack() },
                onBack = { if (isTop()) navController.popBackStack() },
            )
        }

        // --- Personal data grids (Favorites/Watchlist/History) and Collections
        // are now nested rail destinations inside TvMainShell; only their
        // immersive detail screens remain at the top level.

        composable(
            route = TvRoute.LibraryCollectionDetail.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.LibraryCollectionDetail.ARG_LIBRARY_ID) { type = NavType.IntType },
                navArgument(TvRoute.LibraryCollectionDetail.ARG_COLLECTION_ID) {
                    type = NavType.StringType
                },
                navArgument(TvRoute.LibraryCollectionDetail.ARG_TITLE) {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument(TvRoute.LibraryCollectionDetail.ARG_MEDIA_SCOPE) {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument(TvRoute.LibraryCollectionDetail.ARG_SOURCE) {
                    type = NavType.StringType
                    defaultValue = "library_collection"
                },
                navArgument(TvRoute.LibraryCollectionDetail.ARG_LIBRARY_TYPE) {
                    type = NavType.StringType
                    defaultValue = ""
                },
            ),
        ) { backStack ->
            val libraryId = backStack.arguments
                ?.getInt(TvRoute.LibraryCollectionDetail.ARG_LIBRARY_ID)
                ?: return@composable
            val collectionId = backStack.arguments
                ?.getString(TvRoute.LibraryCollectionDetail.ARG_COLLECTION_ID)
                ?: return@composable
            val title = backStack.arguments
                ?.getString(TvRoute.LibraryCollectionDetail.ARG_TITLE)
                .orEmpty()
            val libraryType = backStack.arguments
                ?.getString(TvRoute.LibraryCollectionDetail.ARG_LIBRARY_TYPE)
                .orEmpty()
            TvLibraryCollectionDetailScreen(
                mediaScope = backStack.arguments?.getString(TvRoute.LibraryCollectionDetail.ARG_MEDIA_SCOPE)?.takeIf { it in setOf("movie", "series") },
                collectionSource = backStack.arguments?.getString(TvRoute.LibraryCollectionDetail.ARG_SOURCE) ?: "library_collection",
                libraryId = libraryId,
                collectionId = collectionId,
                title = title,
                libraryType = libraryType,
                // Collection items can live in other libraries, and a
                // library-scoped item read 404s for those. Open them, and
                // shuffle picks, unscoped, like the web client.
                onItemClick = { contentId ->
                    navController.navigateToTvItemDetail(contentId)
                },
                onBack = { navController.popBackStack() },
                onShuffleStarted = { shuffle ->
                    navController.navigateToTvShufflePlayback(shuffle, null, lastPlaybackNavigation)
                },
            )
        }

        composable(
            route = TvRoute.SectionBrowse.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.SectionBrowse.ARG_SECTION_ID) { type = NavType.StringType },
                navArgument(TvRoute.SectionBrowse.ARG_TITLE) {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument(TvRoute.SectionBrowse.ARG_LIBRARY_ID) {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument(TvRoute.SectionBrowse.ARG_MEDIA_SCOPE) {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument(TvRoute.SectionBrowse.ARG_COLLECTION) {
                    type = NavType.BoolType
                    defaultValue = false
                },
            ),
        ) { backStack ->
            val sectionId = backStack.arguments
                ?.getString(TvRoute.SectionBrowse.ARG_SECTION_ID)
                ?.takeIf { it.isNotBlank() }
                ?: return@composable
            val libraryId = backStack.arguments?.getString(TvRoute.SectionBrowse.ARG_LIBRARY_ID)?.toIntOrNull()
            TvSectionBrowseScreen(
                args = SectionBrowseArgs(
                    sectionId = sectionId,
                    title = backStack.arguments?.getString(TvRoute.SectionBrowse.ARG_TITLE).orEmpty(),
                    libraryId = libraryId,
                    mediaScope = backStack.arguments?.getString(TvRoute.SectionBrowse.ARG_MEDIA_SCOPE)
                        ?.takeIf { it in setOf("movie", "series") },
                    isCollection = backStack.arguments?.getBoolean(TvRoute.SectionBrowse.ARG_COLLECTION) == true,
                ),
                onShuffleStarted = { shuffle ->
                    cardPlayGuard.requestPlay {
                        navController.navigateToTvShufflePlayback(shuffle, null, lastPlaybackNavigation)
                    }
                },
                // An episode opens its series at that episode, as Home's rows do.
                onItemClick = { item ->
                    val seriesId = item.seriesId?.takeIf { it.isNotBlank() }
                    if (item.type.equals("episode", ignoreCase = true) && seriesId != null && item.seasonNumber != null) {
                        navController.navigateToTvItemDetail(
                            contentId = seriesId,
                            seasonNumber = item.seasonNumber,
                            episodeContentId = item.contentId,
                            libraryId = libraryId,
                        )
                    } else {
                        navController.navigateToTvItemDetail(item.contentId, libraryId = libraryId)
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = TvRoute.CollectionDetail.ROUTE,
            arguments = listOf(
                navArgument(TvRoute.CollectionDetail.ARG_COLLECTION_ID) {
                    type = NavType.StringType
                },
                navArgument(TvRoute.CollectionDetail.ARG_TITLE) {
                    type = NavType.StringType
                    defaultValue = ""
                },
            ),
        ) { backStack ->
            val collectionId = backStack.arguments
                ?.getString(TvRoute.CollectionDetail.ARG_COLLECTION_ID) ?: return@composable
            val title = backStack.arguments
                ?.getString(TvRoute.CollectionDetail.ARG_TITLE).orEmpty()
            TvCollectionDetailScreen(
                collectionId = collectionId,
                title = title,
                onItemClick = { contentId ->
                    navController.navigateToTvItemDetail(contentId)
                },
                onBack = { navController.popBackStack() },
                onShuffleStarted = { shuffle ->
                    navController.navigateToTvShufflePlayback(shuffle, null, lastPlaybackNavigation)
                },
            )
        }
    }
    }
    val membershipRepository: org.siloserver.silo.repository.PersonalDataRepository = koinInject()
    val liveViewer by livePlayback.collectAsState()
    org.siloserver.silo.common.ui.FailedChangeToasts(membershipRepository, koinInject())
    org.siloserver.silo.common.ui.MembershipNoticeHost(
        actions = membershipRepository.memberships,
        // The dialog would take the remote from a picture.
        deferred = currentEntry?.destination?.route.let {
            it in tvPlayerRoutes || (it == TvRoute.LiveTv.route && liveViewer?.channel != null)
        },
        legacyModifier = Modifier.align(androidx.compose.ui.Alignment.BottomCenter).fillMaxWidth(),
    ) { notice ->
        // OK comes first so it takes focus: a stray Select closes the notice.
        org.siloserver.silo.tv.ui.components.TvDialog(
            title = notice.title,
            message = notice.message,
            onDismissRequest = notice.onDismiss,
            actions = listOf(
                org.siloserver.silo.tv.ui.components.TvDialogAction(
                    label = stringResource(CommonR.string.shell_notice_ok),
                    onClick = notice.onDismiss,
                ),
                org.siloserver.silo.tv.ui.components.TvDialogAction(
                    label = notice.actionLabel,
                    onClick = notice.onAction,
                    style = org.siloserver.silo.tv.ui.components.TvDialogActionStyle.Primary,
                ),
            ),
        )
    }

    // Above the player, which can close or open underneath it.
    org.siloserver.silo.tv.ui.screens.player.TvRoomsPickerHost(remoteDevices)

    val isPhoneStarting by siloCastReceiver.isStarting.collectAsState()
    TakeBackForLaunches(siloCastReceiver, isPhoneStarting || liveViewer?.isLaunching == true)

    val shownStandby = siloCastStandby?.takeIf { it.shouldShowOn(currentEntry?.destination?.route, liveViewer) }
    // Below the top navigation and the player's top row, above its transport.
    RemotePlaybackStatus(
        remoteDevices,
        tv = true,
        Modifier.align(androidx.compose.ui.Alignment.TopCenter).padding(top = 88.dp),
        // The standby screen covers it, and Back is for that one then.
        onBack = { dismiss -> BackHandler(enabled = shownStandby == null, onBack = dismiss) },
    )

    org.siloserver.silo.tv.ui.screens.profiles.TvHouseholdReverifyHost(profileRepository)
    shownStandby?.let { state ->
        TvSiloCastStandbyView(
            state = state,
            onDisconnect = siloCastReceiver::disconnectRemoteControl,
            onBack = siloCastReceiver::backOnStandby,
        )
    }
    diagnosticsState.prompt
        ?.takeIf {
            tvShouldShowDiagnosticsPrompt(
                currentRoute = currentEntry?.destination?.route,
                diagnosticsSurfaceVisible = TvDiagnosticsSurfacePresence.isVisible,
            )
        }
        ?.let { prompt ->
        TvDiagnosticsPromptScreen(
            prompt = prompt,
            // "Review" means review *this* report, so it lands on the report
            // itself rather than on a list the viewer would then have to
            // navigate. (The diagnostics list is now Settings › Diagnostics.)
            onReview = {
                navController.navigate(TvRoute.DiagnosticsReport(prompt.reportId).route) {
                    launchSingleTop = true
                }
            },
            onSend = { diagnosticsViewModel.uploadPrompt(prompt) },
            onAlwaysSend = { diagnosticsViewModel.alwaysSendPrompt(prompt) },
            onDontSend = { diagnosticsViewModel.declinePrompt(prompt) },
            allowAlwaysSend = diagnosticsState.allowsAutomaticUpload,
            canManageConsent = !diagnosticsState.isChild,
        )
    }
    }
    }
    }
    }
    }
    }
}
