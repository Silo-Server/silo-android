package org.siloserver.silo.playback

import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.PlaybackVariant
import org.siloserver.silo.model.catalog.PlaybackVariantPart
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackVersionSelectorTest {
    private val version4k = FileVersion(fileId = 2160, resolution = "2160p")
    private val version1080 = FileVersion(fileId = 1080, resolution = "1080p")
    private val version720 = FileVersion(fileId = 720, resolution = "720p")

    @Test
    fun autoPreservesServerOrderInsteadOfResortingByBitrate() {
        val selected = selectPlaybackVersion(
            versions = listOf(version1080, version4k, version720),
            lastFileId = null,
            preferredQuality = "auto",
        )

        assertEquals(1080, selected.fileId)
    }

    @Test
    fun explicitQualityCapFiltersServerOrderedVersions() {
        val selected = selectPlaybackVersion(
            versions = listOf(version4k, version1080, version720),
            lastFileId = null,
            preferredQuality = "1080p",
        )

        assertEquals(1080, selected.fileId)
    }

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
    fun numericResolutionLabelsRankByTheirActualHeight() {
        val version540 = FileVersion(fileId = 540, resolution = "540p")
        val version480 = FileVersion(fileId = 480, resolution = "480p")
        val version360 = FileVersion(fileId = 360, resolution = "360p")

        assertEquals(540, playbackResolutionRank("540p"))
        assertEquals(360, playbackResolutionRank("360"))
        assertEquals(
            480,
            selectPlaybackVersion(
                versions = listOf(version540, version480, version360),
                lastFileId = null,
                preferredQuality = "480p",
            ).fileId,
        )
    }

    @Test
    fun playbackVariantsRecommendDefaultEditionOverHigherResolutionAlternateCut() {
        val extended4k = FileVersion(fileId = 20, resolution = "2160p", editionKey = "extended", editionRaw = "Extended")
        val standard1080 = FileVersion(fileId = 10, resolution = "1080p", editionKey = "standard", editionRaw = "Standard")
        val variants = listOf(
            PlaybackVariant(
                variantId = "standard",
                editionKey = "standard",
                editionRaw = "Standard",
                parts = listOf(PlaybackVariantPart(partIndex = 1, versions = listOf(standard1080))),
            ),
            PlaybackVariant(
                variantId = "extended",
                editionKey = "extended",
                editionRaw = "Extended",
                parts = listOf(PlaybackVariantPart(partIndex = 1, versions = listOf(extended4k))),
            ),
        )

        val selected = selectPlaybackVersion(
            versions = listOf(extended4k, standard1080),
            lastFileId = null,
            preferredQuality = "auto",
            variants = variants,
        )

        assertEquals(10, selected.fileId)
    }

    @Test
    fun lastPlayedFileStillWinsWhenAvailable() {
        val selected = selectPlaybackVersion(
            versions = listOf(version4k, version1080, version720),
            lastFileId = 720,
            preferredQuality = "original",
        )

        assertEquals(720, selected.fileId)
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

    @Test
    fun autoSkipsUnknownResolutionWhenKnownResolutionExists() {
        val unknown = FileVersion(fileId = 1, resolution = "")
        val hd = FileVersion(fileId = 2, resolution = "1080p")

        val selected = selectPlaybackVersion(
            versions = listOf(unknown, hd),
            lastFileId = null,
            preferredQuality = "auto",
        )

        assertEquals(2, selected.fileId)
    }
}
