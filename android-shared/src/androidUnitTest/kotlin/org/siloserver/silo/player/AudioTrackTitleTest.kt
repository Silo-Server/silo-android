package org.siloserver.silo.player

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class AudioTrackTitleTest {
    @Test
    fun keepsWhatTheTitleAddsAndDropsWhatTheRowShows() {
        val cases = listOf(
            "TrueHD Atmos 7.1" to "Atmos",
            "TrueHD.Atmos.7.1" to "Atmos",
            "DDP 5.1 JOC" to "Atmos",
            "Dolby Digital Plus + Dolby Atmos" to "Atmos",
            "Commentary (AC-3)" to "Commentary",
            "Commentary by Isaac" to "Commentary by Isaac",
            "Director Commentary AAC 2.0 192 kbps" to "Director Commentary",
            "English (Commentary)" to "Commentary",
            "ENG Isolated Score" to "Isolated Score",
            "DTS-HD MA 5.1" to null,
            "DTS:X" to null,
            "ATSC A/52B (AC-3, E-AC-3)" to null,
            "AAC (Advanced Audio Coding)" to null,
            "English 5.1" to null,
            "Track 2" to null,
            "Director's Commentary (Blu-ray)" to "Director's Commentary (Blu-ray)",
            "Film (2021) [Remux-2160p HEVC DV]" to null,
            "Film.2021.1080p.BluRay.x264" to null,
            "Film.2021.BluRay.DTS" to null,
            " " to null,
        )
        assertEquals(cases, cases.map { (title, _) -> title to meaningfulAudioTitle(title, "eng", Locale.US) })
    }

    @Test
    fun dropsTheEnglishLanguageNameInAnotherInterfaceLanguage() {
        assertEquals("Kommentar", meaningfulAudioTitle("Deutsch German Kommentar", "ger", Locale.GERMAN))
        assertEquals("Commentary por Ana", meaningfulAudioTitle("Commentary por Ana", "por", Locale.US))
    }
}
