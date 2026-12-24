package org.siloserver.silo.android

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresApi
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject
import org.siloserver.silo.android.profiles.ProfileReturnDecision
import org.siloserver.silo.android.ui.navigation.RemoteEntry
import org.siloserver.silo.android.ui.navigation.RemoteOverlays
import org.siloserver.silo.android.ui.navigation.SoloPlayer
import org.siloserver.silo.android.ui.navigation.SoloPlayerWindow
import org.siloserver.silo.android.ui.navigation.awaitPlayerGone
import org.siloserver.silo.android.ui.navigation.continuesPlaying
import org.siloserver.silo.android.ui.navigation.playerDestination
import org.siloserver.silo.android.ui.navigation.resumingFrom
import org.siloserver.silo.android.ui.screens.player.MobilePlayerRouteTarget
import org.siloserver.silo.android.ui.theme.SiloTheme
import org.siloserver.silo.common.cards.ProvideEpisodeSpoilerPrefs
import org.siloserver.silo.common.i18n.AppLanguageStore
import org.siloserver.silo.common.i18n.AppLocales
import org.siloserver.silo.common.pip.SiloPictureInPictureCoordinator
import org.siloserver.silo.common.pip.SiloPictureInPictureSurface
import org.siloserver.silo.common.player.ActivePlayerHolder
import org.siloserver.silo.common.profiles.ProfileAwayTracker
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.profiles.ProfileLaunchBehavior
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.settings.EpisodeSpoilerStore
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager

/**
 * Plays solo video in a window of its own, so Picture in Picture shrinks only
 * the video and the app under it stays free to browse. There is one player:
 * opening another title replaces what it plays. It belongs to the profile that
 * opened it and closes when that profile is no longer in use.
 */
class PlayerActivity : ComponentActivity() {

    private val soloPlayer: SoloPlayer by inject()
    private val presence: SiloPresence by inject()
    private val awayTracker: ProfileAwayTracker by inject()
    private val pictureInPicture: SiloPictureInPictureCoordinator by inject()
    private val activePlayer: ActivePlayerHolder by inject()

    private val remoteDevices: RemoteDevices by inject()

    /** A video to play, and the command when another device asked for it. */
    private class Request(val route: String, val remoteCommand: String?)

