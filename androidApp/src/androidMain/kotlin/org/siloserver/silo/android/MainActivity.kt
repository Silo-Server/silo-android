package org.siloserver.silo.android

import android.Manifest
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.lifecycleScope
import org.siloserver.silo.android.downloads.LEGACY_PUBLIC_DOWNLOAD_PERMISSION
import org.siloserver.silo.android.downloads.hasLegacyPublicDownloadPermission
import org.siloserver.silo.android.auth.ActiveProfileReset
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.profiles.ProfileLaunchAction
import org.siloserver.silo.android.profiles.launchOnlyProfileId
import org.siloserver.silo.android.profiles.profileLaunchAction
import org.siloserver.silo.android.push.PushNotificationPresenter
import org.siloserver.silo.android.ui.navigation.AppNavigation
import org.siloserver.silo.android.ui.navigation.ExternalRouteRequest
import org.siloserver.silo.android.ui.navigation.ExternalRouteRequestFactory
import org.siloserver.silo.android.ui.navigation.PhonePinLink
import org.siloserver.silo.android.ui.navigation.Route
import org.siloserver.silo.android.ui.navigation.SoloPlayer
import org.siloserver.silo.android.ui.navigation.clearConsumedExternalRouteRequest
import org.siloserver.silo.android.ui.navigation.contentDeepLinkRouteOrNull
import org.siloserver.silo.android.ui.navigation.ExternalRouteScope
import org.siloserver.silo.android.ui.navigation.notificationExternalRouteOrNull
import org.siloserver.silo.android.ui.navigation.deviceLoginPairRouteOrNull
import org.siloserver.silo.android.ui.navigation.hasLocalDownloadsForScope
import org.siloserver.silo.android.ui.navigation.hasOtherSession
import org.siloserver.silo.android.ui.navigation.hasSingleOpenTile
import org.siloserver.silo.android.ui.navigation.onlyOpenTile
import org.siloserver.silo.android.ui.navigation.inviteClaimRouteOrNull
import org.siloserver.silo.android.ui.navigation.isPhonePinLink
import org.siloserver.silo.android.ui.navigation.notificationNavigationRouteOrNull
import org.siloserver.silo.android.ui.navigation.phonePinLinkOrNull
import org.siloserver.silo.android.ui.navigation.shouldStartOnDownloads
import org.siloserver.silo.android.ui.screens.pin.PhonePinController
import org.siloserver.silo.android.ui.screens.pin.PhonePinRequests
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartyHandoff
import org.siloserver.silo.android.ui.screens.watchparty.watchPartyAppLinkOrNull
import org.siloserver.silo.android.ui.screens.watchparty.watchPartyInviteRoute
import org.siloserver.silo.common.i18n.AppLanguageStore
import org.siloserver.silo.common.i18n.AppLocales
import org.siloserver.silo.common.watchparty.WatchPartyExperiment
import org.siloserver.silo.android.ui.screens.onboarding.OnboardingTourLocalCache
import org.siloserver.silo.android.ui.theme.SiloTheme
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.profiles.ProfileAwayTracker
import org.siloserver.silo.common.profiles.ProfileLaunchBehavior
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.common.profiles.ProfileSelectionPrompt
import org.siloserver.silo.common.profiles.profileSelectionPrompt
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.ServerDrivenConfigRefresher
import org.siloserver.silo.common.startup.StartupArtworkPlan
import org.siloserver.silo.common.startup.warmAuthenticatedStartup
import org.siloserver.silo.common.startup.warmPlaybackStartup
import org.siloserver.silo.common.startup.warmProfileSelectionStartup
import org.siloserver.silo.common.ui.components.StartupSplashVideo
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.requiresApproval
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.ProfileCommitResult
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SavedServerCheck
import org.siloserver.silo.repository.SavedServerValidator
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.repository.port.HomeCachePort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent.get

class MainActivity : ComponentActivity() {

