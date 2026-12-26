package org.siloserver.silo.android.ui.navigation

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import org.koin.compose.koinInject
import org.siloserver.silo.android.PlayerActivity
import org.siloserver.silo.common.pip.SiloPictureInPictureCoordinator
import org.siloserver.silo.network.ServerRegistry

/** Where solo video is showing. */
internal enum class SoloPlayerWindow { None, FullScreen, PictureInPicture }

/**
 * What the app knows about solo video, which plays in [PlayerActivity]'s own
 * window, and the way to end it from the app. Main thread only.
 */
internal class SoloPlayer(
    private val registry: ServerRegistry,
    private val pictureInPicture: SiloPictureInPictureCoordinator,
    /** Waits until the closing player's stop has reached the server or failed. */
    private val awaitPlayerExit: suspend () -> Boolean,
) {
    /**
     * Whose video this is: the server, account and profile the app last opened
     * one under. Kept in memory only, so a window Android brings back after it
     * ended Silo has no owner, and Silo's launch decides whose profile opens.
     */
    var owner: String? = null
        private set

    /**
     * Names the last [open], differently in every run of Silo. A window takes back
     * what it played only if nothing was opened since: that may be someone else's.
     */
    var opening: String? = null
        private set

    /** Who is using Silo now, in the terms of [owner]. */
    fun viewer(): String = registry.activeEntry.value.let { "${it?.id}\n${it?.accountId}\n${it?.profileId}" }

    /**
     * Plays [route] in the video player's own window, replacing what that window shows.
     * [remoteCommand] names the start another device asked for. After a wait, [askedBy] is the
     * [viewer] from before it: what one person asked for never plays for the next.
     */
    fun open(context: Context, route: String, remoteCommand: String? = null, askedBy: String = viewer()) {
        if (askedBy != viewer()) return
        owner = askedBy
        opening = UUID.randomUUID().toString()
        context.startActivity(
            Intent(context, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_ROUTE, route)
                .putExtra(PlayerActivity.EXTRA_REMOTE_COMMAND, remoteCommand)
                // Opening a video is not leaving Silo, so a Live TV channel under it must not turn small.
                .addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION),
        )
    }

    /** The viewer chose the small window, or opened something else beside it. False when it is small only because they left Silo. */
    var staysSmall = false

    /** Something else opens in Silo beside the small video. */
    fun keepSmall() {
        if (window.value == SoloPlayerWindow.PictureInPicture) staysSmall = true
    }

    /** Back in Silo: the video fills the screen again, unless it is meant to stay small. */
    fun returnToVideo(context: Context) {
        if (staysSmall || isFree || window.value != SoloPlayerWindow.PictureInPicture) return
        context.startActivity(Intent(context, PlayerActivity::class.java))
    }

    /** No solo video is open. One that is closing no longer counts: the next waits for it ([awaitEngine]). */
    val isFree: Boolean get() = hosts.value.all(PlayerActivity::isFinishing)

    private val _window = MutableStateFlow(SoloPlayerWindow.None)

    /** [SoloPlayerWindow.None] only once the player has let go of the playback engine. */
    val window: StateFlow<SoloPlayerWindow> = _window.asStateFlow()

    // Oldest first. Android can destroy a closed window seconds after the next one opens.
    private val hosts = MutableStateFlow(emptyList<PlayerActivity>())

    fun attach(activity: PlayerActivity) {
        hosts.value += activity
        updateWindow()
    }

    fun detach(activity: PlayerActivity) {
        hosts.value -= activity
        updateWindow()
    }

    fun updateWindow() {
        val newest = hosts.value.lastOrNull()
        _window.value = when {
            newest == null -> SoloPlayerWindow.None
            newest.isInPictureInPictureMode -> SoloPlayerWindow.PictureInPicture
            else -> SoloPlayerWindow.FullScreen
        }
        if (_window.value == SoloPlayerWindow.FullScreen) staysSmall = false
        // A small window can be gone without Android reporting that it left
        // Picture in Picture, and the next player reads this too.
        pictureInPicture.setInPictureInPictureMode(_window.value == SoloPlayerWindow.PictureInPicture)
    }

    /** Waits for the windows closed before [activity] opened: their players still hold the one playback engine. */
    suspend fun awaitEngine(activity: PlayerActivity) {
        hosts.first { it.firstOrNull() === activity }
    }

    /** Ends solo video and closes its window. [window] says when it is gone. */
    fun close() {
        hosts.value.forEach(PlayerActivity::end)
    }

    /** [close], returning once the server has the last position. Call it before a switch, while the profile it played for is open. */
    suspend fun end() {
        if (window.value == SoloPlayerWindow.None) return
        close()
        window.first { it == SoloPlayerWindow.None }
        awaitPlayerExit()
    }
}

/** Ends solo video, which holds the one playback engine, and turns true once it is gone. */
@Composable
internal fun SoloPlayer.closed(): Boolean {
    var closed by remember { mutableStateOf(window.value == SoloPlayerWindow.None) }
    LaunchedEffect(this) {
        close()
        window.first { it == SoloPlayerWindow.None }
        closed = true
    }
    return closed
}

/**
 * Runs [onEnded] when solo video that played small ends while this page stays
 * in front. No resume tells the page then, so it reads again here what it
 * reads on a return from the full-screen player.
 */
@Composable
internal fun SmallVideoEndedEffect(onEnded: () -> Unit) {
    val soloPlayer: SoloPlayer = koinInject()
    val lifecycleOwner = LocalLifecycleOwner.current
    val ended by rememberUpdatedState(onEnded)
    LaunchedEffect(soloPlayer, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                soloPlayer.window.first { it == SoloPlayerWindow.PictureInPicture }
                soloPlayer.window.first { it == SoloPlayerWindow.None }
                ended()
            }
        }
    }
}
