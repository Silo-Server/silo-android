package org.siloserver.silo.common.player

import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The framework derives a decoder's bitrate range from the spec table for its
 * highest level, so level 5.1 AV1 and HEVC Main tier decoders read 40 Mbps. The
 * server treats an exact entry's max_bitrate_kbps as a hard limit on playing
 * the original, which transcoded 4K AV1 and HEVC above 40 Mbps that the device
 * plays (#1186, #238).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaCodecBitrateCeilingTest {

    @Before
    fun setUp() {
        ShadowMediaCodecList.reset()
        MediaCodecCapabilitiesProbe.resetCacheForTest()
    }

    @After
    fun tearDown() {
        ShadowMediaCodecList.reset()
        MediaCodecCapabilitiesProbe.resetCacheForTest()
    }

    @Test
    fun `AV1 and HEVC decoder entries carry no level-table bitrate ceiling while H264 keeps its own`() {
        addDecoder("c2.vendor.av1.decoder", MediaFormat.MIMETYPE_VIDEO_AV1,
            CodecProfileLevel.AV1ProfileMain10HDR10, CodecProfileLevel.AV1Level51)
        addDecoder("c2.vendor.hevc.decoder", MediaFormat.MIMETYPE_VIDEO_HEVC,
            CodecProfileLevel.HEVCProfileMain10, CodecProfileLevel.HEVCMainTierLevel51)
        addDecoder("c2.vendor.avc.decoder", MediaFormat.MIMETYPE_VIDEO_AVC,
            CodecProfileLevel.AVCProfileHigh, CodecProfileLevel.AVCLevel51)

        val entries = MediaCodecCapabilitiesProbe.probe().videoDecodeCapabilities
        val av1 = assertNotNull(entries.singleOrNull { it.codec == "av1" })
        assertNull(av1.maxBitrateKbps)
        val hevc = assertNotNull(entries.singleOrNull { it.codec == "hevc" })
        assertNull(hevc.maxBitrateKbps)
        // The server sizes its H.264 encodes for this device to the H.264 figure.
        val h264 = assertNotNull(entries.singleOrNull { it.codec == "h264" })
        assertNotNull(h264.maxBitrateKbps)
    }

    private fun addDecoder(name: String, mime: String, profile: Int, level: Int) {
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
            .setName(name)
            .setIsHardwareAccelerated(true).setIsSoftwareOnly(false)
            .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(MediaFormat.createVideoFormat(mime, 3840, 2160))
                .setColorFormats(intArrayOf(CodecCapabilities.COLOR_FormatYUV420Flexible))
                .setProfileLevels(arrayOf(CodecProfileLevel().apply {
                    this.profile = profile
                    this.level = level
                })).build()).build())
    }
}
