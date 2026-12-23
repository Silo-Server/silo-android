package org.siloserver.silo.playback

import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class TrackSelectionFingerprintTest {

    @Test
    fun localMedia3SubtitleIdentityRoundTripsExactTrackMetadata() {
        val identity = SubtitleIdentity.LocalMedia3(
            SubtitleMediaIdentity(
                trackId = "decoder:text:9",
                label = "Commentary",
                language = "fr-CA",
                codecFamily = "vtt",
                forced = null,
                hearingImpaired = false,
            ),
        )

        val encoded = encodeSubtitleIdentityPreference(identity)

        assertEquals(identity, decodeSubtitleIdentityPreference(encoded))
        assertNull(decodeSubtitleIdentityPreference(subtitleTrackFingerprint(
            PlayerSubtitleInfo(index = 1, label = "Legacy", url = "/1.vtt"),
        )))
        assertNull(decodeSubtitleIdentityPreference("silo-subtitle-v2:{broken"))
    }

    @Test
    fun resolvesAudioFingerprintBackToTrackOrdinal() {
        val tracks = listOf(
            AudioTrack(index = 0, codec = "aac", language = "eng", title = "Stereo"),
            AudioTrack(index = 1, codec = "eac3", language = "eng", title = "5.1"),
        )
        val saved = audioTrackFingerprint(tracks[1])

        assertEquals(1, resolveAudioTrackOrdinal(tracks, saved))
    }

    @Test
    fun playerTypedOffAndServerPreferencesResolveOnDetailScreen() {
        val tracks = catalogTracksInMixedIndexSpaces()

        assertEquals(
            -1,
            resolveCatalogSubtitlePreferenceOrdinal(
                tracks,
                encodeSubtitleIdentityPreference(SubtitleIdentity.Off),
            ),
        )
        assertEquals(
            3,
            resolveCatalogSubtitlePreferenceOrdinal(
                tracks,
                encodeSubtitleIdentityPreference(SubtitleIdentity.ServerSidecar(serverIndex = 1)),
            ),
        )
    }

    @Test
    fun detailEmbeddedPreferenceUsesCombinedIndexInsteadOfDemuxIndex() {
        val tracks = catalogTracksInMixedIndexSpaces()

        val encoded = encodeCatalogSubtitlePreference(
            tracks = tracks,
            selectedOrdinal = 0,
        )
        val identity = decodeSubtitleIdentityPreference(encoded)

        assertEquals(2, (identity as SubtitleIdentity.Embedded).serverIndex)
        assertEquals("Embedded English", identity.media.label)
    }

    @Test
    fun nativelyDrawnVobsubAndDvbPreferencesResolveOnTheDetailScreen() {
        val tracks = listOf(
            SubtitleTrack(index = 2, codec = "subrip", language = "eng", title = "English"),
            SubtitleTrack(index = 3, codec = "dvd_subtitle", language = "eng", title = "English VobSub"),
            SubtitleTrack(index = 4, codec = "dvb_subtitle", language = "deu", title = "German DVB"),
        )
        // A direct-play plan draws these from the stream, and the player then
        // remembers the committed Embedded identity rather than burn-in.
        for (ordinal in 1..2) {
            val media = decodeSubtitleIdentityPreference(encodeCatalogSubtitlePreference(tracks, ordinal)!!)
                .let { assertIs<SubtitleIdentity.ServerBurnIn>(it).media!! }
            val saved = encodeSubtitleIdentityPreference(SubtitleIdentity.Embedded(ordinal, media))

            assertEquals(ordinal, resolveCatalogSubtitlePreferenceOrdinal(tracks, saved))
        }
    }

    @Test
    fun embeddedTypedPreferenceFollowsStableMetadataAcrossCombinedIndexReorder() {
        val external = SubtitleTrack(
            index = 0,
            codec = "srt",
            language = "fr",
            title = "French",
            external = true,
        )
        val english = SubtitleTrack(
            index = 17,
            codec = "ass",
            language = "en",
            title = "English embedded",
            external = false,
        )
        val dutch = SubtitleTrack(
            index = 23,
            codec = "ass",
            language = "nl",
            title = "Dutch embedded",
            external = false,
        )
        val original = listOf(external, english, dutch)
        val reordered = listOf(external, dutch, english)
        val saved = encodeCatalogSubtitlePreference(original, selectedOrdinal = 1)

        assertEquals(
            2,
            resolveCatalogSubtitlePreferenceOrdinal(reordered, saved),
        )
    }

    @Test
    fun typedServerPreferenceSafelyMissesWhenStableMetadataNoLongerMatches() {
        val original = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "en", title = "English", external = true),
        )
        val replacement = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "es", title = "Spanish", external = true),
        )
        val saved = encodeCatalogSubtitlePreference(original, selectedOrdinal = 0)

        assertNull(resolveCatalogSubtitlePreferenceOrdinal(replacement, saved))
    }

    @Test
    fun playerCanonicalLanguagePreferenceResolvesCatalogIso639Aliases() {
        val englishPreference = encodedPlayerServerPreference("English", "en", "subrip")
        val frenchPreference = encodedPlayerServerPreference("French", "fr", "subrip")
        val catalog = listOf(
            SubtitleTrack(
                index = 7,
                codec = "srt",
                language = "eng",
                title = "English",
                external = true,
            ),
            SubtitleTrack(
                index = 9,
                codec = "srt",
                language = "fra",
                title = "French",
                external = true,
            ),
        )

        assertEquals(0, resolveCatalogSubtitlePreferenceOrdinal(catalog, englishPreference))
        assertEquals(1, resolveCatalogSubtitlePreferenceOrdinal(catalog, frenchPreference))
    }

    @Test
    fun playerCanonicalLanguagePreferenceSafelyMissesAmbiguousAliasRows() {
        val preference = encodedPlayerServerPreference("English", "en", "subrip")
        val catalog = listOf(
            SubtitleTrack(index = 7, codec = "srt", language = "en", title = "English", external = true),
            SubtitleTrack(index = 9, codec = "srt", language = "eng", title = "English", external = true),
        )

        assertNull(resolveCatalogSubtitlePreferenceOrdinal(catalog, preference))
    }

    private fun encodedPlayerServerPreference(
        label: String,
        language: String,
        codecFamily: String,
    ): String = encodeSubtitleIdentityPreference(
        SubtitleIdentity.ServerSidecar(
            serverIndex = 7,
            media = SubtitleMediaIdentity(
                label = label,
                language = language,
                codecFamily = codecFamily,
                forced = false,
            ),
        ),
    )

    private fun catalogTracksInMixedIndexSpaces(): List<SubtitleTrack> = listOf(
        SubtitleTrack(
            index = 17,
            codec = "ass",
            language = "en",
            title = "Embedded English",
            external = false,
        ),
        SubtitleTrack(
            index = 0,
            codec = "srt",
            language = "fr",
            title = "External French",
            external = true,
        ),
        SubtitleTrack(
            index = 23,
            codec = "ass",
            language = "nl",
            title = "Embedded Dutch",
            external = false,
        ),
        SubtitleTrack(
            index = 0,
            codec = "srt",
            language = "en",
            title = "External English",
            external = true,
        ),
    )
}
