package org.siloserver.silo.playback

import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.PlaybackVariant
import org.siloserver.silo.model.catalog.PlaybackVariantPart
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertEquals

class DetailVersionSelectorTest {
    // Server-ordered versions (higher resolution first) and server-ordered playback_variants
    // (Theatrical first, then Extended).
    private val theatrical4k = FileVersion(1, resolution = "2160p", editionRaw = "Theatrical", editionKey = "theatrical")
    private val theatrical1080 = FileVersion(2, resolution = "1080p", editionRaw = "Theatrical", editionKey = "theatrical")
    private val extended1080 = FileVersion(3, resolution = "1080p", editionRaw = "Extended", editionKey = "extended")
    private val versions = listOf(theatrical4k, theatrical1080, extended1080)
    private val defaultVariants = listOf(
        PlaybackVariant(
            variantId = "theatrical",
            editionKey = "theatrical",
            editionRaw = "Theatrical",
            parts = listOf(PlaybackVariantPart(partIndex = 1, versions = listOf(theatrical4k, theatrical1080))),
        ),
        PlaybackVariant(
            variantId = "extended",
            editionKey = "extended",
            editionRaw = "Extended",
            parts = listOf(PlaybackVariantPart(partIndex = 1, versions = listOf(extended1080))),
        ),
    )

    private fun select(
        editionId: String? = null,
        lastFileId: Int? = null,
        lastEditionKey: String? = null,
        inProgress: Boolean = false,
        files: List<FileVersion> = versions,
        variants: List<PlaybackVariant> = if (files === versions) defaultVariants else emptyList(),
    ) = selectDetailPlaybackVersion(
        files, variants, null, editionId, lastFileId, lastEditionKey, inProgress, "2160p",
    )?.fileId

    @Test
    fun theLastPlayedEditionOpensWithItsBestFileForThePreference() {
        assertEquals(3, select(lastFileId = 3))
        // Last played the Theatrical 1080p file: the cut comes from history, the file from the preference.
        assertEquals(1, select(lastFileId = 2))
        // The last file is gone; its edition key still names the cut.
        assertEquals(3, select(lastFileId = 99, lastEditionKey = "extended"))
        // The edition key wins over the last file's edition; a key no edition has falls back to the file.
        assertEquals(1, select(lastFileId = 3, lastEditionKey = "theatrical"))
        assertEquals(3, select(lastFileId = 3, lastEditionKey = "imax"))
        // A present "" names the unnamed edition.
        val unnamed = FileVersion(5, resolution = "720p")
        assertEquals(5, select(lastFileId = 3, lastEditionKey = "", files = versions + unnamed))
    }

    @Test
    fun withNoHistoryTheCutFollowsServerPlaybackVariantsOrder() {
        fun cut(id: Int, key: String?, resolution: String, hdr: Boolean = false, size: Long = 1) =
            FileVersion(id, resolution = resolution, hdr = hdr, fileSize = size, editionKey = key, editionRaw = key)
        val extended4k = cut(2, "extended", "2160p", hdr = true)
        val standard1080 = cut(1, "standard", "1080p")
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
        // Server's playback_variants[0] wins even when a later variant has a higher-res file in versions[0].
        assertEquals(1, select(files = listOf(extended4k, standard1080), variants = variants))
        // Without variants, falls back to first edition appearing in versions.
        assertEquals(2, select(files = listOf(extended4k, standard1080), variants = emptyList()))
    }

    @Test
    fun resumeStaysOnTheLaterPartOfAMultiPartEdition() {
        val part1 = FileVersion(10, resolution = "1080p", presentationKind = "multipart_movie", presentationPartIndex = 1)
        val part2 = FileVersion(11, resolution = "1080p", presentationKind = "multipart_movie", presentationPartIndex = 2)
        val variant = PlaybackVariant(
            variantId = "standard",
            parts = listOf(
                PlaybackVariantPart(partIndex = 1, defaultFileId = 10, versions = listOf(part1)),
                PlaybackVariantPart(partIndex = 2, defaultFileId = 11, versions = listOf(part2)),
            ),
        )
        assertEquals(11, select(lastFileId = 11, inProgress = true, files = listOf(part1, part2), variants = listOf(variant)))
        assertEquals(11, select(lastFileId = 11, inProgress = true, editionId = "", files = listOf(part1, part2), variants = listOf(variant)))
        assertEquals(10, select(files = listOf(part1, part2), variants = listOf(variant)))
        // Without variants, a later part is still recognised, and Auto starts at part 1
        // even when a later part has the better file.
        assertEquals(11, select(lastFileId = 11, inProgress = true, files = listOf(part1, part2)))
        assertEquals(10, select(files = listOf(part1, part2.copy(bitrate = 9_000))))
    }

    @Test
    fun onlyASavedPositionKeepsALaterPart() {
        val part1 = FileVersion(10, resolution = "1080p", presentationKind = "multipart_movie", presentationPartIndex = 1)
        val part2 = part1.copy(fileId = 11, presentationPartIndex = 2)
        fun selectFor(userData: LeafItemUserData) =
            select(lastFileId = 11, inProgress = userData.hasResumePoint, files = listOf(part1, part2))
        // Finished on the last part: the server reset the position, so a rewatch starts at part 1.
        assertEquals(10, selectFor(LeafItemUserData(played = true, positionSeconds = 0.0, lastFileId = 11)))
        // A rewatch stopped in part 2 keeps it, though the title stays marked played.
        assertEquals(11, selectFor(LeafItemUserData(played = true, positionSeconds = 600.0, lastFileId = 11)))
    }

    @Test
    fun aChannelTakesTheVersionThatFitsTheQualityAndTheSlot() {
        fun version(id: Int, resolution: String, length: Double, edition: String? = null) =
            FileVersion(fileId = id, resolution = resolution, duration = length, editionKey = edition)
        val versions = listOf(
            version(1, "2160p", 3000.0), version(2, "1080p", 3300.0), version(3, "1080p", 3004.0),
            version(4, "720p", 2996.0), version(5, "1080p", 3000.0, edition = "extended"),
        )
        fun pick(quality: String?, scheduled: Int = 1) = selectChannelVersion(scheduled, versions, emptyList(), quality)?.fileId

        assertEquals(1, pick(null))
        // Not 2, which is five minutes longer, nor 5, another edition.
        assertEquals(3, pick("1080p"))
        assertEquals(4, pick("720p"))
        // Nothing else is as long as this one.
        assertEquals(2, pick("720p", scheduled = 2))
        assertNull(pick(null, scheduled = 9))
        assertFalse(versions.areOnly4K())
        assertTrue(versions.take(1).areOnly4K())
    }
}