    companion object {
        // The startup splash plays once per process (a genuine cold launch). It
        // survives Activity recreation / return-from-background so we don't replay
        // it on warm re-open; a process death resets it, which is itself a cold
        // start. Mirrors the TV-side flag in MainTvActivity.
        @Volatile
        private var hasShownColdSplash = false

        // Profile Selection's launch rule applies once per process; a later
        // Activity in the same process (Back left Silo, then it was reopened)
        // follows the return rule instead. Mirrors MainTvActivity.
        @Volatile
        private var hasResolvedLaunchProfile = false

        // Whether that launch asked who's watching. Until a profile is picked
        // the question stands, also after the page for an unusable server.
        @Volatile
        private var launchAskedForProfile = false

        private const val EXTRA_HANDED_ON = "org.siloserver.silo.HANDED_ON"

        // Saved accounts migrated from one-account-per-server lack their
        // server user id and username; fill them in once per process.
        @Volatile
        private var hasStartedAccountBackfill = false

        /**
         * Set on the launch Intent once its external route has been delivered.
         * `putExtra` mutates the process-local Intent, which covers ordinary
         * in-process Activity recreation but NOT process death — the system may
         * rebuild the task from the original launch Intent, without this. The
         * saved-state route below is what covers that case; this is the fast
         * path.
         */
        private const val EXTRA_EXTERNAL_ROUTE_CONSUMED =
            "org.siloserver.silo.EXTERNAL_ROUTE_CONSUMED"

        /**
         * Stands in for an active server whose identity could not be read, so a
         * scope built from it matches nothing instead of everything.
         */
        private const val UNRESOLVED_IDENTITY = "silo:unresolved-identity"

        /** [consumedExternalRoute] for a `silo://pin` link, whose code must not be saved. */
        private const val PHONE_PIN_CONSUMED = "phone_pin"

        /** Saved-state key for [consumedExternalRoute]. */
        private const val STATE_CONSUMED_EXTERNAL_ROUTE =
            "org.siloserver.silo.CONSUMED_EXTERNAL_ROUTE"

        /**
         * Longest a launch with no remembered profile waits for the server's
         * profile list before the cached list decides. The splash is still
         * playing meanwhile.
         */
        private const val LAUNCH_PROFILE_LIST_TIMEOUT_MS = 3_000L

        /** Start routes that open the active server; Change Account and Downloads don't need it. */
        private val serverStartRoutes =
            setOf(Route.Home.route, Route.OnboardingTour.route, Route.ProfileSelection.route, Route.Login.route)
    }

    private val externalRouteRequestFactory = ExternalRouteRequestFactory()
    // Retain the latest request even while Compose is between collectors (for
    // example while an existing top Activity is being resumed by onNewIntent).
    // A replay-free SharedFlow can silently drop exactly that warm delivery.
    private val pendingExternalRouteRequests = MutableStateFlow<ExternalRouteRequest?>(null)

    /**
     * The external route already delivered for the Intent this Activity was
     * launched with, carried across process death in saved state so a restored
     * task cannot replay a link the user already followed and navigated away
     * from.
     */
    private var consumedExternalRoute: String? = null

