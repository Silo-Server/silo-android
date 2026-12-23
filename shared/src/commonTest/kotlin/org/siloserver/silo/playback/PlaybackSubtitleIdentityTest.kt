package org.siloserver.silo.playback

import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaybackSubtitleIdentityTest {
    @Test
    fun legacyDownloadedIdentityResolvesByUniquePositiveMetadata() {
        val identity = SubtitleIdentity.Downloaded(
            downloadId = 91,
            media = SubtitleMediaIdentity(
                trackId = "silo-downloaded-subtitle:91",
                label = "Downloaded English",
                language = "eng",
                codecFamily = "vtt",
                forced = false,
                hearingImpaired = false,
            ),
        )
        val rows = listOf(
            downloadedRow(
                serverTrackId = "file:22:subtitle:4",
                serverDelivery = "sidecar",
            ),
        )

        assertEquals(0, resolveDownloadedSubtitlePreferenceOrdinal(identity, rows))
    }

    @Test
    fun legacySyntheticIdAndNegativeBooleansAreNotEnoughToSelect() {
        val identity = SubtitleIdentity.Downloaded(
            downloadId = 91,
            media = SubtitleMediaIdentity(
                trackId = "silo-downloaded-subtitle:91",
                forced = false,
                hearingImpaired = false,
            ),
        )
        val rows = listOf(
            downloadedRow(
                serverTrackId = "file:22:subtitle:4",
                serverDelivery = "sidecar",
            ),
        )

        assertNull(resolveDownloadedSubtitlePreferenceOrdinal(identity, rows))
    }

    private fun downloadedRow(
        serverTrackId: String? = null,
        serverDelivery: String? = null,
    ): PlayerSubtitleInfo = PlayerSubtitleInfo(
        index = 4,
        language = "en",
        codec = "webvtt",
        label = "Downloaded English",
        source = "downloaded",
        forced = false,
        url = "/stream/s1/subtitles/4.vtt",
        serverTrackId = serverTrackId,
        serverDelivery = serverDelivery,
    )
}
