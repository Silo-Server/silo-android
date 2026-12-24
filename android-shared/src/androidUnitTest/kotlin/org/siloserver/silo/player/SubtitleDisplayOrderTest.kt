package org.siloserver.silo.player

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.model.catalog.SubtitleTrack

class SubtitleDisplayOrderTest {
    private fun order(preferred: String?, vararg tracks: SubtitleTrack, locale: Locale = Locale.US): List<Int> =
        subtitleDisplayOrder(tracks.map(SubtitleTrack::orderTraits), preferred, locale)

    @Test
    fun preferredLanguageLeadsAndTheRestFollowTheirNames() {
        val tracks = arrayOf(
            SubtitleTrack(language = null, codec = "srt"),
            SubtitleTrack(language = "spa", codec = "srt"),
            SubtitleTrack(language = "ger", codec = "srt"),
            SubtitleTrack(language = "en", codec = "srt"),
            SubtitleTrack(language = "eng", codec = "srt"),
        )
        assertEquals(listOf(1, 3, 4, 2, 0), order("es-419", *tracks))
        assertEquals(listOf(3, 4, 2, 1, 0), order(null, *tracks))
        // French names them Allemand, Anglais, Espagnol.
        assertEquals(listOf(2, 3, 4, 1, 0), order(null, *tracks, locale = Locale.FRENCH))
    }

    @Test
    fun aTrackOnlyTheServerMarksHearingImpairedFollowsThePlainAndForcedOnes() {
        assertEquals(
            listOf(2, 1, 0),
            order(
                "en",
                SubtitleTrack(language = "en", codec = "srt", title = "English", hearingImpaired = true),
                SubtitleTrack(language = "en", codec = "srt", title = "English", forced = true),
                SubtitleTrack(language = "en", codec = "srt", title = "English"),
            ),
        )
    }
}
