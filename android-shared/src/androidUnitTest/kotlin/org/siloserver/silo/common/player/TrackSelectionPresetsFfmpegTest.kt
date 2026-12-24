package org.siloserver.silo.common.player

import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals

/** The automatic audio pick made before the server plans the playback. */
class TrackSelectionPresetsFfmpegTest {

    @Test
    fun `automatic audio keeps preferred language and falls from unsupported TrueHD to E-AC-3`() {
        val tracks = listOf(
            AudioTrack(codec = "truehd", channels = 8, language = "ja"),
            AudioTrack(codec = "eac3", channels = 6, language = "jpn"),
            AudioTrack(codec = "aac", channels = 2, language = "en", isDefault = true),
        )
        val capabilities = ClientCodecCapabilities(codecsAudio = listOf("eac3", "aac"))

        assertEquals(
            1,
            TrackSelectionPresets.selectBestCompatibleAudioTrackOrdinal(
                tracks = tracks,
                preferredAudioLanguage = "ja",
                capabilities = capabilities,
            ),
        )
    }

    @Test
    fun `automatic audio falls to the default track, not English, when preferred language is unavailable`() {
        val tracks = listOf(
            AudioTrack(codec = "aac", channels = 2, language = "de", isDefault = true),
            AudioTrack(codec = "eac3", channels = 6, language = "eng"),
        )

        assertEquals(
            0,
            TrackSelectionPresets.selectBestCompatibleAudioTrackOrdinal(
                tracks = tracks,
                preferredAudioLanguage = "fr",
                capabilities = ClientCodecCapabilities(codecsAudio = listOf("eac3", "aac")),
            ),
        )
    }

    @Test
    fun `automatic audio chooses TrueHD 7 point 1 when the output supports it`() {
        val tracks = listOf(
            AudioTrack(codec = "eac3", channels = 6, language = "en"),
            AudioTrack(codec = "truehd", channels = 8, language = "en"),
        )
        val capabilities = ClientCodecCapabilities(
            codecsAudio = listOf("eac3", "aac"),
            audioPassthrough = AudioPassthroughCapabilities(
                passthroughCodecs = listOf("truehd", "eac3"),
                maxChannels = 8,
            ),
        )

        assertEquals(
            1,
            TrackSelectionPresets.selectBestCompatibleAudioTrackOrdinal(
                tracks = tracks,
                preferredAudioLanguage = "en",
                capabilities = capabilities,
            ),
        )
    }

    @Test
    fun `automatic audio does not promote a commentary mix over the main track`() {
        val tracks = listOf(
            AudioTrack(codec = "truehd", channels = 8, language = "en", title = "Director Commentary"),
            AudioTrack(codec = "eac3", channels = 6, language = "en", title = "Main"),
        )

        assertEquals(
            1,
            TrackSelectionPresets.selectBestCompatibleAudioTrackOrdinal(
                tracks = tracks,
                preferredAudioLanguage = "en",
                capabilities = ClientCodecCapabilities(codecsAudio = listOf("truehd", "eac3")),
            ),
        )
    }
}
