package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.common.player.video.EpisodeSubtitleMode
import org.siloserver.silo.common.player.video.ResolvedEpisodeSelection
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvPlayNextSelectionHandoffTest {
    @Test
    fun startErrorKeepsHandoffForOwnedRetry() {
        val handoff = captureTvEpisodeSelectionHandoff(
            activeVersion = FileVersion(fileId = 42, resolution = "2160p"),
            committedSubtitleIdentity = SubtitleIdentity.ServerSidecar(serverIndex = 3),
            catalogSubtitles = listOf(subtitle(index = 3, language = "nl", codec = "srt")),
            hasExplicitSubtitleSelection = true,
        )
        val slot = TvEpisodeSelectionHandoffSlot(handoff)

        val failedStart = requireNotNull(slot.leaseForStart(ownerGeneration = 7L))
        assertTrue(slot.retainForRetry(failedStart))

        assertEquals(handoff, slot.leaseForStart(ownerGeneration = 8L)?.handoff)
    }

    @Test
    fun explicitReplacementInvalidatesHandoffAndStaleCompletionCannotRestoreIt() {
        val handoff = captureTvEpisodeSelectionHandoff(
            activeVersion = FileVersion(fileId = 42, resolution = "1080p"),
            committedSubtitleIdentity = SubtitleIdentity.Off,
            catalogSubtitles = emptyList(),
            hasExplicitSubtitleSelection = true,
        )
        val slot = TvEpisodeSelectionHandoffSlot(handoff)
        val staleStart = requireNotNull(slot.leaseForStart(ownerGeneration = 21L))

        slot.invalidate()

        assertTrue(slot.retainForRetry(staleStart).not())
        assertTrue(slot.acknowledgeReady(staleStart).not())
        assertNull(slot.leaseForStart(ownerGeneration = 22L))
    }

    @Test
    fun nextEpisodeCapturesCurrentSourceAndCommittedSubtitleSemantics() {
        val handoff = captureTvEpisodeSelectionHandoff(
            activeVersion = FileVersion(
                fileId = 42,
                resolution = "2160p",
                codecVideo = "hevc",
                container = "mkv",
            ),
            committedSubtitleIdentity = SubtitleIdentity.ServerSidecar(serverIndex = 9),
            catalogSubtitles = listOf(subtitle(index = 9, language = "nl", codec = "srt")),
            hasExplicitSubtitleSelection = true,
        )

        assertEquals("2160p", handoff.source?.resolution)
        assertEquals("hevc", handoff.source?.videoCodec)
        assertEquals("nl", handoff.subtitle.language)
        assertEquals("subrip", handoff.subtitle.codecFamily)
        assertTrue(handoff.toString().contains("42").not(), "episode-local file IDs must not cross episodes")
        assertTrue(handoff.toString().contains("9").not(), "episode-local subtitle indexes must not cross episodes")
    }

    @Test
    fun nextEpisodeCarriesAutoWhenNoExplicitSubtitleWasCommitted() {
        val handoff = captureTvEpisodeSelectionHandoff(
            activeVersion = null,
            committedSubtitleIdentity = SubtitleIdentity.ServerSidecar(serverIndex = 9),
            catalogSubtitles = listOf(subtitle(index = 9, language = "nl", codec = "srt")),
            hasExplicitSubtitleSelection = false,
        )

        assertEquals(EpisodeSubtitleMode.AUTO, handoff.subtitle.mode)
    }

    @Test
    fun resolvedOffAppliesMedia3OffAndAutoPreservesDurableRestore() {
        val off = resolveTvEpisodeInitialSubtitleSelection(
            episodeSelectionHandoff = captureTvEpisodeSelectionHandoff(
                activeVersion = null,
                committedSubtitleIdentity = SubtitleIdentity.Off,
                catalogSubtitles = emptyList(),
                hasExplicitSubtitleSelection = true,
            ),
            resolvedEpisodeSelection = ResolvedEpisodeSelection(
                fileId = null,
                subtitleTrackIndex = -1,
                subtitleIntentSpecified = true,
            ),
            existingPendingInitialSubtitleIndex = null,
        )
        val automatic = resolveTvEpisodeInitialSubtitleSelection(
            episodeSelectionHandoff = captureTvEpisodeSelectionHandoff(
                activeVersion = null,
                committedSubtitleIdentity = SubtitleIdentity.Off,
                catalogSubtitles = emptyList(),
                hasExplicitSubtitleSelection = false,
            ),
            resolvedEpisodeSelection = ResolvedEpisodeSelection(
                fileId = null,
                subtitleTrackIndex = null,
                subtitleIntentSpecified = false,
            ),
            existingPendingInitialSubtitleIndex = null,
        )

        assertEquals(-1, off.pendingInitialSubtitleIndex)
        assertTrue(off.suppressDurableSubtitleRestore)
        assertTrue(automatic.suppressDurableSubtitleRestore.not())
    }

    private fun subtitle(index: Int, language: String, codec: String) = PlayerSubtitleInfo(
        index = index,
        language = language,
        codec = codec,
        url = "https://example.test/$index.$codec",
    )
}
