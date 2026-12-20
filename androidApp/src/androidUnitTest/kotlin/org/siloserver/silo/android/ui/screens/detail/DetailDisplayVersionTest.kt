package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.SpannedEpisode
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
    private val playedThe720p = LeafItemUserData(lastFileId = 720)

    private fun index(
        explicitIndex: Int? = null,
        userData: LeafItemUserData? = playedThe720p,
        preferredQuality: String? = "auto",
        files: List<FileVersion> = versions,
        editionId: String? = null,
    ) = detailDisplayVersionIndex(
        versions = files,
        variants = emptyList(),
        explicitIndex = explicitIndex,
        editionId = editionId,
        userData = userData,
        preferredQuality = preferredQuality,
        fallbackIndex = 0,
    )

    @Test
    fun `auto shows the best file for the preference, not the last played one`() {
        assertEquals(1080, versions[index()].fileId)
        assertEquals(720, versions[index(preferredQuality = "720p")].fileId)
    }

    @Test
    fun `an explicit pick wins`() {
        assertEquals(720, versions[index(explicitIndex = 1)].fileId)
    }

    @Test
    fun `auto names no version until the quality preference loads`() {
        assertEquals(-1, index(preferredQuality = null))
    }

    @Test
    fun `a picked edition keeps its file while the quality preference loads`() {
        val theatrical = FileVersion(fileId = 1, resolution = "2160p", editionRaw = "Theatrical", editionKey = "theatrical")
        val extended = FileVersion(fileId = 2, resolution = "1080p", editionRaw = "Extended", editionKey = "extended")
        val files = listOf(theatrical, extended)
        assertEquals(2, files[index(preferredQuality = null, files = files, editionId = "extended", userData = null)].fileId)
    }

    @Test
    fun `an explicit pick with no versions loaded yields the fallback`() {
        assertEquals(0, index(explicitIndex = 1, files = emptyList()))
    }

    @Test
    fun `a stale explicit pick names no version instead of another one`() {
        assertEquals(-1, index(explicitIndex = 5))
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

    @Test
    fun tvUsesTheSeasonRowsEditionForAnEpisodeInASharedFile() {
        val a = FileVersion(fileId = 10, editionKey = "short", editionRaw = "Short")
        val b = FileVersion(fileId = 11, editionKey = "extended", editionRaw = "Extended")
        val row = EpisodeListItem(
            "first", 1, 1, spannedEpisodes = listOf(SpannedEpisode("second", 2)),
            userData = LeafItemUserData(lastFileId = 11, positionSeconds = 120.0),
        )
        val state = ItemDetailUiState(
            detail = ItemDetail("show", "series", title = "Show"),
            episodes = listOf(row), selectedEpisodeContentId = "second",
            selectedEpisodeDetail = ItemDetail(
                "second", "episode", title = "Second", versions = listOf(a, b),
                userData = LeafItemUserData(lastFileId = 10),
            ),
        )
        val fresh = WatchDetail("second", "episode", "Second", versions = listOf(a, b))
        val request = state.tvPlayback(DetailTvAction.Play("second"), fresh, null, "auto")
        assertEquals(11, request?.fileId)
        assertEquals(120.0, request?.resumePosition)
    }
}
