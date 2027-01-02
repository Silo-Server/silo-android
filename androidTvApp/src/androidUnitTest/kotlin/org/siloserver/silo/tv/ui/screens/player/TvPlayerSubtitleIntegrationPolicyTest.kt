package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import org.siloserver.silo.playback.audioTrackFingerprint
import org.siloserver.silo.playback.encodeSubtitleIdentityPreference
import org.siloserver.silo.repository.port.TrackSelectionFingerprintUpdate
import kotlin.test.assertIs

class TvPlayerSubtitleIntegrationPolicyTest {
    @Test
    fun `decoder recovery retains a committed subtitle until Media3 selects it`() {
        val embedded = SubtitleIdentity.Embedded(0, SubtitleMediaIdentity(), containerTrackId = "3")
        assertEquals(0, tvRecoverySubtitleIndex(null, -1, embedded))
        assertEquals(8, tvRecoverySubtitleIndex(null, null, SubtitleIdentity.ServerSidecar(8)))
        assertEquals(2, tvRecoverySubtitleIndex(null, 2, embedded))
        assertEquals(-1, tvRecoverySubtitleIndex(-1, 2, embedded))
        assertEquals(-1, tvRecoverySubtitleIndex(null, -1, SubtitleIdentity.Off))
        assertEquals(null, tvRecoverySubtitleIndex(null, null, SubtitleIdentity.Off))
    }

    @Test
    fun `resolved audio during subtitle persistence writes the exact fingerprint`() {
        // The committed value is an ORDINAL. Resolving it against
        // AudioTrack.index matched nothing above 0, so the chosen track was
        // silently never persisted and reopening the item lost it.
        val english = AudioTrack(language = "en", codec = "aac")
        val japanese = AudioTrack(language = "ja", codec = "ac3")

        val update = tvAudioTrackPersistenceUpdate(
            committedAudioTrackIndex = 1,
            audioTracks = listOf(english, japanese),
        )

        assertEquals(
            TrackSelectionFingerprintUpdate.Set(audioTrackFingerprint(japanese)),
            update,
        )
    }

    @Test
    fun `fresh restore migrates a legacy downloaded identity by unique plan metadata`() {
        val legacy = SubtitleIdentity.Downloaded(
            downloadId = 91,
            media = org.siloserver.silo.model.playback.SubtitleMediaIdentity(
                trackId = "silo-downloaded-subtitle:91",
                label = "Downloaded English",
                language = "en",
                codecFamily = "webvtt",
                forced = false,
                hearingImpaired = false,
            ),
        )
        val row = PlayerSubtitleInfo(
            index = 4,
            language = "en",
            codec = "vtt",
            label = "Downloaded English",
            source = "downloaded",
            forced = false,
            url = "/stream/s1/subtitles/4.vtt",
            serverTrackId = "file:22:subtitle:4",
            serverDelivery = "sidecar",
        )
        val exact = tvSubtitleIdentity(row)

        assertEquals(
            TvFreshSubtitlePreferenceResolution(
                identity = exact,
                migratedPreference = encodeSubtitleIdentityPreference(exact),
            ),
            resolveTvFreshSubtitlePreference(
                preference = encodeSubtitleIdentityPreference(legacy),
                catalogTracks = emptyList(),
                hydratedRows = listOf(row),
            ),
        )
    }

    @Test
    fun `embedded bitmap without a sidecar route requests burn-in`() {
        for (codec in listOf("dvd_subtitle", "dvb_subtitle", "vobsub")) {
            val identity = tvSubtitleIdentity(
                PlayerSubtitleInfo(
                    index = 5,
                    language = "en",
                    codec = codec,
                    label = "English bitmap",
                    source = "embedded",
                    forced = false,
                    url = "",
                ),
            )

            assertIs<SubtitleIdentity.ServerBurnIn>(identity)
            assertEquals(5, identity.serverIndex, codec)
        }
    }

    @Test
    fun `a sidecar pick the server burned in keeps its provenance and restores to its row`() {
        val assRow = PlayerSubtitleInfo(
            index = 4,
            language = "en",
            codec = "ass",
            label = "Full Subs (ASS)",
            source = "embedded",
            forced = false,
            url = "/stream/s1/subtitles/4.ass",
            serverTrackId = "file:22:subtitle:4",
            serverDelivery = "sidecar",
        )
        val sidecar = assertIs<SubtitleIdentity.ServerSidecar>(tvSubtitleIdentity(assRow))
        val burnedIn = SubtitleIdentity.ServerBurnIn(sidecar.serverIndex, sidecar.media)

        // Auto picked the row; the server burning it in is not the viewer choosing.
        assertEquals(
            TrackSelectionFingerprintUpdate.Preserve,
            tvSubtitlePersistenceUpdate(committedIdentity = burnedIn, automaticIdentity = sidecar),
        )
        // A viewer pick saved as burn-in restores to the sidecar row next time.
        assertEquals(
            TvFreshSubtitlePreferenceResolution(sidecar),
            resolveTvFreshSubtitlePreference(
                preference = encodeSubtitleIdentityPreference(burnedIn),
                catalogTracks = emptyList(),
                hydratedRows = listOf(assRow),
            ),
        )
    }

    @Test
    fun `a viewer pick writes the durable subtitle preference`() {
        val automatic = tvSubtitleIdentity(embeddedPgsRow())
        val chosen = SubtitleIdentity.Off

        assertEquals(
            TrackSelectionFingerprintUpdate.Set(encodeSubtitleIdentityPreference(chosen)),
            // The viewer choosing clears the automatic marker in the ViewModel;
            // a stale marker for a different identity must not suppress the write.
            tvSubtitlePersistenceUpdate(committedIdentity = chosen, automaticIdentity = automatic),
        )
    }

    @Test
    fun `v3 sidecar rows do not infer native selection from matching metadata`() {
        val row = planEmbeddedPgsRow()
        val track = embeddedPgsTrack()
        val identity = assertIs<SubtitleIdentity.ServerSidecar>(tvSubtitleIdentity(row))
        assertIs<SubtitleIdentity.LocalMedia3>(tvMountedSubtitleIdentity(track, listOf(track), listOf(row)))
        assertEquals(null, tvResolveMountedSubtitleTrack(identity, listOf(row), listOf(track.toMountedTvSubtitleTrack())))
    }

    /** An embedded PGS track exactly as a v3 plan describes it: delivery `sidecar`. */
    private fun planEmbeddedPgsRow() = embeddedPgsRow().copy(
        url = "/stream/s1/subtitles/8.sup",
        catalogLabel = "English (SDH)",
        catalogSource = "embedded",
        mediaTrackId = null,
        serverTrackId = "file:22:subtitle:8",
        serverDelivery = "sidecar",
    )

    private fun embeddedPgsRow() = PlayerSubtitleInfo(
        index = 8,
        language = "eng",
        codec = "hdmv_pgs_subtitle",
        label = "English (SDH)",
        source = "embedded",
        forced = false,
        url = "",
        mediaTrackId = "1:pgs:8",
    )

    private fun embeddedPgsTrack() = PlayerTrackEntry(
        index = 3,
        label = "English (SDH)",
        language = "en",
        isSelected = false,
        displayLabel = "English (SDH)",
        codecOrMime = "application/pgs",
        isHearingImpaired = true,
        trackId = "1:pgs:8",
    )
}
