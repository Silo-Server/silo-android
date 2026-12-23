package org.siloserver.silo.common.player

import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackStreamProtocol
import org.siloserver.silo.model.playback.PlaybackStreamV3
import org.siloserver.silo.model.playback.PlaybackSubtitleArtifactV3
import org.siloserver.silo.model.playback.PlaybackSubtitleDecisionV3
import org.siloserver.silo.model.playback.PlaybackSubtitleInventoryItemV3
import org.siloserver.silo.model.playback.PlaybackSubtitleModeV3
import org.siloserver.silo.model.playback.PlaybackTrackIdentityV3
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SelectedPlaybackTracksV3
import org.siloserver.silo.network.SiloJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackV3SessionTest {
    @Test
    fun offPlanProjectsTheCompleteAuthoritativeInventoryForPhoneAndTv() {
        val response = plan(
            mode = PlaybackSubtitleModeV3.OFF,
            format = "",
            url = "",
            inventory = listOf(
                PlaybackSubtitleInventoryItemV3(
                    trackId = "external",
                    combinedIndex = 0,
                    source = "external",
                    codec = "srt",
                    language = "eng",
                    label = "English",
                    delivery = "sidecar",
                    url = "/subtitles/0.vtt",
                ),
                PlaybackSubtitleInventoryItemV3(
                    trackId = "bitmap",
                    combinedIndex = 1,
                    source = "embedded",
                    codec = "dvd_subtitle",
                    language = "fra",
                    label = "French",
                    delivery = "burn_in_only",
                ),
                PlaybackSubtitleInventoryItemV3(
                    trackId = "provider",
                    combinedIndex = 2,
                    source = "downloaded",
                    codec = "ass",
                    language = "spa",
                    label = "Spanish",
                    forced = true,
                    delivery = "sidecar",
                    url = "/subtitles/2.ass",
                ),
            ),
        ).toSessionResponse("session", "profile", 482)

        val rows = response.subtitleUrls.orEmpty()
        assertEquals(listOf(0, 1, 2), rows.map(PlayerSubtitleInfo::index))
        assertEquals(listOf("/subtitles/0.vtt", "", "/subtitles/2.ass"), rows.map(PlayerSubtitleInfo::url))
        assertEquals("bitmap", rows[1].serverTrackId)
        assertEquals("burn_in_only", rows[1].serverDelivery)
        assertEquals("downloaded", rows[2].source)
        assertTrue(rows[2].forced == true)
        assertTrue(!rows[2].isDownloadedSubtitleArtifact())
    }

    @Test
    fun burnInPlanKeepsInventorySelectableButDoesNotMountAlternatives() {
        val response = plan(
            mode = PlaybackSubtitleModeV3.BURN_IN,
            format = "",
            url = "",
            inventory = listOf(
                PlaybackSubtitleInventoryItemV3(
                    trackId = "text",
                    combinedIndex = 0,
                    source = "external",
                    codec = "srt",
                    delivery = "sidecar",
                    url = "/subtitles/0.srt",
                ),
                PlaybackSubtitleInventoryItemV3(
                    trackId = "bitmap",
                    combinedIndex = 1,
                    source = "embedded",
                    codec = "dvd_subtitle",
                    delivery = "burn_in_only",
                ),
            ),
        ).toSessionResponse("session", "profile", 482)

        val rows = response.subtitleUrls.orEmpty()
        assertEquals(listOf(0, 1), rows.map(PlayerSubtitleInfo::index))
        assertTrue(rows.all { it.url.isEmpty() })
    }

    @Test
    fun originalEmbeddedBitmapRenderArtifactBecomesSelectionMetadataNotASidecar() {
        val response = plan(
            mode = PlaybackSubtitleModeV3.RENDER,
            format = "dvd_subtitle",
            url = "/stream/session/subtitles/2.vtt",
        ).toSessionResponse("session", "profile", 482)

        val subtitle = response.subtitleUrls.orEmpty().single()
        assertEquals(2, subtitle.index)
        assertEquals("dvd_subtitle", subtitle.codec)
        assertEquals("embedded", subtitle.source)
        assertEquals("", subtitle.url)
    }

    // Servers predating the descriptor omit it entirely; decoding must not fail
    // and the runtime must read as unknown rather than zero.
    @Test
    fun planWithoutASourceDescriptorDecodesWithAnUnknownRuntime() {
        val decoded = SiloJson.decodeFromString<PlaybackPlanV3>(
            """
            {
              "plan_id": "plan",
              "delivery": "original_http",
              "stream": {"url": "/stream/session", "protocol": "http_progressive"},
              "decision_reason": "test"
            }
            """.trimIndent(),
        )

        assertNull(decoded.source.durationSeconds)
        assertNull(decoded.toSessionResponse("session", "profile", 482).durationSeconds)
    }

    private fun plan(
        mode: PlaybackSubtitleModeV3,
        format: String,
        url: String,
        inventory: List<PlaybackSubtitleInventoryItemV3> = emptyList(),
    ): PlaybackPlanV3 {
        val inventorySelection = inventory.firstOrNull {
            mode != PlaybackSubtitleModeV3.OFF &&
                (mode != PlaybackSubtitleModeV3.BURN_IN || it.delivery == "burn_in_only")
        }
        val selectedSubtitle = when {
            mode == PlaybackSubtitleModeV3.OFF -> null
            inventorySelection != null -> PlaybackTrackIdentityV3(
                inventorySelection.trackId,
                inventorySelection.combinedIndex,
            )
            else -> PlaybackTrackIdentityV3("subtitle", 2)
        }
        val selectedArtifact = if (
            mode == PlaybackSubtitleModeV3.CONVERT || mode == PlaybackSubtitleModeV3.RENDER
        ) {
            PlaybackSubtitleArtifactV3(
                url = url,
                mimeType = "text/vtt",
                format = format,
            )
        } else {
            null
        }
        return PlaybackPlanV3(
            planId = "plan",
            planAttemptKey = "v3:test:plan",
            delivery = PlaybackDelivery.ORIGINAL_HTTP,
            stream = PlaybackStreamV3(
                url = "/stream/session",
                protocol = PlaybackStreamProtocol.HTTP_PROGRESSIVE,
                container = "mkv",
            ),
            selectedTracks = SelectedPlaybackTracksV3(subtitle = selectedSubtitle),
            subtitle = PlaybackSubtitleDecisionV3(
                mode = mode,
                trackId = selectedSubtitle?.id,
                artifact = selectedArtifact,
                inventory = inventory,
            ),
            decisionReason = "test",
        )
    }
}
