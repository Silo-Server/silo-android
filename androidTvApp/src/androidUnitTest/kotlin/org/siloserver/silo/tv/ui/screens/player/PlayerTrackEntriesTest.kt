package org.siloserver.silo.tv.ui.screens.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(UnstableApi::class)
class PlayerTrackEntriesTest {

    @Test
    fun planOrdinalWinsOverTheMountedMedia3Ordinal() {
        // Audio carries no server index, so these are ORDINALS throughout. The
        // old code did catalogTracks.getOrNull(ordinal).index, which evaluated
        // to 0 for every track: every explicit pick asked for track 0.
        val catalogTracks = listOf(AudioTrack(language = "eng"), AudioTrack(language = "nld"))

        // The transcode case: the delivered stream carries only the chosen
        // track, so Media3 reports ordinal 0. The plan says 1 and must win, or
        // the next replan reverts the audio to the first language.
        assertEquals(1, selectedServerAudioTrackIndex(0, catalogTracks, currentPlanTrackIndex = 1))
        assertEquals(0, selectedServerAudioTrackIndex(1, catalogTracks, currentPlanTrackIndex = 0))
        assertEquals(0, selectedServerAudioTrackIndex(null, catalogTracks, currentPlanTrackIndex = 0))
        assertEquals(1, selectedServerAudioTrackIndex(9, catalogTracks, currentPlanTrackIndex = 1))
    }

    @Test
    fun initialSubtitleOrdinalResolvesThroughMountedSubtitleMetadata() {
        val tracks = listOf(
            PlayerTrackEntry(
                index = 0,
                label = "",
                language = null,
                isSelected = false,
                codecOrMime = MimeTypes.APPLICATION_CEA608,
            ),
            PlayerTrackEntry(
                index = 1,
                label = "English SRT",
                language = "en",
                isSelected = false,
                codecOrMime = MimeTypes.TEXT_VTT,
            ),
            PlayerTrackEntry(
                index = 5,
                label = "ASS",
                language = "en",
                isSelected = false,
                codecOrMime = "text/x-ssa",
            ),
        )
        val mounted = listOf(
            PlayerSubtitleInfo(index = 0, language = "en", codec = "srt", label = "English SRT", url = "/sub/0.srt"),
            PlayerSubtitleInfo(index = 2, language = "en", codec = "ass", label = "ASS", url = "/sub/2.ass"),
        )

        assertEquals(
            5,
            resolveInitialSubtitleTrackIndex(
                requestedOrdinal = 1,
                subtitleTracks = tracks,
                mountedSubtitles = mounted,
            ),
        )
    }

    @Test
    fun initialEmbeddedDvbSubtitleOrdinalNormalizesFfprobeAndMedia3CodecNames() {
        val tracks = listOf(
            PlayerTrackEntry(
                index = 0,
                label = "",
                language = "fi",
                isSelected = false,
                codecOrMime = "application/dvbsubs",
            ),
        )
        val mounted = listOf(
            PlayerSubtitleInfo(
                index = 0,
                codec = "dvb_subtitle",
                source = "embedded",
                url = "",
            ),
        )

        assertEquals(
            0,
            resolveInitialSubtitleTrackIndex(
                requestedOrdinal = 0,
                subtitleTracks = tracks,
                mountedSubtitles = mounted,
            ),
        )
    }

    @Test
    fun textTracksExposeEmbeddedBitmapSubtitlesAndPreserveMedia3FlatIndex() {
        val group = TrackGroup(
            Format.Builder()
                .setLabel("English SDH")
                .setLanguage("en")
                .setSampleMimeType("application/x-media3-cues")
                .setCodecs(MimeTypes.APPLICATION_PGS)
                .build(),
            subtitle(label = "English VTT", language = "en"),
        )
        val tracks = Tracks(
            listOf(
                Tracks.Group(
                    group,
                    false,
                    intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED),
                    booleanArrayOf(false, false),
                ),
            ),
        )

        val entries = extractTrackEntries(tracks, C.TRACK_TYPE_TEXT)

        assertEquals(2, entries.size)
        assertEquals(listOf(0, 1), entries.map { it.index })
        assertEquals(listOf("English SDH", "English VTT"), entries.map { it.label })
        assertTrue(entries[0].displayLabel.contains("PGS"))
        assertEquals(listOf(MimeTypes.APPLICATION_PGS, MimeTypes.APPLICATION_SUBRIP), entries.map { it.codecOrMime })
    }

    private fun subtitle(
        label: String,
        language: String,
    ): Format = Format.Builder()
        .setLabel(label)
        .setLanguage(language)
        .setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
        .build()
}