    private val requests = Channel<Request>(Channel.UNLIMITED)
    private var closing = false
    private var leavingSilo = false
    private val currentTarget = MutableStateFlow<(() -> MobilePlayerRouteTarget?)?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // When another video was opened since Android destroyed this window, start
        // empty: its route follows in onNewIntent.
        super.onCreate(savedInstanceState?.takeIf { it.getString(STATE_OPENING) == soloPlayer.opening })
        // Android can bring this window back on its own after it ended Silo, or
        // when someone else is using Silo by now. The app decides who that is.
        val owner = soloPlayer.owner
        // Without a route this was to bring back a video that closed meanwhile.
        val hasNothing = savedInstanceState == null && !intent.hasExtra(EXTRA_ROUTE)
        if (owner == null || owner != soloPlayer.viewer() || hasNothing) {
            closeToApp(inFront = true)
            return
        }
        enableEdgeToEdge()
        soloPlayer.attach(this)
        if (savedInstanceState == null) requestRoute(intent)
        closeWithProfile(owner)
        setContent {
            // Stays over the video until it is decided whether Silo asks who is watching.
            val covered by awayTracker.selectionRequired.collectAsState()
            SiloTheme {
                PlayerWindow(covered)
                if (covered) ProfileCover()
            }
        }
    }

    @Composable
    private fun PlayerWindow(covered: Boolean) {
        val navController = rememberNavController()
        LaunchedEffect(navController) {
            soloPlayer.awaitEngine(this@PlayerActivity)
            for (request in requests) {
                val route = request.route
                val playing = currentTarget.value?.invoke()
                // Opening what already plays only brings the window back.
                if (request.remoteCommand == null && playing != null && continuesPlaying(route, playing)) continue
                // Both players use the one playback engine: let the last one go first.
                navController.popBackStack(WAITING_ROUTE, inclusive = false)
                navController.awaitPlayerGone()
                currentTarget.value = null
                navController.navigate(if (playing == null) route else resumingFrom(playing, route))
                navController.currentBackStackEntry?.savedStateHandle?.set(REMOTE_COMMAND_KEY, request.remoteCommand)
                // The next request, such as a double tap's, must find this player able to say what it plays.
                currentTarget.first { it != null }
            }
        }
        val tokenManager: TokenManager = koinInject()
        val profileId by produceState<String?>(null) { value = tokenManager.getProfileId() }
        ProvideEpisodeSpoilerPrefs(store = koinInject<EpisodeSpoilerStore>(), sessionKey = profileId) {
            NavHost(
                navController = navController,
                startDestination = WAITING_ROUTE,
                modifier = Modifier.fillMaxSize().background(Color.Black),
                // A closing player lets go of the engine at once: a group's next episode can follow in a moment.
                enterTransition = { EnterTransition.None },
                exitTransition = { ExitTransition.None },
            ) {
                composable(WAITING_ROUTE) { Box(Modifier.fillMaxSize()) }
                playerDestination(
                    onClose = {
                        closing = true
                        navController.popBackStack(WAITING_ROUTE, inclusive = false)
                        closeToApp()
                    },
                    // Only a Watch Party uses these, and it plays inside the app.
                    onOpenPartyHub = { closeToApp() },
                    onOpenPartyLobby = { closeToApp() },
                    onTargetProvider = {
                        currentTarget.value = it
                        // This player has saved its place and is gone; Android may keep the window for seconds.
                        if (it == null && closing) soloPlayer.detach(this@PlayerActivity)
                    },
                    // A restored window can't repeat an old command.
                    remoteStart = { entry ->
                        entry.savedStateHandle.get<String>(REMOTE_COMMAND_KEY)
                            ?.let { RemoteEntry(remoteDevices.pendingStart(it)) }
                    },
                )
            }
            // The app's window shows these unless this one is in front.
            val front by presence.front.collectAsState()
            val window by soloPlayer.window.collectAsState()
            if (!covered && front == SiloWindow.Player && window == SoloPlayerWindow.FullScreen) {
                Box(Modifier.fillMaxSize()) { RemoteOverlays(remoteDevices, koinInject(), overVideo = true) }
            }
        }
    }

    /** One person's video never plays on under another's profile, or while Silo asks who is watching. */
    private fun closeWithProfile(owner: String) {
        val registry: ServerRegistry by inject()
        lifecycleScope.launch {
            registry.activeEntry.first { soloPlayer.viewer() != owner }
            silence()
            closeToApp()
        }
        // The account stays, needing to sign in again, so its identity doesn't change.
        val tokenManager: TokenManager by inject()
        lifecycleScope.launch {
            tokenManager.sessionExpired.first()
            silence()
            closeToApp()
        }
        val profileReturn: ProfileReturnDecision by inject()
        lifecycleScope.launch {
            profileReturn.awaitQuestion()
            silence()
            closeToApp()
        }
        // As in MainActivity: no snapshot of this profile's screen when Silo asks.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val launch: ProfileLaunchPreferences by inject()
            lifecycleScope.launch {
                launch.state.map { it.behavior == ProfileLaunchBehavior.Automatic }.distinctUntilChanged()
                    .collect(::setRecentsScreenshotEnabled)
            }
        }
    }

    /** Ends the video from outside this window. */
    fun end() {
        silence()
        finish()
    }

    /**
     * Android can destroy a closed window seconds later, and its sound would
     * go on until then, over whoever is choosing a profile.
     */
    private fun silence() {
        // It lists what this profile plays on every device.
        remoteDevices.closePicker()
        if (currentTarget.value != null) activePlayer.player.value?.stop()
    }

    /**
     * Leaves the video for the app. After Picture in Picture this window can
     * be a task of its own with nothing of Silo behind it, so bring the app
     * forward, unless the viewer closed the small window from somewhere else.
     */
    private fun closeToApp(inFront: Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
        if (isTaskRoot && inFront) {
            packageManager.getLaunchIntentForPackage(packageName)?.let(::startActivity)
        }
        finish()
    }

    private fun requestRoute(intent: Intent) {
        val route = intent.getStringExtra(EXTRA_ROUTE) ?: return
        requests.trySend(Request(route, intent.getStringExtra(EXTRA_REMOTE_COMMAND)))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_OPENING, soloPlayer.opening)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestRoute(intent)
    }

    override fun onStart() {
        super.onStart()
        presence.onStart()
        val language: AppLanguageStore by inject()
        language.check(this)
    }

    override fun onResume() {
        super.onResume()
        presence.onResume(SiloWindow.Player)
    }

    override fun onPause() {
        super.onPause()
        presence.onPause(handsOver = isFinishing && !isInPictureInPictureMode)
    }

    // As in MainActivity: what the viewer just changed must not wait for its delayed save.
    override fun onStop() {
        super.onStop()
        presence.onStop(isChangingConfigurations)
        val settings: PlayerSettingsStore by inject()
        lifecycleScope.launch { settings.flushPendingDeviceSettings() }
    }

    override fun onDestroy() {
        // The player's view model ends its session in here, before the window counts as gone.
        super.onDestroy()
        soloPlayer.detach(this)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocales.wrap(newBase))
    }

    // As in MainActivity: a language chosen while this window stays open.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isInPictureInPictureMode && AppLocales.needsRecreate(this)) recreate()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        leavingSilo = true
        pictureInPicture.enterPictureInPictureIfEligible(this, SiloPictureInPictureSurface.Mobile)
        leavingSilo = false
    }

    // The player's own button comes here too. When Android makes the video small by itself, the viewer left Silo.
    @RequiresApi(Build.VERSION_CODES.O)
    override fun enterPictureInPictureMode(params: PictureInPictureParams): Boolean =
        super.enterPictureInPictureMode(params).also { entered -> if (entered) soloPlayer.staysSmall = !leavingSilo }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        soloPlayer.updateWindow()
    }

    internal companion object {
        const val EXTRA_ROUTE = "org.siloserver.silo.PLAYER_ROUTE"
        const val EXTRA_REMOTE_COMMAND = "org.siloserver.silo.REMOTE_COMMAND"
        private const val REMOTE_COMMAND_KEY = "remote_command"
        private const val WAITING_ROUTE = "waiting"
        private const val STATE_OPENING = "opening"
    }
}
