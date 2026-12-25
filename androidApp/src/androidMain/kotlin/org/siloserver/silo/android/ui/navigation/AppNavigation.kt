package org.siloserver.silo.android.ui.navigation

import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.whileRemoteAppVisible
import org.siloserver.silo.common.remote.RemotePlaybackStatus

import android.app.Activity
import androidx.compose.animation.AnimatedContentTransitionScope
import android.widget.Toast
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import org.siloserver.silo.android.ui.components.GlassBackdrop
import org.siloserver.silo.android.ui.components.LocalGlassBackdrop
import org.siloserver.silo.android.ui.metadata.*
import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import org.siloserver.silo.android.ui.screens.profiles.LocalProfileOpeningCover
import org.siloserver.silo.android.ui.screens.profiles.ProfileChoice
import org.siloserver.silo.android.ui.screens.profiles.ProfileOpeningCover
import org.siloserver.silo.android.ui.screens.profiles.ProfileOpeningCoverHost
import org.siloserver.silo.android.ui.screens.profiles.ProfileSwitcherSheet
import org.siloserver.silo.android.ui.screens.servers.ChangeAccountDestination
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.repository.ProfileCommitResult
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.android.auth.ActiveProfileReset
import org.siloserver.silo.android.auth.openAccountForPairing
import org.siloserver.silo.android.profiles.ProfileLaunchAction
import org.siloserver.silo.android.profiles.profileLaunchAction
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.network.ServerReachabilityStatus
import org.siloserver.silo.common.ui.marquee.SignInHandoff
import org.siloserver.silo.common.profiles.ProfileAwayTracker
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.common.profiles.profileSelectionPrompt
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.android.ui.components.rememberVideoSeekIntervals
import org.siloserver.silo.android.cast.GOOGLE_CAST_LEGACY_SEEK_INTERVALS
import org.siloserver.silo.android.ui.screens.auth.DevicePairingWrongServerScreen
import org.siloserver.silo.android.ui.screens.auth.DevicePairingUnknownServerScreen
import androidx.compose.runtime.collectAsState
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import org.siloserver.silo.android.ui.components.LocalDownloadedContentIds
import org.siloserver.silo.android.ui.components.rememberDownloadedContentIds
import org.siloserver.silo.android.ui.components.LoadingIndicator
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import org.siloserver.silo.common.ui.marquee.MarqueeBackdrop
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.core.os.bundleOf
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navDeepLink
import androidx.navigation.navArgument
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.siloserver.silo.android.cast.GoogleCastMiniBar
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.SiloCastSessionManager
import org.siloserver.silo.android.ui.screens.cast.SiloCastLaunchHaptics
import org.siloserver.silo.android.ui.screens.cast.SiloCastMiniBar
import org.siloserver.silo.android.ui.screens.MainScreen
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookPlaybackBridge
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookPlaybackRequest
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookSessionViewModel
import org.siloserver.silo.android.ui.screens.audiobook.LocalAudiobookSession
import org.siloserver.silo.android.ui.screens.auth.LoginScreen
import org.siloserver.silo.android.ui.screens.auth.PasswordChangeScreen
import org.siloserver.silo.android.ui.screens.auth.DevicePairingScreen
import org.siloserver.silo.android.ui.screens.auth.ServerRecoveryScreen
import org.siloserver.silo.android.ui.screens.auth.ServerSetupScreen
import org.siloserver.silo.android.ui.screens.auth.SetupScreen
import org.siloserver.silo.android.ui.screens.auth.ForgotPasswordScreen
import org.siloserver.silo.android.ui.screens.auth.InviteClaimScreen
import org.siloserver.silo.android.ui.screens.auth.SignupScreen
import org.siloserver.silo.android.ui.screens.onboarding.OnboardingTourScreen
import org.siloserver.silo.android.ui.screens.boxset.BoxSetScreen
import org.siloserver.silo.android.ui.screens.browse.BrowseScreen
import org.siloserver.silo.android.ui.screens.browse.BrowseViewModel
import org.siloserver.silo.android.ui.screens.browse.SectionBrowseScreen
import org.siloserver.silo.viewmodel.SectionBrowseArgs
import org.siloserver.silo.android.ui.screens.calendar.CalendarScreen
import org.siloserver.silo.android.ui.screens.collections.CollectionDetailScreen
import org.siloserver.silo.android.ui.screens.collections.CollectionsScreen
import org.siloserver.silo.android.ui.screens.detail.ItemDetailScreen
import org.siloserver.silo.android.ui.screens.detail.ItemDetailViewModel
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartyHandoff
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartyHubScreen
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartyLobbyScreen
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartySoloGuardDialog
import org.siloserver.silo.android.ui.screens.watchparty.rememberWatchPartySoloGuard
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.common.recovery.sessionEnds
import org.siloserver.silo.repository.SavedServerCheck
import org.siloserver.silo.repository.SavedServerValidator
import org.siloserver.silo.repository.WatchTogetherRepository
import org.siloserver.silo.android.ui.screens.people.PersonDetailScreen
import org.siloserver.silo.android.ui.screens.people.PersonDetailViewModel
import org.siloserver.silo.android.ui.screens.notifications.InboxScreen
import org.siloserver.silo.android.ui.screens.personal.FavoritesScreen
import org.siloserver.silo.android.ui.screens.personal.HistoryScreen
import org.siloserver.silo.android.ui.screens.personal.PersonalListsScreen
import org.siloserver.silo.android.ui.screens.personal.WatchlistScreen
import org.siloserver.silo.android.ui.screens.player.MobilePlayerRouteTarget
import org.siloserver.silo.android.ui.screens.player.PlaySource
import org.siloserver.silo.android.ui.screens.player.PlayerScreen
import org.siloserver.silo.android.ui.screens.player.PlayerViewModel
import org.siloserver.silo.android.ui.screens.profiles.CreateProfileScreen
import org.siloserver.silo.android.ui.screens.profiles.EditProfileScreen
import org.siloserver.silo.android.ui.screens.profiles.ProfileSelectionScreen
import org.siloserver.silo.android.ui.screens.profiles.toProfile
import org.siloserver.silo.model.profile.householdPrimary
import org.siloserver.silo.viewmodel.MenuAddProfileSession
import org.siloserver.silo.android.ui.screens.requests.MyRequestsScreen
import org.siloserver.silo.android.ui.screens.requests.RequestDiscoverRowScreen
import org.siloserver.silo.android.ui.screens.requests.RequestDetailScreen
import org.siloserver.silo.android.ui.screens.requests.RequestsScreen
import org.siloserver.silo.android.ui.screens.search.MobileSearchMediaType
import org.siloserver.silo.android.ui.screens.search.SearchScreen
import org.siloserver.silo.android.ui.screens.search.SearchViewModel
import org.siloserver.silo.android.ui.screens.servers.AccountDetailScreen
import org.siloserver.silo.android.ui.screens.servers.AccountsScreen
import org.siloserver.silo.android.ui.screens.servers.ChangeAccountScreen
import org.siloserver.silo.android.ui.screens.servers.ServerSwitchDestination
import org.siloserver.silo.android.ui.screens.settings.SettingsAccountServerScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsAcknowledgementsScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsDownloadsScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsExternalSignInScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsGeneralRoute
import org.siloserver.silo.android.ui.screens.settings.SettingsInterfaceScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsNotificationsScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsPlaybackAdvancedScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsPlaybackScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsProfileSelectionScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsSubtitlesScreen
import org.siloserver.silo.android.ui.screens.settings.SettingsSupportAboutScreen
import org.siloserver.silo.android.ui.screens.settings.diagnostics.DiagnosticsPromptDialog
import org.siloserver.silo.common.diagnostics.DiagnosticsLifecycleLogger
import org.siloserver.silo.android.ui.screens.settings.diagnostics.DiagnosticsReportScreen
import org.siloserver.silo.android.ui.screens.settings.diagnostics.DiagnosticsSettingsScreen
import org.siloserver.silo.android.ui.screens.settings.diagnostics.DiagnosticsViewModel
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.common.cards.ProvideCardPresentation
import org.siloserver.silo.common.cards.ProvideEpisodeSpoilerPrefs
import org.siloserver.silo.common.settings.AdvisoryAgeStore
import org.siloserver.silo.common.settings.ProvideAdvisoryAge
import org.siloserver.silo.common.settings.ProvideTitleArt
import org.siloserver.silo.common.settings.TitleArtStore
import org.siloserver.silo.common.overlays.ProvideCardOverlays
import org.siloserver.silo.common.player.video.VideoPlayerRouteArgs
import org.siloserver.silo.common.settings.CardPresentationStore
import org.siloserver.silo.common.settings.OverlayPrefsStore
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.unlessSwitched
import org.siloserver.silo.repository.ProfilePromptAction
import org.siloserver.silo.repository.ProfileVerificationRecovery
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * Detail identity actually on screen, which a series redirect can move away
 * from the route's own `contentId` argument.
 */
private const val DisplayedDetailContentIdKey = "displayedDetailContentId"

private fun NavBackStackEntry.displayedDetailContentId(): String? =
    savedStateHandle.get<String>(DisplayedDetailContentIdKey) ?: arguments?.getString("contentId")

/** Set on a picker opened by the switcher's Manage profiles, until manage mode starts. */
private const val StartsManagingKey = "startsManaging"

/** Set on a sign-in page opened for a saved account that the server turned down: whose it is. */
private const val SignInAgainAccountKey = "signInAgainAccount"

/** Set on a sign-in page opened to add an account beside the open one. */
private const val AddsAccountKey = "addsAccount"

/** Set on a detail entry that a title's "More like this" rail opened. */
private const val OpenedFromRelatedRailKey = "openedFromRelatedRail"

/** The [NewServerSignIn] of a sign-in or first-admin form that followed connecting to a server in server setup. */
private const val NewServerKey = "newServer"

/** The profile picker and its screens, where a prompt has nothing to add. */
private val ProfilePromptPickerRoutes: Set<String> = setOf(
    Route.ProfileSelection.route,
    Route.CreateProfile.route,
    Route.EditProfile.ROUTE,
)

/**
 * Whether a return that asks who's watching, while no profile is open, puts a
 * fresh picker in place of [route]: manage mode and the profile forms act with
 * the primary profile's rights, which the person who left had unlocked. The
 * plain picker and the other screens stay.
 */
private fun returnShowsFreshPicker(route: String?, managing: Boolean): Boolean = when (route) {
    Route.CreateProfile.route, Route.EditProfile.ROUTE -> true
    Route.ProfileSelection.route -> managing
    else -> false
}

/**
 * Destinations a profile-verification prompt waits behind: playback and reading
 * keep going on the session they started with, and the sign-in and server
 * screens have no profile in use.
 */
private val ProfilePromptDeferredRoutes: Set<String> = setOf(
    Route.Player.ROUTE,
    Route.AudiobookPlayer.ROUTE,
    Route.BookReader.ROUTE,
    Route.SiloCastRemote.route,
    Route.Login.route,
    Route.ServerSetup.route,
    Route.ServerSetupPrefilled.ROUTE,
    Route.ServerList.route,
    Route.AccountDetail.ROUTE,
    Route.ChangeAccount.ROUTE,
    Route.Setup.route,
    Route.Signup.route,
    Route.ForgotPassword.ROUTE,
    Route.ServerRecovery.ROUTE,
    Route.PairDevice.ROUTE,
    Route.InviteClaim.ROUTE,
    Route.PasswordChange.route,
)

/**
 * Destinations that end a running audiobook session when they open. The video
 * player takes over the one playback engine; the sign-in chain and Who's
 * Watching leave the signed-in profile the book was playing for. Server,
 * account and profile switches that skip these screens end the session
 * through [AudiobookSessionViewModel]'s identity check instead.
 */
private val AudiobookSessionEndingRoutes: Set<String> = setOf(
    Route.Player.ROUTE,
    Route.Login.route,
    Route.ServerSetup.route,
    Route.ServerSetupPrefilled.ROUTE,
    Route.Setup.route,
    Route.Signup.route,
    Route.ForgotPassword.ROUTE,
    Route.ServerRecovery.ROUTE,
    Route.ProfileSelection.route,
    Route.PasswordChange.route,
)

/** Page-to-page cross-fade duration (ms). Snappier than Compose Nav's 700ms default. */
private const val PageFadeDurationMs = 200

/** Both ends of this navigation are pages of the tab bar. */
private fun AnimatedContentTransitionScope<NavBackStackEntry>.switchesTabs(): Boolean =
    listOf(initialState, targetState).all { entry -> entry.destination.route?.let(::tabForRoute) != null }

/** Screens that show no profile: sign-in, server setup, and the profile picker itself. */
private val ProfileFreeRoutes: Set<String> get() =
    MarqueeRoutes + ProfilePromptPickerRoutes + Route.ServerList.route + Route.AccountDetail.ROUTE

/** Start routes MainActivity chooses only while the active account has a session. */
private val SignedInStartRoutes = setOf(
    Route.Home.route,
    Route.OnboardingTour.route,
    Route.ProfileSelection.route,
    Route.Downloads.route,
)

/**
 * The route to put in place of the screens Android restored over
 * [startDestination], the one this launch chose; null while they may stay.
 *
 * A launch can close the previous profile, find its session ended, or find
 * that the server can't be used. The restored screens know nothing of that:
 * they would show the previous profile's page with nobody chosen, and hide
 * the page that says what is wrong.
 *
 * @param restoredRoute the screen on top, [isStartDestination] when it is the
 *   very page about the server that [startDestination] is.
 * @param tabBeneath a tab's screens are somewhere in the stack.
 */
internal fun routeOverRestoredScreens(
    startDestination: String,
    restoredRoute: String?,
    isStartDestination: Boolean,
    tabBeneath: Boolean,
    hasSession: Boolean,
    hasProfile: Boolean,
): String? {
    val showsProfile = restoredRoute != null && restoredRoute !in ProfileFreeRoutes
    val replaces = when (startDestination) {
        Route.ProfileSelection.route -> hasSession && !hasProfile && (showsProfile || tabBeneath)
        // With the session gone, a sign-in someone was in the middle of stays.
        Route.ChangeAccount.ROUTE -> if (hasSession) !hasProfile && (showsProfile || tabBeneath) else showsProfile
        Route.Login.route -> !hasSession && showsProfile
        else -> startDestination.startsWith(Route.ServerRecovery.PREFIX) && !isStartDestination
    }
    return if (replaces) navigableStartRoute(startDestination) else null
}

/** Change Account's start route is a pattern, which can't be navigated to. */
private fun navigableStartRoute(startRoute: String): String =
    if (startRoute == Route.ChangeAccount.ROUTE) Route.ChangeAccount().route else startRoute

/** This is the page about a saved server that [route] opens. */
private fun NavBackStackEntry.showsServerRecovery(route: String): Boolean =
    destination.route == Route.ServerRecovery.ROUTE && Route.ServerRecovery.of(arguments).route == route

internal class PlayerTargetProviderRegistration(
    val backStackEntryId: String,
    val target: () -> MobilePlayerRouteTarget?,
)

internal fun currentPlayerTargetOrNull(
    currentBackStackEntryId: String?,
    registration: PlayerTargetProviderRegistration?,
): MobilePlayerRouteTarget? {
    if (currentBackStackEntryId == null || registration?.backStackEntryId != currentBackStackEntryId) {
        return null
    }
    return registration.target()
}

/** First-run routes, drawn transparent over the shared [MarqueeBackdrop]. */
private val MarqueeRoutes = setOf(
    Route.ServerSetup.route,
    Route.ServerSetupPrefilled.ROUTE,
    Route.Login.route,
    Route.Setup.route,
    Route.Signup.route,
    Route.ForgotPassword.ROUTE,
    Route.ServerRecovery.ROUTE,
    Route.InviteClaim.ROUTE,
    Route.ProfileSelection.route,
    Route.ChangeAccount.ROUTE,
    Route.PasswordChange.route,
)

/** Every [detailPage]. Opaque, so the page below can show whole while one of these moves. */
private val DetailPageRoutes = setOf(
    Route.AccountDetail.ROUTE,
    Route.RequestDetail.ROUTE,
    Route.CollectionDetail.ROUTE,
    Route.BoxSet.ROUTE,
    Route.ItemDetail.ROUTE,
    Route.PersonDetail.ROUTE,
)

