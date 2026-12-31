package org.siloserver.silo.playback

import org.siloserver.silo.model.catalog.FileVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class PlaybackPartsTest {
    private fun part(id: Int, index: Int?, resolution: String = "1080p", group: String = "Film", edition: String? = null) =
        FileVersion(
            fileId = id,
            resolution = resolution,
            presentationKind = "multipart_movie",
            presentationGroupKey = group,
            presentationPartIndex = index,
            editionKey = edition,
        )

    @Test fun nextPartIsTheLowestLaterPartOfTheSamePresentation() {
        val versions = listOf(
            part(1, 1), part(2, 2), part(3, 3),
            part(4, 2, resolution = "720p"),
            part(5, 2, edition = "extended"),
            part(6, 2, group = "Other"),
        )
        assertEquals(2, nextPlaybackPartFileId(versions, 1))
        assertEquals(3, nextPlaybackPartFileId(versions, 2))
        assertNull(nextPlaybackPartFileId(versions, 3))
        // The current file's resolution wins when a part has several versions.
        assertEquals(4, nextPlaybackPartFileId(listOf(part(7, 1, resolution = "720p"), part(2, 2), part(4, 2, resolution = "720p")), 7))
    }

    @Test fun aStartFromTheBeginningOpensTheFirstPart() {
        val versions = listOf(part(2, 2), part(1, 1), part(3, 1, resolution = "720p"), part(4, 2, resolution = "720p"))
        assertEquals(1, firstPlaybackPart(versions, versions[0]).fileId)
        assertEquals(3, firstPlaybackPart(versions, versions[3]).fileId)
        assertSame(versions[1], firstPlaybackPart(versions, versions[1]))
        val single = FileVersion(fileId = 9, resolution = "1080p")
        assertSame(single, firstPlaybackPart(listOf(single), single))
    }

    @Test fun aTrackPickOnALaterPartStillStartsOverAtTheFirst() {
        val versions = listOf(part(1, 1), part(2, 2))
        fun startOver(pinned: Boolean = false, tracksPicked: Boolean = false) =
            detailStartOverFileId(versions, versions[1], pinned, tracksPicked, lastFileId = 2)
        assertEquals(1, startOver(tracksPicked = true))
        // No pick: the player starts the last-played item at its first part itself.
        assertNull(startOver())
        assertEquals(2, startOver(pinned = true, tracksPicked = true))
    }
}
