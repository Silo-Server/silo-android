package org.siloserver.silo.common.player

import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubtitleMountResolverTest {

    @Test
    fun catalogTextIdentityMatchesTheWebvttArtifactTheServerMaterialised() {
        // A catalog row names its source format; the server serves the artifact
        // it materialises for that row as WebVTT. Demanding an exact family
        // match meant a picked embedded SubRip track never resolved to the
        // sidecar produced for it — the mount deadline fired and the selection
        // rolled back to Off.
        val identity = SubtitleIdentity.Embedded(
            serverIndex = 12,
            media = SubtitleMediaIdentity(
                trackId = null,
                label = "SUBRIP",
                language = "nl",
                codecFamily = "subrip",
            ),
        )

        val match = resolveMountedSubtitle(
            identity = identity,
            tracks = listOf(
                track(index = 0, trackId = "1:silo-subtitle:12", language = "nl", codec = "text/vtt"),
            ),
        )

        assertEquals(0, match?.track?.index)
    }

    @Test
    fun bitmapIdentityStillRequiresAnExactCodecFamily() {
        val identity = SubtitleIdentity.Embedded(
            serverIndex = 4,
            media = SubtitleMediaIdentity(
                trackId = null,
                label = "English",
                language = "en",
                codecFamily = "pgs",
            ),
        )

        val match = resolveMountedSubtitle(
            identity = identity,
            tracks = listOf(
                track(index = 0, trackId = "1:silo-subtitle:4", language = "en", codec = "text/vtt"),
            ),
        )

        assertNull(match, "a bitmap identity must not match a text artifact")
    }

    @Test
    fun serverDownloadedAndOrdinaryIdentityNamespacesCannotCrossMatch() {
        val duplicateLabel = "English"
        val tracks = listOf(
            track(
                index = 0,
                trackId = "silo-subtitle:3",
                label = duplicateLabel,
                language = "en",
                codec = "text/vtt",
                forced = false,
                hearingImpaired = false,
            ),
            track(
                index = 1,
                trackId = "silo-downloaded-subtitle:99",
                label = duplicateLabel,
                language = "en",
                codec = "text/vtt",
                forced = false,
                hearingImpaired = false,
            ),
            track(
                index = 2,
                trackId = "decoder-text-5",
                label = duplicateLabel,
                language = "en",
                codec = "text/vtt",
                forced = false,
                hearingImpaired = false,
            ),
        )
        val downloadedMedia = media(
            trackId = "silo-downloaded-subtitle:4",
            label = duplicateLabel,
            language = "en",
            codecFamily = "webvtt",
            forced = false,
            hearingImpaired = false,
        )

        assertEquals(
            0,
            resolveMountedSubtitle(SubtitleIdentity.ServerSidecar(3), tracks)?.track?.index,
        )
        assertEquals(
            1,
            resolveMountedSubtitle(
                SubtitleIdentity.Downloaded(downloadId = 99, media = downloadedMedia),
                tracks,
            )?.track?.index,
        )
        assertEquals(
            2,
            resolveMountedSubtitle(
                SubtitleIdentity.LocalMedia3(
                    downloadedMedia.copy(trackId = "decoder-text-5"),
                ),
                tracks,
            )?.track?.index,
        )

        assertNull(
            resolveMountedSubtitle(
                SubtitleIdentity.LocalMedia3(downloadedMedia),
                tracks,
            ),
        )
        assertNull(
            resolveMountedSubtitle(
                SubtitleIdentity.Embedded(serverIndex = 4, media = downloadedMedia),
                tracks,
            ),
        )
        assertNull(
            resolveMountedSubtitle(
                SubtitleIdentity.Downloaded(
                    downloadId = 99,
                    media = downloadedMedia.copy(trackId = "silo-subtitle:3"),
                ),
                listOf(tracks.first(), tracks.last()),
            ),
        )
    }

    @Test
    fun embeddedPgsFallbackSeparatesForcedAndFullDuplicates() {
        val full = track(
            index = 5,
            trackId = null,
            label = "English",
            language = "eng",
            codec = "application/pgs",
            forced = false,
            hearingImpaired = false,
        )
        val forced = full.copy(index = 6, forced = true)
        val identity = SubtitleIdentity.Embedded(
            serverIndex = 7,
            media = media(
                label = "English",
                language = "en",
                codecFamily = "pgs",
                forced = true,
                hearingImpaired = false,
            ),
        )

        assertEquals(6, resolveMountedSubtitle(identity, listOf(full, forced))?.track?.index)
    }

    // Shield repro (Supergirl): a disc with three English SubRip streams —
    // "Forced", an untitled one the catalog labels with the placeholder
    // "SUBRIP", and "SDH". The v3 row for the untitled one is typed sidecar
    // (url present), so it mounts its sidecar. The resolver must not guess it
    // onto the untitled Media3 track the direct-play stream carries.
    @Test
    fun v3SidecarRowDoesNotInferAnUntitledNativeSibling() {
        val tracks = listOf(
            track(index = 0, trackId = "2", label = "Forced", language = "en", codec = "application/x-subrip", forced = true, hearingImpaired = false),
            // The TV synthesises "EN" for a track Media3 exposes without a label.
            track(index = 1, trackId = "3", label = "EN", language = "en", codec = "application/x-subrip", forced = false, hearingImpaired = false),
            track(index = 2, trackId = "4", label = "SDH", language = "en", codec = "application/x-subrip", forced = false, hearingImpaired = true),
        )
        val row = PlayerSubtitleInfo(
            index = 8,
            language = "en",
            codec = "subrip",
            label = "SUBRIP",
            source = "embedded",
            catalogSource = "embedded",
            serverTrackId = "file:22069955:subtitle:8",
            serverDelivery = "sidecar",
            url = "/stream/s/subtitles/8.srt",
        )

        assertNull(resolveMountedSubtitle(row, tracks))
    }

    private fun track(
        index: Int,
        trackId: String?,
        label: String? = null,
        language: String? = null,
        codec: String? = null,
        forced: Boolean? = null,
        hearingImpaired: Boolean? = null,
    ): MountedSubtitleTrack = MountedSubtitleTrack(
        index = index,
        trackId = trackId,
        label = label,
        language = language,
        codec = codec,
        forced = forced,
        hearingImpaired = hearingImpaired,
    )

    private fun media(
        trackId: String? = null,
        label: String? = null,
        language: String? = null,
        codecFamily: String? = null,
        forced: Boolean? = null,
        hearingImpaired: Boolean? = null,
    ): SubtitleMediaIdentity = SubtitleMediaIdentity(
        trackId = trackId,
        label = label,
        language = language,
        codecFamily = codecFamily,
        forced = forced,
        hearingImpaired = hearingImpaired,
    )
}
