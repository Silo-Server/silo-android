package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.WatchDetail
import org.siloserver.silo.playback.detailPlaybackFileId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DetailDisplayVersionTest {
    // The 1080p file is listed first; the 720p file is the one the profile
    // last played.
    private val versions = listOf(
        FileVersion(fileId = 1080, resolution = "1080p"),
        FileVersion(fileId = 720, resolution = "720p"),
    )

    private fun index(preferredQuality: String) = detailDisplayVersionIndex(
        versions = versions,
        variants = emptyList(),
        explicitIndex = null,
        editionId = null,
        userData = LeafItemUserData(lastFileId = 720),
        preferredQuality = preferredQuality,
        fallbackIndex = 0,
    )

    @Test
    fun `auto shows the best file for the preference, not the last played one`() {
        assertEquals(1080, versions[index(preferredQuality = "auto")].fileId)
        assertEquals(720, versions[index(preferredQuality = "720p")].fileId)
    }

    @Test
    fun `play leaves the last played file to the player and sends any other`() {
        assertNull(detailPlaybackFileId(versions[1], pinned = false, tracksPicked = false, lastFileId = 720))
        assertEquals(1080, detailPlaybackFileId(versions[0], pinned = false, tracksPicked = false, lastFileId = 720))
        assertEquals(720, detailPlaybackFileId(versions[1], pinned = true, tracksPicked = false, lastFileId = 720))
        assertEquals(720, detailPlaybackFileId(versions[1], pinned = false, tracksPicked = true, lastFileId = 720))
    }

    @Test
    fun tvKeepsTrackOrdinalsOnTheDisplayedFileWhenFreshProgressMovesToAnotherPart() {
        val first = FileVersion(fileId = 10, presentationKind = "multipart_movie", presentationPartIndex = 1)
        val second = first.copy(fileId = 11, presentationPartIndex = 2)
        val files = listOf(first, second)
        val movie = ItemDetail("movie", "movie", title = "Movie", versions = files)
        val fresh = WatchDetail(
            "movie", "movie", title = "Movie", versions = files,
            userData = LeafItemUserData(lastFileId = 11, positionSeconds = 120.0),
        )
        fun launch(state: ItemDetailUiState) =
            state.tvPlayback(DetailTvAction.Play("movie"), fresh, libraryId = null, preferredQuality = "auto")
        val auto = ItemDetailUiState(detail = movie, selectedVersionIndex = 1)
        assertEquals(11, launch(auto)?.fileId)
        assertEquals(120.0, launch(auto)?.resumePosition)
        val audio = launch(auto.copy(hasExplicitAudioSelection = true, selectedAudioIndex = 2))
        assertEquals(10, audio?.fileId)
        assertEquals(true, audio?.pinsVersion)
        assertEquals(2, audio?.audioTrackIndex)
        assertEquals(0.0, audio?.resumePosition)
        val subtitles = launch(auto.copy(hasExplicitSubtitleSelection = true, selectedSubtitleIndex = 1))
        assertEquals(10, subtitles?.fileId)
        assertEquals(1, subtitles?.subtitleTrackIndex)
    }
}
