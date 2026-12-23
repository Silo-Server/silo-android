package org.siloserver.silo.common.player

import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals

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
    fun `a set language still wins`() {
        assertEquals(2, pick(settings = "en", profile = null, original = "ko"))
        assertEquals(2, pick(settings = null, profile = "eng", original = "ko"))
    }
}
