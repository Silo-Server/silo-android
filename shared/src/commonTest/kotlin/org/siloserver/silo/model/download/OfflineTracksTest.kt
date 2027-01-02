package org.siloserver.silo.model.download

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineTracksTest {

    /** A multi-track prepared download, shaped like the server's manifest. */
    private val preparedManifest = """
        {
          "download_id": "dl_1",
          "media_file_id": "4567",
          "delivery_format": "transcode",
          "container": "mp4",
          "selected_audio_track_index": 1,
          "audio_tracks": [
            {"index": 0, "language": "eng", "title": "Main", "codec": "aac", "layout": "stereo", "channels": 2, "default": true},
            {"index": 1, "language": "jpn", "codec": "aac", "channels": 2, "default": false},
            {"index": 2, "language": "eng", "title": "Commentary", "codec": "aac", "channels": 2, "default": false}
          ],
          "subtitles": [
            {"language": "eng", "format": "ass", "forced": false, "hearing_impaired": false,
             "fetch_url": "/api/v2/downloads/dl_1/subtitles/embedded:2"},
            {"language": "eng", "format": "sup", "forced": true, "hearing_impaired": false,
             "fetch_url": "/api/v2/downloads/dl_1/subtitles/embedded:3"}
          ],
          "manifest_version": 3
        }
    """.trimIndent()

    @Test
    fun audioTracksKeepFilePositionsAndTheManifestSelection() {
        val info = assertNotNull(decodeOfflineManifestTracks(preparedManifest)).toOfflineTrackInfo(emptyList())
        assertTrue(info.audioByPosition)

        assertEquals(listOf(0, 1, 2), info.audioTracks.map { it.index })
        assertEquals(listOf("Main", null, "Commentary"), info.audioTracks.map { it.title })
        assertEquals(1, info.defaultAudioPosition())
        assertEquals("jpn", info.audioTracks[1].language)
    }

    @Test
    fun originalDownloadsKeepAudioRowsWithoutPositionalSelection() {
        val manifest = assertNotNull(
            decodeOfflineManifestTracks(preparedManifest.replace("\"transcode\"", "\"original\"")),
        )
        val sidecar = OfflineSubtitleFile(path = "subtitles/0.srt", format = "srt", language = "eng")

        val info = manifest.toOfflineTrackInfo(listOf(sidecar))

        // Media3 may not report a source container's audio groups in file order,
        // so an original file keeps its menu rows but is not selected by position.
        assertFalse(info.audioByPosition)
        assertEquals(3, info.audioTracks.size)
        assertEquals(1, info.defaultAudioPosition())
        assertEquals(listOf(sidecar), info.subtitles)
    }

    @Test
    fun onlyManagedDownloadSubtitleProxyPathsAreFetched() {
        assertTrue(isOfflineSubtitleFetchUrl("/api/v2/downloads/dl_1/subtitles/embedded:2"))
        assertTrue(isOfflineSubtitleFetchUrl("/api/v2/downloads/dl_1/subtitles/downloaded:17"))
        assertFalse(isOfflineSubtitleFetchUrl("https://evil.example/api/v2/downloads/dl_1/subtitles/external:0"))
        assertFalse(isOfflineSubtitleFetchUrl("/api/v2/downloads/dl_1/../../admin/subtitles/x"))
        assertFalse(isOfflineSubtitleFetchUrl("/api/v2/downloads/dl_1/artwork/poster"))
        assertFalse(isOfflineSubtitleFetchUrl("/api/v1/downloads/dl_1/subtitles/external:0"))
    }

    @Test
    fun endCreditsStartIsTheLastCreditsInTheFilesEndWindow() {
        fun endCredits(episodeId: String?, vararg starts: Double): Double? = decodeOfflineManifestEndCreditsStart(
            """
            {"episode_id": ${episodeId?.let { "\"$it\"" } ?: "null"}, "duration_seconds": 1304,
             "marker_segments": [${starts.joinToString { """{"kind": "credits", "start_seconds": $it, "end_seconds": ${it + 20}}""" }}]}
            """.trimIndent(),
        )

        // An episode's window is its last 450 s, from 854 s; the last credits in it win.
        assertEquals(1080.0, endCredits("ep-1", 300.0, 900.0, 1080.0))
        // Credits placed before the window never finish the title early.
        assertNull(endCredits("ep-1", 300.0))
        // Anything not linked to an episode uses the movie window, its last 25% from 978 s.
        assertNull(endCredits(null, 900.0))
        assertEquals(1080.0, endCredits(null, 1080.0))
        // The singular credits field stands in when the manifest has no segments.
        assertEquals(1080.0, decodeOfflineManifestEndCreditsStart("""{"episode_id": "ep-1", "duration_seconds": 1304, "credits": {"start": 1080, "end": 1290}}"""))
    }

    @Test
    fun savesEveryMarkerTheManifestListsForTheSkipButtons() {
        val listed = decodeOfflineManifestMarkers(
            """
            {"intro": {"start": 60, "end": 90}, "marker_segments": [
              {"kind": "credits", "start_seconds": 1080, "end_seconds": 1290},
              {"kind": "recap", "start_seconds": 0, "end_seconds": 45},
              {"kind": "intro", "start_seconds": 45, "end_seconds": 105}
            ]}
            """.trimIndent(),
        )
        assertEquals(listOf("recap" to 0.0, "intro" to 45.0, "credits" to 1080.0), listed?.map { it.kind to it.startSeconds })
        // A file without markers is known to have none; unreadable ones stay unknown and are asked for again.
        assertEquals(emptyList(), decodeOfflineManifestMarkers("""{"marker_segments": []}"""))
        assertNull(decodeOfflineManifestMarkers("""{"marker_segments": [{"kind": "intro"}]}"""))
    }

    @Test
    fun refreshesSavedExternalSidecarsButNotOnesWhosePositionNowNamesAnotherFile() {
        val manifest = requireNotNull(
            decodeOfflineManifestTracks(
                """
                {"subtitles": [
                  {"language": "en", "format": "srt", "fetch_url": "/api/v2/downloads/dl_1/subtitles/external:0", "revision": "x2"},
                  {"language": "de", "format": "srt", "fetch_url": "/api/v2/downloads/dl_1/subtitles/external:1", "revision": "y2"},
                  {"language": "es", "format": "ass", "fetch_url": "/api/v2/downloads/dl_1/subtitles/external:2", "revision": "z2"},
                  {"language": "en", "format": "srt", "title": "Commentary", "fetch_url": "/api/v2/downloads/dl_1/subtitles/external:3", "revision": "t2"},
                  {"language": "en", "format": "srt", "hearing_impaired": true, "fetch_url": "/api/v2/downloads/dl_1/subtitles/external:4", "revision": "h2"},
                  {"language": "fr", "format": "srt", "fetch_url": "/api/v2/downloads/dl_1/subtitles/downloaded:9", "revision": "d2"}
                ]}
                """.trimIndent(),
            ),
        )
        val english = OfflineSubtitleFile(
            path = "/d/0.srt", format = "srt", language = "en",
            fetchUrl = "/api/v2/downloads/dl_1/subtitles/external:0", revision = "x1",
        )
        // external:1 was French when saved; another file now sits at that position.
        val shifted = english.copy(path = "/d/1.srt", language = "fr", fetchUrl = "/api/v2/downloads/dl_1/subtitles/external:1", revision = "y1")
        val reformatted = english.copy(path = "/d/2.srt", language = "es", fetchUrl = "/api/v2/downloads/dl_1/subtitles/external:2", revision = "z1")
        // Same language and format, but the row now lists another title or SDH flag.
        val retitled = english.copy(path = "/d/3.srt", fetchUrl = "/api/v2/downloads/dl_1/subtitles/external:3", revision = "t1")
        val nowSdh = english.copy(path = "/d/4.srt", fetchUrl = "/api/v2/downloads/dl_1/subtitles/external:4", revision = "h1")
        // A stored subtitle's ref is stable, so its edited metadata does not block a refresh.
        val stored = english.copy(path = "/d/5.srt", fetchUrl = "/api/v2/downloads/dl_1/subtitles/downloaded:9", revision = "d1")
        val tracks = OfflineTrackInfo(subtitles = listOf(english, shifted, reformatted, retitled, nowSdh, stored))

        assertEquals(listOf(english to "x2", stored to "d2"), tracks.subtitlesWithNewRevision(manifest))
    }
}
