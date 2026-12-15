package org.siloserver.silo.common.player.backend

import android.content.Context
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.test.utils.StubPlayer
import androidx.test.core.app.ApplicationProvider
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.player.AudioTrackManager
import org.siloserver.silo.common.player.DecodedVideoDynamicRange
import org.siloserver.silo.common.player.DecodedVideoDynamicRangeSample
import org.siloserver.silo.common.player.DolbyVisionTransformMode
import org.siloserver.silo.common.player.MediaAuthSession
import org.siloserver.silo.common.player.PlaybackAnalyticsListener
import org.siloserver.silo.common.player.PlaybackThroughputMeter
import org.siloserver.silo.common.player.SiloMediaTransformTag
import org.siloserver.silo.common.player.SiloPlayerFactory
import org.siloserver.silo.common.player.SubtitleManager
import org.siloserver.silo.common.player.audio.DelayAudioProcessor
import org.siloserver.silo.common.player.subtitle.SubtitleOffsetHolder
import org.siloserver.silo.common.player.video.VideoTrackSelectionCoordinator
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.network.TokenManagerImpl
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A screen recreated around a player that kept playing builds a new backend.
 * That backend has to know which mount the player is on, or the player's
 * decoder readings are dropped as belonging to another mount.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class Media3VideoPlaybackBackendMountTest {

    private fun backendFor(item: MediaItem?): Media3VideoPlaybackBackend {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tokenManager = TokenManagerImpl()
        val factory = SiloPlayerFactory(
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
        val player = object : ForwardingPlayer(StubPlayer()) {
            override fun getCurrentMediaItem(): MediaItem? = item
        }
        return Media3VideoPlaybackBackend(factory, AudioTrackManager(), VideoTrackSelectionCoordinator(), player)
    }

    @Test
    fun `a backend for a retained player starts on the mount it is playing`() {
        val item = MediaItem.Builder()
            .setUri("https://example.invalid/video.mkv")
            .setTag(SiloMediaTransformTag(dolbyVisionMode = DolbyVisionTransformMode.DISABLED, mountInstanceId = 42L))
            .build()

        val backend = backendFor(item)

        assertEquals(42L, backend.activeMountInstanceId)
        val reading = DecodedVideoDynamicRangeSample(42L, DecodedVideoDynamicRange.Hdr10)
        assertEquals(DecodedVideoDynamicRange.Hdr10, reading.rangeFor(backend.activeMountInstanceId))
    }

    @Test
    fun `a backend for an idle or foreign player has no mount`() {
        assertNull(backendFor(null).activeMountInstanceId)
        assertNull(backendFor(MediaItem.fromUri("https://example.invalid/other.mkv")).activeMountInstanceId)
    }
}
