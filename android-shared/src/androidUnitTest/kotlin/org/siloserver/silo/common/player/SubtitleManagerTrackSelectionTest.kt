package org.siloserver.silo.common.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(UnstableApi::class)
class SubtitleManagerTrackSelectionTest {

    @Test
    fun nativeConfirmationRequiresTheExactPublishedTrackToBeSelected() {
        val identity = SubtitleIdentity.Embedded(4, SubtitleMediaIdentity(language = "en"), "19")
        fun group(id: String, selected: Boolean) = Tracks.Group(
            TrackGroup(subtitle(label = "English", language = "en", sampleMimeType = MimeTypes.APPLICATION_TX3G, id = id)),
            false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(selected),
        )
        assertFalse(isSubtitleSelected(Tracks(listOf(group("19", false), group("20", true))), identity))
        assertTrue(isSubtitleSelected(Tracks(listOf(group("19", true), group("20", false))), identity))
        assertFalse(isSubtitleSelected(Tracks(listOf(group("20", true))), identity))
        assertFalse(isSubtitleSelected(Tracks(listOf(group("19", true), group("0:19", true))), identity))
    }

    @Test
    fun serverAndDownloadedConfigurationsUseDisjointStableIds() {
        val configurations = SubtitleManager().buildSubtitleConfigurations(
            subtitles = listOf(
                PlayerSubtitleInfo(3, "en", "webvtt", "English", "server_artifact", false, "/api/v2/stream/s1/subtitles/3.vtt"),
                PlayerSubtitleInfo(
                    index = 4,
                    language = "en",
                    codec = "webvtt",
                    label = "English",
                    source = "downloaded",
                    forced = false,
                    url = "/api/v2/stream/s1/subtitles/4.vtt",
                    downloadId = 312,
                ),
                PlayerSubtitleInfo(
                    index = 5,
                    language = "en",
                    codec = "webvtt",
                    label = "English",
                    source = null,
                    forced = false,
                    url = "/api/v2/stream/s1/subtitles/5.vtt",
                    catalogSource = "downloaded",
                    downloadId = 313,
                ),
                PlayerSubtitleInfo(
                    index = 6,
                    language = "en",
                    codec = "webvtt",
                    label = "English",
                    source = "server_artifact",
                    forced = false,
                    url = "/api/v2/stream/s1/subtitles/6.vtt",
                    catalogSource = "downloaded",
                    downloadId = 314,
                ),
            ),
            serverUrl = "https://silo.example",
        )

        assertEquals(
            listOf(
                "silo-subtitle:3",
                "silo-downloaded-subtitle:312",
                "silo-downloaded-subtitle:313",
                "silo-downloaded-subtitle:314",
            ),
            configurations.map { it.id },
        )
    }

    @Test
    fun mobileSelectionUsesDownloadedStableIdAcrossDuplicateLabels() {
        val server = TrackGroup(
            subtitle("English", "en", id = "silo-subtitle:3"),
        )
        val downloaded = TrackGroup(
            subtitle("English", "en", id = "silo-downloaded-subtitle:312"),
        )
        val tracks = Tracks(
            listOf(
                Tracks.Group(server, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)),
                Tracks.Group(downloaded, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)),
            ),
        )

        val selection = resolveSubtitleSelection(
            tracks,
            PlayerSubtitleInfo(
                index = 4,
                language = "en",
                codec = "webvtt",
                label = "English",
                source = "server_artifact",
                forced = false,
                url = "/api/v2/stream/s1/subtitles/4.vtt",
                catalogSource = "downloaded",
                downloadId = 312,
            ),
        )

        assertSame(downloaded, selection?.mediaTrackGroup)
        assertEquals(0, selection?.trackIndex)
    }

    @Test
    fun bitmapSubtitleUrlsAreMountedAsMedia3Sidecars() {
        val configurations = SubtitleManager().buildSubtitleConfigurations(
            subtitles = listOf(
                PlayerSubtitleInfo(
                    index = 0,
                    language = "en",
                    codec = "subrip",
                    label = "English",
                    source = "external",
                    forced = null,
                    url = "/api/v2/stream/session-1/subtitles/0.vtt",
                ),
                PlayerSubtitleInfo(
                    index = 1,
                    language = "en",
                    codec = "hdmv_pgs_subtitle",
                    label = "English (PGS)",
                    source = "embedded",
                    forced = null,
                    url = "/api/v2/stream/session-1/subtitles/1.sup",
                ),
            ),
            serverUrl = "https://silo.example",
        )

        assertEquals(2, configurations.size)
        assertEquals("English", configurations[0].label)
        assertEquals(MimeTypes.TEXT_VTT, configurations[0].mimeType)
        assertEquals("English (PGS)", configurations[1].label)
        assertEquals(MimeTypes.APPLICATION_PGS, configurations[1].mimeType)
    }

    @Test
    fun nativeBitmapSelectionUsesTheMatroskaTrackNumberOnly() {
        // MatroskaExtractor publishes S_HDMV/PGS, S_VOBSUB and S_DVBSUB with
        // Format.id set to the TrackNumber; parsing during extraction turns
        // them into Media3 cues that keep the source MIME in `codecs`.
        fun bitmap(id: String, mime: String, selected: Boolean = false) = Tracks.Group(
            TrackGroup(subtitle(null, "en", sampleMimeType = "application/x-media3-cues", codecs = mime, id = id)),
            false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(selected),
        )
        val tracks = Tracks(
            listOf(
                bitmap("4", MimeTypes.APPLICATION_PGS),
                bitmap("5", MimeTypes.APPLICATION_VOBSUB, selected = true),
                bitmap("6", MimeTypes.APPLICATION_DVBSUBS),
            ),
        )
        for ((id, family) in listOf("4" to "pgs", "5" to "vobsub", "6" to "dvbsub")) {
            val identity = SubtitleIdentity.Embedded(
                serverIndex = 1,
                media = SubtitleMediaIdentity(language = "en", codecFamily = family),
                containerTrackId = id,
            )
            val selection = resolveSubtitleSelection(tracks, identity)
            assertEquals(id, selection?.mediaTrackGroup?.getFormat(0)?.id)
            assertEquals(id == "5", isSubtitleSelected(tracks, identity))
        }
        assertNull(
            resolveSubtitleSelection(
                tracks,
                SubtitleIdentity.Embedded(1, SubtitleMediaIdentity(language = "en", codecFamily = "pgs"), "7"),
            ),
        )
    }

    private fun subtitle(
        label: String?,
        language: String?,
        sampleMimeType: String = MimeTypes.APPLICATION_SUBRIP,
        codecs: String? = null,
        id: String? = null,
    ): Format =
        Format.Builder()
            .setId(id)
            .setLabel(label)
            .setLanguage(language)
            .setSampleMimeType(sampleMimeType)
            .setCodecs(codecs)
            .build()
}
