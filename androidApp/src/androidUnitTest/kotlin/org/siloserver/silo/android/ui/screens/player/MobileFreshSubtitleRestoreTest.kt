package org.siloserver.silo.android.ui.screens.player

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import org.siloserver.silo.model.subtitles.DownloadedSubtitle
import org.siloserver.silo.model.subtitles.DownloadedSubtitlesResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.playback.encodeSubtitleIdentityPreference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class MobileFreshSubtitleRestoreTest {
    @Test
    fun `fresh playback hydrates downloads before resolving typed download id`() = runTest {
        val result = prepareMobileFreshSubtitleRestore(
            mediaFileId = 7,
            mountedSubtitles = listOf(serverTrack()),
            sessionId = "fresh-session",
            persistedPreference = encodeSubtitleIdentityPreference(
                SubtitleIdentity.Downloaded(
                    downloadId = 312,
                    media = SubtitleMediaIdentity(
                        trackId = "silo-downloaded-subtitle:312",
                    ),
                ),
            ),
            loadDownloadedSubtitles = {
                ApiResult.Success(DownloadedSubtitlesResponse(listOf(downloadedTrack(312))))
            },
        )

        assertEquals(listOf(null, 312), result.subtitleTracks.map(PlayerSubtitleInfo::downloadId))
        assertEquals(1, result.persistedSelectionOrdinal)
        assertEquals(
            312,
            assertIs<SubtitleIdentity.Downloaded>(result.persistedSelectionIdentity).downloadId,
        )
    }

    @Test
    fun `a track remembered while it played natively restores when the next plan offers it as a sidecar`() = runTest {
        // Last session mounted the Spanish track from the container; the next
        // session's first plan lists the same server track as a sidecar.
        fun row(index: Int, language: String) = PlayerSubtitleInfo(
            index = index,
            language = language,
            codec = "subrip",
            label = "$language SRT",
            source = "embedded",
            url = "/api/v2/stream/fresh/subtitles/$index.vtt",
            serverTrackId = "file:9:subtitle:$index",
            serverDelivery = "sidecar",
        )
        val rows = listOf(row(0, "en"), row(1, "es"))
        fun remembered(trackId: String) = encodeSubtitleIdentityPreference(
            SubtitleIdentity.Embedded(
                serverIndex = 1,
                media = SubtitleMediaIdentity(
                    trackId = trackId, label = "es SRT", language = "es", codecFamily = "subrip", forced = false,
                ),
            ),
        )

        val restored = prepareMobileFreshSubtitleRestore(
            mediaFileId = 9,
            mountedSubtitles = rows,
            sessionId = "fresh",
            persistedPreference = remembered("file:9:subtitle:1"),
            authoritativeInventory = true,
            loadDownloadedSubtitles = { error("not hydrated") },
        )
        assertEquals(1, restored.persistedSelectionOrdinal)
        assertIs<SubtitleIdentity.ServerSidecar>(restored.persistedSelectionIdentity)

        // Another file's track id is not this track, whatever its metadata.
        val stranger = prepareMobileFreshSubtitleRestore(
            mediaFileId = 9,
            mountedSubtitles = rows,
            sessionId = "fresh",
            persistedPreference = remembered("file:8:subtitle:1"),
            authoritativeInventory = true,
            loadDownloadedSubtitles = { error("not hydrated") },
        )
        assertNull(stranger.persistedSelectionOrdinal)
    }

    private fun serverTrack() = PlayerSubtitleInfo(
        index = 0,
        language = "fr",
        codec = "srt",
        label = "Server French",
        source = "external",
        url = "/stream/fresh-session/subtitles/0.vtt",
    )

    private fun downloadedTrack(id: Int) = DownloadedSubtitle(
        id = id,
        mediaFileId = 7,
        provider = "opensubtitles",
        language = "en",
        format = "srt",
        releaseName = "Release $id",
    )
}
