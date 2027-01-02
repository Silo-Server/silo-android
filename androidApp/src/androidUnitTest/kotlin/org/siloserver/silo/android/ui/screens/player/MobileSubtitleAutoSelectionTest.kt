package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SUBTITLE_DELIVERY_SIDECAR
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import org.siloserver.silo.model.playback.SubtitleTrackSignature
import kotlin.test.Test
import kotlin.test.assertEquals

class MobileSubtitleAutoSelectionTest {
    @Test
    fun sidecarRowTheServerBurnsInStaysSelected() {
        // A sidecar pick the server can only burn in commits as burn-in of
        // that same server track; the menu still marks the row the viewer picked.
        val rows = listOf(
            subtitle(0, "Full Subs (ASS)", "en", codec = "ass")
                .copy(serverTrackId = "file:11:subtitle:0", serverDelivery = SUBTITLE_DELIVERY_SIDECAR),
            subtitle(1, "English (SRT)", "en")
                .copy(serverTrackId = "file:11:subtitle:1", serverDelivery = SUBTITLE_DELIVERY_SIDECAR),
        )
        val picked = mobileSubtitleIdentity(rows[0]) as SubtitleIdentity.ServerSidecar
        val burnedIn = SubtitleIdentity.ServerBurnIn(picked.serverIndex, picked.media)

        assertEquals(0, resolveMobileSubtitleOrdinal(burnedIn, rows))
        // A saved burn-in whose index now holds another track is not that row.
        val reindexed = listOf(rows[1].copy(index = 0))
        assertEquals(null, resolveMobileSubtitleOrdinal(burnedIn, reindexed))
        // The same track at another index is still that row.
        val moved = listOf(rows[1].copy(index = 0), rows[0].copy(index = 1))
        assertEquals(1, resolveMobileSubtitleOrdinal(burnedIn, moved))
    }

    @Test
    fun persistedServerSidecarFollowsMetadataWhenMountedIndicesReorder() {
        val persisted = mobileSubtitleIdentity(
            subtitle(
                index = 4,
                label = "English",
                language = "en",
                codec = "webvtt",
            ).copy(source = "external"),
        )
        val reordered = listOf(
            subtitle(4, "Deutsch", "de", codec = "webvtt").copy(source = "external"),
            subtitle(9, "English", "en", codec = "webvtt").copy(source = "external"),
        )

        assertEquals(1, resolveMobileSubtitleOrdinal(persisted, reordered))
        // With that track gone, the stored index must not select the stranger holding it.
        assertEquals(null, resolveMobileSubtitleOrdinal(persisted, reordered.take(1)))
    }

    @Test
    fun typedMobileOrdinalSeparatesHearingImpairedDuplicatesAndRejectsAmbiguity() {
        val hearingIdentity = SubtitleIdentity.LocalMedia3(
            SubtitleMediaIdentity(
                language = "en",
                codecFamily = "webvtt",
                forced = false,
                hearingImpaired = true,
            ),
        )
        val rows = listOf(
            subtitle(4, "English", "en", codec = "vtt").copy(
                source = "downloaded",
                downloadId = null,
            ),
            subtitle(5, "English SDH", "en", codec = "webvtt").copy(
                source = "downloaded",
                downloadId = null,
            ),
        )

        assertEquals(1, resolveMobileSubtitleOrdinal(hearingIdentity, rows))
        assertEquals(
            null,
            resolveMobileSubtitleOrdinal(
                hearingIdentity.copy(media = hearingIdentity.media.copy(hearingImpaired = null)),
                rows,
            ),
        )
    }

    @Test
    fun autoSubtitleResolverSelectsForcedTrackWhenAudioAlreadyMatchesPreferredLanguage() {
        val subtitles = listOf(
            subtitle(index = 1, label = "English", language = "en"),
            subtitle(index = 2, label = "English Forced", language = "en", forced = true),
        )

        assertEquals(
            MobileSubtitleAutoSelection.Select(1),
            resolveMobileAutoSubtitleSelection(
                // selectedAudioIndex is an ORDINAL. The wire sends no audio
                // index, so a fixture keying on one tested a shape that cannot
                // occur; two rows make the ordinal meaningful.
                audioTracks = listOf(audio(language = "nld"), audio(language = "eng")),
                selectedAudioIndex = 1,
                subtitles = subtitles,
                preferredLanguage = "en",
                subtitleMode = "auto",
                showForcedSubtitles = true,
            ),
        )
    }

