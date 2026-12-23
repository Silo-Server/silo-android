package org.siloserver.silo.playback

import org.siloserver.silo.model.catalog.FileVersion
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackVersionSelectorTest {
    private val version4k = FileVersion(fileId = 2160, resolution = "2160p")
    private val version1080 = FileVersion(fileId = 1080, resolution = "1080p")

    @Test
    fun explicitQualityCapFallsBackToClosestAboveCap() {
        val selected = selectPlaybackVersion(
            versions = listOf(version4k, version1080),
            lastFileId = null,
            preferredQuality = "480p",
        )

        assertEquals(1080, selected.fileId)
    }

    @Test
    fun qualityCapWithoutVariantsStaysInFirstEdition() {
        val standard4k = FileVersion(fileId = 10, resolution = "2160p", editionKey = "standard", editionRaw = "Standard")
        val extended1080 = FileVersion(fileId = 20, resolution = "1080p", editionKey = "extended", editionRaw = "Extended")

        val selected = selectPlaybackVersion(
            versions = listOf(standard4k, extended1080),
            lastFileId = null,
            preferredQuality = "1080p",
        )

        assertEquals(10, selected.fileId)
    }
}
