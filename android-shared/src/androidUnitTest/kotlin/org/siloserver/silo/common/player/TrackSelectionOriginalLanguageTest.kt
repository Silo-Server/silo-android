package org.siloserver.silo.common.player

import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * With no audio language set, or Original language, Android TV's local
 * fallback follows the server (Silo-Server/silo-server#6281): the item's
 * original language, then the file's default track, with no English tier.
 */
class TrackSelectionOriginalLanguageTest {

    // A German dub flagged default, the Korean original, and English.
    private val tracks = listOf(
        AudioTrack(codec = "dts", channels = 6, language = "ger", isDefault = true),
        AudioTrack(codec = "dts", channels = 6, language = "kor"),
        AudioTrack(codec = "aac", channels = 2, language = "eng"),
    )
    private val capabilities = ClientCodecCapabilities(codecsAudio = listOf("dts", "aac"))

    private fun pick(settings: String?, profile: String?, original: String?): Int? =
        TrackSelectionPresets.selectBestCompatibleAudioTrackOrdinal(
            tracks = tracks,
            preferredAudioLanguage = TrackSelectionPresets.effectivePreferredAudioLanguage(
                settingsLanguage = settings,
                profileLanguage = profile,
                originalLanguage = original,
            ),
            capabilities = capabilities,
        )

    @Test
    fun `no language set plays the original language over a default-flagged dub`() {
        assertEquals(1, pick(settings = null, profile = null, original = "ko"))
        assertEquals(1, pick(settings = "", profile = " ", original = "ko"))
    }

    @Test
    fun `original language choices play the original language`() {
        assertEquals(1, pick(settings = "x-silo-original", profile = "en", original = "ko"))
        assertEquals(1, pick(settings = null, profile = "original", original = "ko"))
        assertEquals(1, pick(settings = "OriginalLanguage", profile = null, original = "ko"))
    }

    @Test
    fun `unknown or unmatched original language keeps the default track`() {
        assertEquals(0, pick(settings = null, profile = null, original = null))
        assertEquals(0, pick(settings = "x-silo-original", profile = null, original = "fr"))
    }

    @Test
    fun `without a language match or default the first track wins even when it needs adaptation`() {
        val unflagged = listOf(
            AudioTrack(codec = "truehd", channels = 8, language = "kor"),
            AudioTrack(codec = "aac", channels = 2, language = "eng"),
        )
        for (language in listOf(null, "fr")) {
            assertEquals(
                0,
                TrackSelectionPresets.selectBestCompatibleAudioTrackOrdinal(unflagged, language, capabilities),
            )
        }
    }

    @Test
    fun `a set language still wins`() {
        assertEquals(2, pick(settings = "en", profile = null, original = "ko"))
        assertEquals(2, pick(settings = null, profile = "eng", original = "ko"))
    }

    @Test
    fun `the original language tag never comes back as a language`() {
        assertNull(TrackSelectionPresets.effectivePreferredAudioLanguage("x-silo-original", "de"))
        assertNull(TrackSelectionPresets.effectivePreferredAudioLanguage("", "OriginalLanguage"))
        assertEquals("ko", TrackSelectionPresets.effectivePreferredAudioLanguage("x-silo-original", "de", "ko"))
        assertEquals("de", TrackSelectionPresets.effectivePreferredAudioLanguage("", "de", "ko"))
    }

    @Test
    fun `TMDB Cantonese matches yue and nonspoken metadata leaves the default track in control`() {
        fun resolve(tag: String) = TrackSelectionPresets.effectivePreferredAudioLanguage(null, null, tag)
        assertEquals("yue", resolve(" CN "))
        assertNull(resolve("xx"))
        assertNull(resolve("und"))
        assertNull(resolve("zxx"))
    }
}
