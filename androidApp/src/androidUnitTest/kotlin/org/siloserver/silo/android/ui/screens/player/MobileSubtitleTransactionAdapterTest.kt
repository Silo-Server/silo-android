package org.siloserver.silo.android.ui.screens.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import org.siloserver.silo.model.playback.CommittedSubtitle
import org.siloserver.silo.model.playback.PlaybackSubtitleModeV3
import org.siloserver.silo.model.playback.PlaybackTimeline
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleHlsRendition
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.port.PlaybackWriteScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MobileSubtitleTransactionAdapterTest {
    @Test
    fun `A to B to C discards B and commits only latest C`() = runTest {
        val harness = harness(backgroundScope)

        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.adapter.select(sidecar(5))
        runCurrent()
        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertEquals(sidecar(5), harness.adapter.snapshot.pendingIdentity)

        harness.port.completeStage(candidate("b", 4))
        runCurrent()
        assertEquals(listOf("b"), harness.port.discarded)
        assertEquals(listOf(4, 5), harness.port.requests.map { it.subtitleTrackIndex })

        harness.port.completeStage(candidate("c", 5))
        runCurrent()
        assertEquals(sidecar(5), harness.adapter.snapshot.committedIdentity)
        assertEquals(listOf("c"), harness.port.committed)
        assertEquals(listOf(sidecar(5)), harness.persistence.persisted.map { it.identity })
    }

    @Test
    fun `adapted edition commits returned audio and subtitle identities`() = runTest {
        val harness = harness(backgroundScope)

        harness.adapter.select(sidecar(4))
        runCurrent()
        val adapted = candidate(
            id = "adapted",
            selectedIndex = 1,
            selectedAudioIndex = 5,
            effectiveMediaFileId = 22,
            selectedSubtitleIdentity = sidecar(1),
        )
        assertEquals(sidecar(1), adapted.selectedSubtitleIdentity)
        harness.port.completeStage(adapted)
        runCurrent()

        assertEquals(listOf("adapted"), harness.port.committed)
        assertEquals(1, harness.committedPlaybacks.size)
        assertEquals(sidecar(1), harness.adapter.snapshot.committedIdentity)
        assertEquals(5, harness.adapter.snapshot.transition.committed.audioTrackIndex)
        assertEquals(22, harness.committedPlaybacks.single().effectiveMediaFileId)
    }

    @Test
    fun `local then audio before mount keeps one client-owned transaction`() = runTest {
        val downloaded = downloadedIdentity()
        val row = downloadedTrack(
            index = 9,
            downloadId = downloaded.downloadId,
            url = "https://silo.test/api/v1/stream/s1/subtitles/9.vtt",
        )
        val harness = harness(backgroundScope, tracks = listOf(row))

        harness.adapter.select(downloaded)
        harness.adapter.selectAudio(7)
        runCurrent()

        assertEquals(downloaded, harness.adapter.snapshot.pendingIdentity)
        assertEquals(downloaded, harness.adapter.snapshot.localMountIdentity)
        assertEquals(-1, harness.port.requests.single().subtitleTrackIndex)
        assertEquals(7, harness.port.requests.single().audioTrackIndex)
        assertTrue(harness.persistence.persisted.isEmpty())

        harness.adapter.reportMountedSelection(
            identity = downloaded,
            selected = true,
            snapshotKey = "pre-adoption-download",
            settled = true,
        )
        runCurrent()
        assertEquals(downloaded, harness.adapter.snapshot.pendingIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())

        harness.port.completeStage(clientOwnedCandidate("local-audio", audioIndex = 7))
        runCurrent()
        assertEquals(downloaded, harness.adapter.snapshot.localMountIdentity)
        harness.adapter.reportMountedSelection(
            identity = downloaded,
            selected = true,
            snapshotKey = "post-adoption-download",
            settled = true,
        )
        runCurrent()

        assertEquals(downloaded, harness.adapter.snapshot.committedIdentity)
        assertEquals(7, harness.adapter.snapshot.transition.committed.audioTrackIndex)
        assertEquals(
            listOf(
                CommittedSubtitle(
                    downloaded,
                    audioTrackIndex = 7,
                    qualityPreference = "auto",
                    // This scenario changes AUDIO explicitly, which is now
                    // recorded so a subtitle-only commit cannot be mistaken for
                    // the viewer choosing the audio it happened to carry.
                    audioPreferenceSpecified = true,
                ),
            ),
            harness.persistence.persisted,
        )
    }

    @Test
    fun `validation discard exception cannot skip rollback or kill worker`() = runTest {
        val downloaded = downloadedIdentity()
        val harness = harness(backgroundScope)
        prepareEarlyMountedLocalAudioTransaction(harness, downloaded)
        harness.port.discardThrowable = IllegalStateException("discard failed")

        harness.port.completeStage(clientOwnedCandidate("invalid", audioIndex = 2))
        runCurrent()

        assertFalse(harness.adapter.snapshot.subtitleApplying)
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)

        harness.adapter.select(sidecar(5))
        runCurrent()
        assertEquals(listOf(-1, 5), harness.port.requests.map { it.subtitleTrackIndex })
        harness.port.completeStage(candidate("next", selectedIndex = 5))
        runCurrent()
        assertEquals(sidecar(5), harness.adapter.snapshot.committedIdentity)
    }

    @Test
    fun `adoption failure after early local mount remounts prior committed local identity`() = runTest {
        val oldDownloaded = downloadedIdentity()
        val newDownloaded = SubtitleIdentity.Downloaded(
            downloadId = 913,
            media = media(
                trackId = "silo-downloaded-subtitle:913",
                label = "French",
                language = "fr",
                codec = "webvtt",
            ),
        )
        val harness = harness(
            backgroundScope,
            adoption = AdoptionControl(failure = IllegalStateException("adoption failed")),
        )
        harness.adapter.resetContent(
            context(sessionId = "s1"),
            committedIdentity = oldDownloaded,
        )
        prepareEarlyMountedLocalAudioTransaction(harness, newDownloaded)

        harness.port.completeStage(clientOwnedCandidate("adoption-failure", audioIndex = 7))
        runCurrent()

        assertEquals(oldDownloaded, harness.adapter.snapshot.committedIdentity)
        assertEquals(oldDownloaded, harness.adapter.snapshot.localMountIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
        assertTrue(harness.adapter.snapshot.subtitleApplying)

        harness.adapter.reportMountedSelection(
            identity = oldDownloaded,
            selected = true,
            snapshotKey = "prior-identity-restored",
            settled = true,
        )
        runCurrent()

        assertFalse(harness.adapter.snapshot.subtitleApplying)
        assertNull(harness.adapter.snapshot.localMountIdentity)
    }

    @Test
    fun `operation local cancellation rolls back exact local owner and keeps worker alive`() = runTest {
        val downloaded = downloadedIdentity()
        val harness = harness(backgroundScope)
        prepareEarlyMountedLocalAudioTransaction(harness, downloaded)
        harness.port.commitThrowable = CancellationException("commit request cancelled locally")

        harness.port.completeStage(clientOwnedCandidate("cancelled-commit", audioIndex = 7))
        runCurrent()

        assertFalse(harness.adapter.snapshot.subtitleApplying)
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)

        harness.adapter.select(sidecar(5))
        runCurrent()
        assertEquals(listOf(-1, 5), harness.port.requests.map { it.subtitleTrackIndex })
        assertEquals(sidecar(5), harness.adapter.snapshot.pendingIdentity)

        // The same for a cancelled stage request.
        harness.port.cancelStage("stage request cancelled locally")
        runCurrent()
        assertFalse(harness.adapter.snapshot.subtitleApplying)
        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)

        harness.adapter.select(sidecar(4))
        runCurrent()
        assertEquals(listOf(-1, 5, 4), harness.port.requests.map { it.subtitleTrackIndex })
    }

    @Test
    fun `audio change remounts committed downloaded subtitle without sending client index to server`() = runTest {
        val row = downloadedTrack(
            index = 9,
            downloadId = 312,
            url = "https://silo.test/api/v1/stream/s1/subtitles/9.vtt",
        )
        val downloaded = SubtitleIdentity.Downloaded(
            downloadId = 312,
            media = media(
                trackId = "silo-downloaded-subtitle:312",
                language = "en",
                codec = "webvtt",
            ),
        )
        val harness = harness(backgroundScope, tracks = listOf(row))
        harness.adapter.resetContent(
            context(sessionId = "s1", tracks = listOf(row)),
            committedIdentity = downloaded,
        )

        harness.adapter.selectAudio(7)
        runCurrent()

        assertEquals(-1, harness.port.requests.single().subtitleTrackIndex)
        harness.port.completeStage(
            candidate(
                id = "downloaded-audio",
                selectedIndex = null,
                selectedAudioIndex = 7,
                mode = PlaybackSubtitleModeV3.OFF,
                hasSidecar = false,
            ),
        )
        runCurrent()

        assertEquals(downloaded, harness.adapter.snapshot.committedIdentity)
        assertEquals(7, harness.adapter.snapshot.transition.committed.audioTrackIndex)
        assertEquals(downloaded, harness.adapter.snapshot.localMountIdentity)
        assertEquals(
            312,
            harness.committedPlaybacks.single().subtitleTracks.single().downloadId,
        )
        assertTrue(
            harness.committedPlaybacks.single().subtitleTracks.single().url
                .contains("/stream/s-downloaded-audio/"),
        )
        val persistedBeforeRestoreConfirmation = harness.persistence.persisted.size
        harness.adapter.reportMountedSelection(
            identity = downloaded,
            selected = true,
            snapshotKey = "downloaded-restored",
            settled = true,
        )
        runCurrent()
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertEquals(downloaded, harness.adapter.snapshot.committedIdentity)
        assertEquals(persistedBeforeRestoreConfirmation + 1, harness.persistence.persisted.size)
        assertEquals(7, harness.persistence.persisted.last().audioTrackIndex)
        assertEquals(downloaded, harness.persistence.persisted.last().identity)
    }

    @Test
    fun `each pick goes out under its own replan classification`() = runTest {
        val harness = harness(backgroundScope)

        // A track change keeps the session's quality and cap, and the kept
        // step-down estimate.
        harness.adapter.select(sidecar(4))
        runCurrent()
        assertFalse(harness.port.requests.last().qualityChanged)
        assertEquals("subtitle_track_changed", harness.port.requests.last().replanClassification())
        harness.port.failStage(ApiResult.NetworkError(IllegalStateException("offline")))
        runCurrent()

        // The harness commits "auto"; picking it again changes nothing. A
        // pick goes out as a quality_change, which discards the estimate.
        harness.adapter.selectQuality("720p-medium")
        runCurrent()
        assertTrue(harness.port.requests.last().qualityChanged)
        assertEquals("quality_changed", harness.port.requests.last().replanClassification())
        assertTrue(harness.port.requests.last().qualityFromMenu)
        harness.port.failStage(ApiResult.NetworkError(IllegalStateException("offline")))
        runCurrent()

        // A room offer for the refused rung must keep the session cap.
        harness.adapter.selectQuality("720p-medium", fromMenu = false)
        runCurrent()
        assertTrue(harness.port.requests.last().qualityChanged)
        assertFalse(harness.port.requests.last().qualityFromMenu)
        harness.port.failStage(ApiResult.NetworkError(IllegalStateException("offline")))
        runCurrent()

        // The session manager adopts a subtitle_track_changed answer on the
        // same transport without a remount, which would leave the old audio
        // playing.
        harness.adapter.selectAudio(7)
        runCurrent()
        assertEquals(7, harness.port.requests.last().audioTrackIndex)
        assertEquals("audio_track_changed", harness.port.requests.last().replanClassification())
    }

    @Test
    fun `a quality pick names the audio chosen on the player`() = runTest {
        val harness = harness(backgroundScope)

        // Audio 1 was switched on the player; the transaction still holds the
        // audio the session started with, so the quality replan names it.
        harness.adapter.selectQuality("720p-medium", chosenAudioTrackIndex = 1)
        runCurrent()

        val qualityRequest = harness.port.requests.lastOrNull { it.qualityChanged }
            ?: run {
                harness.port.failStage(ApiResult.NetworkError(IllegalStateException("superseded")))
                runCurrent()
                harness.port.requests.last { it.qualityChanged }
            }
        assertEquals(1, qualityRequest.audioTrackIndex)
    }

    @Test
    fun `missing sidecar and network failure retain committed selection and preference`() = runTest {
        val harness = harness(backgroundScope)

        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(
            candidate(
                id = "missing-sidecar",
                selectedIndex = 4,
                mode = PlaybackSubtitleModeV3.RENDER,
                hasSidecar = false,
            ),
        )
        runCurrent()

        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertNull(harness.adapter.snapshot.pendingIdentity)
        assertEquals(listOf("missing-sidecar"), harness.port.discarded)
        assertTrue(harness.persistence.persisted.isEmpty())
        assertTrue(harness.adapter.snapshot.failureMessage?.contains("sidecar", ignoreCase = true) == true)

        harness.adapter.select(sidecar(5))
        runCurrent()
        harness.port.failStage(ApiResult.NetworkError(IllegalStateException("offline")))
        runCurrent()

        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertNull(harness.adapter.snapshot.pendingIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
    }

    @Test
    fun `sidecar pick the server can only burn in commits as burn-in`() = runTest {
        // On an HLS transcode the server burns an ASS track in, because that
        // delivery declares no attached-font support. The replan has already
        // switched the session's transcode, so refusing it left the old player
        // on a session that no longer served its segments.
        val harness = harness(backgroundScope)
        val assMedia = media(trackId = "file:11:subtitle:4", label = "Full Subs (ASS)", language = "en", codec = "ssa")
        val requested = SubtitleIdentity.ServerSidecar(4, assMedia)

        harness.adapter.select(requested)
        runCurrent()
        harness.port.completeStage(
            candidate(
                id = "hls-burn-in",
                selectedIndex = 4,
                mode = PlaybackSubtitleModeV3.BURN_IN,
                hasSidecar = false,
                selectedSubtitleIdentity = requested,
            ),
        )
        runCurrent()

        assertEquals(emptyList(), harness.port.discarded)
        assertEquals(listOf("hls-burn-in"), harness.port.committed)
        assertNull(harness.adapter.snapshot.failureMessage)
        assertEquals(1, harness.committedPlaybacks.size)
        assertEquals(SubtitleIdentity.ServerBurnIn(4, assMedia), harness.adapter.snapshot.committedIdentity)

        // A later replan carries the burn-in identity; when it leaves the
        // transcode the server hands the same track back as a sidecar.
        harness.adapter.select(SubtitleIdentity.ServerBurnIn(4, assMedia))
        runCurrent()
        harness.port.completeStage(
            candidate(id = "back-to-sidecar", selectedIndex = 4, selectedSubtitleIdentity = requested),
        )
        runCurrent()

        assertEquals(emptyList(), harness.port.discarded)
        assertEquals(listOf("hls-burn-in", "back-to-sidecar"), harness.port.committed)
        assertNull(harness.adapter.snapshot.failureMessage)
    }

    @Test
    fun `changed local mount snapshot must stabilize again before failure`() = runTest {
        val harness = harness(backgroundScope)
        val local = SubtitleIdentity.LocalMedia3(
            media(label = "English", language = "en", codec = "webvtt"),
        )

        harness.adapter.select(local)
        harness.adapter.reportMountedSelection(
            identity = local,
            selected = false,
            snapshotKey = "initial-track-catalog",
            settled = true,
        )
        harness.adapter.reportMountedSelection(
            identity = local,
            selected = false,
            snapshotKey = "changed-track-catalog",
            settled = true,
        )
        runCurrent()

        assertEquals(local, harness.adapter.snapshot.pendingIdentity)
        assertEquals(local, harness.adapter.snapshot.localMountIdentity)
        assertNull(harness.adapter.snapshot.failureMessage)

        harness.adapter.reportMountedSelection(
            identity = local,
            selected = false,
            snapshotKey = "changed-track-catalog",
            settled = true,
        )
        runCurrent()

        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertNull(harness.adapter.snapshot.pendingIdentity)
        assertTrue(harness.adapter.snapshot.failureMessage?.contains("mount", ignoreCase = true) == true)
    }

    @Test
    fun `local mount rolls back after bounded timeout when tracks never settle`() = runTest {
        val harness = harness(backgroundScope)
        val local = SubtitleIdentity.LocalMedia3(
            media(label = "English", language = "en", codec = "webvtt"),
        )

        harness.adapter.select(local)
        repeat(5) {
            harness.adapter.reportMountedSelection(
                identity = local,
                selected = false,
                snapshotKey = if (it == 0) null else "same-transient-catalog",
            )
        }
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(local, harness.adapter.snapshot.pendingIdentity)

        advanceTimeBy(1)
        runCurrent()

        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertNull(harness.adapter.snapshot.pendingIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
        assertTrue(harness.adapter.snapshot.failureMessage?.contains("mount", ignoreCase = true) == true)
    }

    @Test
    fun `reset during suspended commit prevents old playback adoption and persistence`() = runTest {
        val harness = harness(backgroundScope)
        harness.port.suspendCommits = true
        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("b", 4, sessionId = "s2"))
        runCurrent()

        harness.adapter.resetContent(
            context(contentId = "content-2", mediaFileId = 22, versionId = "v2", sessionId = "s9"),
            committedIdentity = SubtitleIdentity.Off,
        )
        harness.port.completeCommit("b")
        runCurrent()

        assertEquals(SubtitleIdentity.Off, harness.adapter.snapshot.committedIdentity)
        assertTrue(harness.committedPlaybacks.isEmpty())
        assertTrue(harness.persistence.persisted.isEmpty())
        assertEquals(listOf("s2"), harness.port.abandoned)
    }

    @Test
    fun `failed old commit after reset cannot poison next content commit`() = runTest {
        val harness = harness(backgroundScope)
        harness.port.suspendCommits = true
        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("old", 4, sessionId = "s2"))
        runCurrent()
        harness.port.commitFailure = ApiResult.Error(
            code = 503,
            error = "commit_failed",
            message = "old commit failed",
        )

        harness.adapter.resetContent(
            context(
                contentId = "content-2",
                mediaFileId = 22,
                versionId = "v2",
                sessionId = "s9",
            ),
            committedIdentity = SubtitleIdentity.Off,
        )
        harness.port.completeCommit("old")
        runCurrent()
        assertFalse(harness.adapter.snapshot.subtitleApplying)

        harness.port.commitFailure = null
        harness.adapter.select(sidecar(5))
        runCurrent()
        harness.port.completeStage(candidate("new", 5, sessionId = "s10"))
        harness.port.completeCommit("new")
        runCurrent()

        assertEquals(sidecar(5), harness.adapter.snapshot.committedIdentity)
        assertFalse(harness.adapter.snapshot.subtitleApplying)
        assertEquals(listOf("s10"), harness.committedPlaybacks.map { it.sessionId })
        assertEquals(listOf(sidecar(5)), harness.persistence.persisted.map { it.identity })
    }

    @Test
    fun `new selection stays queued until suspended playback adoption completes`() = runTest {
        val adoption = AdoptionControl(suspendAdoption = true)
        val harness = harness(backgroundScope, adoption = adoption)
        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("b", 4, sessionId = "s2"))
        runCurrent()
        assertEquals(1, adoption.started)

        harness.adapter.select(sidecar(5))
        runCurrent()

        assertEquals(
            listOf(4),
            harness.port.requests.map { it.subtitleTrackIndex },
            "A newer intent must not stage from the manager-committed base before lifecycle adoption finishes.",
        )
        assertEquals(sidecar(5), harness.adapter.snapshot.pendingIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
        assertTrue(harness.port.abandoned.isEmpty())

        adoption.complete()
        runCurrent()

        assertEquals(listOf(4, 5), harness.port.requests.map { it.subtitleTrackIndex })
        assertEquals(sidecar(4), harness.adapter.snapshot.committedIdentity)
        assertEquals(sidecar(5), harness.adapter.snapshot.pendingIdentity)
    }

    @Test
    fun `first preference write exception is retried and later write remains FIFO`() = runTest {
        val harness = harness(backgroundScope, sessionId = null)
        harness.persistence.throwFirst = true

        harness.adapter.select(sidecar(4))
        harness.adapter.select(sidecar(5))
        runCurrent()

        assertEquals(
            listOf(sidecar(4), sidecar(5)),
            harness.persistence.persisted.map { it.identity },
        )
    }

    @Test
    fun `false persistence result retries until an accepted durable write`() = runTest {
        val harness = harness(
            scope = backgroundScope,
            sessionId = null,
            durablePersistenceScope = backgroundScope,
        )
        harness.persistence.rejectionsRemaining = 3

        val flushed = async { harness.adapter.persistCommittedSelectionAndFlush() }
        runCurrent()

        assertTrue(flushed.await())
        assertEquals(4, harness.persistence.attempts)
        assertEquals(listOf(sidecar(3)), harness.persistence.persisted.map { it.identity })
    }

    @Test
    fun `flush is bounded when active consumer persistence never completes`() = runTest {
        val harness = harness(
            scope = backgroundScope,
            sessionId = null,
            durablePersistenceScope = backgroundScope,
        )
        harness.persistence.suspendEveryWrite = true

        val flushed = async { harness.adapter.persistCommittedSelectionAndFlush() }
        runCurrent()
        advanceTimeBy(11_000L)
        runCurrent()

        assertFalse(flushed.await())
        assertTrue(harness.persistence.persisted.isEmpty())
    }

    @Test
    fun `refresh owner rejects stale response after intent and session changes`() = runTest {
        val harness = harness(backgroundScope)
        val first = harness.adapter.beginRefresh()
        assertTrue(harness.adapter.ownsRefresh(first))

        harness.adapter.select(sidecar(4))
        runCurrent()
        assertFalse(harness.adapter.ownsRefresh(first))

        val second = harness.adapter.beginRefresh()
        assertTrue(harness.adapter.ownsRefresh(second))
        harness.adapter.replaceSession("s2")
        assertFalse(harness.adapter.ownsRefresh(second))
    }

    @Test
    fun `native decision commits exact identity and requests sidecar recovery on mount timeout`() = runTest {
        val failures = mutableListOf<Int>()
        val harness = harness(backgroundScope, onEmbeddedFailure = failures::add)
        val native = SubtitleIdentity.Embedded(4, SubtitleMediaIdentity(language = "eng", codecFamily = "mov_text"), "19")
        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("native", 4, hasSidecar = false, selectedSubtitleIdentity = native))
        runCurrent()
        assertEquals(native, harness.adapter.snapshot.localMountIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(4), failures)
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertEquals(SubtitleIdentity.Off, harness.adapter.snapshot.committedIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
    }

    @Test
    fun `native mount deadline runs once tracks exist and is capped while they never do`() = runTest {
        val failures = mutableListOf<Int>()
        var tracksPublished = false
        val harness = harness(backgroundScope, onEmbeddedFailure = failures::add, hasMountableTracks = { tracksPublished })
        val native = SubtitleIdentity.Embedded(4, SubtitleMediaIdentity(language = "eng", codecFamily = "pgs"), "5")
        harness.adapter.resetContent(context(), committedIdentity = native)
        harness.adapter.restoreCommittedLocalMount()
        advanceTimeBy(9_900)
        runCurrent()
        assertEquals(emptyList(), failures)

        // Published just before the 10 s check: the window starts there, so
        // the selection still has a whole one to confirm, not 100 ms.
        tracksPublished = true
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(emptyList(), failures)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(listOf(4), failures)

        val already = harness(backgroundScope, onEmbeddedFailure = failures::add, hasMountableTracks = { true })
        already.adapter.resetContent(context(), committedIdentity = native)
        already.adapter.restoreCommittedLocalMount()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(4, 4), failures)

        val never = harness(backgroundScope, onEmbeddedFailure = failures::add, hasMountableTracks = { false })
        never.adapter.resetContent(context(), committedIdentity = native)
        never.adapter.restoreCommittedLocalMount()
        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(listOf(4, 4), failures)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(4, 4, 4), failures)

        // Tracks appearing 100 ms before the 30 s cap still get a full 5 s confirmation window.
        var lateTracks = false
        val late = harness(backgroundScope, onEmbeddedFailure = failures::add, hasMountableTracks = { lateTracks })
        late.adapter.resetContent(context(), committedIdentity = native)
        late.adapter.restoreCommittedLocalMount()
        advanceTimeBy(29_900)
        runCurrent()
        lateTracks = true
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(4, 4, 4), failures)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(listOf(4, 4, 4, 4), failures)
    }

    @Test
    fun `in-place switch shows the track at once and confirms it on the adopted plan`() = runTest {
        val harness = harness(backgroundScope, canSwitchInPlace = { _, _ -> true })
        val native = SubtitleIdentity.Embedded(4, SubtitleMediaIdentity(language = "eng", codecFamily = "pgs"), "5")

        harness.adapter.select(native)
        runCurrent()

        assertEquals(native, harness.adapter.snapshot.localMountIdentity)
        assertEquals(listOf(4), harness.port.requests.map { it.subtitleTrackIndex })
        harness.adapter.reportMountedSelection(native, selected = true, snapshotKey = "switched")
        runCurrent()
        assertTrue(harness.persistence.persisted.isEmpty())

        harness.port.completeStage(
            candidate("native", 4, hasSidecar = false, selectedSubtitleIdentity = native, sessionId = "s1"),
        )
        runCurrent()
        assertEquals(1, harness.committedPlaybacks.size)
        assertEquals(native, harness.adapter.snapshot.localMountIdentity)
        harness.adapter.reportMountedSelection(native, selected = true, snapshotKey = "confirmed")
        runCurrent()

        assertEquals(native, harness.adapter.snapshot.committedIdentity)
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertEquals(listOf(native), harness.persistence.persisted.map { it.identity })
    }

    @Test
    fun `failed in-place switch goes back to the committed subtitle`() = runTest {
        val harness = harness(backgroundScope, canSwitchInPlace = { _, _ -> true })
        val rendition = SubtitleIdentity.Embedded(
            4,
            SubtitleMediaIdentity(language = "eng"),
            hlsRendition = SubtitleHlsRendition("subs", "English", index = 2),
        )

        harness.adapter.select(rendition)
        runCurrent()
        harness.adapter.reportMountedSelection(rendition, selected = true, snapshotKey = "switched")
        runCurrent()
        harness.port.failStage(ApiResult.Error(503, "unavailable", "The server is unavailable."))
        runCurrent()

        // The sidecar stays committed; the screen reselects it once the local mount ends.
        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertNull(harness.adapter.snapshot.pendingIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
        assertTrue(harness.committedPlaybacks.isEmpty())
    }

    @Test
    fun `a stream prepared before a seek starts at the seek`() = runTest {
        val harness = harness(backgroundScope)

        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.adapter.moveTo(600.0)
        harness.port.completeStage(candidate("whole", 4, timeline = PlaybackTimeline()))
        runCurrent()

        assertEquals(listOf(42.0), harness.port.requests.map { it.positionSeconds })
        assertEquals(listOf(600.0), harness.adoptedPositions)
    }

    @Test
    fun `a seek the prepared stream cannot reach prepares another from there`() = runTest {
        val harness = harness(backgroundScope)

        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.adapter.moveTo(600.0)
        val growing = PlaybackTimeline(
            canSeekAnywhere = false,
            seekWindowStartSeconds = 40.0,
            seekRestoration = "source_position",
        )
        harness.port.completeStage(candidate("short", 4, timeline = growing))
        runCurrent()
        assertEquals(listOf("short"), harness.port.discarded)
        assertEquals(listOf(42.0, 600.0), harness.port.requests.map { it.positionSeconds })

        // Nothing moved since this one was asked for, so its open end doesn't matter.
        harness.port.completeStage(candidate("moved", 4, timeline = growing.copy(seekWindowStartSeconds = 598.0)))
        runCurrent()
        assertEquals(listOf("moved"), harness.port.committed)
        assertEquals(listOf(600.0), harness.adoptedPositions)
    }

    private fun harness(
        scope: CoroutineScope,
        sessionId: String? = "s1",
        tracks: List<PlayerSubtitleInfo> = emptyList(),
        adoption: AdoptionControl = AdoptionControl(),
        durablePersistenceScope: CoroutineScope = scope,
        onEmbeddedFailure: (Int) -> Unit = {},
        hasMountableTracks: () -> Boolean = { true },
        canSwitchInPlace: (SubtitleIdentity, SubtitleIdentity) -> Boolean = { _, _ -> false },
    ): Harness {
        val port = FakeStagedPort()
        val persistence = RecordingPersistence()
        val committedPlaybacks = mutableListOf<MobileSubtitleCommittedPlayback>()
        val adoptedPositions = mutableListOf<Double>()
        val adapter = MobileSubtitleTransactionAdapter(
            scope = scope,
            stagedPort = port,
            persistencePort = persistence,
            durablePersistenceScope = durablePersistenceScope,
            onEmbeddedSubtitleFailure = onEmbeddedFailure,
            hasMountableTracks = hasMountableTracks,
            canSwitchInPlace = canSwitchInPlace,
            onCommittedPlayback = { adoptionRequest ->
                adoption.started += 1
                if (adoption.suspendAdoption) adoption.completions.receive()
                adoption.failure?.let { throw it }
                if (!adoptionRequest.isCurrent()) {
                    MobileSubtitleAdoptionResult.Superseded
                } else {
                    committedPlaybacks += adoptionRequest.playback
                    adoptedPositions += adoptionRequest.requestedSourcePositionSeconds
                    MobileSubtitleAdoptionResult.Adopted
                }
            },
        )
        adapter.resetContent(
            context(sessionId = sessionId, tracks = tracks),
            committedIdentity = sidecar(3),
        )
        return Harness(adapter, port, persistence, committedPlaybacks, adoptedPositions)
    }

    private suspend fun TestScope.prepareEarlyMountedLocalAudioTransaction(
        harness: Harness,
        identity: SubtitleIdentity.Downloaded,
    ) {
        harness.adapter.select(identity)
        harness.adapter.selectAudio(7)
        runCurrent()
        harness.adapter.reportMountedSelection(
            identity = identity,
            selected = true,
            snapshotKey = "mounted-before-adoption",
            settled = true,
        )
        runCurrent()
        assertEquals(identity, harness.adapter.snapshot.localMountIdentity)
        assertTrue(harness.adapter.snapshot.subtitleApplying)
    }

    private class AdoptionControl(
        val suspendAdoption: Boolean = false,
        val failure: Throwable? = null,
    ) {
        var started: Int = 0
        val completions = Channel<Unit>(Channel.UNLIMITED)

        suspend fun complete() {
            completions.send(Unit)
        }
    }

    private fun context(
        contentId: String = "content-1",
        mediaFileId: Int = 11,
        versionId: String = "version-1",
        sessionId: String? = "s1",
        tracks: List<PlayerSubtitleInfo> = emptyList(),
    ): MobileSubtitlePlaybackContext = MobileSubtitlePlaybackContext(
        contentId = contentId,
        mediaFileId = mediaFileId,
        versionId = versionId,
        sessionId = sessionId,
        positionSeconds = 42.0,
        audioTrackIndex = 2,
        qualityPreference = "auto",
        subtitleTracks = tracks,
        writeScope = PlaybackWriteScope(
            serverId = "server-test",
            profileId = "profile-test",
            credentialGenerationId = null,
            identityGeneration = 1L,
        ),
    )

    private fun candidate(
        id: String,
        selectedIndex: Int?,
        selectedAudioIndex: Int? = null,
        mode: PlaybackSubtitleModeV3 = PlaybackSubtitleModeV3.RENDER,
        hasSidecar: Boolean = mode == PlaybackSubtitleModeV3.RENDER ||
            mode == PlaybackSubtitleModeV3.CONVERT,
        sessionId: String = "s-$id",
        effectiveMediaFileId: Int? = null,
        selectedSubtitleIdentity: SubtitleIdentity? = null,
        timeline: PlaybackTimeline? = null,
    ): MobileStagedSubtitleCandidate = MobileStagedSubtitleCandidate(
        id = id,
        sessionId = sessionId,
        selectedSubtitleIndex = selectedIndex,
        selectedAudioIndex = selectedAudioIndex,
        subtitleMode = mode,
        hasSidecar = hasSidecar,
        subtitleTracks = emptyList(),
        effectiveMediaFileId = effectiveMediaFileId,
        selectedSubtitleIdentity = selectedSubtitleIdentity,
        timeline = timeline,
    )

    private fun clientOwnedCandidate(
        id: String,
        audioIndex: Int,
    ): MobileStagedSubtitleCandidate = candidate(
        id = id,
        selectedIndex = null,
        selectedAudioIndex = audioIndex,
        mode = PlaybackSubtitleModeV3.OFF,
        hasSidecar = false,
    )

    private fun sidecar(index: Int): SubtitleIdentity = SubtitleIdentity.ServerSidecar(index)

    private fun media(
        trackId: String? = null,
        label: String? = null,
        language: String? = null,
        codec: String? = null,
    ): SubtitleMediaIdentity = SubtitleMediaIdentity(
        trackId = trackId,
        label = label,
        language = language,
        codecFamily = codec,
        hearingImpaired = false,
    )

    private fun downloadedTrack(index: Int, downloadId: Int, url: String): PlayerSubtitleInfo =
        PlayerSubtitleInfo(
            index = index,
            language = "en",
            codec = "vtt",
            label = "English",
            source = "downloaded",
            forced = false,
            url = url,
            downloadId = downloadId,
        )

    private fun downloadedIdentity(): SubtitleIdentity.Downloaded =
        SubtitleIdentity.Downloaded(
            downloadId = 312,
            media = media(
                trackId = "silo-downloaded-subtitle:312",
                label = "English",
                language = "en",
                codec = "webvtt",
            ),
        )

    private data class Harness(
        val adapter: MobileSubtitleTransactionAdapter,
        val port: FakeStagedPort,
        val persistence: RecordingPersistence,
        val committedPlaybacks: MutableList<MobileSubtitleCommittedPlayback>,
        val adoptedPositions: List<Double>,
    )

    private class FakeStagedPort : MobileSubtitleStagedReplanPort {
        private sealed interface StageOutcome {
            data class Result(
                val value: ApiResult<MobileStagedSubtitleCandidate>,
            ) : StageOutcome

            data class Failure(val error: Throwable) : StageOutcome
        }

        val requests = mutableListOf<MobileSubtitleStageRequest>()
        val committed = mutableListOf<String>()
        val discarded = mutableListOf<String>()
        val abandoned = mutableListOf<String>()
        var suspendCommits = false
        var commitFailure: ApiResult<MobileSubtitleCommittedPlayback>? = null
        var commitThrowable: Throwable? = null
        var discardThrowable: Throwable? = null
        private val stageResults = Channel<StageOutcome>(Channel.UNLIMITED)
        private val commitResults = Channel<String>(Channel.UNLIMITED)

        override suspend fun stage(request: MobileSubtitleStageRequest): ApiResult<MobileStagedSubtitleCandidate> {
            requests += request
            return when (val outcome = stageResults.receive()) {
                is StageOutcome.Result -> outcome.value
                is StageOutcome.Failure -> throw outcome.error
            }
        }

        override suspend fun commit(
            candidate: MobileStagedSubtitleCandidate,
        ): ApiResult<MobileSubtitleCommittedPlayback> {
            if (suspendCommits) {
                val committedId = commitResults.receive()
                check(committedId == candidate.id)
            }
            commitThrowable?.let {
                commitThrowable = null
                throw it
            }
            commitFailure?.let { return it }
            committed += candidate.id
            return ApiResult.Success(
                MobileSubtitleCommittedPlayback(
                    sessionId = candidate.sessionId,
                    subtitleTracks = candidate.subtitleTracks,
                    effectiveMediaFileId = candidate.effectiveMediaFileId,
                ),
            )
        }

        override suspend fun discard(candidate: MobileStagedSubtitleCandidate) {
            discarded += candidate.id
            discardThrowable?.let {
                discardThrowable = null
                throw it
            }
        }

        override suspend fun abandonCommitted(playback: MobileSubtitleCommittedPlayback) {
            abandoned += playback.sessionId
        }

        suspend fun completeStage(candidate: MobileStagedSubtitleCandidate) {
            stageResults.send(StageOutcome.Result(ApiResult.Success(candidate)))
        }

        suspend fun failStage(result: ApiResult<Nothing>) {
            stageResults.send(StageOutcome.Result(result))
        }

        suspend fun cancelStage(message: String) {
            stageResults.send(StageOutcome.Failure(CancellationException(message)))
        }

        suspend fun completeCommit(id: String) {
            commitResults.send(id)
        }
    }

    private class RecordingPersistence : MobileSubtitlePersistencePort {
        val persisted = mutableListOf<CommittedSubtitle>()
        var suspendEveryWrite = false
        var throwFirst = false
        var rejectionsRemaining = 0
        var attempts = 0
            private set

        override suspend fun persist(
            committed: CommittedSubtitle,
            context: MobileSubtitlePlaybackContext,
        ): Boolean {
            val call = attempts++
            if (throwFirst && call == 0) {
                throw IllegalStateException("first persistence write failed")
            }
            if (rejectionsRemaining > 0) {
                rejectionsRemaining -= 1
                return false
            }
            if (suspendEveryWrite) awaitCancellation()
            persisted += committed
            return true
        }
    }
}
