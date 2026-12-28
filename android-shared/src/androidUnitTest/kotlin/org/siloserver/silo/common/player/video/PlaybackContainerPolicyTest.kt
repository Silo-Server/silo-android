package org.siloserver.silo.common.player.video

import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.VideoTrack
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.PlaybackSourceDescriptorV3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame

class PlaybackContainerPolicyTest {
    @Test
    fun dolbyVisionTransportStreamsNeedRepackagingOnStartAndReplan() {
        val probe = ClientCodecCapabilities(containers = listOf("mp4", "ts", "mpegts", "mpeg-ts", "mkv"))
        val version = FileVersion(fileId = 1, container = ".TS", videoTracks = listOf(VideoTrack(dolbyVisionProfile = 5)))
        val source = PlaybackSourceDescriptorV3(container = "mpegts", dynamicRange = "dolby_vision")
        val expected = probe.copy(containers = listOf("mp4", "mkv"))

        assertEquals(expected, probe.forVideoSource(version))
        assertEquals(expected, probe.forVideoSource(source))
        assertEquals(expected, probe.forVideoSource(version.copy(videoTracks = listOf(VideoTrack(videoRangeType = "DOVI")))))
        assertSame(probe, probe.forVideoSource(version.copy(container = "mkv")))
        assertSame(probe, probe.forVideoSource(version.copy(container = "mp4")))
        assertSame(probe, probe.forVideoSource(version.copy(videoTracks = listOf(VideoTrack(hdrFormat = "HDR10")))))
        assertSame(probe, probe.forVideoSource(source.copy(dynamicRange = "sdr")))
    }

    @Test
    fun media3ContainersExcludeBdavTransportStreams() {
        // Media3's TsExtractor reads 188-byte packets only; Blu-ray/AVCHD
        // m2ts/mts use 192-byte packets and must be remuxed by the server.
        listOf("m2ts", "mts").forEach { container ->
            assertFalse(container in media3OriginalPlaybackContainers, "container=$container")
        }
    }
}
