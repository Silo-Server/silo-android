package org.siloserver.silo.common.player

import android.media.MediaCodecInfo.CodecProfileLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Regression guard for the resolution label the client reports in its
 * `ClientCodecCapabilities.maxResolution` payload.
 *
 * The server's `access.qualityRank` map in
 * `Silo/internal/access/quality.go` keys off the canonical
 * `"{vertical}p"` strings. An earlier iteration of this probe reported
 * `"4k"` / `"8k"` instead, which the server parsed as rank 0 (unknown)
 * and consequently failed `resolutionFits()` for every file — forcing
 * every playback session into TRANSCODE, even for codec- and container-
 * compatible files that should have direct-played.
 *
 * If someone regresses these strings back to the pretty labels, the
 * entire FFmpeg audio extension work (direct-play of E-AC3/TrueHD/DTS)
 * becomes unreachable server-side. These asserts pin the shape.
 */
class MediaCodecCapabilitiesProbeTest {

    @Test
    fun `no bucket reports the pretty label shape the server rejects`() {
        // Explicit: we never return "4k"/"8k" — the server's qualityRank map
        // won't recognize those and every resolutionFits() check collapses.
        val allBuckets = listOf(0, 480, 720, 1080, 1440, 2160, 4320)
            .map(MediaCodecCapabilitiesProbe::resolutionBucket)
            .toSet()
        assertEquals(
            setOf("sd", "720p", "1080p", "1440p", "2160p", "4320p"),
            allBuckets,
        )
        assert("4k" !in allBuckets) { "maxResolution must use canonical 2160p" }
        assert("8k" !in allBuckets) { "maxResolution must use canonical 4320p" }
    }

    @Test
    fun `HEVC evidence uses ffprobe profile and level vocabulary`() {
        assertEquals(
            "main 10",
            MediaCodecCapabilitiesProbe.profileName("hevc", CodecProfileLevel.HEVCProfileMain10),
        )
        assertEquals(
            10,
            MediaCodecCapabilitiesProbe.profileBitDepth("hevc", CodecProfileLevel.HEVCProfileMain10),
        )
        assertEquals(
            153,
            MediaCodecCapabilitiesProbe.normalizedLevel("hevc", CodecProfileLevel.HEVCMainTierLevel51),
        )
    }

    @Test
    fun `Dolby Vision decoders are listed with profile and level bounds`() {
        assertEquals("dolby_vision", MediaCodecCapabilitiesProbe.codecName("video/dolby-vision"))
        assertEquals(
            "profile 8",
            MediaCodecCapabilitiesProbe.profileName("dolby_vision", CodecProfileLevel.DolbyVisionProfileDvheSt),
        )
        assertEquals(
            10,
            MediaCodecCapabilitiesProbe.profileBitDepth("dolby_vision", CodecProfileLevel.DolbyVisionProfileDvheSt),
        )
        assertEquals(7, MediaCodecCapabilitiesProbe.dolbyVisionProfileNumber(CodecProfileLevel.DolbyVisionProfileDvheDtb))
        assertEquals(9, MediaCodecCapabilitiesProbe.dolbyVisionLevelNumber(CodecProfileLevel.DolbyVisionLevelUhd60))
        assertEquals(6, MediaCodecCapabilitiesProbe.normalizedLevel("dolby_vision", CodecProfileLevel.DolbyVisionLevelUhd24))
        assertNull(MediaCodecCapabilitiesProbe.dolbyVisionLevelNumber(0))
    }
}