private fun AnimatedContentTransitionScope<NavBackStackEntry>.leavesDetailPage(): Boolean =
    initialState.destination.route in DetailPageRoutes

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun AppNavigation(
    navController: NavHostController = rememberNavController(),
    startDestination: String = Route.Login.route,
    /** What this launch learned about its server. Null until then, and when Android only recreated the screen. */
    serverCheck: SavedServerCheck? = null,
    /** Where a launch would open now, once a server that couldn't be used works again. */
    resolveLaunchRoute: suspend () -> String = { startDestination },
    pendingExternalRoute: ExternalRouteRequest? = null,
    onExternalRouteConsumed: (ExternalRouteRequest) -> Unit = {},
    /**
     * Re-queues [route] as a pending external request. Used when an action
     * inside a destination is about to send the user through authentication,
     * which clears the back stack and would otherwise lose that destination.
     */
    onRequeueExternalRoute: (String) -> Unit = {},
) {
    val tokenManager: TokenManager = koinInject()
    val serverRegistry: org.siloserver.silo.network.ServerRegistry = koinInject()
    val authRepository: org.siloserver.silo.repository.AuthRepository = koinInject()
    val savedServerValidator: SavedServerValidator = koinInject()
    val overlayPrefsStore: OverlayPrefsStore = koinInject()
    val activeProfileStore: ActiveProfileStore = koinInject()
    val cardPresentationStore: CardPresentationStore = koinInject()
    val episodeSpoilerStore: org.siloserver.silo.common.settings.EpisodeSpoilerStore = koinInject()
    val seekIntervalStore: org.siloserver.silo.common.settings.SeekIntervalStore = koinInject()
    val titleArtStore: TitleArtStore = koinInject()
    val advisoryAgeStore: AdvisoryAgeStore = koinInject()
    val signOutTeardown: org.siloserver.silo.android.auth.SignOutTeardown = koinInject()
    val nativeSignInCoordinator: org.siloserver.silo.android.auth.NativeSignInCoordinator = koinInject()
    val profileSwitchTeardown: org.siloserver.silo.android.auth.ProfileSwitchTeardown = koinInject()
    val siloCastController: SiloCastController = koinInject()
    val siloCastContext = LocalContext.current
    val siloCastLifecycle = LocalLifecycleOwner.current.lifecycle
    // App-wide so the notice shows with only the mini bar up, too. Only while
    // Silo is on screen: the TV also ends sessions nobody is watching (an idle
    // profile hand-back), and the toast must not land over another app.
    LaunchedEffect(siloCastController, siloCastLifecycle) {
        siloCastLifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            siloCastController.endedByTv.collect { notice ->
                Toast.makeText(siloCastContext, notice.resolve(siloCastContext.resources), Toast.LENGTH_SHORT).show()
            }
        }
    }
    // Activity-scoped: the audiobook session outlives its player route, so a
    // minimized book keeps playing under the mini player.
    val audiobookSession: AudiobookSessionViewModel = koinViewModel()
    // Lives as long as the nav host, so work started from a destination that is
    // popped in the same gesture (re-hydrating after a profile switch) is not
    // cancelled with that destination's own scope.
    val navScope = rememberCoroutineScope()
    val profileSwitching by profileSwitchTeardown.switching.collectAsState()
    // Every way to the open account's picker (Settings' Switch Profile, the
    // switcher's Manage profiles, a profile just created) runs here, so leaving
    // a tab while settings are pushed cannot cancel the switch; the teardown
    // ignores a repeat request while one is in flight. The switch closes the
    // profile, so none of its screens stay below the picker: Back there leaves
    // the app, as when the picker is the first screen.
    fun openPicker(startsManaging: Boolean) {
        navScope.launch {
            profileSwitchTeardown.switchProfile(endPlayback = { audiobookSession.stop()?.join() }) {
                navController.navigate(Route.ProfileSelection.route) {
                    popUpTo(0) { inclusive = true }
                }
                if (startsManaging) navController.currentBackStackEntry?.savedStateHandle?.set(StartsManagingKey, true)
            }
        }
    }
    val switchProfile: () -> Unit = remember(navController, profileSwitchTeardown) { { openPicker(startsManaging = false) } }
    val profileCover = remember { ProfileOpeningCover() }
    // The back stack entry the switcher was opened over. It belongs to the
    // profile whose screen that is, so any other screen closes it.
    var switcherOpenOver by rememberSaveable { mutableStateOf<String?>(null) }
    // The account open then. An account switch can fail after it has moved.
    var switcherAccount by rememberSaveable { mutableStateOf<Pair<String?, String?>?>(null) }
    // The switcher is changing profile or account: links and remote playback wait for the outcome.
    var switcherBusy by remember { mutableStateOf(false) }
    val openSwitcher: () -> Unit = remember(navController) {
        {
            switcherAccount = serverRegistry.activeServerId.value to serverRegistry.activeAccountId.value
            switcherOpenOver = navController.currentBackStackEntry?.id
        }
    }
    val switchTab = rememberTabSwitch(navController) {
        serverRegistry.activeEntry.value?.let { Triple(it.id, it.accountId, it.profileId) }
    }
    val diagnosticsViewModel = koinViewModel<DiagnosticsViewModel>()
    val diagnosticsState by diagnosticsViewModel.state.collectAsState()
    var activePlayerTargetProvider by remember {
        mutableStateOf<PlayerTargetProviderRegistration?>(null)
    }
    val watchTogetherRepository: WatchTogetherRepository = koinInject()
    val watchPartyHandoff: WatchPartyHandoff = koinInject()
    // D5: an external link that starts solo playback asks to leave a party first.
    val externalSoloGuard = rememberWatchPartySoloGuard()

    // The party player loads from the room itself; the route's content
    // arguments are placeholders only. There is one party player at a time:
    // when this room's player is already in the back stack, return to it; it
    // follows the room's selection on its own.
    fun openPartyPlayer(room: RoomSnapshot, replacing: String?) {
        val topPlayer = runCatching { navController.getBackStackEntry(Route.Player.ROUTE) }.getOrNull()
        if (topPlayer?.arguments?.getString("roomId") == room.roomId) {
            navController.popBackStack(Route.Player.ROUTE, inclusive = false)
            return
        }
        navController.navigate(
            Route.Player(
                contentId = room.selectedContentId?.takeIf { it.isNotBlank() } ?: PARTY_PLAYER_PLACEHOLDER_ID,
                fileId = room.selectedFileId,
                libraryId = room.selectedLibraryId,
                roomId = room.roomId,
            ).route,
        ) {
            if (replacing != null) popUpTo(replacing) { inclusive = true }
        }
    }

    // Back to the hub below, or replace [replacing] with a new hub.
    fun openPartyHub(replacing: String) {
        if (!navController.popBackStack(Route.WatchPartyHub.ROUTE, inclusive = false)) {
            navController.navigate(Route.WatchPartyHub().route) {
                popUpTo(replacing) { inclusive = true }
            }
        }
    }

    DisposableEffect(siloCastController) {
        siloCastController.startBrowsing()
        onDispose { siloCastController.stopBrowsing() }
    }
    SiloCastLaunchHaptics(siloCastController)

    // Compose offers a form's marked fields for saving once they leave the
    // screen, and an invitation link or an expired session can close a form the
    // server hasn't accepted. Drop what was typed on every navigation: a form
    // whose password was accepted has made its offer before it navigates.
    val autofill = LocalAutofillManager.current
    DisposableEffect(navController, autofill) {
        // Adding a listener reports the screen already showing, which isn't a navigation.
        var listening = false
        val listener = NavController.OnDestinationChangedListener { _, _, _ -> if (listening) autofill?.cancel() }
        navController.addOnDestinationChangedListener(listener)
        listening = true
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }

    // Graceful handling of server-side session invalidation (refresh 401'd).
    // The TokenManager has already wiped the active account's tokens (the
    // account stays, needing to sign in again) by the time this fires: Change
    // Account while another account has a session, so the expired one shows
    // "Sign in again" beside it; otherwise Login for the same account.
    LaunchedEffect(Unit) {
        tokenManager.sessionEnds(startedSignedIn = startDestination in SignedInStartRoutes).collect {
            // Someone adding a server can be on its pages by the time this is
            // known. They have nothing to do with the session that ended.
            val route = serverRegistry.unlessSwitched {
                when {
                    serverRegistry.hasOtherSession() -> Route.ChangeAccount().route
                    // A server that was reset refuses every session, and signing
                    // in again can't work on it: say what is wrong instead.
                    else -> savedServerValidator.quickRecovery()?.let { Route.ServerRecovery(it).route } ?: Route.Login.route
                }
            } ?: return@collect
            navController.navigate(route) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    // Same per-profile teardown as Switch Profile. Call it after leaving the
    // shell, so the shell does not repaint first.
    fun clearProfileCaches() {
        overlayPrefsStore.clear()
        activeProfileStore.reset()
        cardPresentationStore.clear()
        seekIntervalStore.clear()
        episodeSpoilerStore.clear()
        titleArtStore.clear()
        advisoryAgeStore.clear()
    }

    // The server stopped accepting the active profile's PIN proof (an admin
    // changed the account's access). The recovery has already cleared the
    // stale profile selection, but not the sign-in; send the user to the
    // profile picker to choose a profile and enter its PIN again. Playback and
    // the sign-in screens are not interrupted: the prompt waits until the user
    // leaves them (or a remote-playback overlay ends), and is dropped after a
    // sign-out, a server switch, or a profile pick.
    val profileVerificationRecovery: ProfileVerificationRecovery = koinInject()
    LaunchedEffect(Unit) {
        // promptChecks re-emits when a remote-playback overlay ends, so a
        // prompt deferred behind it does not wait for the next navigation.
        kotlinx.coroutines.flow.combine(
            profileVerificationRecovery.promptChecks,
            navController.currentBackStackEntryFlow,
        ) { prompt, entry -> prompt to entry.destination.route }
            .collect { (prompt, route) ->
                if (prompt == null) return@collect
                when (
                    profileVerificationRecovery.actionFor(
                        prompt = prompt,
                        currentRoute = route,
                        deferRoutes = ProfilePromptDeferredRoutes,
                        pickerRoutes = ProfilePromptPickerRoutes,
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
                        navController.navigate(Route.ProfileSelection.route) {
                            popUpTo(0) { inclusive = true }
                            launchSingleTop = true
                        }
                        clearProfileCaches()
                    }
                }
            }
    }

    // The server can turn Requests off while a Requests screen is open (seen
    // when the app returns to the foreground, or when it refuses a requests
    // call). Leave the Requests screens for whatever opened them, as the TV
    // shell does. A screen opened from Requests (an item detail) stays; Back
    // into Requests then closes it here.
    val requestsFeatureStore: org.siloserver.silo.model.feature.RequestsFeatureStore = koinInject()
    LaunchedEffect(navController, requestsFeatureStore) {
        kotlinx.coroutines.flow.combine(
            requestsFeatureStore.isKnownUnavailable,
            navController.currentBackStackEntryFlow,
        ) { _, entry -> entry }.collect { entry ->
            val leave = shouldLeaveRequests(
                currentRoute = entry.destination.route,
                requestsKnownUnavailable = requestsFeatureStore.isKnownUnavailable.value,
            )
            if (!leave || navController.currentBackStackEntry != entry) return@collect
            // Pop the run of Requests screens on top one at a time; public
            // NavController calls only (currentBackStack is restricted API).
            while (isRequestsRoute(navController.currentBackStackEntry?.destination?.route) &&
                navController.previousBackStackEntry != null
            ) {
                if (!navController.popBackStack()) break
            }
            if (isRequestsRoute(navController.currentBackStackEntry?.destination?.route)) {
                navController.navigate(Tab.Home.route) {
                    popUpTo(0) { inclusive = true }
                    launchSingleTop = true
                }
            }
        }
    }

    // Android can restore Silo's previous back stack over the start route
    // MainActivity chose: after its process was killed in the background.
    // First settle which of the two stays, then what the launch still learns.
    val currentServerCheck by rememberUpdatedState(serverCheck)
    val profileAwayTracker: ProfileAwayTracker = koinInject()
    val externalRoute by rememberUpdatedState(pendingExternalRoute)
    LaunchedEffect(navController) {
        fun replaceAll(route: String) = navController.navigate(route) {
            popUpTo(0) { inclusive = true }
            launchSingleTop = true
        }
        suspend fun replaceIfOutdated(shown: NavBackStackEntry) {
            val route = routeOverRestoredScreens(
                startDestination = startDestination,
                restoredRoute = shown.destination.route,
                isStartDestination = shown.showsServerRecovery(startDestination),
                // Look beneath the top too: Manage Servers over Home would
                // otherwise let Back reach Home with no profile chosen, and every
                // stack of profile screens has a tab at its root.
                tabBeneath = Tab.entries.any { tab -> runCatching { navController.getBackStackEntry(tab.route) }.isSuccess },
                hasSession = !tokenManager.getAccessToken().isNullOrBlank(),
                hasProfile = !tokenManager.getProfileId().isNullOrBlank(),
            ) ?: return
            replaceAll(route)
        }
        replaceIfOutdated(navController.currentBackStackEntryFlow.first())
        // Then keep looking, beside the wait for the server check, which may never
        // end. A move to another account closes its profile in the
        // same save, and the step that would have opened the picker can be
        // cancelled while the server is still being checked. Ask who's watching
        // instead of leaving a profile's screens up with none open. Leave the
        // screen to a flow that chooses it itself: a notification opening its own
        // profile, Profile Selection, "Sign out & remove server", the switcher
        // while it is open, Switch Profile, and the PIN prompt above, which waits
        // behind playback and reading.
        launch {
            merge(
                navController.currentBackStackEntryFlow,
                serverRegistry.activeAccount,
                snapshotFlow { externalRoute to switcherOpenOver },
                profileSwitchTeardown.switching,
                profileAwayTracker.selectionRequired,
                signOutTeardown.removingServer,
                // Also looks again when a cast ends: until then its profile is the open one.
                profileVerificationRecovery.promptChecks,
            ).collect {
                if (tokenManager.getAccessToken().isNullOrBlank() || !tokenManager.getProfileId().isNullOrBlank()) {
                    return@collect
                }
                val opensOwnProfile = (externalRoute?.scope as? ExternalRouteScope.Identity)?.switchesToTile == true
                val chosenElsewhere = opensOwnProfile || profileAwayTracker.selectionRequired.value ||
                    signOutTeardown.removingServer.value || profileVerificationRecovery.pending.value != null ||
                    profileSwitchTeardown.switching.value ||
                    (switcherOpenOver != null && switcherOpenOver == navController.currentBackStackEntry?.id)
                val signedIn = serverRegistry.activeAccount.value?.needsSignIn == false
                val route = navController.currentBackStackEntry?.destination?.route
                if (chosenElsewhere || !signedIn || route == null ||
                    route in ProfileFreeRoutes || route in ProfilePromptDeferredRoutes
                ) {
                    return@collect
                }
                navController.navigate(Route.ProfileSelection.route) {
                    popUpTo(0) { inclusive = true }
                    launchSingleTop = true
                }
                clearProfileCaches()
            }
        }
        if (startDestination == Route.Login.route || startDestination == Route.ChangeAccount.ROUTE) {
            // A sign-in that stayed can still have the profile's screens
            // beneath it. Back must not reach them without their session.
            launch {
                replaceIfOutdated(navController.currentBackStackEntryFlow.first { it.destination.route !in ProfileFreeRoutes })
            }
        }
        // A restored page about the server says what was wrong last time.
        val oldWarning = runCatching { navController.getBackStackEntry(Route.ServerRecovery.ROUTE).id }.getOrNull()
            ?.takeUnless { startDestination.startsWith(Route.ServerRecovery.PREFIX) }
        val check = snapshotFlow { currentServerCheck }.filterNotNull().first()
        if (check is SavedServerCheck.Recovery) {
            // Someone who has already moved on from the launch's first screen
            // stays where they are. The tour's gate goes on to Home by itself.
            val showing = navController.currentBackStackEntry ?: return@LaunchedEffect
            val onLaunchScreen = showing.destination.route == startDestination || showing.id == oldWarning ||
                (startDestination == Route.OnboardingTour.route && showing.destination.route == Route.Home.route)
            if (onLaunchScreen) replaceAll(Route.ServerRecovery(check).route)
        } else if (oldWarning != null) {
            // At once, or when Back leads to it from Manage servers. By then
            // [startDestination] can be out of date, as after a long time away.
            navController.currentBackStackEntryFlow.collectLatest { showing ->
                if (showing.id == oldWarning) replaceAll(navigableStartRoute(resolveLaunchRoute()))
            }
        }
    }

    // Profile Selection's return rule (silo-apple `applyProfileReturnPolicy`):
    // when Silo comes back from the background and the setting asks, Who's
    // Watching replaces whatever was on screen; with several accounts saved,
    // Change Account does. Playback that kept going in the background never
    // raises the request (see ProfileAwayTracker).
    val profileLaunchPreferences: ProfileLaunchPreferences = koinInject()
    val activeProfileReset: ActiveProfileReset = koinInject()
    val profileRepository: org.siloserver.silo.repository.ProfileRepository = koinInject()
    val downloadStorage: DownloadStorage = koinInject()
    val reachabilityMonitor: ServerReachabilityMonitor = koinInject()

    /** The open profile has downloads here, and its server can't be used: a launch opens on them then. */
    suspend fun hasDownloadsWithoutServer(): Boolean {
        val server = serverRegistry.activeEntry.value
        val profileId = tokenManager.getProfileId()
        return withContext(Dispatchers.IO) {
            hasLocalDownloadsForScope(downloadStorage, server?.id, server?.accountId, profileId) &&
                !reachabilityMonitor.retryNow().canUseServer
        }
    }

    LaunchedEffect(profileAwayTracker) {
        kotlinx.coroutines.flow.combine(
            profileAwayTracker.selectionRequired,
            navController.currentBackStackEntryFlow,
        ) { required, entry -> required to entry.destination.route }.collect { (required, route) ->
            if (!required) return@collect
            // The server can't open the picker either. The interval stays
            // recorded, and the launch route it goes on to asks.
            if (route == Route.ServerRecovery.ROUTE) {
                profileAwayTracker.onSelectionHandled()
                return@collect
            }
            // Nothing to replace when signed out, or when no profile is in
            // use and none of its screens are showing (already choosing a
            // profile, or adding a server).
            val profileId = tokenManager.getProfileId()
            if (route == null ||
                tokenManager.getAccessToken().isNullOrBlank() ||
                (profileId.isNullOrBlank() && route in ProfileFreeRoutes)
            ) {
                // Whoever left may have unlocked Manage Profiles, though.
                val management = profileRepository.householdManagement
                val showsFreshPicker = returnShowsFreshPicker(route, managing = management.isActive.value)
                management.end()
                if (showsFreshPicker) {
                    navController.navigate(Route.ProfileSelection.route) { popUpTo(0) { inclusive = true } }
                    navController.awaitReplacedScreensGone()
                }
                profileAwayTracker.onSelectionHandled()
                return@collect
            }
            // Adding an account while this one is open: a browser sign-in
            // leaves Silo and must come back to the sign-in screen. The away
            // interval stays recorded, and leaving sign-in asks. The live
            // destination, as [route] can still be sign-in just after leaving.
            val showing = navController.currentDestination?.route
            if (showing == Route.Login.route || showing == Route.Signup.route || showing == Route.ForgotPassword.ROUTE) {
                profileAwayTracker.onSelectionHandled()
                return@collect
            }
            val offlineWithDownloads = hasDownloadsWithoutServer()
            // Re-check after the wait, as silo-apple's return policy does.
            val action = profileLaunchAction(
                // With one account saved, one tile with no PIN never asks
                // (multi-account spec §4.2).
                prompt = profileSelectionPrompt(
                    selectionRequired = profileLaunchPreferences.requiresSelectionAfterBackground(),
                    savedAccounts = serverRegistry.accounts.value.size,
                    onlyProfileNeedsNoChoice = serverRegistry.hasSingleOpenTile(),
                ),
                startsOfflineOnDownloads = offlineWithDownloads,
            )
            if (action != ProfileLaunchAction.AskWhoIsWatching && action != ProfileLaunchAction.AskWhichAccount) {
                if (action == ProfileLaunchAction.KeepProfileOffline) {
                    navController.closeProfileManagement(profileRepository.householdManagement)
                }
                profileAwayTracker.onSelectionHandled()
                return@collect
            }
            // Closes the PIN prompt the menu's Add Profile may have open, too.
            profileRepository.householdManagement.end()
            // Leave the profile's screens before clearing its state, as
            // Switch Profile does. The reset pushes pending device-setting
            // writes under this profile before it drops it. Several accounts
            // are saved: Change Account asks whose account first.
            val target = if (action == ProfileLaunchAction.AskWhichAccount) {
                Route.ChangeAccount().route
            } else {
                Route.ProfileSelection.route
            }
            navController.navigate(target) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
            activeProfileReset.clearActiveProfile()
            // MainActivity covers the screen while the request is up; lift
            // it once the previous profile's screens have faded out.
            navController.awaitReplacedScreensGone()
            profileAwayTracker.onSelectionHandled()
        }
    }

    // The offline exception above keeps a profile for its downloads while the
    // server cannot be reached, with the away interval still recorded. Ask
    // once the server answers again, without waiting for the next return.
    // Playback and reading keep going until the user leaves them, as the
    // profile-verification prompt waits.
    LaunchedEffect(reachabilityMonitor) {
        kotlinx.coroutines.flow.combine(
            reachabilityMonitor.state.map { it.status == ServerReachabilityStatus.Reachable }.distinctUntilChanged(),
            navController.currentBackStackEntryFlow,
        ) { reachable, entry -> reachable to entry.destination.route }.collect { (reachable, route) ->
            if (!reachable || route == null || route in ProfilePromptDeferredRoutes || route in ProfileFreeRoutes) {
                return@collect
            }
            // In use with a profile, a recorded interval that requires
            // selection is only left behind by that exception: every other
            // path ends the interval or asks.
            if (profileAwayTracker.selectionRequired.value ||
                !profileLaunchPreferences.requiresSelectionAfterBackground() ||
                tokenManager.getProfileId().isNullOrBlank()
            ) {
                return@collect
            }
            profileAwayTracker.requestSelection()
        }
    }

    fun navigateExternalRoute(route: String) {
        // An external link to a TAB (silo://downloads) must switch tabs,
        // not push a second copy of that tab. A duplicate tab entry also
        // makes the tab anchor ambiguous: popUpTo(route) resolves to the
        // NEWEST match, so the older anchor entry would survive and Back
        // could loop through a hidden tab.
        if (tabForRoute(route) != null) {
            // Tear the player down BEFORE the tab switch, and without
            // saving it. switchTab saves state so a tab keeps
            // its stack, which is right for a tab — but a saved player
            // entry keeps its ViewModelStore alive, so onCleared never
            // runs and the playback session it owns is never stopped.
            // The save is also keyed to the LOWEST popped destination,
            // so a later clearBackStack on the player route would not
            // even find it. Popping first means the player's teardown
            // runs the ordinary way.
            // ONLY when the player is the current destination. An
            // inclusive pop also removes everything above its target,
            // so a player sitting BELOW other entries — an external
            // item link pushed over it, say — would take those with it
            // and silently discard state the viewer expected back.
            // Leaving that rarer case saved is the pre-existing
            // behaviour; destroying history to fix it is worse.
            if (shouldPopPlayerBeforeExternalTab(
                    navController.currentBackStackEntry?.destination?.route,
                )
            ) {
                navController.popBackStack(
                    route = Route.Player.ROUTE,
                    inclusive = true,
                    saveState = false,
                )
            }
            switchTab(route)
            // The switch brings back the pages left open in the tab; a link names the tab itself.
            navController.popBackStack(route, inclusive = false)
        } else {
            val replaceCurrentPlayer = shouldReplaceCurrentPlayer(
                currentDestinationRoute = navController.currentBackStackEntry
                    ?.destination?.route,
                targetRoute = route,
            )
            // Single-top only when the arguments agree it really is the
            // same screen. AndroidX matches the destination NODE, so an
            // external link to item B while item A's detail is showing
            // reused A's entry and Back skipped A entirely — the same
            // defect this branch fixes for in-app navigation.
            val useSingleTop = navController.currentBackStackEntry?.arguments?.getString("libraryId") == null &&
                shouldLaunchExternalRouteSingleTop(
                    currentDestinationRoute = navController.currentBackStackEntry
                        ?.destination?.route,
                    currentContentId = navController.currentBackStackEntry?.displayedDetailContentId(),
                    targetRoute = route,
                )
            navController.navigate(route) {
                if (replaceCurrentPlayer) {
                    popUpTo(Route.Player.ROUTE) { inclusive = true }
                }
                // Decided from the finite external-route producer set,
                // not punctuation. A route's spelling does not say
                // whether its arguments identify a distinct request.
                launchSingleTop = useSingleTop
            }
        }
    }

    val playerSettingsStore: org.siloserver.silo.common.settings.PlayerSettingsStore = koinInject()

    // The switcher's "Add". Household management acts as the account's primary
    // profile, as the picker's Add does, and asks for its PIN first when it
    // has one (HouseholdReverifyHost shows the prompt). The new-profile form
    // then opens over the screen the switcher was on. With no primary known, the
    // picker opens instead, where Add runs the same steps.
    val addProfileJob = remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val addProfile: () -> Unit = remember(navController, profileRepository, switchProfile) {
        {
            if (addProfileJob.value?.isActive != true) {
                addProfileJob.value = navScope.launch {
                    val primary = serverRegistry.activeAccount.value?.cachedProfiles.orEmpty()
                        .map { it.toProfile() }
                        .householdPrimary()
                    if (primary == null) {
                        switchProfile()
                        return@launch
                    }
                    val scope = profileRepository.captureIdentityScope()
                    if (profileRepository.householdManagement.beginVerified(primary, scope)) {
                        navController.navigate(Route.CreateProfile.route) { launchSingleTop = true }
                    }
                }
            }
        }
    }
    val notificationTileSwitch = remember {
        org.siloserver.silo.android.push.NotificationTileSwitch(
            authRepository, serverRegistry, tokenManager, profileRepository, activeProfileReset, playerSettingsStore,
            profileLaunchPreferences,
        )
    }

    // The server switch's per-profile teardown: the previous identity's active
    // profile must not render under the next one. The overlay, card presentation
    // and seek interval stores have already reset themselves and are loading for
    // the new one; clearing them here would drop that.
    fun clearSwitchedIdentityCaches() {
        activeProfileStore.reset()
    }

    // Side by side: the profile cover waits for all of them.
    suspend fun hydrateProfileStores() = kotlinx.coroutines.coroutineScope {
        launch { overlayPrefsStore.hydrateIfNeeded() }
        launch { cardPresentationStore.hydrateIfNeeded() }
        launch { seekIntervalStore.hydrateIfNeeded() }
        launch { episodeSpoilerStore.hydrateIfNeeded() }
        launch { titleArtStore.hydrateIfNeeded() }
        launch { advisoryAgeStore.hydrateIfNeeded() }
    }

    // Opens the profile just selected. Its picture covers the app until the
    // server has answered for its Home's rows and badges, so the screens of
    // two profiles never mix; a slow server holds it for a few seconds at most.
    suspend fun openHome(profile: Profile?) {
        if (profile != null && profileCover.profile == null) {
            // Home goes in once the cover hides it.
            profileCover.show(profile)
            if (tokenManager.getProfileId() != profile.id || profileAwayTracker.selectionRequired.value) {
                profileCover.hide()
                return
            }
        }
        // The switch dropped the per-profile card and seek-interval caches;
        // re-hydrate for the profile just picked. The providers above the
        // graph only re-run when the profile id itself changes, so re-selecting
        // the SAME profile would otherwise render cleared (default) cards until
        // the next foreground refresh. Idempotent when they already ran.
        val stores = navScope.launch { hydrateProfileStores() }
        val covered = profileCover.profile
        profileCover.expectHome()
        // Route through the tour gate: OnboardingTourScreen checks server-side
        // state and immediately hands off to Home when the profile has already
        // completed or skipped the tour.
        navController.navigate(Route.OnboardingTour.route) {
            popUpTo(0) { inclusive = true }
        }
        withTimeoutOrNull(ProfileOpeningCover.LIMIT_MS) {
            kotlinx.coroutines.flow.merge(
                kotlinx.coroutines.flow.flow {
                    stores.join()
                    profileCover.awaitHome()
                    emit(Unit)
                },
                // Any other screen, such as a picker that asks again, has something to show.
                navController.currentBackStackEntryFlow
                    .filter { it.destination.route != Route.OnboardingTour.route && it.destination.route != Route.Home.route }
                    .map { },
            ).first()
        }
        // Not a later switch's cover: a tour uncovers early and leads to Home.
        if (profileCover.profile === covered) profileCover.hide()
    }

    // A profile chosen in the switcher. The cover goes up before the open
    // profile closes, because closing it resets its cards, and before the
    // switcher does, so the screen below doesn't show in between.
    fun openChosenProfile(choice: ProfileChoice) {
        navScope.launch {
            profileCover.show(choice.profile)
            switcherOpenOver = null
            var timedOut = false
            // Asking who is watching, on a return from the background, wins over a choice made before it.
            val opened = profileSwitchTeardown.openProfile(endPlayback = { audiobookSession.stop()?.join() }) {
                if (profileAwayTracker.selectionRequired.value) return@openProfile false
                // An upload in the open profile's name can hold its identity for minutes.
                val result = withTimeoutOrNull(ProfileOpeningCover.LIMIT_MS) {
                    profileRepository.selectProfile(choice.profile.id, choice.token, choice.scope)
                }
                timedOut = result == null
                result == ProfileCommitResult.Committed || (timedOut && tokenManager.getProfileId() == choice.profile.id)
            }
            when {
                profileAwayTracker.selectionRequired.value -> profileCover.hide()
                opened -> {
                    // A chosen profile ends the away interval, as on the picker. If Silo
                    // was left during the switch, the return still has to ask.
                    if (siloCastLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) profileLaunchPreferences.clearBackgroundedAt()
                    openHome(choice.profile)
                }
                else -> {
                    // The switch didn't happen, or another account or profile opened meanwhile and stays open.
                    profileCover.hide()
                    val message = if (timedOut) CommonR.string.status_errorGeneric else CommonR.string.watchParty_error_profileChanged
                    Toast.makeText(siloCastContext, message, Toast.LENGTH_SHORT).show()
                    hydrateProfileStores()
                }
            }
        }
    }

    // Another account is active now, so nothing below its picker applies.
    fun openPickerAsRoot() {
        navController.navigate(Route.ProfileSelection.route) {
            popUpTo(0) { inclusive = true }
        }
    }

    // Another account (or none) is active now, so nothing below applies;
    // Back from sign-in returns to Change Account.
    fun openAccountSignIn(signIn: String = Route.Login.route) {
        navController.navigate(Route.ChangeAccount().route) {
            popUpTo(0) { inclusive = true }
        }
        navController.navigate(signIn)
    }

    // Another account became active over a profile's screens. They must not
    // come back under it, and neither must a profile it had open: that one
    // asks for its PIN again, as Change Account makes it.
    fun leaveForActiveAccount() {
        navScope.launch {
            if (tokenManager.getAccessToken().isNullOrBlank()) {
                navController.navigate(serverRegistry.routeAfterSignOut()) { popUpTo(0) { inclusive = true } }
            } else {
                profileRepository.clearProfile()
                openPickerAsRoot()
            }
        }
    }

    // Server setup made its server active. The switcher and Settings › Accounts open setup over a profile's screens.
    fun leaveServerSetup(next: String) {
        val overProfile = Tab.entries.any { tab -> runCatching { navController.getBackStackEntry(tab.route) }.isSuccess }
        when {
            !overProfile -> navController.navigate(next) { popUpTo(Route.ServerSetup.route) { inclusive = true } }
            next == Route.ProfileSelection.route -> leaveForActiveAccount()
            else -> openAccountSignIn(next)
        }
    }

    // A fresh Who's watching for the account just signed in to: whatever was
    // open belonged to the account before it, which may have stayed open until
    // now.
    fun showSignedInAccount() {
        clearSwitchedIdentityCaches()
        openPickerAsRoot()
    }

    // The one place for every way the sign-in page can go.
    LaunchedEffect(navController) {
        nativeSignInCoordinator.followSignInPage(navController.signInPageId()) {
            SignInHandoff.skipsSingleProfilePicker = true
            showSignedInAccount()
        }
    }

    /** [open] shows a sign-in on the server just connected to; it keeps what was open [before] server setup. */
    fun openNewServer(before: BeforeServerSetup, open: () -> Unit) {
        open()
        val serverId = serverRegistry.activeServerId.value ?: return
        navController.currentBackStackEntry?.savedStateHandle?.set(NewServerKey, NewServerSignIn(serverId, before))
    }

    // Leaving the sign-in of a server just connected to while another is
    // saved. The screens below were loaded for the account before it, so the
    // app starts again on that account instead of popping back to them.
    val leavingNewServer = remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun leaveNewServer(signIn: NewServerSignIn) {
        if (leavingNewServer.value?.isActive == true) return
        leavingNewServer.value = navScope.launch {
            val target = serverRegistry.leaveNewServer(
                authRepository = authRepository,
                signIn = signIn,
                // Time away during the sign-in counts, as on any return.
                mayReopenProfile = !profileLaunchPreferences.requiresSelectionAfterBackground(),
                clearActiveProfile = activeProfileReset::clearActiveProfile,
            )
            clearSwitchedIdentityCaches()
            navController.navigate(target) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
            if (target == Route.OnboardingTour.route) hydrateProfileStores()
        }
    }
    fun leaveNewServerFrom(entry: NavBackStackEntry): (() -> Unit)? {
        val signIn = entry.newServerSignIn?.takeIf { serverRegistry.entries.value.size > 1 } ?: return null
        return { leaveNewServer(signIn) }
    }

    // Android can also restore such a sign-in after a launch opened the
    // account used before it. The form would then belong to that account's
    // server, so leave it as Back does. A tapped notification opens its own
    // screens instead.
    LaunchedEffect(navController) {
        navController.currentBackStackEntryFlow.first()
        val signIn = listOf(Route.Login.route, Route.Setup.route)
            .firstNotNullOfOrNull { navController.entryOrNull(it)?.newServerSignIn } ?: return@LaunchedEffect
        val opensTile = (pendingExternalRoute?.scope as? ExternalRouteScope.Identity)?.switchesToTile == true
        if (serverRegistry.activeServerId.value != signIn.serverId && !opensTile) leaveNewServer(signIn)
    }

    // Keyed on request identity, not route text, so delivering the same deep
    // link again after Back still restarts the wait. The back-stack flow emits
    // the current entry immediately, covering both "request arrives on Main"
    // and "Main arrives with a request queued". Delivery itself is one-shot.
    LaunchedEffect(pendingExternalRoute?.generation) {
        // A notification opens its tile first; the route then waits below for
        // that tile's screens, and is checked against it as any other.
        val tile = (pendingExternalRoute?.scope as? ExternalRouteScope.Identity)?.takeIf { it.switchesToTile }
        val tileServerId = tile?.serverId
        val tileAccountId = tile?.accountId
        val tileProfileId = tile?.profileId
        if (tileServerId != null && tileAccountId != null && tileProfileId != null) {
            val destination = notificationTileSwitch.switchTo(tileServerId, tileAccountId, tileProfileId)
            if (destination != null) {
                clearSwitchedIdentityCaches()
                navController.navigate(destination) {
                    popUpTo(0) { inclusive = true }
                    launchSingleTop = true
                }
                if (destination == Route.OnboardingTour.route) {
                    navScope.launch { hydrateProfileStores() }
                }
            }
        }
        consumeExternalRouteOnce(
            pendingExternalRoute = pendingExternalRoute,
            // While Profile Selection is replacing the previous profile's
            // screens, those screens are not a place to deliver a link: it
            // would open (or start playing) under the profile being cleared,
            // then be wiped. Wait until the request is handled; Who's
            // Watching then holds the link as it does at launch. The switcher
            // changing profile or account holds it the same way.
            currentDestinationRoutes = kotlinx.coroutines.flow.combine(
                navController.currentBackStackEntryFlow,
                profileAwayTracker.selectionRequired,
                snapshotFlow { switcherBusy || profileCover.profile != null },
            ) { entry, selectionRequired, switching -> entry.destination.route to (selectionRequired || switching) }
                .filter { (_, waits) -> !waits }
                .map { (route, _) -> route },
            isAlreadyAtRoute = { route ->
                navController.isDisplayingExactPlayerRoute(
                    route = route,
                    currentPlayerTarget = currentPlayerTargetOrNull(
                        currentBackStackEntryId = navController.currentBackStackEntry?.id,
                        registration = activePlayerTargetProvider,
                    ),
                )
            },
            navigate = { route ->
                // D5: solo playback from a link asks to leave a party first.
                if (route.startsWith("player/") && !route.contains("roomId=")) {
                    externalSoloGuard.run { navigateExternalRoute(route) }
                } else {
                    navigateExternalRoute(route)
                }
            },
            isStillValidForScope = { scope ->
                // Checked AFTER the wait: the identity can move while a request
                // sits through setup, login and profile selection.
                when (scope) {
                    ExternalRouteScope.Unscoped -> true
                    is ExternalRouteScope.Identity -> {
                        // One snapshot, for the same reason the capture side
                        // takes one: separate getters can tear across a switch
                        // and validate against an identity that never existed.
                        val live = tokenManager.snapshotCurrentScope()
                        scope.matches(
                            serverId = live?.serverId,
                            profileId = live?.profileId,
                            identityGeneration = live?.identityGeneration,
                            accountId = live?.accountId,
                        )
                    }
                }
            },
            onConsumed = onExternalRouteConsumed,
        )
    }

    // Re-read the authenticated profile id whenever the current destination
    // changes (Login → ProfileSelection → Main). This drives card-overlay
    // hydration off the authenticated identity instead of a one-shot at app
    // start, where the user is still on Login and the settings calls 401.
    val currentEntry by navController.currentBackStackEntryAsState()
    LaunchedEffect(currentEntry?.destination?.route) {
        DiagnosticsLifecycleLogger.route(currentEntry?.destination?.route)
    }
    val metadata: ManagementViewModel = koinViewModel()
    val overlaySessionKey by produceState<String?>(
        initialValue = null,
        currentEntry?.destination?.route,
    ) {
        value = tokenManager.getProfileId()
    }

    val remoteDevices: RemoteDevices = koinInject()
    val remoteLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(remoteDevices, remoteLifecycle) {
        remoteLifecycle.whileRemoteAppVisible(remoteDevices.unfinished) { canReceive ->
            remoteDevices.foreground(
                tv = false,
                canOpen = {
                    canReceive() && !switcherBusy && profileCover.profile == null && navController.currentDestination?.route?.let {
                        it !in ProfileFreeRoutes &&
                            it != Route.Player.ROUTE && it != Route.AudiobookPlayer.ROUTE &&
                            it != Route.WatchPartyLobby.ROUTE && it != Route.WatchPartyHub.ROUTE
                        // A member of a party can look at any page without leaving it.
                    } == true && watchTogetherRepository.roomSnapshot.value == null
                },
                open = { start ->
                    navController.navigate(
                        Route.Player(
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
            )
        }
    }
    LaunchedEffect(remoteDevices, siloCastController) {
        remoteDevices.moves.collect(siloCastController::follow)
    }

    ProvideCardOverlays(store = overlayPrefsStore, sessionKey = overlaySessionKey) {
    ProvideCardPresentation(store = cardPresentationStore, sessionKey = overlaySessionKey) {
    ProvideEpisodeSpoilerPrefs(store = episodeSpoilerStore, sessionKey = overlaySessionKey) {
    ProvideTitleArt(store = titleArtStore, sessionKey = overlaySessionKey) {
    ProvideAdvisoryAge(store = advisoryAgeStore, sessionKey = overlaySessionKey) {
    // Shared-element host: lets a tapped poster morph into the item-detail
    // backdrop. The scope is published via CompositionLocal so deep descendants
    // (a poster card, the detail hero) can opt in without threading it through
    // every composable signature in between.
    SharedTransitionLayout(modifier = Modifier.fillMaxSize()) {
    // One hand-off shared by every media source. It also carries the browse
    // deck used by the horizontally paged detail sheet.
    val heroSourceHandoff = remember { HeroSourceHandoff() }
    val tabBarMotion = rememberTabBarMotion()
    val glassContent = rememberHazeState()
    val window = LocalView.current.rootView
    val glassBackdrop = remember(glassContent, window) { GlassBackdrop(glassContent, window) }
    CompositionLocalProvider(
        LocalManagement provides metadata.management,
        LocalSharedTransitionScope provides this,
        LocalHeroSourceHandoff provides heroSourceHandoff,
        LocalProfileSwitcher provides openSwitcher,
        LocalProfileOpeningCover provides profileCover,
        LocalTabSwitch provides switchTab,
        LocalAudiobookSession provides audiobookSession,
        LocalTabBarMotion provides tabBarMotion,
        LocalGlassBackdrop provides glassBackdrop,
        LocalDownloadedContentIds provides rememberDownloadedContentIds(),
    ) {
    // Menus open in their own window over this one, and their glass samples it.
    // It is only captured while a menu is open.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .hazeSource(glassContent)
            // Behind the profile cover the app is gone for TalkBack too.
            .then(if (profileCover.profile != null) Modifier.clearAndSetSemantics {} else Modifier),
    ) {
    // The pages without the bars over them, which the remote bar's glass shows.
    // It can't sample glassContent, which it is drawn in.
    val pageGlass = rememberHazeState()
    Box(modifier = Modifier.fillMaxSize().hazeSource(pageGlass)) {
    // The first-run screens draw over one shared brand-light backdrop that
    // lives outside the destinations, so it keeps moving while they fade.
    AnimatedVisibility(
        visible = currentEntry?.destination?.route in MarqueeRoutes,
        enter = fadeIn(tween(PageFadeDurationMs)),
        exit = fadeOut(tween(PageFadeDurationMs)),
    ) {
        MarqueeBackdrop()
    }
    val detailPull = rememberDetailPullNavigation(navController)
    NavHost(
        navController = navController,
        startDestination = startDestination,
        // Fill the bounded Surface so destinations get a bounded height. Without
        // this the host wraps to content, leaking unbounded height into screens
        // like the reader whose WebView paginates against the viewport height.
        modifier = Modifier.fillMaxSize(),
        // A detail pull already animates the departing page. Keep the source
        // visible underneath it, and use the usual fades for other navigation.
        // Tabs swap at once, as on iOS: each page draws its own glass tab bar,
        // and fading one into the other would make the bar flicker.
        enterTransition = {
            if (switchesTabs()) EnterTransition.None else fadeIn(tween(PageFadeDurationMs))
        },
        exitTransition = {
            if (switchesTabs()) ExitTransition.None else fadeOut(tween(PageFadeDurationMs))
        },
        popEnterTransition = {
            if (switchesTabs() || detailPull?.owns(initialState) == true) EnterTransition.None else fadeIn(tween(PageFadeDurationMs))
        },
        popExitTransition = {
            if (switchesTabs() || detailPull?.owns(initialState) == true) ExitTransition.None else fadeOut(tween(PageFadeDurationMs))
        },
        // The back gesture. Left unset, Navigation shrinks the page to a bare
        // rectangle. A detail page slides off the page below it instead, and
        // other pages keep the usual fades.
        predictivePopEnterTransition = {
            if (switchesTabs() || leavesDetailPage()) EnterTransition.None else fadeIn(tween(PageFadeDurationMs))
        },
        predictivePopExitTransition = { swipeEdge ->
            when {
                switchesTabs() || detailPull?.owns(initialState) == true -> ExitTransition.None
                leavesDetailPage() -> slideOutWithBackSwipe(swipeEdge)
                else -> fadeOut(tween(PageFadeDurationMs))
            }
        },
    ) {
        // Where a server switch or removal leads, from Settings › Accounts
        // or the page for a server that can't be used.
        val onAccountsSwitched: (ServerSwitchDestination) -> Unit = { destination ->
            // Route to whichever screen the new server's stored
            // credentials can support — Home if a token+profile
            // already exist (so the user stays signed in), else
            // ProfileSelection or Login as appropriate.
            val target = when (destination) {
                // Through the tour gate, not straight to Home — the
                // switched-to server's profile may not have seen the
                // tour; the gate short-circuits when it has.
                ServerSwitchDestination.Home -> Route.OnboardingTour.route
                ServerSwitchDestination.ProfileSelection -> Route.ProfileSelection.route
                ServerSwitchDestination.ChangeAccount -> Route.ChangeAccount().route
                ServerSwitchDestination.Login -> Route.Login.route
                ServerSwitchDestination.ServerSetup -> Route.ServerSetup.route
            }
            // Overlays and card presentation are cached per profile on
            // the old server. Drop them so the new server's shell can't
            // render — or write back — the previous identity's values;
            // the providers above re-hydrate for the new session.
            // Parity with the TV shell's server-switch path.
            clearSwitchedIdentityCaches()
            // Not seekIntervalStore.clear() or episodeSpoilerStore.clear():
            // the registry switch has already reset them and started
            // hydrating the new server's profile through their identity
            // flow, and a clear here would discard that load.
            navController.navigate(target) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }

        // ---- Auth flow ----
        composable(Route.ServerSetup.route) {
            // Read before a connect saves a server and makes it active.
            val before = rememberSaveable { serverRegistry.beforeServerSetup(profileOpen = navController.showsOpenProfile()) }
            ServerSetupScreen(
                onNavigateToSetup = { openNewServer(before) { leaveServerSetup(Route.Setup.route) } },
                onNavigateToLogin = { _ -> openNewServer(before) { leaveServerSetup(Route.Login.route) } },
                onNavigateToProfiles = { leaveServerSetup(Route.ProfileSelection.route) },
            )
        }
        composable(
            route = Route.ServerSetupPrefilled.ROUTE,
            arguments = listOf(navArgument("url") { type = NavType.StringType }),
        ) { backStackEntry ->
            val before = rememberSaveable { serverRegistry.beforeServerSetup(profileOpen = navController.showsOpenProfile()) }
            ServerSetupScreen(
                prefillUrl = backStackEntry.arguments?.getString("url"),
                onNavigateToSetup = {
                    openNewServer(before) {
                        navController.navigate(Route.Setup.route) {
                            popUpTo(Route.ServerSetupPrefilled.ROUTE) { inclusive = true }
                        }
                    }
                },
                onNavigateToLogin = { _ ->
                    openNewServer(before) {
                        navController.navigate(Route.Login.route) {
                            popUpTo(Route.ServerSetupPrefilled.ROUTE) { inclusive = true }
                        }
                    }
                },
                onNavigateToProfiles = {
                    navController.navigate(Route.ProfileSelection.route) {
                        popUpTo(Route.ServerSetupPrefilled.ROUTE) { inclusive = true }
                    }
                },
            )
        }
        composable(Route.Login.route) { backStackEntry ->
            LoginScreen(
                addsAccount = backStackEntry.savedStateHandle[AddsAccountKey] ?: false,
                signInAgainAccountId = backStackEntry.savedStateHandle.get<String>(SignInAgainAccountKey),
                onLeaveNewServer = leaveNewServerFrom(backStackEntry),
                onNavigateToSignup = {
                    navController.navigate(Route.Signup.route)
                },
                onForgotPassword = { login, server ->
                    navController.navigate(Route.ForgotPassword(login, server.id, server.url).route) { launchSingleTop = true }
                },
                onNavigateToProfiles = { showSignedInAccount() },
                onChangeServer = {
                    // Back to the screen this sign-in was opened from (Change
                    // Account, server setup); at the root, Change Account
                    // while other accounts or servers are saved, else server
                    // setup.
                    when {
                        navController.previousBackStackEntry != null -> {
                            navController.popBackStack()
                            // Put off while signing in: see the return rule above.
                            if (profileLaunchPreferences.requiresSelectionAfterBackground()) profileAwayTracker.requestSelection()
                        }
                        serverRegistry.hasOtherAccountsOrServers() -> navController.navigate(Route.ChangeAccount().route) {
                            popUpTo(Route.Login.route) { inclusive = true }
                        }
                        else -> navController.navigate(Route.ServerSetup.route) {
                            popUpTo(Route.Login.route) { inclusive = true }
                        }
                    }
                },
            )
        }
        composable(
            route = Route.ServerRecovery.ROUTE,
            arguments = listOf("server", "reason").map { navArgument(it) { type = NavType.StringType } },
        ) { backStackEntry ->
            ServerRecoveryScreen(
                problem = Route.ServerRecovery.of(backStackEntry.arguments).problem,
                // A profile closed for Who's Watching has none until it is chosen again.
                opensOffline = { !tokenManager.getAccessToken().isNullOrBlank() && hasDownloadsWithoutServer() },
                onContinue = {
                    navScope.launch {
                        navController.navigate(navigableStartRoute(resolveLaunchRoute())) {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                },
                onManageServers = { navController.navigate(Route.ServerList.route) { launchSingleTop = true } },
                onChangeAccount = if (serverRegistry.hasOtherSession()) {
                    { navController.navigate(Route.ChangeAccount().route) { launchSingleTop = true } }
                } else {
                    null
                },
                onForgotten = { onAccountsSwitched(it) },
            )
        }
        composable(Route.Setup.route) { backStackEntry ->
            val activity = androidx.activity.compose.LocalActivity.current
            SetupScreen(
                onLeave = { navController.leaveForm(activity) },
                onLeaveNewServer = leaveNewServerFrom(backStackEntry),
                onNavigateToProfiles = {
                    navController.navigate(Route.ProfileSelection.route) {
                        popUpTo(Route.Setup.route) { inclusive = true }
                    }
                },
            )
        }
        composable(Route.Signup.route) {
            SignupScreen(
                onNavigateToLogin = {
                    navController.popBackStack()
                },
                onNavigateToProfiles = {
                    navController.navigate(Route.ProfileSelection.route) {
                        popUpTo(Route.Signup.route) { inclusive = true }
                    }
                },
            )
        }
        composable(
            route = Route.ForgotPassword.ROUTE,
            arguments = listOf("login", "serverId", "serverUrl").map { name ->
                navArgument(name) {
                    type = NavType.StringType
                    defaultValue = ""
                }
            },
        ) { backStackEntry ->
            ForgotPasswordScreen(
                login = backStackEntry.arguments?.getString("login").orEmpty(),
                serverId = backStackEntry.arguments?.getString("serverId").orEmpty(),
                serverUrl = backStackEntry.arguments?.getString("serverUrl").orEmpty(),
                onBackToSignIn = { navController.popBackStack(Route.ForgotPassword.ROUTE, inclusive = true) },
            )
        }
        composable(
            route = Route.InviteClaim.ROUTE,
            arguments = listOf(
                navArgument("server") { type = NavType.StringType },
                navArgument("token") { type = NavType.StringType },
            ),
            deepLinks = listOf(
                navDeepLink { uriPattern = "silo://invite?server={server}&token={token}" },
            ),
        ) { backStackEntry ->
            val server = backStackEntry.arguments?.getString("server").orEmpty()
            val claimToken = backStackEntry.arguments?.getString("token").orEmpty()
            val activity = androidx.activity.compose.LocalActivity.current
            InviteClaimScreen(
                serverUrl = server,
                token = claimToken,
                onLeave = { navController.leaveForm(activity) },
                onNavigateToLogin = {
                    navController.navigate(Route.Login.route) {
                        popUpTo(0) { inclusive = true }
                    }
                },
                onClaimComplete = {
                    navController.navigate(Route.ProfileSelection.route) {
                        popUpTo(0) { inclusive = true }
                    }
                },
            )
        }

        composable(Route.OnboardingTour.route) {
            OnboardingTourScreen(
                onTourShown = profileCover::hide,
                onDone = {
                    navController.navigate(Route.Home.route) {
                        popUpTo(0) { inclusive = true }
                    }
                },
            )
        }

        composable(
            route = Route.PairDevice.ROUTE,
            arguments = listOf(
                navArgument("token") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("code") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("serverOrigin") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("serverId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("serverUrl") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
            // Deliberately NO navDeepLink registrations. While they existed,
            // Navigation matched the Activity's launch Intent itself when the
            // graph was installed and landed Pair Device before any
            // server/token/profile gate had run — the exact bypass
            // MainActivity's pending-route queue exists to prevent. The
            // manifest filter still delivers the Intent; MainActivity parses
            // and queues it.
        ) { backStackEntry ->
            val token = backStackEntry.arguments?.getString("token")
            val code = backStackEntry.arguments?.getString("code")
            val requiredOrigin = backStackEntry.arguments?.getString("serverOrigin")
            val requiredServerId = backStackEntry.arguments?.getString("serverId")
            val linkServerUrl = backStackEntry.arguments?.getString("serverUrl")
            val knownServers by serverRegistry.entries.collectAsState()
            val activeServer by serverRegistry.activeEntry.collectAsState()
            val serverIdentities: org.siloserver.silo.repository.ServerIdentityRepository = koinInject()
            // A `silo://device?server=` link names its server by deployment
            // identity; matching it may need a probe, so it resolves async.
            // Origin-scoped and unscoped links resolve at once, as before.
            val match by produceState<DeviceLoginServerMatch?>(
                initialValue = if (requiredServerId == null) {
                    deviceLoginServerMatch(requiredOrigin, activeServer?.url, knownServers)
                } else {
                    null
                },
                requiredServerId, requiredOrigin, activeServer?.id, knownServers.map { it.id to it.url },
            ) {
                value = if (requiredServerId == null) {
                    deviceLoginServerMatch(requiredOrigin, activeServer?.url, knownServers)
                } else {
                    deviceLoginServerMatchByIdentity(
                        requiredServerId = requiredServerId,
                        linkUrl = linkServerUrl,
                        activeEntry = activeServer,
                        entries = knownServers,
                        identityOf = { entry -> serverIdentities.identityOf(entry) },
                        entriesWithIdentity = serverIdentities::entriesFor,
                    )
                }
            }
            /** This request again, with [pendingCode] as its code: for re-queueing it. */
            fun pairDeviceRoute(pendingCode: String?) = Route.PairDevice(
                token = token,
                code = pendingCode,
                serverOrigin = requiredOrigin,
                serverId = requiredServerId,
                serverUrl = linkServerUrl,
            ).route
            val requeueRoute = pairDeviceRoute(code)
            val pairingScope = rememberCoroutineScope()
            val pairingDone: () -> Unit = {
                if (!navController.popBackStack()) {
                    navController.navigate(Route.Home.route) {
                        popUpTo(0) { inclusive = true }
                    }
                }
            }
            /**
             * Sign in on [serverId]'s server (the active one when null), then
             * come back to [pendingCode]: signing in ends at profile selection,
             * whose popUpTo(0) wipes this destination, so the request is
             * re-queued. Sign-in runs on the active server, so a different
             * server becomes active. Runs in the nav host's scope: it
             * outlives this destination.
             */
            fun signInThenReturn(serverId: String?, pendingCode: String?) {
                navScope.launch {
                    val switchTo = serverId?.takeIf { it != serverRegistry.activeServerId.value }
                    if (switchTo != null) authRepository.switchToServer(switchTo)
                    onRequeueExternalRoute(pairDeviceRoute(pendingCode ?: code))
                    navController.navigate(Route.Login.route) {
                        if (switchTo != null) popUpTo(0) { inclusive = true }
                    }
                }
            }

            /**
             * "Not you? Switch account" (multi-account spec §4.6) when the
             * account can't approve where it is: open another saved account
             * on [serverId]'s server instead of signing out of this one. Its
             * remembered profile is closed, as Change Account does, so a
             * protected one asks for its PIN. [accountId] null is "Add an account":
             * the server becomes active with no account and sign-in follows,
             * its provider asked to offer another account; [startSignIn] (a
             * provider that takes it) has the login screen start that
             * sign-in by itself, as on silo-apple. [signInAgain]: the server
             * turned the account down, so its sign-in page comes first.
             * Either way the request is re-queued and comes back once that
             * account has a profile.
             */
            fun switchAccountThenReturn(
                serverId: String?,
                pendingCode: String?,
                accountId: String?,
                startSignIn: Boolean = false,
                signInAgain: Boolean = false,
            ) {
                navScope.launch {
                    val target = serverId ?: serverRegistry.activeServerId.value ?: return@launch
                    // Settings still waiting to sync go to the account they
                    // were made on, before the switch.
                    signOutTeardown.flushPendingSettings()
                    val destination = openAccountForPairing(
                        serverId = target,
                        accountId = accountId,
                        signInAgain = signInAgain,
                        authRepository = authRepository,
                        serverRegistry = serverRegistry,
                        tokenManager = tokenManager,
                        activeProfileReset = activeProfileReset,
                    ) ?: return@launch
                    clearSwitchedIdentityCaches()
                    if (accountId == null) nativeSignInCoordinator.requestAccountChoice(target, autoStart = startSignIn)
                    onRequeueExternalRoute(pairDeviceRoute(pendingCode ?: code))
                    if (destination == Route.ProfileSelection.route) SignInHandoff.skipsSingleProfilePicker = true
                    navController.navigate(destination) {
                        popUpTo(0) { inclusive = true }
                    }
                    if (signInAgain) navController.currentBackStackEntry?.savedStateHandle?.set(SignInAgainAccountKey, accountId)
                }
            }
            when (val resolved = match) {
                null -> org.siloserver.silo.android.ui.screens.auth.AuthStage {
                    androidx.compose.material3.CircularProgressIndicator(
                        modifier = Modifier.align(androidx.compose.ui.Alignment.Center),
                    )
                }
                is DeviceLoginServerMatch.SwitchRequired -> {
                    val inPlace = resolved.inPlaceApprovalServer(token, code)
                    if (inPlace != null) {
                        // The link's code is approved on the saved server it
                        // names, with that server's own credentials: the phone
                        // stays on its active server (silo-apple parity).
                        DevicePairingScreen(
                            token = null,
                            code = code,
                            serverId = inPlace.id,
                            lockServer = true,
                            onDone = pairingDone,
                            onSignIn = { selectedServerId, typedCode ->
                                signInThenReturn(selectedServerId ?: inPlace.id, typedCode)
                            },
                            onSwitchAccount = { selectedServerId, typedCode, accountId, startSignIn ->
                                switchAccountThenReturn(selectedServerId ?: inPlace.id, typedCode, accountId, startSignIn)
                            },
                            onSignInAgain = { selectedServerId, typedCode, accountId ->
                                switchAccountThenReturn(selectedServerId ?: inPlace.id, typedCode, accountId, signInAgain = true)
                            },
                        )
                    } else {
                        // A `token` link: only the active server's lookup takes it.
                        DevicePairingWrongServerScreen(
                            serverName = resolved.entry.displayName,
                            onSwitch = {
                                pairingScope.launch {
                                    authRepository.switchToServer(resolved.entry.id)
                                    // Following a link is not choosing the
                                    // profile last open there: the switch
                                    // closed it, so the picker below asks.
                                    clearSwitchedIdentityCaches()
                                    // Re-queue ONLY if the target server will send
                                    // the user through auth: that flow ends at
                                    // profile selection, whose popUpTo(0) wipes this
                                    // destination and the code would have to be
                                    // scanned again. Re-queueing unconditionally was
                                    // worse — with no sign-in needed the request just
                                    // waited for this screen to close and then
                                    // reopened it.
                                    val authRoute = pairingAuthRouteOrNull(
                                        tokenManager = tokenManager,
                                        activeEntryProfileId = serverRegistry.activeEntry.value
                                            ?.profileId,
                                    )
                                    if (authRoute != null) {
                                        onRequeueExternalRoute(requeueRoute)
                                        // Requeueing alone left the user sitting on
                                        // a pairing screen for a server they are not
                                        // signed in to; the queued request only
                                        // fires once something else takes them
                                        // somewhere authenticated. Send them.
                                        navController.navigate(authRoute) {
                                            popUpTo(0) { inclusive = true }
                                        }
                                    }
                                }
                            },
                            onCancel = {
                                if (!navController.popBackStack()) {
                                    navController.navigate(Route.Home.route) {
                                        popUpTo(0) { inclusive = true }
                                    }
                                }
                            },
                        )
                    }
                }
                is DeviceLoginServerMatch.UnknownServer ->
                    DevicePairingUnknownServerScreen(
                        origin = resolved.origin,
                        onAddServer = {
                            // Adding a server always runs setup and login, which
                            // clear this destination — so this one always
                            // re-queues. The link's address is filled in.
                            onRequeueExternalRoute(requeueRoute)
                            val linkOrigin = resolved.origin.takeIf {
                                it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
                            }
                            navController.navigate(
                                linkOrigin?.let { Route.ServerSetupPrefilled(it).route } ?: Route.ServerSetup.route,
                            )
                        },
                        onCancel = {
                            if (!navController.popBackStack()) {
                                navController.navigate(Route.Home.route) {
                                    popUpTo(0) { inclusive = true }
                                }
                            }
                        },
                    )
                DeviceLoginServerMatch.Active -> DevicePairingScreen(
                    token = token,
                    code = code,
                    serverId = activeServer?.id,
                    // A link that names this server keeps the code on it.
                    lockServer = requiredServerId != null || requiredOrigin != null,
                    onDone = pairingDone,
                    // "Sign in" after a 401 on the chosen server: sign in there
                    // (it becomes active) and come back to the typed code.
                    onSignIn = { selectedServerId, typedCode ->
                        signInThenReturn(selectedServerId, typedCode)
                    },
                    onSwitchAccount = { selectedServerId, typedCode, accountId, startSignIn ->
                        // "Not you? Switch account": an account to sign in to
                        // on the server the card names; then back to this code.
                        switchAccountThenReturn(selectedServerId, typedCode, accountId, startSignIn)
                    },
                    onSignInAgain = { selectedServerId, typedCode, accountId ->
                        switchAccountThenReturn(selectedServerId, typedCode, accountId, signInAgain = true)
                    },
                )
            }
        }

        // ---- Settings › Accounts (servers and their accounts) ----
        composable(Route.ServerList.route) {
            // A server connected to from here can have no profile open yet.
            // The screens below belong to the one before it: choose first,
            // as on the TV.
            val coversProfile = remember { navController.showsOpenProfile() }
            val noProfileOpen = coversProfile && serverRegistry.activeEntry.collectAsState().value?.profileId.isNullOrBlank()
            val leave: () -> Unit = {
                if (noProfileOpen) {
                    val signedIn = serverRegistry.activeAccount.value?.needsSignIn == false
                    navController.navigate(if (signedIn) Route.ProfileSelection.route else Route.ChangeAccount().route) {
                        popUpTo(0) { inclusive = true }
                    }
                } else {
                    navController.popBackStack()
                }
            }
            BackHandler(enabled = noProfileOpen, onBack = leave)
            AccountsScreen(
                onAddServer = { navController.navigate(Route.ServerSetup.route) },
                onAddAccount = navController::openAddAccount,
                onOpenAccount = { accountId -> navController.navigate(Route.AccountDetail(accountId).route) },
                onSwitched = onAccountsSwitched,
                onBack = leave,
            )
        }
        detailPage(
            detailPull,
            route = Route.AccountDetail.ROUTE,
            arguments = listOf(navArgument("accountId") { type = NavType.StringType }),
        ) { backStackEntry ->
            AccountDetailScreen(
                accountId = backStackEntry.arguments?.getString("accountId").orEmpty(),
                onSwitched = onAccountsSwitched,
                onBack = { navController.popBackStack() },
            )
        }

        // ---- Change Account (every saved server's accounts) ----
        composable(
            route = Route.ChangeAccount.ROUTE,
            arguments = listOf(
                navArgument("addOn") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val changeActivity = androidx.activity.compose.LocalActivity.current
            // The account open when this screen came up. Back returns to the
            // screen below only while that account is still the one open;
            // after a sign-in was started elsewhere (the active account
            // changed) the screens below belong to another account.
            val openedWith = remember {
                serverRegistry.activeServerId.value to serverRegistry.activeAccountId.value
            }
            val canReturn = navController.previousBackStackEntry != null
            ChangeAccountScreen(
                addAccountOn = backStackEntry.arguments?.getString("addOn"),
                onOpenPicker = ::openPickerAsRoot,
                // Only the picker opens this screen over another.
                onReturnToPicker = { navController.popBackStack() },
                onSignIn = { openAccountSignIn() },
                onAddAccount = navController::openAddAccount,
                onAddServer = { navController.navigate(Route.ServerSetup.route) },
                onBack = if (canReturn) {
                    {
                        val current = serverRegistry.activeServerId.value to serverRegistry.activeAccountId.value
                        val open = serverRegistry.activeAccount.value?.takeIf { !it.needsSignIn }
                        when {
                            current == openedWith -> navController.popBackStack()
                            // Another account is open: its picker.
                            open != null -> navController.navigate(Route.ProfileSelection.route) {
                                popUpTo(0) { inclusive = true }
                            }
                            // None is open: this is the root now.
                            else -> changeActivity?.finish()
                        }
                    }
                } else {
                    null
                },
            )
        }

        // ---- Profile selection ----
        composable(Route.ProfileSelection.route) { entry ->
            // The picker is usually the first screen, and Back leaves the app.
            // With another screen below but no profile open, every request
            // there would fail, so Back leaves the app too. A picker opened
            // from the server list or a sign-in screen (adding a server) has
            // no profile yet either; Back there still returns to that screen.
            val pickerActivity = androidx.activity.compose.LocalActivity.current
            val selectedProfileId = serverRegistry.activeEntry.collectAsState().value?.profileId
            val previousRoute = navController.previousBackStackEntry?.destination?.route
            androidx.activity.compose.BackHandler(
                enabled = selectedProfileId.isNullOrBlank() &&
                    previousRoute != null &&
                    previousRoute !in ProfilePromptDeferredRoutes,
            ) {
                pickerActivity?.finish()
            }
            ProfileSelectionScreen(
                onNavigateToHome = { profile ->
                    // A chosen profile ends any away interval (silo-apple `remember`).
                    profileLaunchPreferences.clearBackgroundedAt()
                    navScope.launch { openHome(profile) }
                },
                startsManaging = entry.savedStateHandle.get<Boolean>(StartsManagingKey) == true,
                onManagingStarted = { entry.savedStateHandle.remove<Boolean>(StartsManagingKey) },
                onNavigateToCreateProfile = {
                    // A picker that a return replaced must not open it over the new one.
                    if (navController.isOnTop(entry)) navController.navigate(Route.CreateProfile.route)
                },
                onNavigateToEditProfile = { profileId ->
                    navController.navigate(Route.EditProfile(profileId).route)
                },
                onChangeAccount = {
                    navController.navigate(Route.ChangeAccount().route) { launchSingleTop = true }
                },
                onAddAccount = {
                    val serverId = serverRegistry.activeServerId.value
                    navController.navigate(Route.ChangeAccount(addAccountOn = serverId).route) { launchSingleTop = true }
                },
                onAddServer = { navController.navigate(Route.ServerSetup.route) },
                onSignInAgain = { openAccountSignIn() },
                onSignOut = { removeServer ->
                    navScope.launch {
                        val signedOut = if (removeServer) signOutTeardown.signOutAndRemoveServer() else signOutTeardown.signOut()
                        if (!signedOut) return@launch
                        navController.navigate(serverRegistry.routeAfterSignOut()) {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                },
                onPasswordChangeRequired = {
                    // The restricted session can't use any screen beneath
                    // (another server's, or Home), so this becomes the root
                    // and Back leaves the app, as the picker's Back does then.
                    navController.navigate(Route.PasswordChange.route) {
                        popUpTo(0) { inclusive = true }
                        launchSingleTop = true
                    }
                },
            )
        }
        composable(Route.PasswordChange.route) {
            val activity = androidx.activity.compose.LocalActivity.current
            PasswordChangeScreen(
                onLeave = { navController.leaveForm(activity) },
                onFinished = {
                    navController.navigate(Route.ProfileSelection.route) {
                        popUpTo(0) { inclusive = true }
                    }
                },
                onSignOut = {
                    navScope.launch {
                        if (!signOutTeardown.signOut()) return@launch
                        // As the picker's Sign out: another signed-in account opens Change Account.
                        navController.navigate(serverRegistry.routeAfterSignOut()) {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                },
            )
        }
        composable(Route.CreateProfile.route) { entry ->
            // Opened from the picker, or by the switcher's Add over the
            // profile's screens. From the switcher, a new profile leads
            // to the picker as Switch profile opens it, Back returns to the
            // screen the switcher was on, and the management session it
            // started ends once this entry leaves the back stack.
            val fromPicker = remember {
                navController.previousBackStackEntry?.destination?.route == Route.ProfileSelection.route
            }
            if (!fromPicker) {
                androidx.lifecycle.viewmodel.compose.viewModel { MenuAddProfileSession(profileRepository) }
            }
            CreateProfileScreen(
                onNavigateBack = { navController.closeIfOnTop(entry) },
                onProfileCreated = {
                    if (fromPicker) {
                        navController.closeIfOnTop(entry)
                    } else if (navController.isOnTop(entry)) {
                        switchProfile()
                    }
                },
            )
        }
        composable(
            route = Route.EditProfile.ROUTE,
            arguments = listOf(
                navArgument("profileId") { type = NavType.StringType },
            ),
        ) { backStackEntry ->
            val profileId = backStackEntry.arguments?.getString("profileId").orEmpty()
            EditProfileScreen(
                profileId = profileId,
                onNavigateBack = { navController.closeIfOnTop(backStackEntry) },
            )
        }

        // ---- Main tabs ----
        composable(Route.Home.route) {
            // Publish this destination's visibility scope so poster cards in the
            // home rails can morph into the detail hero on tap.
            CompositionLocalProvider(LocalNavAnimatedVisibilityScope provides this) {
                MainScreen(navController, Tab.Home)
            }
        }
        composable(Route.Libraries.route) {
            MainScreen(navController, Tab.Libraries)
        }
        composable(Route.Recommendations.route) {
            MainScreen(navController, Tab.ForYou)
        }
        composable(Route.Downloads.route) {
            MainScreen(navController, Tab.Downloads)
        }
        composable(Route.MonitoredSeries.route) {
            org.siloserver.silo.android.ui.screens.downloads.MonitoredSeriesScreen(
                onBackClick = { navController.popBackStack() },
                onSeriesClick = { seriesId -> navController.navigate(Route.ItemDetail(seriesId).route) },
            )
        }
        composable(Route.Inbox.route) {
            InboxScreen(
                onBackClick = { navController.popBackStack() },
                onItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
            )
        }
        // ---- Legacy route aliases (defensive) ----
        // Pre-consolidation builds had standalone Video/Audio/Reading
        // destinations; they were folded into the Home shell. A NavController
        // back stack restored from such a build could still reference these route
        // strings — and navigating to a route with no registered destination
        // throws (crash on launch). Register no-op aliases that redirect to Home
        // so a restore can never hit an unregistered destination.
        for (legacyRoute in listOf("video", "audio", "reading")) {
            composable(legacyRoute) {
                LaunchedEffect(Unit) {
                    navController.navigate(Route.Home.route) {
                        popUpTo(legacyRoute) { inclusive = true }
                        // A restored stack can already hold Home IMMEDIATELY
                        // below the legacy entry; without this the redirect adds
                        // a second one, and a duplicate tab route makes the tab
                        // anchor ambiguous (popUpTo resolves to the newest
                        // match). Home further down is not collapsed — this
                        // checks the new top after the alias is popped.
                        launchSingleTop = true
                    }
                }
            }
        }
        // Same reasoning for the withdrawn admin dashboard, except that Settings
        // is where its entry point used to live, so that is where it lands.
        // Registered, never rendered — the admin surface stays deleted.
        composable("admin") {
            LaunchedEffect(Unit) {
                navController.navigate(Route.Settings.route) {
                    popUpTo("admin") { inclusive = true }
                    launchSingleTop = true
                }
            }
        }
        // The Card overlays editor was removed (overlays are edited on the web
        // app); a saved back stack from an older build can still hold its
        // route, so keep a hidden redirect to Settings rather than crash on
        // restore. Registered, never rendered.
        composable("settings/card_overlays") {
            LaunchedEffect(Unit) {
                navController.navigate(Route.Settings.route) {
                    popUpTo("settings/card_overlays") { inclusive = true }
                    launchSingleTop = true
                }
            }
        }
        // The request Approvals screen was removed (request administration is
        // web admin only); a saved back stack from an older build can still
        // hold its route, so keep a hidden redirect to Requests rather than
        // crash on restore. Registered, never rendered.
        composable("requests/approvals") {
            LaunchedEffect(Unit) {
                navController.navigate(Route.Requests.route) {
                    popUpTo("requests/approvals") { inclusive = true }
                    launchSingleTop = true
                }
            }
        }
        composable(Route.Settings.route) {
            SettingsScreen(
                onOpenGeneral = { navController.navigate(Route.SettingsGeneral.route) },
                onOpenInterface = { navController.navigate(Route.SettingsInterface.route) },
                onOpenPlayback = { navController.navigate(Route.SettingsPlayback.route) },
                onOpenSubtitles = { navController.navigate(Route.SettingsSubtitles.route) },
                onOpenDownloads = { navController.navigate(Route.SettingsDownloads.route) },
                onOpenAccountServer = { navController.navigate(Route.SettingsAccountServer.route) },
                onOpenSupportAbout = { navController.navigate(Route.SettingsSupportAbout.route) },
                onNavigateToServers = {
                    navController.navigate(Route.ServerList.route)
                },
                onPairDevice = {
                    navController.navigate(Route.PairDevice().route)
                },
                // The open account's picker: push pending settings,
                // leave the shell, then drop the per-profile caches.
                onSwitchProfile = switchProfile,
                onReportSelected = { reportId ->
                    navController.navigate(Route.DiagnosticsReport(reportId).route)
                },
                onLoggedOut = {
                    navController.navigate(serverRegistry.routeAfterSignOut()) {
                        popUpTo(0) { inclusive = true }
                    }
                },
                onBackClick = { navController.popBackStack() },
            )
        }
        // Settings sub-pages share the overview's view model, so the value a
        // page changes is the value its overview row shows on the way back.
        composable(Route.SettingsGeneral.route) { entry ->
            SettingsGeneralRoute(
                viewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                onBackClick = { navController.popBackStack() },
            )
        }
        composable(Route.SettingsInterface.route) { entry ->
            SettingsInterfaceScreen(
                viewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                onBackClick = { navController.popBackStack() },
            )
        }
        composable(Route.SettingsPlayback.route) { entry ->
            SettingsPlaybackScreen(
                viewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                onBackClick = { navController.popBackStack() },
                onOpenAdvanced = { navController.navigate(Route.SettingsPlaybackAdvanced.route) },
            )
        }
        composable(Route.SettingsPlaybackAdvanced.route) { entry ->
            SettingsPlaybackAdvancedScreen(
                viewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                onBackClick = { navController.popBackStack() },
            )
        }
        composable(Route.SettingsSubtitles.route) { entry ->
            SettingsSubtitlesScreen(
                viewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                onBackClick = { navController.popBackStack() },
            )
        }
        composable(Route.SettingsDownloads.route) { entry ->
            SettingsDownloadsScreen(
                viewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                downloadsViewModel = koinViewModel(),
                onBackClick = { navController.popBackStack() },
            )
        }
        composable(Route.SettingsAccountServer.route) { entry ->
            SettingsAccountServerScreen(
                viewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                signInViewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                onBackClick = { navController.popBackStack() },
                onSwitchProfile = switchProfile,
                onNavigateToServers = { navController.navigate(Route.ServerList.route) },
                onPairDevice = { navController.navigate(Route.PairDevice().route) },
                onOpenExternalSignIn = { navController.navigate(Route.SettingsExternalSignIn.route) },
            )
        }
        composable(Route.SettingsExternalSignIn.route) { entry ->
            SettingsExternalSignInScreen(
                signInViewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                onBackClick = { navController.popBackStack() },
            )
        }
        composable(Route.SettingsSupportAbout.route) { entry ->
            SettingsSupportAboutScreen(
                diagnosticsViewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                onBackClick = { navController.popBackStack() },
                onReportSelected = { reportId ->
                    navController.navigate(Route.DiagnosticsReport(reportId).route)
                },
                onOpenAcknowledgements = { navController.navigate(Route.SettingsAcknowledgements.route) },
            )
        }
        composable(Route.SettingsAcknowledgements.route) {
            SettingsAcknowledgementsScreen(
                onBackClick = { navController.popBackStack() },
            )
        }
        composable(Route.SettingsNotifications.route) { entry ->
            SettingsNotificationsScreen(
                viewModel = koinViewModel(viewModelStoreOwner = settingsOwner(navController, entry)),
                onBackClick = { navController.popBackStack() },
            )
        }
        composable(Route.SettingsProfileSelection.route) {
            SettingsProfileSelectionScreen(onBackClick = { navController.popBackStack() })
        }
        composable(Route.Diagnostics.route) {
            DiagnosticsSettingsScreen(
                onBackClick = { navController.popBackStack() },
                onReportSelected = { reportId ->
                    navController.navigate(Route.DiagnosticsReport(reportId).route)
                },
            )
        }
        composable(
            route = Route.DiagnosticsReport.ROUTE,
            arguments = listOf(navArgument("reportId") { type = NavType.StringType }),
        ) { backStackEntry ->
            DiagnosticsReportScreen(
                reportId = backStackEntry.arguments?.getString("reportId").orEmpty(),
                onBackClick = { navController.popBackStack() },
            )
        }
        remoteDestination(navController)
        composable(
            route = Route.Search.ROUTE,
            arguments = listOf(
                navArgument("mediaType") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val searchViewModel = koinViewModel<SearchViewModel>()
            SearchScreen(
                onItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
                onBoxSetClick = { boxSet ->
                    navController.navigate(Route.BoxSet(boxSet.id, boxSet.libraryId).route)
                },
                onPersonClick = { personId ->
                    navController.navigate(Route.PersonDetail(personId).route)
                },
                onRequestMediaClick = { mediaType, tmdbId ->
                    navController.navigate(Route.RequestDetail(mediaType, tmdbId).route)
                },
                onRequestLibraryItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
                onBackClick = { navController.popBackStack() },
                viewModel = searchViewModel,
                initialMediaType = MobileSearchMediaType.fromRouteValue(
                    backStackEntry.arguments?.getString("mediaType"),
                ),
            )
        }

        // ---- Requests ----
        val openRequestDetail: (String, Int) -> Unit = { mediaType, tmdbId ->
            navController.navigate(Route.RequestDetail(mediaType, tmdbId).route)
        }
        val openRequestLibraryItem: (String) -> Unit = { contentId ->
            navController.navigate(Route.ItemDetail(contentId).route)
        }
        composable(Route.Requests.route) {
            RequestsScreen(
                onBackClick = { navController.popBackStack() },
                onMyRequestsClick = { navController.navigate(Route.MyRequests.route) },
                onRequestDetailClick = openRequestDetail,
                onLibraryItemClick = openRequestLibraryItem,
                onDiscoverRowClick = { key, title -> navController.navigate(Route.RequestDiscoverRow(key, title).route) },
            )
        }
        composable(
            route = Route.RequestDiscoverRow.ROUTE,
            arguments = listOf(
                navArgument("key") { type = NavType.StringType },
                navArgument("title") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { backStackEntry ->
            RequestDiscoverRowScreen(
                rowKey = backStackEntry.arguments?.getString("key").orEmpty(),
                title = backStackEntry.arguments?.getString("title").orEmpty(),
                onBackClick = { navController.popBackStack() },
                onRequestDetailClick = openRequestDetail,
                onLibraryItemClick = openRequestLibraryItem,
            )
        }
        composable(Route.MyRequests.route) {
            MyRequestsScreen(
                onBackClick = { navController.popBackStack() },
                onRequestDetailClick = openRequestDetail,
                onLibraryItemClick = openRequestLibraryItem,
            )
        }
        detailPage(
            detailPull,
            route = Route.RequestDetail.ROUTE,
            arguments = listOf(
                navArgument("mediaType") { type = NavType.StringType },
                navArgument("tmdbId") { type = NavType.IntType },
            ),
        ) { backStackEntry ->
            val mediaType = backStackEntry.arguments?.getString("mediaType").orEmpty()
            val tmdbId = backStackEntry.arguments?.getInt("tmdbId") ?: 0
            RequestDetailScreen(
                mediaType = mediaType,
                tmdbId = tmdbId,
                onBackClick = { navController.popBackStack() },
                onRequestDetailClick = openRequestDetail,
                onLibraryItemClick = openRequestLibraryItem,
            )
        }

        // ---- Browse / Catalog ----
        composable(
            route = Route.Browse.ROUTE,
            arguments = listOf(
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val browseViewModel = koinViewModel<BrowseViewModel>()
            BrowseScreen(
                onItemClick = { contentId ->
                    navController.navigate(
                        Route.ItemDetail(
                            contentId,
                            libraryId = backStackEntry.arguments?.getString("libraryId")?.toIntOrNull(),
                        ).route,
                    )
                },
                onBackClick = { navController.popBackStack() },
                viewModel = browseViewModel,
            )
        }

        detailPage(
            detailPull,
            route = Route.CollectionDetail.ROUTE,
            arguments = listOf(
                navArgument("collectionId") { type = NavType.StringType },
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("source") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("mediaScope") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            CollectionDetailScreen(
                collectionId = backStackEntry.arguments?.getString("collectionId") ?: "",
                onBackClick = { navController.popBackStack() },
                // Collection items can live in other libraries, and a
                // library-scoped item read 404s for those. Open them, and
                // shuffle picks, unscoped, like the web client.
                onShuffleStarted = { shuffle ->
                    navController.navigate(
                        org.siloserver.silo.android.ui.screens.shuffle.shufflePlayerRoute(shuffle),
                    )
                },
                onItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
            )
        }

        composable(
            route = Route.SectionBrowse.ROUTE,
            arguments = listOf(
                navArgument("sectionId") { type = NavType.StringType },
                navArgument("title") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("mediaScope") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val libraryId = backStackEntry.arguments?.getString("libraryId")?.toIntOrNull()
            SectionBrowseScreen(
                args = SectionBrowseArgs(
                    sectionId = backStackEntry.arguments?.getString("sectionId").orEmpty(),
                    title = backStackEntry.arguments?.getString("title").orEmpty(),
                    libraryId = libraryId,
                    mediaScope = backStackEntry.arguments?.getString("mediaScope")
                        ?.takeIf { it in setOf("movie", "series") },
                ),
                onBackClick = { navController.popBackStack() },
                onItemClick = { item -> navController.navigate(sectionBrowseDetailRoute(item, libraryId)) },
            )
        }

        // ---- Detail screens ----
        detailPage(
            detailPull,
            route = Route.BoxSet.ROUTE,
            arguments = listOf(
                navArgument("boxSetId") { type = NavType.StringType },
                navArgument("libraryId") { type = NavType.StringType },
            ),
        ) { backStackEntry ->
            val boxSetId = backStackEntry.arguments?.getString("boxSetId").orEmpty()
            val boxSetLibraryId = backStackEntry.arguments?.getString("libraryId").orEmpty()
            val libraryId = boxSetLibraryId.toIntOrNull()
            BoxSetScreen(
                viewModel = koinViewModel { parametersOf(boxSetId, boxSetLibraryId) },
                onBackClick = { navController.popBackStack() },
                onPlayMovie = { contentId, resumePositionSeconds ->
                    val launchedRemotely = siloCastController.launchOnConnectedTarget(
                        SiloCastPlaybackRequest(
                            contentId = contentId,
                            libraryId = libraryId,
                            // A box set's movies carry no saved position. Leave the
                            // resume to the player instead of forcing a start over.
                            startFromBeginning = false,
                            resumePosition = resumePositionSeconds,
                        ),
                    )
                    if (launchedRemotely) {
                        navController.navigate(Route.SiloCastRemote.route) { launchSingleTop = true }
                    } else {
                        navController.navigate(
                            Route.Player(
                                libraryId = libraryId,
                                contentId = contentId,
                                resumePositionSeconds = resumePositionSeconds,
                            ).route,
                        )
                    }
                },
                onMovieClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId, libraryId = libraryId).route)
                },
            )
        }

        detailPage(
            detailPull,
            route = Route.ItemDetail.ROUTE,
            arguments = listOf(
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("contentId") { type = NavType.StringType },
                navArgument("seasonNumber") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("episodeContentId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val libraryId = backStackEntry.arguments?.getString("libraryId")?.toIntOrNull()
            // Keep the destination scope available to media cards nested in
            // the detail page so the poster shared-element hand-off still runs.
            CompositionLocalProvider(LocalNavAnimatedVisibilityScope provides this) {
            val initialContentId = backStackEntry.arguments?.getString("contentId").orEmpty()
            val openingArtworkUrl = remember(initialContentId) { heroSourceHandoff.pendingArtworkUrl }
            val openingArtworkThumbhash = remember(initialContentId) {
                heroSourceHandoff.pendingArtworkThumbhash
            }
            LaunchedEffect(Unit) {
                heroSourceHandoff.pendingArtworkUrl = null
                heroSourceHandoff.pendingArtworkThumbhash = null
            }
            // A season or episode detail replaces this page's content with its
            // series in place, preserving the Back destination. Saved across
            // recreation so the redirect does not have to run again.
            var resolvedSeriesId by rememberSaveable(initialContentId) { mutableStateOf<String?>(null) }
            var resolvedSeason by rememberSaveable(initialContentId) { mutableStateOf<Int?>(null) }
            var resolvedEpisodeId by rememberSaveable(initialContentId) { mutableStateOf<String?>(null) }
            // The reverse: a series opened for one of its episodes that cannot
            // load shows that episode, which then stays put.
            var fallbackEpisodeId by rememberSaveable(initialContentId) { mutableStateOf<String?>(null) }
            var rematchedId by rememberSaveable(initialContentId) { mutableStateOf<String?>(null) }
            val resolvedContentId = rematchedId ?: fallbackEpisodeId ?: resolvedSeriesId ?: initialContentId
            SideEffect {
                // A redirected episode now displays Series. External links
                // must compare against this identity, not the original args.
                backStackEntry.savedStateHandle[DisplayedDetailContentIdKey] = resolvedContentId
            }
            val detailViewModel: ItemDetailViewModel = if (resolvedContentId == initialContentId) {
                koinViewModel()
            } else {
                koinViewModel(
                    key = "detail-${backStackEntry.id}-$resolvedContentId",
                    extras = MutableCreationExtras(backStackEntry.defaultViewModelCreationExtras).apply {
                        // Koin supplies SavedStateHandle from creation extras
                        // ahead of explicit parameters, so replace its route args.
                        set(DEFAULT_ARGS_KEY, bundleOf(
                            "contentId" to resolvedContentId,
                            "libraryId" to libraryId?.toString(),
                            "seasonNumber" to resolvedSeason?.toString(),
                            "episodeContentId" to resolvedEpisodeId,
                        ))
                    },
                )
            }
            OnMetadataChange { change ->
                val replacement = change.replacement(resolvedContentId, libraryId?.toString())
                if (replacement != null) {
                    resolvedSeason = null
                    resolvedEpisodeId = null
                    rematchedId = replacement
                } else if (resolvedContentId == change.target.id || resolvedContentId == change.target.series) {
                    detailViewModel.refreshAfterMetadataChange()
                }
            }
            CompositionLocalProvider(
                LocalHeroSourceHandoff provides heroSourceHandoff,
                LocalLibrary provides libraryId?.toString(),
                LocalSeries provides resolvedContentId,
            ) {
            key(resolvedContentId) {
            val visibleEntry by navController.currentBackStackEntryAsState()
            ItemDetailScreen(
                remoteVisible = visibleEntry?.destination?.route == Route.SiloCastRemote.route,
                openingArtworkUrl = openingArtworkUrl,
                openingArtworkThumbhash = openingArtworkThumbhash,
                onBackClick = { navController.popBackStack() },
                onPlayClick = {
                        contentId, fileId, versionChosen, audioTrackIndex, subtitleTrackIndex, resumePositionSeconds, source ->
                    val launchedRemotely = siloCastController.launchOnConnectedTarget(
                        SiloCastPlaybackRequest(
                            contentId = contentId,
                            libraryId = libraryId,
                            fileId = fileId,
                            audioTrackIndex = audioTrackIndex,
                            subtitleTrackIndex = subtitleTrackIndex,
                            startFromBeginning = resumePositionSeconds == null,
                            resumePosition = resumePositionSeconds,
                            pinsVersion = true.takeIf { versionChosen && fileId != null },
                        ),
                    )
                    if (launchedRemotely) {
                        navController.navigate(Route.SiloCastRemote.route) { launchSingleTop = true }
                    } else {
                        navController.navigate(
                            Route.Player(
                                libraryId = libraryId,
                                contentId = contentId,
                                fileId = fileId,
                                versionChosen = versionChosen,
                                source = source,
                                audioTrackIndex = audioTrackIndex,
                                subtitleTrackIndex = subtitleTrackIndex,
                                resumePositionSeconds = resumePositionSeconds,
                            ).route,
                        )
                    }
                },
                onSimilarItemClick = { contentId ->
                    if (!navController.navigateToRelatedItemDetail(contentId)) {
                        // The tapped card handed off its artwork, but no new page
                        // opened to take it, so clear it for the next detail.
                        heroSourceHandoff.pendingKey = null
                        heroSourceHandoff.pendingArtworkUrl = null
                        heroSourceHandoff.pendingArtworkThumbhash = null
                    }
                },
                onEpisodeDetailClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId, libraryId = libraryId).route)
                },
                onSeriesClick = { seriesId ->
                    navController.navigate(Route.ItemDetail(seriesId, libraryId = libraryId).route)
                },
                onSeriesDetailReplace = { seriesId, seasonNumber, episodeId ->
                    resolvedSeason = seasonNumber
                    resolvedEpisodeId = episodeId
                    resolvedSeriesId = seriesId
                },
                onEpisodeFallback = { episodeId ->
                    resolvedSeason = null
                    resolvedEpisodeId = null
                    resolvedSeriesId = null
                    fallbackEpisodeId = episodeId
                },
                allowSeriesRedirect = fallbackEpisodeId == null,
                onShuffleStarted = { shuffle ->
                    navController.navigate(
                        org.siloserver.silo.android.ui.screens.shuffle.shufflePlayerRoute(shuffle, libraryId),
                    )
                },
                onPersonClick = { personId ->
                    personId.toLongOrNull()?.let { id ->
                        navController.navigate(Route.PersonDetail(id).route)
                    }
                },
                onAudiobookPlayClick = { contentId, fileId, fromStart, startPosition ->
                    navController.navigate(
                        Route.AudiobookPlayer(contentId, fileId, fromStart, startPosition, libraryId).route,
                    )
                },
                onBookReadClick = { contentId, fileId ->
                    navController.navigate(Route.BookReader(contentId, fileId, libraryId).route)
                },
                libraryId = libraryId,
                onWatchParty = { item ->
                    navController.navigate(Route.WatchPartyHub(host = watchPartyHandoff.offerHost(item)).route)
                },
                onPartySelected = { room -> openPartyPlayer(room, replacing = null) },
                onOpenCastRemote = {
                    navController.navigate(Route.SiloCastRemote.route) { launchSingleTop = true }
                },
                onBoxSetClick = { boxSetId, boxSetLibraryId ->
                    navController.navigate(Route.BoxSet(boxSetId, boxSetLibraryId).route)
                },
                onBoxSetMovieClick = { contentId, boxSetLibraryId ->
                    navController.navigate(Route.ItemDetail(contentId, libraryId = boxSetLibraryId.toIntOrNull()).route)
                },
                onCollectionClick = { card ->
                    sectionCollectionCardRoute(card)?.let { navController.navigate(it) }
                },
                onCollectionItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
                viewModel = detailViewModel,
            )
            }
            }
            }
        }

        // ---- Watch Party ----
        composable(
            route = Route.WatchPartyHub.ROUTE,
            arguments = listOf(
                navArgument(Route.WatchPartyHub.ARG_INVITE) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(Route.WatchPartyHub.ARG_HOST) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            WatchPartyHubScreen(
                inviteId = backStackEntry.arguments?.getString(Route.WatchPartyHub.ARG_INVITE),
                hostId = backStackEntry.arguments?.getString(Route.WatchPartyHub.ARG_HOST),
                onBack = { navController.popBackStack() },
                // The hub stays below the lobby: it owns a create that may
                // still be staging the host's item.
                onOpenLobby = { roomId -> navController.navigate(Route.WatchPartyLobby(roomId).route) },
                onOpenPlayer = { room -> openPartyPlayer(room, replacing = null) },
            )
        }

        composable(
            route = Route.WatchPartyLobby.ROUTE,
            arguments = listOf(
                navArgument(Route.WatchPartyLobby.ARG_ROOM_ID) { type = NavType.StringType },
            ),
        ) { backStackEntry ->
            val roomId = backStackEntry.arguments
                ?.getString(Route.WatchPartyLobby.ARG_ROOM_ID)
                .orEmpty()
            // A lobby restored without a live membership (process death):
            // the room token was memory-only, so open the hub and its Rejoin
            // instead of re-adopting silently.
            val live = remember(roomId) {
                watchTogetherRepository.roomSnapshot.value?.roomId == roomId ||
                    watchTogetherRepository.ended.value?.roomId == roomId
            }
            if (!live) {
                LaunchedEffect(roomId) { openPartyHub(replacing = Route.WatchPartyLobby.ROUTE) }
            } else {
                WatchPartyLobbyScreen(
                    roomId = roomId,
                    onBack = { navController.popBackStack() },
                    onOpenPlayer = { room -> openPartyPlayer(room, replacing = Route.WatchPartyLobby.ROUTE) },
                    onPartyEnded = { openPartyHub(replacing = Route.WatchPartyLobby.ROUTE) },
                    onLeft = { navController.popBackStack() },
                )
            }
        }

        // ---- Audiobook player (audio-only UI) ----
        composable(
            route = Route.AudiobookPlayer.ROUTE,
            arguments = listOf(
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(Route.AudiobookPlayer.ARG_CONTENT_ID) { type = NavType.StringType },
                navArgument(Route.AudiobookPlayer.ARG_FILE_ID) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(Route.AudiobookPlayer.ARG_FROM_START) {
                    type = NavType.BoolType
                    defaultValue = false
                },
                navArgument(Route.AudiobookPlayer.ARG_START_POSITION) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { entry ->
            // Opening the book that is already playing shows its session;
            // anything else starts a new one (see AudiobookPlaybackRequest).
            // The entry id keeps a recreated activity on the same session.
            val player = remember(entry.id) {
                audiobookSession.open(AudiobookPlaybackRequest.from(entry.arguments), entry.id)
            }
            val activeSession by audiobookSession.active.collectAsState()
            // The session ended under the full player (an account or profile
            // change): close the player rather than show a dead session.
            LaunchedEffect(activeSession, player) {
                if (activeSession?.player !== player &&
                    navController.currentBackStackEntry?.id == entry.id
                ) {
                    navController.popBackStack()
                }
            }
            org.siloserver.silo.android.ui.screens.audiobook.AudiobookPlayerScreen(
                viewModel = player,
                // Back and the chevron minimize: the book keeps playing.
                onMinimize = { navController.popBackStack() },
                // The effect above closes the route once the session ends.
                onStop = { audiobookSession.stop() },
            )
        }

        // ---- Book reader (dispatches on format) ----
        composable(
            route = Route.BookReader.ROUTE,
            arguments = listOf(
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(Route.BookReader.ARG_CONTENT_ID) { type = NavType.StringType },
                navArgument(Route.BookReader.ARG_FILE_ID) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) {
            org.siloserver.silo.android.ui.screens.reader.ReaderScreen(
                onBackClick = { navController.popBackStack() },
            )
        }

        detailPage(
            detailPull,
            route = Route.PersonDetail.ROUTE,
            arguments = listOf(
                navArgument("personId") { type = NavType.LongType },
            ),
        ) {
            val personViewModel = koinViewModel<PersonDetailViewModel>()
            PersonDetailScreen(
                onBackClick = { navController.popBackStack() },
                onItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
                viewModel = personViewModel,
            )
        }

        // ---- Player (fullscreen) ----
        composable(
            route = Route.Player.ROUTE,
            arguments = listOf(
                navArgument("libraryId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("contentId") { type = NavType.StringType },
                navArgument("fileId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("quality") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("audioTrackIndex") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("subtitleTrackIndex") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("resumePosition") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("roomId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("shuffleId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("versionChosen") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("playSource") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val commandId = backStackEntry.savedStateHandle.get<String>("remote_command")
            val remoteStart = remember(backStackEntry.id) { commandId?.let(remoteDevices::pendingStart) }
            if (commandId != null && remoteStart == null) {
                LaunchedEffect(backStackEntry.id) {
                    if (navController.currentBackStackEntry?.id == backStackEntry.id) navController.popBackStack()
                }
                return@composable
            }
            val playerViewModel = koinViewModel<PlayerViewModel>()
            DisposableEffect(backStackEntry.id, playerViewModel) {
                val registration = PlayerTargetProviderRegistration(
                    backStackEntryId = backStackEntry.id,
                    target = playerViewModel::currentExternalRouteTarget,
                )
                activePlayerTargetProvider = registration
                onDispose {
                    if (activePlayerTargetProvider === registration) {
                        activePlayerTargetProvider = null
                    }
                }
            }
            // Nothing can sample the video, so menus over it stay opaque.
            CompositionLocalProvider(LocalGlassBackdrop provides null) {
            PlayerScreen(
                remotePlayback = remoteStart,
                libraryId = backStackEntry.arguments?.getString("libraryId")?.toIntOrNull(),
                contentId = backStackEntry.arguments?.getString("contentId") ?: "",
                initialFileId = backStackEntry.arguments?.getString("fileId")?.toIntOrNull(),
                initialVersionChosen = backStackEntry.arguments?.getString("versionChosen") == "true",
                source = PlaySource.fromWire(backStackEntry.arguments?.getString("playSource")),
                initialQuality = VideoPlayerRouteArgs.normalizeQuality(
                    backStackEntry.arguments?.getString("quality"),
                ),
                initialAudioTrackIndex = backStackEntry.arguments?.getString("audioTrackIndex")?.toIntOrNull(),
                initialSubtitleTrackIndex = backStackEntry.arguments?.getString("subtitleTrackIndex")?.toIntOrNull(),
                resumePositionOverride = VideoPlayerRouteArgs.parseResumePosition(
                    backStackEntry.arguments?.getString("resumePosition"),
                ),
                roomId = backStackEntry.arguments?.getString("roomId"),
                shuffleId = backStackEntry.arguments?.getString("shuffleId"),
                navController = navController,
                viewModel = playerViewModel,
            )
            }
        }

        // ---- Personal data ----
        composable(Route.Favorites.route) {
            FavoritesScreen(
                onBackClick = { navController.popBackStack() },
                onItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
            )
        }
        composable(Route.Watchlist.route) {
            WatchlistScreen(
                onBackClick = { navController.popBackStack() },
                onItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
            )
        }
        composable(Route.PersonalLists.route) {
            PersonalListsScreen(
                onBackClick = { navController.popBackStack() },
                onItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
            )
        }
        composable(Route.Calendar.route) {
            MainScreen(navController, Tab.Calendar)
        }
        composable(Route.History.route) {
            HistoryScreen(
                onBackClick = { navController.popBackStack() },
                onItemClick = { contentId ->
                    navController.navigate(Route.ItemDetail(contentId).route)
                },
            )
        }
        composable(Route.Collections.route) {
            CollectionsScreen(
                onBackClick = { navController.popBackStack() },
                onCollectionClick = { collectionId ->
                    navController.navigate(Route.CollectionDetail(collectionId).route)
                },
            )
        }

    }
    }
    val membershipRepository: org.siloserver.silo.repository.PersonalDataRepository = koinInject()
    org.siloserver.silo.common.ui.FailedChangeToasts(membershipRepository, koinInject())
    org.siloserver.silo.common.ui.MembershipNoticeHost(
        actions = membershipRepository.memberships,
        deferred = currentEntry?.destination?.route == Route.Player.ROUTE ||
            currentEntry?.destination?.route == Route.AudiobookPlayer.ROUTE,
        legacyModifier = Modifier.align(androidx.compose.ui.Alignment.BottomCenter).fillMaxWidth(),
    ) { notice ->
        org.siloserver.silo.android.ui.components.SiloDialog(
            title = notice.title,
            message = notice.message,
            onDismissRequest = notice.onDismiss,
            actions = listOf(
                org.siloserver.silo.android.ui.components.SiloDialogAction(
                    label = notice.actionLabel,
                    onClick = notice.onAction,
                    style = org.siloserver.silo.android.ui.components.SiloDialogActionStyle.Primary,
                ),
                org.siloserver.silo.android.ui.components.SiloDialogAction(label = stringResource(CommonR.string.shell_notice_ok), onClick = notice.onDismiss),
            ),
        )
    }
        diagnosticsState.prompt
            ?.takeIf {
                val route = currentEntry?.destination?.route
                route != null && route !in ProfileFreeRoutes &&
                    // Tablet Support & About shares the Settings root destination.
                    route != Route.Settings.route && route != Route.SettingsSupportAbout.route &&
                    route != Route.Diagnostics.route &&
                    route != Route.DiagnosticsReport.ROUTE
            }
            ?.let { prompt ->
            DiagnosticsPromptDialog(
                prompt = prompt,
                onReview = { navController.navigate(Route.DiagnosticsReport(prompt.reportId).route) },
                onSend = { diagnosticsViewModel.uploadPrompt(prompt) },
                onAlwaysSend = { diagnosticsViewModel.alwaysSendPrompt(prompt) },
                onDontSend = { diagnosticsViewModel.declinePrompt(prompt) },
                allowAlwaysSend = diagnosticsState.allowsAutomaticUpload,
                canManageConsent = !diagnosticsState.isChild,
            )
        }
        // Menu-less routes (detail screens etc.) get the cast bar as a bottom
        // overlay, in the same glass capsule. Tab routes render it inside
        // MainScreen's Scaffold, stacked above the nav menu (iOS placement);
        // the full remote and the local player own their whole screen.
        val currentRoute = currentEntry?.destination?.route
        val castBarInlineRoutes = setOf(
            Route.Home.route,
            Route.Libraries.route,
            Route.Recommendations.route,
            Route.Downloads.route,
            Route.Calendar.route,
            Route.SiloCastRemote.route,
            Route.Player.ROUTE,
        )
        if (currentRoute !in castBarInlineRoutes) {
            SiloCastMiniBar(
                controller = siloCastController,
                onOpenRemote = { navController.navigate(Route.SiloCastRemote.route) },
                modifier = Modifier.align(Alignment.BottomCenter),
                hazeState = pageGlass,
            )
        }

        // Google Cast (Chromecast) mini controller — app-wide except the player,
        // which shows the full cast takeover overlay instead. On tab routes it
        // stacks above MainScreen's bottom nav menu.
        val googleCastManager: SiloCastSessionManager = koinInject()
        val googleCastState by googleCastManager.castState.collectAsState()
        if (googleCastState.isConnected && currentRoute != Route.Player.ROUTE) {
            val tabRoutes = setOf(
                Route.Home.route,
                Route.Libraries.route,
                Route.Recommendations.route,
                Route.Downloads.route,
                Route.Calendar.route,
            )
            // Profile-wide video intervals; the mini bar's 30s/30s on older servers.
            val castSeekIntervals = rememberVideoSeekIntervals(GOOGLE_CAST_LEGACY_SEEK_INTERVALS)
            GoogleCastMiniBar(
                castState = googleCastState,
                onPlayPause = { googleCastManager.togglePlayback() },
                onSkipBack = { googleCastManager.skipBy(-castSeekIntervals.backSeconds.toDouble()) },
                onSkipForward = { googleCastManager.skipBy(castSeekIntervals.forwardSeconds.toDouble()) },
                skipBackSeconds = castSeekIntervals.backSeconds,
                skipForwardSeconds = castSeekIntervals.forwardSeconds,
                onSelectSubtitle = { googleCastManager.selectSubtitleTrack(it) },
                onStop = { googleCastManager.disconnect() },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = if (currentRoute in tabRoutes) 80.dp else 0.dp),
            )
        }

        // Below the player's top bar, and above its centered controls.
        RemotePlaybackStatus(
            remoteDevices,
            tv = false,
            Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 72.dp, start = 16.dp, end = 16.dp),
        )

        // Above the player, which can close or open underneath it.
        org.siloserver.silo.android.ui.screens.cast.RoomsPickerHost(
            remoteDevices, siloCastController, immersive = currentRoute == Route.Player.ROUTE,
        )

        org.siloserver.silo.android.ui.screens.cast.RemotePlaybackPrompt(
            remoteDevices, overVideo = currentRoute == Route.Player.ROUTE,
        )

        WatchPartySoloGuardDialog(externalSoloGuard)

        // Runs the audiobook session's engine wiring while one is active,
        // whichever screen shows it (the full player, the mini player, or
        // none). Keyed so each session gets its own controller.
        val activeAudiobook by audiobookSession.active.collectAsState()
        activeAudiobook?.let { session ->
            key(session) {
                AudiobookPlaybackBridge(session)
            }
        }
        // The video player shares the one playback engine, and the sign-in
        // chain and profile picker leave the signed-in session: each ends the
        // audiobook first (iOS closes its players at the same boundaries).
        LaunchedEffect(currentRoute) {
            if (currentRoute in AudiobookSessionEndingRoutes) audiobookSession.stop()
        }

        // Nearby-TV offer, app-wide once signed in (iOS parity). Not over the
        // sign-in chain, where the phone has no session to approve with, nor
        // over playback or reading.
        val companionHiddenRoutes = setOf(
            Route.Login.route,
            Route.ServerSetup.route,
            Route.ServerSetupPrefilled.ROUTE,
            Route.Setup.route,
            Route.Signup.route,
            Route.ForgotPassword.ROUTE,
            Route.ServerRecovery.ROUTE,
            Route.ProfileSelection.route,
            Route.PasswordChange.route,
            Route.CreateProfile.route,
            Route.InviteClaim.ROUTE,
            Route.PairDevice.ROUTE,
            Route.Player.ROUTE,
            Route.AudiobookPlayer.ROUTE,
            Route.BookReader.ROUTE,
            Route.SiloCastRemote.route,
        )
        org.siloserver.silo.android.ui.screens.pairing.CompanionPairingHost(
            enabled = currentRoute != null && currentRoute !in companionHiddenRoutes,
        )
        org.siloserver.silo.android.ui.screens.profiles.HouseholdReverifyHost()

        if (!profileSwitching && currentRoute !in companionHiddenRoutes) ManagementHost(metadata.management)

        // While a profile switch pushes pending settings (bounded at a few
        // seconds), show that it is under way and take input, so nothing else
        // can be opened over a switch that is about to leave the shell.
        if (profileSwitching && profileCover.profile == null) {
            // System Back too: composed after the NavHost, this handler wins, so
            // Back can neither pop the screen under the switch nor close the
            // app and cancel it.
            BackHandler {}
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.4f))
                    .pointerInput(Unit) {
                        awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
                    },
            ) {
                LoadingIndicator()
            }
        }

        LaunchedEffect(currentEntry?.id) {
            if (currentEntry != null && currentEntry?.id != switcherOpenOver) switcherOpenOver = null
        }
        if (switcherOpenOver != null && switcherOpenOver == currentEntry?.id) {
            val close = { switcherOpenOver = null }
            // An account switch that failed can have moved the account already: then only its picker may open.
            val unlessMoved: (() -> Unit) -> Unit = { next ->
                val account = serverRegistry.activeServerId.value to serverRegistry.activeAccountId.value
                if (switcherAccount != null && switcherAccount != account) {
                    close()
                    leaveForActiveAccount()
                } else {
                    next()
                }
            }
            val closeThen: (() -> Unit) -> Unit = { next ->
                unlessMoved {
                    close()
                    next()
                }
            }
            // Its view models last as long as the sheet, not the activity.
            CompositionLocalProvider(LocalViewModelStoreOwner provides rememberViewModelStoreOwner()) {
                ProfileSwitcherSheet(
                    onDismiss = { closeThen {} },
                    onBusyChange = { switcherBusy = it },
                    // Closes the sheet itself, once the cover hides the app.
                    onOpenProfile = { choice -> unlessMoved { openChosenProfile(choice) } },
                    onAddProfile = { closeThen(addProfile) },
                    onManageProfiles = { closeThen { openPicker(startsManaging = true) } },
                    onAccountDestination = { destination ->
                        when (destination) {
                            ChangeAccountDestination.SignIn -> {
                                close()
                                openAccountSignIn()
                            }
                            ChangeAccountDestination.Picker, ChangeAccountDestination.CurrentPicker -> {
                                close()
                                openPickerAsRoot()
                            }
                            // The profile stays open below sign-in, so only while its account is still the open one.
                            ChangeAccountDestination.AddAccount -> closeThen(navController::openAddAccount)
                        }
                    },
                    onAddServer = { closeThen { navController.navigate(Route.ServerSetup.route) } },
                    // The picker hands over to the password change.
                    onPasswordChangeRequired = { closeThen(switchProfile) },
                )
            }
        }
    }
    ProfileOpeningCoverHost(profileCover)
    }
    }
    }
    }
    }
    }
    }
}

/** Route placeholder for a party player; the room, not the route, decides what plays. */
private const val PARTY_PLAYER_PLACEHOLDER_ID = "watch-party"

/**
 * Exact player redelivery is idempotent. Navigating the same concrete route
 * with launchSingleTop replaces the top entry and tears down active playback;
 * a different content/file/quality/track route must still navigate normally.
 */
private fun NavHostController.isDisplayingExactPlayerRoute(
    route: String,
    currentPlayerTarget: MobilePlayerRouteTarget?,
): Boolean {
    val entry = currentBackStackEntry ?: return false
    if (entry.destination.route != Route.Player.ROUTE) return false
    val arguments = entry.arguments ?: return false
    // A normal silo://play link is a solo-playback request. Never swallow it
    // merely because a Watch Party room currently happens to play the same
    // content/file.
    if (!arguments.getString("roomId").isNullOrBlank()) return false
    if (arguments.getString("libraryId") != null) return false
    val requestedTarget = playerRouteIntentOrNull(route) ?: return false
    return currentPlayerTarget?.let(requestedTarget::matches) == true
}

private val NavBackStackEntry.newServerSignIn: NewServerSignIn? get() = savedStateHandle[NewServerKey]

private fun NavHostController.entryOrNull(route: String): NavBackStackEntry? =
    runCatching { getBackStackEntry(route) }.getOrNull()

/**
 * Whether the screens below belong to a profile somebody opened: every stack
 * of profile screens has a tab at its root, and a picker above it asks again.
 */
private fun NavHostController.showsOpenProfile(): Boolean =
    Tab.entries.any { entryOrNull(it.route) != null } && entryOrNull(Route.ProfileSelection.route) == null

/**
 * Back from an account form: to the screen below it, or out of Silo the way
 * Android leaves an app's first screen.
 */
private fun NavHostController.leaveForm(activity: Activity?) {
    when {
        previousBackStackEntry != null -> popBackStack()
        activity?.isTaskRoot == true -> activity.moveTaskToBack(true)
        else -> activity?.finish()
    }
}

/**
 * The sign-in page among the open screens, also under another one, or null. A
 * page that replaces it has another id; one that is restored keeps its own.
 */
internal fun NavHostController.signInPageId(): Flow<String?> =
    currentBackStackEntryFlow.map { runCatching { getBackStackEntry(Route.Login.route) }.getOrNull()?.id }

/** Sign-in over the current screen, for someone new: the open account stays until they have signed in. */
private fun NavHostController.openAddAccount() {
    navigate(Route.Login.route) { launchSingleTop = true }
    currentBackStackEntry?.savedStateHandle?.set(AddsAccountKey, true)
}

/**
 * Opens a title picked from another title's "More like this" rail. The first
 * hop from a title pushes, so Back returns to that title. A hop from a page
 * such a rail opened replaces that page, so however many recommendations
 * someone follows, two Backs leave the chain: one to the title it started
 * from, one to wherever that title was opened. Picking the starting title
 * again goes back to it instead of opening a second copy.
 *
 * Returns whether a new page opened, so the caller can drop what the tapped
 * card handed to it otherwise.
 */
private fun NavHostController.navigateToRelatedItemDetail(contentId: String): Boolean {
    val current = currentBackStackEntry
    // A second tap on the same card, or on the title just returned to, can
    // arrive while the page is still changing; it opens nothing.
    if (current?.destination?.route == Route.ItemDetail.ROUTE && current.displayedDetailContentId() == contentId) {
        return false
    }
    if (current?.savedStateHandle?.get<Boolean>(OpenedFromRelatedRailKey) == true) {
        val start = previousBackStackEntry?.takeIf { it.destination.route == Route.ItemDetail.ROUTE }
        if (start?.displayedDetailContentId() == contentId) {
            popBackStack()
            return false
        }
        navigate(Route.ItemDetail(contentId).route) {
            popUpTo(Route.ItemDetail.ROUTE) { inclusive = true }
        }
    } else {
        navigate(Route.ItemDetail(contentId).route)
    }
    currentBackStackEntry?.takeIf { it !== current }?.savedStateHandle?.set(OpenedFromRelatedRailKey, true)
    return true
}

/**
 * The route the newly active server must pass through before pairing is
 * possible, or null when it can pair immediately.
 *
 * Same credential check `ServerListViewModel` uses to pick a switch
 * destination, including its preference for the registry entry's profile id
 * over the token manager's cached one.
 */
private suspend fun pairingAuthRouteOrNull(
    tokenManager: TokenManager,
    activeEntryProfileId: String?,
): String? {
    if (tokenManager.getAccessToken().isNullOrBlank()) return Route.Login.route
    val profileId = activeEntryProfileId ?: tokenManager.getProfileId()
    return if (profileId.isNullOrBlank()) Route.ProfileSelection.route else null
}

/**
 * The Settings overview's back-stack entry, which owns the SettingsViewModel
 * its sub-pages share. Falls back to the page's own entry should the overview
 * ever be missing from the stack, so the page still renders.
 */
@Composable
private fun settingsOwner(navController: NavHostController, entry: NavBackStackEntry): ViewModelStoreOwner =
    remember(entry) {
        runCatching { navController.getBackStackEntry(Route.Settings.route) }.getOrNull() ?: entry
    }
