package org.siloserver.silo.common.downloads

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.siloserver.silo.model.catalog.MarkerSegment
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineTrackAssetFetcherTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val manifest = """
        {
          "download_id": "dl_1",
          "selected_audio_track_index": 1,
          "audio_tracks": [
            {"index": 0, "language": "eng", "codec": "aac", "channels": 2, "default": true},
            {"index": 1, "language": "jpn", "codec": "aac", "channels": 2}
          ],
          "subtitles": [
            {"language": "eng", "format": "ass", "fetch_url": "/api/v2/downloads/dl_1/subtitles/embedded:2"},
            {"language": "fre", "format": "srt", "external": true, "fetch_url": "/api/v2/downloads/dl_1/subtitles/external:0"},
            {"language": "eng", "format": "sup", "forced": true, "fetch_url": "/api/v2/downloads/dl_1/subtitles/embedded:4"},
            {"language": "ger", "format": "sub", "fetch_url": "/api/v2/downloads/dl_1/subtitles/external:1"},
            {"language": "spa", "format": "srt", "fetch_url": "https://elsewhere.example/sub.srt"}
          ],
          "poster_thumbhash": "EPISODE",
          "series_poster_thumbhash": "SERIES",
          "artwork_urls": {
            "poster": "/api/v2/downloads/dl_1/artwork/poster",
            "backdrop": "/api/v2/downloads/dl_1/artwork/backdrop",
            "series_poster": "/api/v2/downloads/dl_1/artwork/series_poster"
          }
        }
    """.trimIndent()

    /** A movie manifest, or an episode manifest from a server without series posters. */
    private val movieManifest = """
        {
          "download_id": "dl_1",
          "poster_thumbhash": "MOVIE",
          "artwork_urls": {"poster": "/api/v2/downloads/dl_1/artwork/poster"}
        }
    """.trimIndent()

    private val posterBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x01)

    private val requested = mutableListOf<String>()

    private fun client(manifestBody: String = manifest) = HttpClient(
        MockEngine { request ->
            val path = request.url.encodedPath
            requested += path
            when {
                path.endsWith("/manifest") -> respond(manifestBody)
                path.contains("/artwork/") -> respond(posterBytes)
                path.endsWith("/subtitles/embedded:2") -> respond("[Script Info]\nTitle: x\n")
                // The server failed to read the external sidecar.
                path.endsWith("/subtitles/external:0") -> respond("", HttpStatusCode.NotFound)
                path.endsWith("/subtitles/embedded:4") -> respond(byteArrayOf(0x50, 0x47, 0x00, 0x01))
                else -> respond("", HttpStatusCode.InternalServerError)
            }
        },
    ) {
        install(HttpTimeout)
        defaultRequest { url("https://silo.example/") }
    }

    /** A server whose stored subtitle 7 is retimed between [revision]s; it serves [cue] for it. */
    private class RetimingServer {
        var revision = "r1"
        var cue = "00:00:42,148 --> 00:00:44,517"
        var mediaFileId = 42
        val client = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith("/manifest") -> respond(
                        """{"media_file_id": "$mediaFileId", "subtitles": [{"language": "en", "format": "srt",
                           "fetch_url": "/api/v2/downloads/dl_1/subtitles/downloaded:7", "revision": "$revision"}]}""",
                        HttpStatusCode.OK,
                    )
                    path.endsWith("/subtitles/downloaded:7") -> respond("1\n$cue\nFor a moment, everyone was silent.\n")
                    else -> respond("", HttpStatusCode.NotFound)
                }
            },
        ) {
            install(HttpTimeout)
            defaultRequest { url("https://silo.example/") }
        }
    }

    @Test
    fun aRetimedSidecarIsStagedAndReplacesTheSavedCopyOnlyWhenPublished() = runBlocking {
        val server = RetimingServer()
        val fetcher = OfflineTrackAssetFetcher(server.client, DownloadStorage(tmp.newFolder("filesDir")))
        // The server lists no markers here, which must not clear the saved ones.
        val saved = assertNotNull(fetcher.fetch("dl_1", "srv", "acct", "prof", 42) {}).tracks
            .copy(markers = listOf(MarkerSegment("intro", 45.0, 105.0)))
        val file = File(saved.subtitles.single().path)
        assertEquals("r1", saved.subtitles.single().revision)
        assertNull(fetcher.stageSubtitleRefresh("dl_1", 42, saved) {}, "nothing changed on the server")

        server.revision = "r2"
        server.cue = "00:00:39,138 --> 00:00:41,507"
        server.mediaFileId = 43
        assertNull(fetcher.stageSubtitleRefresh("dl_1", 42, saved) {}, "the download now names another file")
        server.mediaFileId = 42
        val staged = assertNotNull(fetcher.stageSubtitleRefresh("dl_1", 42, saved) {})
        // Staging leaves the saved copy alone.
        assertTrue(file.readText().contains("00:00:42,148"))

        val refreshed = assertNotNull(staged.publish())
        staged.discard()
        assertEquals("r2", refreshed.subtitles.single().revision)
        assertEquals(saved.markers, refreshed.markers)
        assertTrue(file.readText().contains("00:00:39,138"))
        assertEquals(listOf(file.name), file.parentFile!!.list()!!.toList())
        server.client.close()
    }

    @Test
    fun capturesAudioTracksAndSavesEveryFetchableSidecar() = runBlocking {
        val storage = DownloadStorage(tmp.newFolder("filesDir"))

        val info = assertNotNull(
            OfflineTrackAssetFetcher(client(), storage).fetch("dl_1", "srv", "acct", "prof", 42) {},
        ).tracks

        assertEquals(listOf("eng", "jpn"), info.audioTracks.map { it.language })
        assertEquals(1, info.defaultAudioPosition())
        // The failed SRT, the unmountable .sub and the foreign URL are skipped
        // without failing the rest.
        assertEquals(listOf("ass", "pgs"), info.subtitles.map { it.format })
        assertEquals(listOf(false, true), info.subtitles.map { it.forced })
        val ass = File(info.subtitles[0].path)
        val pgs = File(info.subtitles[1].path)
        assertTrue(ass.isFile && ass.name.endsWith(".ass"))
        assertTrue(pgs.isFile && pgs.name.endsWith(".sup"))
        assertEquals(storage.offlineSubtitleDirectory("srv", "acct", "prof", 42), ass.parentFile)
        assertFalse(requested.any { it.contains("sub.srt") })
        assertTrue(ass.parentFile!!.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test
    fun foreignArtworkUrlsAreNotFollowed() = runBlocking {
        val storage = DownloadStorage(tmp.newFolder("filesDir"))
        val foreign = """
            {"artwork_urls": {
              "poster": "https://elsewhere.example/poster.jpg",
              "series_poster": "/api/v2/downloads/dl_1/artwork/poster"
            }}
        """.trimIndent()

        val artwork = assertNotNull(
            OfflineTrackAssetFetcher(client(manifestBody = foreign), storage).fetch("dl_1", "srv", "acct", "prof", 42) {},
        ).artwork

        assertNull(artwork.posterPath)
        // A series_poster URL that names a different kind is rejected too.
        assertNull(artwork.seriesPosterPath)
        assertTrue(requested.none { it.contains("/artwork/") || it.contains("poster.jpg") })
    }

    @Test
    fun artworkRedirectsAreNotFollowed() = runBlocking {
        val storage = DownloadStorage(tmp.newFolder("filesDir"))
        val client = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                requested += path
                when {
                    path.endsWith("/manifest") -> respond(movieManifest)
                    path.contains("/artwork/") -> respond(
                        "",
                        HttpStatusCode.Found,
                        headersOf(HttpHeaders.Location, "https://elsewhere.example/poster.jpg"),
                    )
                    else -> respond(posterBytes)
                }
            },
        ) {
            install(HttpTimeout)
            defaultRequest { url("https://silo.example/") }
        }

        val artwork = assertNotNull(OfflineTrackAssetFetcher(client, storage).fetch("dl_1", "srv", "acct", "prof", 42) {}).artwork

        assertNull(artwork.posterPath)
        assertTrue(requested.none { it.contains("poster.jpg") })
    }
}
