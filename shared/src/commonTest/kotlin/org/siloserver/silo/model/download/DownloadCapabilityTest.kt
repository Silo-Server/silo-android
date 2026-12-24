package org.siloserver.silo.model.download

import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadCapabilityTest {

    @Test
    fun `a saved default the account can no longer request falls back to Original`() {
        val transcodeOff = DownloadCapability(
            enabled = true,
            downloadAllowed = true,
            qualityPresets = listOf("original"),
            transcodeEnabled = false,
            transcodeUserAllowed = true,
        )
        assertEquals(DownloadQuality.Original, transcodeOff.effectiveDefault(DownloadQuality.Mbps10))
        val transcodeOn = transcodeOff.copy(qualityPresets = listOf("original", "10mbps"), transcodeEnabled = true)
        assertEquals(DownloadQuality.Mbps10, transcodeOn.effectiveDefault(DownloadQuality.Mbps10))
        // Before the capability loads, the saved value stands.
        assertEquals(DownloadQuality.Mbps10, (null as DownloadCapability?).effectiveDefault(DownloadQuality.Mbps10))
        // Without Original on offer, the first offered preset is used.
        val bitrateOnly = transcodeOn.copy(qualityPresets = listOf("5mbps", "2mbps"))
        assertEquals(DownloadQuality.Mbps5, bitrateOnly.effectiveDefault(DownloadQuality.Mbps10))
    }

    @Test
    fun `allowedQualities collapses to Original when transcode is disabled`() {
        val cap = DownloadCapability(
            enabled = true,
            downloadAllowed = true,
            // Even if the server still listed bitrate presets, a disabled
            // transcode gate must hide them (avoids a 403 transcode_disabled).
            qualityPresets = listOf("original", "10mbps", "5mbps"),
            transcodeEnabled = false,
            transcodeUserAllowed = true,
        )
        assertEquals(listOf(DownloadQuality.Original), cap.allowedQualities())
    }
}
