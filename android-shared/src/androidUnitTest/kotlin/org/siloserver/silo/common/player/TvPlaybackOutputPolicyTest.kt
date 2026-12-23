package org.siloserver.silo.common.player

import org.siloserver.silo.model.playback.HdrCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class TvPlaybackOutputPolicyTest {
    @Test
    fun `app-packed passthrough turns tunneling off`() {
        assertFalse(
            TvPlaybackOutputPolicy.shouldEnableTunneling(
                manufacturer = "Amazon",
                model = "AFTGA",
                device = "gauguin",
                appPackedPassthrough = true,
            ),
        )
    }

    @Test
    fun `Google TV Streamer keeps tunneling disabled by device codename`() {
        assertFalse(
            TvPlaybackOutputPolicy.shouldEnableTunneling(
                manufacturer = "Google",
                model = "GZRNL",
                device = "mustang",
            ),
        )
    }

    @Test
    fun `intersection keeps decoder profile bounds only for surviving profiles`() {
        val effective = TvPlaybackOutputPolicy.effectiveHdrCapabilities(
            codec = HdrCapabilities(
                hdr10 = true,
                dolbyVisionProfiles = listOf(5, 8),
                dolbyVisionProfileLevels = listOf(
                    org.siloserver.silo.model.playback.DolbyVisionProfileCapability(5, 9),
                    org.siloserver.silo.model.playback.DolbyVisionProfileCapability(8, 9),
                ),
            ),
            display = HdrCapabilities(hdr10 = true, dolbyVisionProfiles = listOf(8)),
        )

        assertEquals(listOf(8), effective.dolbyVisionProfiles)
        assertEquals(listOf(8), effective.dolbyVisionProfileLevels.map { it.profile })
    }
}
