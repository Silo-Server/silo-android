package org.siloserver.silo.common.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.siloserver.silo.common.player.audio.DelayAudioProcessor
import org.siloserver.silo.common.player.backend.Media3VideoPlaybackBackend
import org.siloserver.silo.common.player.subtitle.SubtitleOffsetHolder
import org.siloserver.silo.common.player.video.VideoTrackSelectionCoordinator
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.network.TokenManagerImpl
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Two player screens share one session player, and the replaced one is
 * disposed after its successor composes. Its exit stops only what it mounted.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SessionPlayerScreenExitTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val factory = run {
        val tokenManager = TokenManagerImpl()
        SiloPlayerFactory(
            context = context,
            tokenManager = tokenManager,
            subtitleManager = SubtitleManager(),
            httpDataSourceFactory = DefaultHttpDataSource.Factory(),
            mediaAuthSession = MediaAuthSession(tokenManager, OkHttpClient()),
            bandwidthMeter = DefaultBandwidthMeter.Builder(context).build(),
            delayProcessor = DelayAudioProcessor(),
            subtitleOffsetHolder = SubtitleOffsetHolder(),
            libassBridge = LibassBridge(false),
            playbackAnalytics = PlaybackAnalyticsListener(),
            throughputMeter = PlaybackThroughputMeter(),
        )
    }
    private val sessionPlayer: ExoPlayer = ExoPlayer.Builder(context).build()

    @After
    fun releasePlayer() = sessionPlayer.release()

    /** A screen's backend, created the way a screen creates it: around the session player as it is. */
    private fun screen() =
        Media3VideoPlaybackBackend(factory, AudioTrackManager(), VideoTrackSelectionCoordinator(), sessionPlayer)

    private fun spec(contentId: String, quality: String = "auto") = VideoPlayerMediaSpec(
        contentId = contentId,
        mountToken = 1L,
        streamUrl = "/videos/$contentId/stream?quality=$quality",
        playMethod = PlayMethod.DIRECT,
        serverUrl = "http://127.0.0.1:1",
    )

    private fun Media3VideoPlaybackBackend.mountTitle(contentId: String, quality: String = "auto") = mount(spec(contentId, quality))

    private fun Media3VideoPlaybackBackend.exit() = stopSessionPlayerOnScreenExit(sessionPlayer, activeMountInstanceId)

    private fun assertPlaying(screen: Media3VideoPlaybackBackend) {
        assertEquals(screen.activeMountInstanceId, sessionPlayer.currentSiloMountInstanceId())
        assertTrue(sessionPlayer.playWhenReady)
    }

    private fun assertStopped() {
        assertNull(sessionPlayer.currentMediaItem)
        assertFalse(sessionPlayer.playWhenReady)
        assertEquals(Player.STATE_IDLE, sessionPlayer.playbackState)
    }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    /** Back in a film: stopped here, and the screen goes when its fade is over, or not before the app is in front again. */
    private fun leaveFilm() {
        sessionPlayer.pause()
        sessionPlayer.stop()
        sessionPlayer.clearAfterStop()
    }

    @Test
    fun `a film left with Back is emptied a moment later, also when its screen stays`() {
        val film = screen()
        film.mountTitle("x")
        leaveFilm()
        assertEquals(1, sessionPlayer.mediaItemCount)
        pass(CLEAR_AFTER_STOP_MS)
        assertStopped()

        // The usual way: the screen goes in between, and stops what is stopped already.
        film.mountTitle("x")
        leaveFilm()
        pass(300)
        stopSessionPlayerOnScreenExit(sessionPlayer, film.activeMountInstanceId, clearsLater = true)
        assertEquals(1, sessionPlayer.mediaItemCount)
        pass(CLEAR_AFTER_STOP_MS)
        assertStopped()
    }

    @Test
    fun `what starts right after a film stays, the same film or an audiobook`() {
        val film = screen()
        film.mountTitle("x")
        leaveFilm()
        val again = screen()
        again.mountTitle("x")
        stopSessionPlayerOnScreenExit(sessionPlayer, film.activeMountInstanceId, clearsLater = true)
        pass(2 * CLEAR_AFTER_STOP_MS)
        assertPlaying(again)

        leaveFilm()
        sessionPlayer.setMediaItem(MediaItem.Builder().setMediaId("book").setUri("http://127.0.0.1:1/book").build())
        sessionPlayer.prepare()
        sessionPlayer.playWhenReady = true
        stopSessionPlayerOnScreenExit(sessionPlayer, again.activeMountInstanceId, clearsLater = true)
        pass(2 * CLEAR_AFTER_STOP_MS)
        assertEquals("book", sessionPlayer.currentMediaItem?.mediaId)
        assertTrue(sessionPlayer.playWhenReady)
    }

    @Test
    fun `a channel's player stops at once and is emptied a moment later, unless the next one is there by then`() {
        fun Media3VideoPlaybackBackend.leave() = stopSessionPlayerOnScreenExit(sessionPlayer, activeMountInstanceId, clearsLater = true)
        val first = screen()
        first.mountTitle("x")
        assertTrue(first.leave())
        // Any controller of the session still finds the queue it is just being told about.
        assertFalse(sessionPlayer.playWhenReady)
        assertEquals(Player.STATE_IDLE, sessionPlayer.playbackState)
        assertEquals(1, sessionPlayer.mediaItemCount)
        pass(CLEAR_AFTER_STOP_MS)
        assertStopped()

        val second = screen()
        second.mountTitle("x")
        second.leave()
        val third = screen()
        third.mountTitle("x")
        pass(CLEAR_AFTER_STOP_MS)
        assertPlaying(third)
    }

    private fun Media3VideoPlaybackBackend.hears(playWhenReady: Boolean, hasMounted: Boolean = true) =
        reportsOwnPlayWhenReady(sessionPlayer, playWhenReady, hasMounted, activeMountInstanceId)

    @Test
    fun `a successor that has not mounted yet ignores the replaced screen's stop`() {
        val replaced = screen()
        replaced.mountTitle("a")
        val successor = screen()
        // Its backend starts from the mount it found, so the id alone would match.
        assertEquals(replaced.activeMountInstanceId, successor.activeMountInstanceId)

        sessionPlayer.pause()
        assertFalse(successor.hears(playWhenReady = false, hasMounted = false))

        replaced.exit()
        assertFalse(successor.hears(playWhenReady = false, hasMounted = false))

        // The report can also arrive once the successor's own stream is on.
        successor.mountTitle("b")
        assertFalse(successor.hears(playWhenReady = false))
        assertPlaying(successor)
    }

    @Test
    fun `a pause of the screen's own stream counts, also while the same title reloads`() {
        val only = screen()
        only.mountTitle("a")
        sessionPlayer.pause()
        assertTrue(only.hears(playWhenReady = false))

        only.mountTitle("a", quality = "720p")
        assertFalse(only.hears(playWhenReady = false))
        sessionPlayer.pause()
        assertTrue(only.hears(playWhenReady = false))
    }

    @Test
    fun `a screen that refreshed its stream knows the new mount as its own and stops it on exit`() {
        val only = screen()
        only.mountTitle("x")
        val first = only.activeMountInstanceId

        only.refresh(spec("x", quality = "1080p"))
        assertFalse(first == sessionPlayer.currentSiloMountInstanceId(), "a refresh is a new mount")
        assertEquals(only.activeMountInstanceId, sessionPlayer.currentSiloMountInstanceId())

        assertTrue(only.exit())
        assertStopped()
    }

    @Test
    fun `a replacement by the same title is told apart by its mount`() {
        val replaced = screen()
        replaced.mountTitle("x", quality = "4k")
        val successor = screen()
        successor.mountTitle("x", quality = "1080p")

        assertFalse(replaced.exit())
        assertPlaying(successor)
    }

    @Test
    fun `a screen reads the shared player only while its own stream is on it`() {
        fun Media3VideoPlaybackBackend.reads(contentId: String) =
            sessionPlayer.holdsOwnStream(activeMountInstanceId, contentId)
        val first = screen()
        first.mountTitle("x")
        assertTrue(first.reads("x"))
        // Rotating recreates the screen around the player it left playing.
        assertTrue(screen().reads("x"))

        // The first screen stays composed behind a second one, whose title plays on.
        val second = screen()
        second.mountTitle("y")
        assertFalse(first.reads("x"))
        assertFalse(screen().reads("x"))
        assertTrue(second.reads("y"))

        // Swiping the app away empties the player.
        sessionPlayer.clearMediaItems()
        assertFalse(second.reads("y"))
        assertFalse(screen().reads("y"))
    }

    @Test
    fun `an item no video screen mounted is left to its owner`() {
        val replaced = screen()
        replaced.mountTitle("x")
        sessionPlayer.setMediaItem(MediaItem.fromUri("http://127.0.0.1:1/audiobooks/a/stream"))
        sessionPlayer.playWhenReady = true

        assertFalse(replaced.exit())
        assertTrue(sessionPlayer.playWhenReady)
    }

    /** What a headset's Play or the system's media controls send. */
    private fun pressPlayOutside() {
        val session = MediaSession.Builder(context, sessionPlayer).build()
        val connecting = MediaController.Builder(context, session.token).buildAsync()
        shadowOf(Looper.getMainLooper()).idle()
        val controller = connecting.get()
        try {
            controller.play()
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            controller.release()
            session.release()
        }
    }

    @Test
    fun `Play from outside starts nothing behind an error and Retry still mounts`() {
        val failed = screen()
        failed.mountTitle("x")

        clearFailedSessionStream(sessionPlayer, failed.activeMountInstanceId)
        pressPlayOutside()
        assertNull(sessionPlayer.currentMediaItem)
        assertFalse(sessionPlayer.isPlaying)

        failed.mountTitle("x")
        assertPlaying(failed)
    }
}
