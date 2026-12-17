package org.siloserver.silo.common.player

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.test.core.app.ApplicationProvider
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

    @Test
    fun `a screen with no successor stops and clears the session player`() {
        val only = screen()
        only.mountTitle("x")

        assertTrue(only.exit())
        assertStopped()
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
    fun `a replaced screen disposed after its successor mounted leaves that mount playing`() {
        val replaced = screen()
        replaced.mountTitle("x")
        val successor = screen()
        successor.mountTitle("y")

        assertFalse(replaced.exit())
        assertPlaying(successor)
    }

    @Test
    fun `a replaced screen disposed before its successor mounted stops its own stream and the successor still starts`() {
        val replaced = screen()
        replaced.mountTitle("x")
        val successor = screen()

        assertTrue(replaced.exit())
        assertStopped()

        successor.mountTitle("y")
        assertPlaying(successor)
    }

    @Test
    fun `a successor that never mounts leaves nothing of its predecessor playing`() {
        val replaced = screen()
        replaced.mountTitle("x")
        val successor = screen()

        // The viewer backs out of the successor before the predecessor is disposed.
        assertTrue(successor.exit())
        assertStopped()
        assertTrue(replaced.exit())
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
    fun `an item no video screen mounted is left to its owner`() {
        val replaced = screen()
        replaced.mountTitle("x")
        sessionPlayer.setMediaItem(MediaItem.fromUri("http://127.0.0.1:1/audiobooks/a/stream"))
        sessionPlayer.playWhenReady = true

        assertFalse(replaced.exit())
        assertTrue(sessionPlayer.playWhenReady)
    }
}
