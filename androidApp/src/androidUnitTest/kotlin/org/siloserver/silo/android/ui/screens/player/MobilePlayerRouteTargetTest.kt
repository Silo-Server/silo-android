package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MobilePlayerRouteTargetTest {
    @Test
    fun readyTargetUsesLiveContentFileAudioAndCatalogSubtitleOrdinal() {
        val catalogSubtitles = listOf(
            SubtitleTrack(index = 10, language = "en", title = "English", external = true),
            SubtitleTrack(index = 20, language = "fr", title = "French", external = true),
        )
        val version = FileVersion(
            fileId = 222,
            audioTracks = listOf(
                AudioTrack(index = 3, language = "en"),
                AudioTrack(index = 7, language = "fr"),
            ),
            subtitleTracks = catalogSubtitles,
        )
        val state = PlayerViewModel.PlayerUiState(
            isLoading = false,
            contentId = "episode-2",
            streamUrl = "https://example.test/video.m3u8",
            versions = listOf(version),
            selectedVersionIndex = 0,
            audioTracks = version.audioTracks.orEmpty(),
            selectedAudioIndex = 1,
            // Mounted order differs from the catalog order. Route values are
            // catalog ordinals, so selectedSubtitleIndex must not be compared.
            subtitleTracks = listOf(
                PlayerSubtitleInfo(index = 1, language = "fr", label = "French", url = "fr.vtt"),
                PlayerSubtitleInfo(index = 0, language = "en", label = "English", url = "en.vtt"),
            ),
            selectedSubtitleIndex = 1,
            committedSubtitleIdentity = SubtitleIdentity.ServerSidecar(serverIndex = 0),
            position = 95.0,
        )

        val target = requireNotNull(
            mobilePlayerRouteTarget(
                intent = MobilePlayerRouteIntent(
                    contentId = "episode-2",
                    resumePositionSeconds = 42.0,
                ),
                state = state,
            ),
        )

        assertEquals("episode-2", target.contentId)
        assertEquals(222, target.fileId)
        assertEquals(1, target.audioTrackIndex)
        assertEquals(0, target.subtitleTrackIndex)
        assertEquals(42.0, target.resumePositionSeconds)
        assertEquals(95.0, target.positionSeconds)
        assertEquals(PlaySource.Stream, target.source)

        // The next title loads: the player still holds the last one's place.
        val intent = MobilePlayerRouteIntent(contentId = "episode-3", source = PlaySource.Download)
        val loading = state.copy(contentId = "episode-3", isLoading = true, startedContentId = "episode-2")
        val next = requireNotNull(mobilePlayerRouteTarget(intent, loading))
        assertNull(next.positionSeconds)
        assertEquals(PlaySource.Download, next.source)
        // One that loads again after it started, such as in another version, keeps its own.
        assertEquals(95.0, mobilePlayerRouteTarget(intent, loading.copy(startedContentId = "episode-3"))?.positionSeconds)
    }

    @Test
    fun internalTrackRestoreStaysAutomaticAndUserIntentCommitsOnlyOnSuccess() {
        val state = MobilePlayerRouteIntentState()
        state.beginLoad(
            contentId = "movie-1",
            fileId = null,
            quality = null,
            audioTrackIndex = null,
            subtitleTrackIndex = null,
            resumePositionSeconds = null,
            preserveCurrent = false,
        )
        val french = SubtitleIdentity.ServerSidecar(serverIndex = 20)

        // A persisted/automatic restore has no staged user provenance.
        state.applyCommittedTracks(
            contentId = "movie-1",
            committedAudioServerIndex = 7,
            committedSubtitleIdentity = french,
            transactionFailed = false,
            transactionActive = false,
        )
        assertFalse(requireNotNull(state.current).audioTrackIsExplicit)
        assertFalse(requireNotNull(state.current).subtitleTrackIsExplicit)

        state.beginAudioSelection(contentId = "movie-1", routeOrdinal = 1, serverIndex = 7)
        state.beginSubtitleSelection(contentId = "movie-1", routeOrdinal = 0, identity = french)
        state.applyCommittedTracks(
            contentId = "movie-1",
            committedAudioServerIndex = 3,
            committedSubtitleIdentity = SubtitleIdentity.Off,
            transactionFailed = false,
            transactionActive = true,
        )
        assertFalse(requireNotNull(state.current).audioTrackIsExplicit)
        assertFalse(requireNotNull(state.current).subtitleTrackIsExplicit)

        state.applyCommittedTracks(
            contentId = "movie-1",
            committedAudioServerIndex = 3,
            committedSubtitleIdentity = SubtitleIdentity.Off,
            transactionFailed = true,
            transactionActive = false,
        )
        assertFalse(requireNotNull(state.current).audioTrackIsExplicit)
        assertFalse(requireNotNull(state.current).subtitleTrackIsExplicit)

        state.beginAudioSelection(contentId = "movie-1", routeOrdinal = 1, serverIndex = 7)
        state.beginSubtitleSelection(contentId = "movie-1", routeOrdinal = 0, identity = french)
        state.applyCommittedTracks(
            contentId = "movie-1",
            committedAudioServerIndex = 7,
            committedSubtitleIdentity = french,
            transactionFailed = false,
            transactionActive = false,
        )
        val committed = requireNotNull(state.current)
        assertEquals(1, committed.audioTrackIndex)
        assertTrue(committed.audioTrackIsExplicit)
        assertEquals(0, committed.subtitleTrackIndex)
        assertTrue(committed.subtitleTrackIsExplicit)
    }
}