    @Test
    fun theSeriesChoiceSignaturePicksTheRememberedTrack() {
        // The viewer chose English SDH for the series; this episode lists the
        // tracks in another order. The signature finds SDH, not plain English.
        val rows = listOf(
            subtitle(index = 0, label = "English", language = "en"),
            subtitle(index = 1, label = "English SDH", language = "en"),
        )
        val signature = SubtitleTrackSignature(
            language = "en", codec = "srt", label = "English SDH", hearingImpaired = true,
        )
        assertEquals(
            MobileSubtitleAutoSelection.Select(1),
            resolveMobileAutoSubtitleSelection(
                audioTracks = listOf(audio(language = "ja")),
                selectedAudioIndex = 0,
                subtitles = rows,
                preferredLanguage = "en",
                subtitleMode = "always",
                showForcedSubtitles = false,
                trackSignature = signature,
            ),
        )
        // Off for the series stays off, whatever the signature says.
        assertEquals(
            MobileSubtitleAutoSelection.Disable,
            resolveMobileAutoSubtitleSelection(
                audioTracks = listOf(audio(language = "ja")),
                selectedAudioIndex = 0,
                subtitles = rows,
                preferredLanguage = "",
                subtitleMode = "off",
                showForcedSubtitles = false,
                trackSignature = signature,
            ),
        )
    }

    @Test
    fun initialDetailOrdinalTranslatesFromCatalogToMountedList() {
        // Catalog order: [Signs (forced), English] with demux indices 3/5;
        // mounted order is reversed — the detail pick must land by match,
        // not by raw ordinal.
        val catalog = listOf(
            catalogSubtitle(index = 3, title = "Signs", forced = true),
            catalogSubtitle(index = 5, title = "English"),
        )
        val mounted = listOf(
            subtitle(index = 0, label = "English", language = "en"),
            subtitle(index = 1, label = "Signs", language = "en", forced = true),
        )

        assertEquals(1, resolveInitialMobileSubtitleOrdinal(0, catalog, mounted))
        assertEquals(0, resolveInitialMobileSubtitleOrdinal(1, catalog, mounted))
        assertEquals(-1, resolveInitialMobileSubtitleOrdinal(-1, catalog, mounted))
    }

    @Test
    fun initialPickAmongUntitledTracksStartsItsOwnLanguage() {
        // The server titles every untitled SRT track "SUBRIP" and counts the
        // external subtitle first, which the title page's list holds last.
        val catalog = listOf(
            catalogSubtitle(index = 2, title = "SUBRIP", language = "ja"),
            catalogSubtitle(index = 3, title = "SUBRIP", language = "es"),
            catalogSubtitle(index = 4, title = "German", language = "de").copy(external = true),
        )
        val mounted = listOf(
            subtitle(index = 0, label = "German", language = "de"),
            subtitle(index = 1, label = "SUBRIP", language = "ja"),
            subtitle(index = 2, label = "SUBRIP", language = "es"),
        )

        assertEquals(2, resolveInitialMobileSubtitleOrdinal(1, catalog, mounted))
    }

    @Test
    fun initialEmbeddedBitmapOrdinalUsesStableServerIndexWithoutSyntheticMetadata() {
        val mounted = listOf(
            PlayerSubtitleInfo(
                index = 2,
                codec = "dvd_subtitle",
                source = "embedded",
                url = "",
            ),
        )

        assertEquals(
            0,
            resolveInitialMobileSubtitleOrdinal(
                requestedOrdinal = 2,
                catalogTracks = listOf(
                    catalogSubtitle(index = 0, title = "English ASS", codec = "ass"),
                    catalogSubtitle(index = 1, title = "Signs", codec = "ass"),
                    catalogSubtitle(index = 2, title = "DVD VobSub", codec = "dvd_subtitle"),
                ),
                mountedSubtitles = mounted,
            ),
        )
    }

    private fun catalogSubtitle(
        index: Int,
        title: String,
        language: String? = "en",
        forced: Boolean = false,
        codec: String = "srt",
    ): org.siloserver.silo.model.catalog.SubtitleTrack =
        org.siloserver.silo.model.catalog.SubtitleTrack(
            index = index,
            language = language,
            codec = codec,
            title = title,
            forced = forced,
        )

    private fun audio(
        language: String?,
    ): AudioTrack = AudioTrack(language = language)

    private fun subtitle(
        index: Int,
        label: String,
        language: String?,
        forced: Boolean = false,
        codec: String = "srt",
    ): PlayerSubtitleInfo = PlayerSubtitleInfo(
        index = index,
        language = language,
        codec = codec,
        label = label,
        source = null,
        forced = forced,
        url = "/stream/subtitles/$index.vtt",
    )
}
