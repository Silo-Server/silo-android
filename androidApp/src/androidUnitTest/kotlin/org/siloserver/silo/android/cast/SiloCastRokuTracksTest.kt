package org.siloserver.silo.android.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.SubtitleTrack

class SiloCastRokuTracksTest {
    // Catalog order mixes embedded and external tracks; the server's combined
    // order puts the externals first.
    private val version = FileVersion(
        fileId = 7,
        subtitleTracks = listOf(
            SubtitleTrack(index = 2, language = "eng"),
            SubtitleTrack(index = 0, language = "fre", external = true),
            SubtitleTrack(index = 3, language = "spa"),
            SubtitleTrack(index = 1, language = "ger", external = true),
        ),
    )
    private val other = FileVersion(fileId = 8, subtitleTracks = listOf(SubtitleTrack(index = 0, language = "eng")))

    private fun launch(subtitle: Int) = SiloCastPlaybackRequest(
        contentId = "movie-1",
        fileId = 7,
        audioTrackIndex = 1,
        subtitleTrackIndex = subtitle,
        startFromBeginning = true,
    )

    @Test
    fun sendsTheCombinedSubtitleOrdinalOfTheLaunchedVersion() {
        val versions = listOf(other, version)
        assertEquals(listOf(2, 0, 3, 1), (0..3).map { SiloCastRokuTracks.forRoku(launch(it), versions).subtitleTrackIndex })
        // The audio ordinal is the picker's position already.
        assertEquals(1, SiloCastRokuTracks.forRoku(launch(1), versions).audioTrackIndex)
    }
}