    // POST_NOTIFICATIONS is required on Android 13+ for any notification —
    // download progress / completion notifications silently never appear
    // without it.
    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* fire-and-forget */ }
    private val requestLegacyPublicDownloadPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* fire-and-forget */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (yieldToFirstCopy()) return
        if (savedInstanceState == null) keepVideoSmallFor(intent)
        consumedExternalRoute = savedInstanceState?.getString(STATE_CONSUMED_EXTERNAL_ROUTE)
        enableEdgeToEdge()
        maybeRequestNotificationPermission()
        maybeRequestLegacyPublicDownloadPermission()

        // Recents and a warm return to Silo show a snapshot of its last screen.
        // When Profile Selection asks, that is the previous viewer's profile,
        // so keep no snapshot then (Android 13+; earlier versions have no
        // equivalent short of blocking screenshots altogether).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            lifecycleScope.launch {
                get<ProfileLaunchPreferences>(ProfileLaunchPreferences::class.java).state
                    .map { it.behavior == ProfileLaunchBehavior.Automatic }
                    .distinctUntilChanged()
                    .collect { automatic -> setRecentsScreenshotEnabled(automatic) }
            }
        }

        setContent {
            var startRoute by remember { mutableStateOf<String?>(null) }
            var serverCheck by remember { mutableStateOf<SavedServerCheck?>(null) }
            val pendingExternalRoute by pendingExternalRouteRequests.collectAsState()
            var splashPlaybackComplete by remember { mutableStateOf(hasShownColdSplash) }
            // Profile Selection: from the moment Silo returns and the setting
            // asks, cover the previous profile's screens until Who's Watching
            // has replaced them (AppNavigation lifts the request).
            val profileAwayTracker = remember { get<ProfileAwayTracker>(ProfileAwayTracker::class.java) }
            val profileCoverVisible by profileAwayTracker.selectionRequired.collectAsState()

            LaunchedEffect(Unit) {
                // Also after Back closed Silo while its process stayed, which
                // plays no splash. Not when Android recreates this screen.
                val opened = !splashPlaybackComplete || savedInstanceState == null
                val route = resolveStartDestination()
                startRoute = route
                // Capture unconditionally: a notification tapped while the
                // user still has to sign in / pick a profile should land on
                // its target after auth instead of being silently dropped.
                // The pending route is only consumed once the main graph is
                // showing, so pre-auth starts just hold it.
                // Skip an Intent whose route was already delivered: it is only
                // still here because the Activity retains it.
                if (intent?.getBooleanExtra(EXTRA_EXTERNAL_ROUTE_CONSUMED, false) != true) {
                    queueExternalRouteFrom(intent)
                }
                launchAuthenticatedStartupWarmup(route)
                launchAccountBackfill()
                // While the splash plays, ask whether the server can still be
                // used (silo-apple `checkInitialState`). The launch never
                // waits for this: an answer after the splash replaces the
                // saved route only while its first screen still shows.
                if (opened && route in serverStartRoutes) {
                    val check = get<SavedServerValidator>(SavedServerValidator::class.java).check()
                    val sessionEnded = get<TokenManager>(TokenManager::class.java).getAccessToken().isNullOrBlank()
                    when {
                        // AppNavigation shows a late problem, and hears by
                        // itself of a session that ends from now on.
                        splashPlaybackComplete -> Unit
                        check is SavedServerCheck.Recovery -> startRoute = Route.ServerRecovery(check).route
                        sessionEnded -> startRoute = routeWithoutSession()
                    }
                    serverCheck = check
                } else if (opened) {
                    serverCheck = SavedServerCheck.Undecided
                }
            }

            SiloTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val resolvedRoute = startRoute
                    if (resolvedRoute == null || !splashPlaybackComplete) {
                        // iOS StartupSplashView parity: the video plays in a
                        // SMALL centered box — min(60% of screen width, 320dp)
                        // on black — not full-bleed (QA 2026-07-08).
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black),
                        ) {
                            val videoWidth = minOf(maxWidth * 0.6f, 320.dp)
                            StartupSplashVideo(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .width(videoWidth)
                                    .aspectRatio(16f / 9f),
                                backgroundColor = Color.Black,
                                // iOS parity: video end or 4s, whichever first
                                // (StartupSplashView maximumDisplayDuration).
                                maxVisibleMillis = 4_000L,
                                onPlaybackComplete = {
                                    splashPlaybackComplete = true
                                    hasShownColdSplash = true
                                },
                            )
                        }
                    } else {
                        Box(modifier = Modifier.fillMaxSize()) {
                            AppNavigation(
                                startDestination = resolvedRoute,
                                serverCheck = serverCheck,
                                resolveLaunchRoute = ::resolveStartDestination,
                                pendingExternalRoute = pendingExternalRoute,
                                onRequeueExternalRoute = { route ->
                                    // A fresh request: clear the consumed marker so
                                    // this re-delivery is not mistaken for the
                                    // already-followed original.
                                    consumedExternalRoute = null
                                    intent?.removeExtra(EXTRA_EXTERNAL_ROUTE_CONSUMED)
                                    pendingExternalRouteRequests.value =
                                        externalRouteRequestFactory.create(route)
                                },
                                onExternalRouteConsumed = { consumedRequest ->
                                    // Record the delivery in two places. The Intent
                                    // extra covers in-process Activity recreation,
                                    // which re-parses the retained Intent in
                                    // onCreate and would otherwise yank the user
                                    // back to a link they already followed. It is
                                    // process-local, so the saved-state route below
                                    // is what covers process death.
                                    intent?.putExtra(EXTRA_EXTERNAL_ROUTE_CONSUMED, true)
                                    consumedExternalRoute = consumedRequest.route
                                    pendingExternalRouteRequests.update { pendingRequest ->
                                        clearConsumedExternalRouteRequest(
                                            pendingRequest = pendingRequest,
                                            consumedRequest = consumedRequest,
                                        )
                                    }
                                },
                            )
                            if (profileCoverVisible) ProfileCover()
                        }
                    }
                }
            }
        }
    }

    /**
     * Opening Silo while the video player covers it can start a second copy of
     * this activity on top of both. A link goes to the first copy instead,
     * which closes the player above it. Anything else, such as Silo's icon,
     * names no page, so it only uncovers what was showing. A copy in another
     * app's task stays there, and a link is handed on once, so two copies never
     * pass it back and forth.
     */
    private fun yieldToFirstCopy(): Boolean {
        if (isTaskRoot || intent.getBooleanExtra(EXTRA_HANDED_ON, false)) return false
        if (taskBaseActivity() != componentName) return false
        // Finish first, or Android gives the link back to this copy.
        finish()
        if (intent.data != null || intent.hasExtra(PushNotificationPresenter.EXTRA_NAV_ROUTE)) {
            startActivity(
                Intent(intent)
                    .setClass(this, MainActivity::class.java)
                    .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_HANDED_ON, true),
            )
        }
        return true
    }

    /** The first activity of this one's task, also when Android has yet to restore it. */
    @Suppress("DEPRECATION") // TaskInfo.taskId needs Android 10.
    private fun taskBaseActivity(): ComponentName? =
        getSystemService(ActivityManager::class.java).appTasks
            // Another task, such as the small video window's, can close while this reads it.
            .firstNotNullOfOrNull { task -> runCatching { task.taskInfo }.getOrNull()?.takeIf { it.id == taskId } }
            ?.baseActivity

    override fun onStart() {
        super.onStart()
        get<SiloPresence>(SiloPresence::class.java).onStart()
        val refresher = get<ServerDrivenConfigRefresher>(ServerDrivenConfigRefresher::class.java)
        lifecycleScope.launch(Dispatchers.IO) { refresher.refreshIfStale() }
        // A return to Silo: the open account's profiles and profile limit
        // may have changed elsewhere, and the profile switcher reads both.
        // The launch refreshes every account (launchAccountBackfill).
        if (hasStartedAccountBackfill) refreshOpenAccountProfiles()
        // A language chosen in system settings while Silo was away.
        get<AppLanguageStore>(AppLanguageStore::class.java).check(this)
    }

    // Before Android 13 the app language is applied here (from 13 the
    // platform does it), and a device language without a catalog is shown as
    // its stand-in on every version (D64).
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocales.wrap(newBase))
    }

    // `locale|layoutDirection` are handled in place, so a language chosen in
    // system settings while this stays started (beside picture-in-picture, split
    // screen) arrives here rather than as a recreation.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // attachBaseContext fixed this activity's locale; a change it can't take in place
        // recreates it.
        if (AppLocales.needsRecreate(this)) return recreate()
        get<AppLanguageStore>(AppLanguageStore::class.java).check(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        consumedExternalRoute?.let { outState.putString(STATE_CONSUMED_EXTERNAL_ROUTE, it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A genuinely new Intent has not been consumed, whatever the old one
        // carried.
        intent.removeExtra(EXTRA_EXTERNAL_ROUTE_CONSUMED)
        consumedExternalRoute = null
        setIntent(intent)
        keepVideoSmallFor(intent)
        lifecycleScope.launch { queueExternalRouteFrom(intent) }
    }

    /** A link, notification or shortcut opens something else than the video. Silo's icon doesn't. */
    private fun keepVideoSmallFor(intent: Intent) {
        if (intent.action != Intent.ACTION_MAIN) get<SoloPlayer>(SoloPlayer::class.java).keepSmall()
    }

    // As on iPhone: back in Silo, a video that went small as the viewer left fills the screen again.
    override fun onResume() {
        super.onResume()
        get<SiloPresence>(SiloPresence::class.java).onResume(SiloWindow.App)
        get<SoloPlayer>(SoloPlayer::class.java).returnToVideo(this)
    }

    override fun onPause() {
        super.onPause()
        get<SiloPresence>(SiloPresence::class.java).onPause()
    }

    /**
     * Mirrors iOS scene-resign / app-background flush — when the user
     * sends the app to the background, drain any debounced device
     * settings so the next session sees what they just toggled. Without
     * this, a process death within the 750ms debounce window would lose
     * the write.
     */
    override fun onStop() {
        super.onStop()
        get<SiloPresence>(SiloPresence::class.java).onStop(isChangingConfigurations)
        val store = get<PlayerSettingsStore>(PlayerSettingsStore::class.java)
        lifecycleScope.launch { store.flushPendingDeviceSettings() }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val perm = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) return
        requestNotificationPermission.launch(perm)
    }

    private fun maybeRequestLegacyPublicDownloadPermission() {
        if (hasLegacyPublicDownloadPermission(this)) return
        requestLegacyPublicDownloadPermission.launch(LEGACY_PUBLIC_DOWNLOAD_PERMISSION)
    }


    /**
     * Parses an Intent into a pending external route, tagged with the identity
     * it is only meaningful under.
     *
     * Everything that can wait through authentication has to declare its scope,
     * because "wait" can mean days for a notification PendingIntent and several
     * profile switches:
     *  - a pairing link names its issuing SERVER ORIGIN;
     *  - a notification was generated for one profile's inbox on one server, so
     *    it carries the identity stamped on it at post time;
     *  - a content link (`silo://item`, `silo://play`) carries no identity of
     *    its own, but its ids are server-local — so it is pinned to whoever is
     *    signed in when the link arrives. Arriving signed-out pins nothing,
     *    which is what lets a link opened before login still work after it.
     */
    @VisibleForTesting
    internal suspend fun queueExternalRouteFrom(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_EXTERNAL_ROUTE_CONSUMED, false) == true) return

        // A TV asking for a PIN (silo://pin). Its code is a secret, so it goes
        // straight to the keypad, never into a route. The marker keeps a
        // restored task from opening it again, and the flag one that Back
        // closed, which Recents starts anew with the same link.
        if (isPhonePinLink(intent?.dataString)) {
            intent?.putExtra(EXTRA_EXTERNAL_ROUTE_CONSUMED, true)
            if (consumedExternalRoute == PHONE_PIN_CONSUMED) return
            if ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            consumedExternalRoute = PHONE_PIN_CONSUMED
            openPhonePin(phonePinLinkOrNull(intent?.dataString))
            return
        }

        // A Roku's pairing link (silo://cast), usually its Connect a Phone QR
        // code scanned with the camera. It names no server or profile and
        // opens no screen: the Roku joins the TV picker, with its pairing key
        // when it requires one.
        if (intent?.dataString?.startsWith("silo://cast", ignoreCase = true) == true) {
            intent.putExtra(EXTRA_EXTERNAL_ROUTE_CONSUMED, true)
            val roku = get<SiloCastController>(SiloCastController::class.java).addPairingLink(intent.dataString.orEmpty())
            val message = if (roku != null) {
                "Added ${roku.name}. Choose it from Remote Control."
            } else {
                "That Roku pairing code isn't valid. Scan it again from Connect a Phone."
            }
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
            return
        }

        // NOT gated on the active server. The route carries its issuing origin
        // and the pairing destination refuses — and explains — a mismatch, with
        // a switch action. Dropping it here was silent: the user scanned a code
        // and nothing happened. A link whose origin cannot be read does not
        // parse into a route at all.
        val deviceRoute = deviceLoginPairRouteOrNull(intent?.dataString)
        // Rejected outright unless it says whose it is — see
        // [notificationExternalRouteOrNull].
        val notification = notificationExternalRouteOrNull(
            route = notificationRouteOrNull(intent),
            serverId = intent?.getStringExtra(PushNotificationPresenter.EXTRA_SERVER_ID),
            profileId = intent?.getStringExtra(PushNotificationPresenter.EXTRA_PROFILE_ID),
            accountId = intent?.getStringExtra(PushNotificationPresenter.EXTRA_ACCOUNT_ID),
        )
        val notificationRoute = notification?.first
        val contentRoute = contentDeepLinkRouteOrNull(intent?.dataString)
        val inviteRoute = inviteClaimRouteOrNull(intent?.dataString)
        // A Watch Party invitation (silo://watch-party). Ignored while Watch
        // Party is turned off (D1). The join token stays in memory in
        // WatchPartyHandoff; the route, and the consumed-route marker saved
        // across process death, carry only an opaque id derived from it.
        val partyLink = watchPartyAppLinkOrNull(intent?.dataString)
            ?.takeIf { get<WatchPartyExperiment>(WatchPartyExperiment::class.java).enabled.value }
        val partyRoute = partyLink?.let(::watchPartyInviteRoute)

        val route = notificationRoute ?: contentRoute ?: deviceRoute ?: inviteRoute ?: partyRoute ?: return
        if (route == consumedExternalRoute) return

        val scope = when {
            // Unscoped for DELIVERY: the pairing screen owns the server check,
            // so the request must actually arrive for it to be explained.
            route === deviceRoute -> ExternalRouteScope.Unscoped
            // Non-null by construction: `route` is only this when `notification`
            // produced it, and that requires a complete identity.
            route === notificationRoute -> checkNotNull(notification).second
            route === contentRoute -> currentIdentityScope()
            // Like an invite claim, a party invitation names its own server
            // and usually arrives before sign-in or profile selection, so it
            // must NOT be pinned to the identity at arrival: signing in moves
            // the identity generation and would drop it. The hub joins only
            // when the invitation's server is the active one, under whoever is
            // signed in by then; a newer link still replaces it.
            // An invite claim carries its own target server and is designed to
            // work before authentication, so it must NOT be pinned either.
            else -> ExternalRouteScope.Unscoped
        }

        if (route === partyRoute && partyLink != null) {
            get<WatchPartyHandoff>(WatchPartyHandoff::class.java).offerInvite(partyLink)
        }
        pendingExternalRouteRequests.value =
            externalRouteRequestFactory.create(route = route, scope = scope)
    }

    /** On a server this phone doesn't have, the browser takes the PIN: the app contacts only saved servers. */
    private fun openPhonePin(link: PhonePinLink?) {
        val controller = get<PhonePinController>(PhonePinController::class.java)
        if (link == null) return controller.openUnreadable()
        val requests = get<PhonePinRequests>(PhonePinRequests::class.java)
        controller.open {
            val request = requests.find(link)
            if (request == null) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link.browserUrl))) }
            }
            request
        }
    }

    /**
     * One cohesive read of the live identity.
     *
     * Reading the server and profile through separate getters could tear across
     * a switch — the cached server id from before it, the profile id from after
     * — producing a hybrid identity that belongs to nobody, which then either
     * consumes a valid one-shot route or weakens it with a null wildcard.
     */
    private suspend fun currentIdentityScope(): ExternalRouteScope {
        val scope = get<TokenManager>(TokenManager::class.java).snapshotCurrentScope()
        if (scope != null) {
            return ExternalRouteScope.Identity(
                serverId = scope.serverId,
                profileId = scope.profileId,
                identityGeneration = scope.identityGeneration,
                accountId = scope.accountId,
            )
        }
        // A null snapshot means "no active server" — nothing to pin to, and the
        // link must survive setup and login. But it ALSO means "snapshotting
        // failed" or "this manager does not model scopes", and turning those
        // into a wildcard would quietly unpin a link that should have been
        // pinned. Only an actually-absent server is allowed to be unpinned.
        val registry = get<ServerRegistry>(ServerRegistry::class.java)
        return if (registry.activeServerId.value == null) {
            ExternalRouteScope.Identity(serverId = null, profileId = null)
        } else {
            // An active server we cannot describe: pin to something nothing
            // matches rather than to everything.
            ExternalRouteScope.Identity(serverId = UNRESOLVED_IDENTITY, profileId = null)
        }
    }

    private fun notificationRouteOrNull(intent: Intent?): String? =
        notificationNavigationRouteOrNull(
            intent?.getStringExtra(PushNotificationPresenter.EXTRA_NAV_ROUTE),
        )

    private fun String.isAuthenticatedStartRoute(): Boolean =
        this == Route.Home.route || this == Route.Downloads.route

    /** The start route while the active account has no session. */
    private fun routeWithoutSession(): String =
        if (get<ServerRegistry>(ServerRegistry::class.java).hasOtherSession()) Route.ChangeAccount.ROUTE else Route.Login.route

    /**
     * Decides which auth-flow screen to land on.
     *
     * The [ServerRegistry] is the source of truth for which servers are saved
     * and which one is active. The [TokenManager] holds the per-server tokens
     * for the active entry — both are loaded from EncryptedSharedPreferences
     * during DI construction, so by the time we run we just consult them.
     *
     *  - No active server → `ServerSetup` (registry is empty)
     *  - Active server but no access token → `Login`
     *  - Tokens but no profile selected for THIS server → `ProfileSelection`
     *    (its only profile, with no PIN, opens without it)
     *  - Profile Selection asks → `ProfileSelection`, or `ChangeAccount` when
     *    several accounts are saved
     *  - All set → `Home`
     */
    private suspend fun resolveStartDestination(): String {
        val registry = get<ServerRegistry>(ServerRegistry::class.java)
        val tokenManager = get<TokenManager>(TokenManager::class.java)
        val processStart = !hasResolvedLaunchProfile

        // NOTE: a device link is deliberately NOT returned as the start
        // destination. It used to be, which put Pair Device at the root of a
        // signed-out app: its "Sign In" pushed Login, and the successful login
        // then cleared the whole stack with popUpTo(0), losing the pairing
        // request entirely. It is queued as a pending external route instead,
        // so the normal server/token/profile gates run first and the pairing
        // screen arrives on top of an authenticated stack — which also means
        // its Back/Done has somewhere real to return to.

        val authRepository = get<AuthRepository>(AuthRepository::class.java)
        val launchPreferences = get<ProfileLaunchPreferences>(ProfileLaunchPreferences::class.java)

        // Automatic reopens the last tile (multi-account spec §4.2), whichever
        // server and account it is on. The registry normally still has that
        // account active; it differs when another account was opened, or its
        // sign-in left unfinished, before a profile was chosen there. A tile
        // that is gone falls through to the picker.
        if (processStart && launchPreferences.state.value.behavior == ProfileLaunchBehavior.Automatic) {
            launchPreferences.tileElsewhere(registry.accounts.value, registry.activeAccountId.value)?.let { (tile, opensProfile) ->
                authRepository.switchToAccount(tile.serverId, tile.accountId, keepsProfile = opensProfile)
            }
        }

        val activeEntry = registry.activeEntry.value
            ?: return Route.ServerSetup.route

        // Restored servers were probed by whichever build saved them (or never,
        // before the v2 pilot); re-establish the contract verdict once per launch.
        // A stored UPDATE_REQUIRED may be stale (server upgraded since), and a
        // stored UNKNOWN (first launch after upgrading the app) passes the gate,
        // so authenticated startup consumers would race the probe and could
        // receive raw v2 404s from a v1-only server. Both wait (bounded) for
        // the probe before routing; only a settled V2 skips the wait. A null
        // result (V2, timeout, or failure) makes the name refresh re-probe.
        val knownContract = kotlinx.coroutines.withContext(Dispatchers.IO) {
            authRepository.awaitContractRefreshIfUnsettled()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            authRepository.refreshActiveServerName(knownContract = knownContract)
        }

        val cleartextConsent = get<org.siloserver.silo.network.CleartextOriginConsent>(
            org.siloserver.silo.network.CleartextOriginConsent::class.java,
        )
        if (cleartextConsent.requiresApproval(activeEntry.url)) {
            return Route.ServerSetup.route
        }

        // No signed-in account here (signed out, its sign-in expired, or a
        // new account's sign-in left unfinished): Change Account while
        // another account still has a session, else sign-in (an expired
        // account's username filled in).
        val accessToken = tokenManager.getAccessToken()
        if (accessToken.isNullOrBlank()) {
            return routeWithoutSession()
        }

        // Profile Selection (silo-apple `ProfileLaunchState.resolution`). A
        // process start applies the launch rule: Every Time, or a timed choice
        // whose away interval ran out while Silo was closed. A later Activity
        // in this process follows the return rule the away tracker evaluated
        // in onStart. Applied below, after the offline check.
        val profileAwayTracker = get<ProfileAwayTracker>(ProfileAwayTracker::class.java)
        val selectionRequired = if (processStart) {
            // A process the playback service started (Android's media
            // resumption) can already be playing this profile's audiobook;
            // that is use of the profile, as on a return.
            (launchPreferences.requiresSelectionAtLaunch() && !profileAwayTracker.keepsProfileActive())
                .also { launchAskedForProfile = it }
        } else {
            // Also an interval still recorded with no request up: one that
            // ended while the page for an unusable server was showing.
            profileAwayTracker.selectionRequired.value ||
                (launchAskedForProfile && tokenManager.getProfileId().isNullOrBlank()) ||
                (launchPreferences.requiresSelectionAfterBackground() && !profileAwayTracker.keepsProfileActive())
        }
        val savedAccounts = registry.accounts.value.size

        // Profile id is per-server: prefer the registry entry's saved value,
        // fall back to whatever the token manager has cached.
        val rememberedProfileId = activeEntry.profileId ?: tokenManager.getProfileId()
        val profileId: String = if (!rememberedProfileId.isNullOrBlank()) {
            rememberedProfileId
        } else {
            // No profile is open. When Profile Selection asks and several
            // accounts are saved, Change Account takes the picker's place.
            val prompt = profileSelectionPrompt(selectionRequired, savedAccounts, onlyProfileNeedsNoChoice = false)
            if (prompt == ProfileSelectionPrompt.ChangeAccount) return Route.ChangeAccount.ROUTE
            // The open account's only profile, with no PIN, opens here, so
            // a one-tile picker is never drawn.
            openOnlyProfileAtLaunch(registry) ?: return Route.ProfileSelection.route
        }
        // With one account saved, its only profile, with no PIN, is never
        // asked for. A profile opened just above is that profile, by the
        // list that decided it, whatever the cached list says.
        val openedOnlyProfile = rememberedProfileId.isNullOrBlank()
        val prompt = profileSelectionPrompt(
            selectionRequired = selectionRequired,
            savedAccounts = savedAccounts,
            onlyProfileNeedsNoChoice = openedOnlyProfile || registry.hasSingleOpenTile(),
        )

        // Offline-with-downloads fast path: if local media exists and either
        // the device has no network OR the configured Silo server fails the
        // authoritative health probe, land directly on Downloads instead of
        // greeting the user with a dead Home request.
        // Filesystem walk + health probe off the main dispatcher: this runs
        // in a main-thread LaunchedEffect during cold start and would
        // otherwise block first-frame work.
        val hasDownloads = kotlinx.coroutines.withContext(Dispatchers.IO) {
            hasLocalDownloads(activeEntry.id, activeEntry.accountId, profileId)
        }
        val online = isOnline()
        val canUseServer = if (hasDownloads && online) {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                get<ServerReachabilityMonitor>(ServerReachabilityMonitor::class.java).retryNow().canUseServer
            }
        } else {
            online
        }
        val startsOnDownloads = shouldStartOnDownloads(
            hasLocalDownloads = hasDownloads,
            isDeviceOnline = online,
            canUseServer = canUseServer,
        )
        when (
            val action = profileLaunchAction(prompt = prompt, startsOfflineOnDownloads = startsOnDownloads)
        ) {
            ProfileLaunchAction.AskWhoIsWatching, ProfileLaunchAction.AskWhichAccount -> {
                // Cleared before the next screen loads; losing its PIN proof
                // makes a protected profile ask for its PIN again.
                get<ActiveProfileReset>(ActiveProfileReset::class.java).clearActiveProfile()
                hasResolvedLaunchProfile = true
                // Several accounts are saved: whose account comes first, with
                // no profile open while Change Account shows.
                return if (action == ProfileLaunchAction.AskWhichAccount) {
                    Route.ChangeAccount.ROUTE
                } else {
                    Route.ProfileSelection.route
                }
            }
            // The away interval stays recorded, so Silo asks once the server
            // can be reached again (AppNavigation watches for it). Every Time
            // can ask with none recorded, so start one.
            ProfileLaunchAction.KeepProfileOffline ->
                if (launchPreferences.state.value.backgroundedAtMs == null) launchPreferences.markBackgrounded()
            ProfileLaunchAction.KeepProfile -> if (processStart) launchPreferences.clearBackgroundedAt()
        }
        // Only once applied, as on the TV: an Activity recreated while this
        // was suspended must still apply the launch rule.
        hasResolvedLaunchProfile = true
        if (startsOnDownloads) return Route.Downloads.route

        // A warm start would otherwise bypass the tour gate entirely (e.g.
        // process death mid-tour). Once completion is confirmed the local
        // cache short-circuits inside the gate, so this costs nothing on
        // launches after the first; the gate itself fails open to Home on
        // any error, so it can't strand an offline start.
        val tourCache = get<OnboardingTourLocalCache>(OnboardingTourLocalCache::class.java)
        if (!tourCache.isDone(activeEntry.id, activeEntry.accountId, profileId)) {
            return Route.OnboardingTour.route
        }

        return Route.Home.route
    }

    /**
     * Opens the open account's only profile, when it has no PIN, and returns
     * its id; null sends the launch to the picker. The server's current list
     * decides when it answers within [LAUNCH_PROFILE_LIST_TIMEOUT_MS], as the
     * picker's own load does on TV; the account's cached list decides when
     * it does not (see [launchOnlyProfileId]).
     */
    private suspend fun openOnlyProfileAtLaunch(registry: ServerRegistry): String? {
        val profileRepository = get<ProfileRepository>(ProfileRepository::class.java)
        val scope = profileRepository.captureIdentityScope()
        val fresh = kotlinx.coroutines.withTimeoutOrNull(LAUNCH_PROFILE_LIST_TIMEOUT_MS) {
            kotlinx.coroutines.withContext(Dispatchers.IO) { profileRepository.listProfiles() }
        }
        val onlyId = launchOnlyProfileId(fresh, registry.onlyOpenTile()?.id) ?: return null
        val opened = profileRepository.selectProfile(onlyId, expectedScope = scope)
        return onlyId.takeIf { opened == ProfileCommitResult.Committed }
    }

    private fun launchAuthenticatedStartupWarmup(startRoute: String) {
        // A launch that lands on profile selection still warms the profile
        // list + avatar art so the grid paints finished after the splash
        // (Apple's prefetchForInitialRoute(.needsProfile)).
        if (startRoute == Route.ProfileSelection.route) {
            lifecycleScope.launch(Dispatchers.IO) {
                // The picker can open with no signed-in account; nothing to warm then.
                if (get<TokenManager>(TokenManager::class.java).getAccessToken().isNullOrBlank()) return@launch
                warmProfileSelectionStartup(
                    context = applicationContext,
                    profileRepository = get(ProfileRepository::class.java),
                    serverUrl = get<ServerRegistry>(ServerRegistry::class.java).activeEntry.value?.url,
                )
            }
            return
        }
        if (startRoute != Route.Home.route) return
        lifecycleScope.launch(Dispatchers.IO) {
            warmAuthenticatedStartup(
                context = applicationContext,
                authRepository = get(AuthRepository::class.java),
                profileRepository = get(ProfileRepository::class.java),
                personalDataRepository = get(PersonalDataRepository::class.java),
                sectionRepository = get(SectionRepository::class.java),
                homeCache = get(HomeCachePort::class.java),
                identityTransitions = get<org.siloserver.silo.network.IdentityTransitionBarrier>(
                    org.siloserver.silo.network.IdentityTransitionBarrier::class.java,
                ),
                serverUrl = get<ServerRegistry>(ServerRegistry::class.java).activeEntry.value?.url,
                artworkPlan = StartupArtworkPlan.phone(),
                warmPlayback = {
                    val entry = get<ServerRegistry>(ServerRegistry::class.java).activeEntry.value
                    warmPlaybackStartup(
                        playerSettingsStore = get(org.siloserver.silo.common.settings.PlayerSettingsStore::class.java),
                        playbackRepository = get(org.siloserver.silo.repository.PlaybackRepository::class.java),
                        capabilityDetector = get(org.siloserver.silo.common.player.PlaybackCapabilityDetector::class.java),
                        mediaClient = get(
                            okhttp3.OkHttpClient::class.java,
                            org.siloserver.silo.common.di.PLAYER_TRANSPORT_OKHTTP_QUALIFIER,
                        ),
                        serverUrl = entry?.url,
                        warmOfflineMedia = {
                            get<org.siloserver.silo.common.downloads.OfflineMediaResolver>(
                                org.siloserver.silo.common.downloads.OfflineMediaResolver::class.java,
                            ).warm(
                                serverId = entry?.id.orEmpty(),
                                accountId = entry?.accountId.orEmpty(),
                                profileId = entry?.profileId.orEmpty(),
                            )
                        },
                    )
                },
            )
        }
    }

    /** Brings the open account's cached profiles and profile limit up to date, in the background. */
    private fun refreshOpenAccountProfiles() {
        val accountId = get<ServerRegistry>(ServerRegistry::class.java).activeAccountId.value ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                get<org.siloserver.silo.repository.AccountProfilesRefresher>(
                    org.siloserver.silo.repository.AccountProfilesRefresher::class.java,
                ).refresh(accountId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best effort: the cached list and limit stand.
            }
        }
    }

    /**
     * Background, once per process: fill in migrated accounts' identities
     * (§5) and refresh every account's cached profiles and profile limits,
     * for the picker and the profile switcher. An account whose only
     * profile opens without the picker never loads them there.
     */
    private fun launchAccountBackfill() {
        if (hasStartedAccountBackfill) return
        hasStartedAccountBackfill = true
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { get<AuthRepository>(AuthRepository::class.java).backfillAccountIdentities() }
            runCatching {
                get<org.siloserver.silo.repository.AccountProfilesRefresher>(
                    org.siloserver.silo.repository.AccountProfilesRefresher::class.java,
                ).refreshAll()
            }
        }
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
            ?: return true   // unknown — assume online so we don't surprise online users
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun hasLocalDownloads(serverId: String, accountId: String?, profileId: String): Boolean {
        val storage = get<org.siloserver.silo.common.downloads.DownloadStorage>(
            org.siloserver.silo.common.downloads.DownloadStorage::class.java
        )
        return hasLocalDownloadsForScope(storage, serverId, accountId, profileId)
    }
}

/**
 * Hides one profile's screens while Silo decides whether to ask who is
 * watching. Swallows touches too, so nothing under it can be tapped meanwhile.
 */
@Composable
internal fun ProfileCover() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
            },
    )
}
