package org.siloserver.silo.tv.ui.screens.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.CommittedSubtitle
import org.siloserver.silo.model.playback.PlaybackOutputContext
import org.siloserver.silo.model.playback.PlaybackSubtitleModeV3
import org.siloserver.silo.model.playback.PlaybackTimeline
import org.siloserver.silo.model.playback.SubtitleHlsRendition
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.NETWORK_ERROR_MESSAGE
import org.siloserver.silo.common.player.PlaybackTrackSelectionWriteCoordinator
import org.siloserver.silo.domain.player.BufferingQualityReplan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TvSubtitleTransactionAdapterTest {
    @Test
    fun `an embedded pick the player cannot mount is staged to the server`() = runTest {
        // Catalog-only embedded rows carry a blank URL, so on a remuxed or
        // transcoded route they never become Media3 tracks. Committing one
        // locally could only ever end at the mount deadline and roll back to the
        // previous subtitle — which is what "switching to Dutch does nothing"
        // looked like. Route it to the staged replan that materialises the
        // artifact instead.
        val embedded = SubtitleIdentity.Embedded(
            serverIndex = 13,
            media = media(label = "SUBRIP", language = "nl", codec = "subrip"),
        )
        val harness = harness(backgroundScope, isLocallyMountable = { false })

        harness.adapter.select(embedded)
        runCurrent()

        assertEquals(
            listOf(13),
            harness.port.requests.map { it.subtitleTrackIndex },
            "an unmountable identity must reach the staged replan port",
        )
    }

    @Test
    fun `a subtitle change with no quality picked neither sends nor records one`() = runTest {
        // The player passes no quality until the viewer picks one, so the
        // session keeps the quality it started at (the saved settings).
        val harness = harness(backgroundScope, isLocallyMountable = { false }, qualityPreference = null)

        harness.adapter.select(sidecar(4))
        runCurrent()
        assertNull(harness.port.requests.single().qualityPreference)

        harness.port.completeStage(candidate("no-pick", 4))
        runCurrent()
        confirmPendingPlayerBoundary(harness, "no-pick-mounted")
        runCurrent()

        assertEquals(sidecar(4), harness.adapter.snapshot.committedIdentity)
        // The player records a committed quality as the viewer's pick, which
        // renewals and recoveries then carry.
        assertNull(harness.adapter.snapshot.transition.committed.qualityPreference)
    }

    @Test
    fun `adapted edition commits returned audio and subtitle identities`() = runTest {
        val harness = harness(backgroundScope)

        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(
            candidate(
                id = "adapted",
                selectedIndex = 1,
                selectedAudioIndex = 5,
                effectiveMediaFileId = 22,
                selectedSubtitleIdentity = sidecar(1),
            ),
        )
        runCurrent()
        confirmPendingPlayerBoundary(harness, "adapted-mounted")
        runCurrent()

        assertEquals(sidecar(1), harness.adapter.snapshot.committedIdentity)
        assertEquals(5, harness.adapter.snapshot.transition.committed.audioTrackIndex)
        assertEquals(22, harness.committedPlaybacks.single().effectiveMediaFileId)
    }

    @Test
    fun `operation local stage cancellation rolls back exact local owner and keeps worker alive`() = runTest {
        val downloaded = downloadedIdentity()
        val harness = harness(backgroundScope)
        prepareEarlyMountedLocalAudioTransaction(harness, downloaded)

        harness.port.cancelStage("stage request cancelled locally")
        runCurrent()

        assertFalse(harness.adapter.snapshot.subtitleApplying)
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)

        harness.adapter.select(sidecar(5))
        runCurrent()
        assertEquals(listOf(-1, 5), harness.port.requests.map { it.subtitleTrackIndex })
        assertEquals(sidecar(5), harness.adapter.snapshot.pendingIdentity)
    }

    @Test
    fun `audio then local while staging restages combined client-owned transaction`() = runTest {
        val downloaded = downloadedIdentity()
        val harness = harness(backgroundScope)

        harness.adapter.selectAudio(7)
        runCurrent()
        harness.adapter.select(downloaded)
        runCurrent()
        harness.port.completeStage(candidate("audio-only", 3, selectedAudioIndex = 7))
        runCurrent()

        assertEquals(listOf(3, -1), harness.port.requests.map { it.subtitleTrackIndex })
        assertEquals(listOf(7, 7), harness.port.requests.map { it.audioTrackIndex })
        assertEquals(listOf("audio-only"), harness.port.discarded)

        harness.port.completeStage(clientOwnedCandidate("audio-local", audioIndex = 7))
        runCurrent()
        assertEquals(downloaded, harness.adapter.snapshot.localMountIdentity)
        harness.adapter.reportMountedSelection(
            identity = downloaded,
            selected = true,
            snapshotKey = "audio-local-mounted",
            settled = true,
        )
        runCurrent()

        assertEquals(downloaded, harness.adapter.snapshot.committedIdentity)
        assertEquals(7, harness.adapter.snapshot.transition.committed.audioTrackIndex)
        assertEquals(downloaded, harness.persistence.persisted.single().identity)
        assertEquals(7, harness.persistence.persisted.single().audioTrackIndex)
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

        assertEquals(NETWORK_ERROR_MESSAGE, harness.adapter.snapshot.failureMessage)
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

        val burnedIn = SubtitleIdentity.ServerBurnIn(4, assMedia)
        assertEquals(emptyList(), harness.port.discarded)
        assertEquals(listOf("hls-burn-in"), harness.port.committed)
        assertNull(harness.adapter.snapshot.failureMessage)
        assertEquals(1, harness.committedPlaybacks.size)
        assertEquals(burnedIn, harness.adapter.snapshot.committedIdentity)

        // A later replan that leaves the transcode hands the same track back
        // as a sidecar; refusing it would strand the player the same way.
        harness.adapter.updateOutputRouteGeneration(1L)
        runCurrent()
        harness.port.completeStage(
            candidate(
                id = "back-to-sidecar",
                selectedIndex = 4,
                outputRouteGeneration = 1L,
                selectedSubtitleIdentity = requested,
            ),
        )
        runCurrent()

        assertEquals(emptyList(), harness.port.discarded)
        assertEquals(listOf("hls-burn-in", "back-to-sidecar"), harness.port.committed)
        assertNull(harness.adapter.snapshot.failureMessage)
    }

    @Test
    fun `downloaded and embedded choices persist only after mounted resolver confirms`() = runTest {
        val harness = harness(backgroundScope)
        val downloaded = SubtitleIdentity.Downloaded(
            downloadId = 312,
            media = media(
                trackId = "silo-downloaded-subtitle:312",
                label = "English",
                language = "en",
                codec = "webvtt",
            ),
        )
        val embedded = SubtitleIdentity.Embedded(
            serverIndex = 7,
            media = media(
                trackId = "decoder-pgs-7",
                label = "English Forced",
                language = "en",
                codec = "pgs",
                forced = true,
            ),
        )

        harness.adapter.select(downloaded)
        runCurrent()
        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertEquals(downloaded, harness.adapter.snapshot.pendingIdentity)
        assertEquals(downloaded, harness.adapter.snapshot.localMountIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
        harness.adapter.reportMountedSelection(
            identity = downloaded,
            selected = true,
            snapshotKey = "downloaded-mounted",
        )
        runCurrent()
        assertEquals(downloaded, harness.adapter.snapshot.committedIdentity)

        harness.adapter.select(embedded)
        runCurrent()
        assertEquals(downloaded, harness.adapter.snapshot.committedIdentity)
        assertEquals(embedded, harness.adapter.snapshot.localMountIdentity)
        harness.adapter.reportMountedSelection(
            identity = embedded,
            selected = true,
            snapshotKey = "embedded-mounted",
        )
        runCurrent()
        assertEquals(embedded, harness.adapter.snapshot.committedIdentity)
        assertTrue(harness.port.requests.isEmpty())
        assertEquals(
            listOf(downloaded, embedded),
            harness.persistence.persisted.map { it.identity },
        )
    }

    @Test
    fun `new selection during suspended commit rolls B publication back before replaying explicit C`() = runTest {
        val harness = harness(backgroundScope)
        harness.port.suspendCommits = true
        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("b", 4, sessionId = "s2"))
        runCurrent()
        assertEquals(listOf("b"), harness.port.commitStarted)

        harness.adapter.select(sidecar(5))
        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertEquals(sidecar(5), harness.adapter.snapshot.pendingIdentity)

        harness.port.completeCommit("b")
        runCurrent()

        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertEquals(sidecar(5), harness.adapter.snapshot.pendingIdentity)
        assertEquals(listOf(4, 5), harness.port.requests.map { it.subtitleTrackIndex })
        assertEquals(listOf("s2"), harness.committedPlaybacks.map { it.sessionId })
        assertEquals(listOf("s2"), harness.port.abandoned)
        assertTrue(harness.persistence.persisted.isEmpty())

        harness.port.completeStage(candidate("c", 5, sessionId = "s3"))
        harness.port.completeCommit("c")
        runCurrent()
        assertEquals(
            sidecar(5),
            harness.adapter.snapshot.localMountIdentity,
            "Explicit C must own the player boundary after its replacement commits.",
        )
        confirmPendingPlayerBoundary(harness, "queued-c-mounted")
        runCurrent()
        assertEquals(sidecar(5), harness.adapter.snapshot.committedIdentity)
        assertEquals(listOf(sidecar(5)), harness.persistence.persisted.map { it.identity })
    }

    @Test
    fun `a queued embedded pick still replans when it carries an audio change`() = runTest {
        // The other half of the contract: the local shortcut skips the server,
        // so it must decline whenever the folded pending also carries an audio,
        // quality or output-route preference — only the server can apply those,
        // and silently dropping them is worse than the rebuffer.
        val harness = harness(backgroundScope)
        val embedded = SubtitleIdentity.Embedded(
            serverIndex = 7,
            media = media(
                trackId = "decoder-pgs-7",
                label = "English",
                language = "en",
                codec = "pgs",
            ),
        )
        harness.port.suspendCommits = true
        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("b", 4, sessionId = "s2"))
        runCurrent()

        harness.adapter.selectAudio(7)
        harness.adapter.select(embedded)
        harness.port.completeCommit("b")
        runCurrent()

        assertEquals(
            7,
            harness.port.requests.last().audioTrackIndex,
            "the audio change must still reach the server",
        )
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
        confirmPendingPlayerBoundary(harness, "new-content-mounted")
        runCurrent()

        assertEquals(sidecar(5), harness.adapter.snapshot.committedIdentity)
        assertFalse(harness.adapter.snapshot.subtitleApplying)
        assertEquals(listOf("s10"), harness.committedPlaybacks.map { it.sessionId })
        assertEquals(listOf(sidecar(5)), harness.persistence.persisted.map { it.identity })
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
    fun `retirement ticket reserved before settlement cannot overwrite replacement adapter`() = runTest {
        val coordinator = PlaybackTrackSelectionWriteCoordinator()
        val persistence = RecordingPersistence()
        val old = harness(
            scope = backgroundScope,
            sessionId = null,
            durablePersistenceScope = backgroundScope,
            persistenceCoordinator = coordinator,
            persistence = persistence,
        )
        old.adapter.select(sidecar(4))
        runCurrent()
        persistence.persisted.clear()
        persistence.persistedContexts.clear()

        val reservation = requireNotNull(old.adapter.reserveDurableFinalPersistence())
        val releaseSettlement = CompletableDeferred<Unit>()
        old.adapter.invalidateAndSettleAsync(restoreUi = false) {
            releaseSettlement.await()
            old.adapter.requestDurableFinalPersistence(reservation)
        }
        runCurrent()

        val replacement = harness(
            scope = backgroundScope,
            sessionId = null,
            durablePersistenceScope = backgroundScope,
            persistenceCoordinator = coordinator,
            persistence = persistence,
        )
        replacement.adapter.select(sidecar(5))
        runCurrent()
        releaseSettlement.complete(Unit)
        runCurrent()

        assertEquals(listOf(sidecar(5)), persistence.persisted.map { it.identity })
    }

    @Test
    fun `durable write leapfrogging another content key does not suppress older valid write`() = runTest {
        val durableJob = Job()
        val durableScope = CoroutineScope(
            durableJob + UnconfinedTestDispatcher(testScheduler),
        )
        val harness = harness(
            scope = backgroundScope,
            sessionId = null,
            durablePersistenceScope = durableScope,
        )

        harness.adapter.select(sidecar(4))
        harness.adapter.resetContent(
            context = context(
                contentId = "content-2",
                mediaFileId = 22,
                sessionId = null,
            ),
            committedIdentity = sidecar(8),
        )
        harness.adapter.requestDurableFinalPersistence()
        runCurrent()

        assertEquals(
            listOf("content-2" to 22, "content-1" to 11),
            harness.persistence.persistedContexts,
        )
        assertEquals(
            listOf(sidecar(8), sidecar(4)),
            harness.persistence.persisted.map { it.identity },
        )
        durableJob.cancel()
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
    fun `a buffering replan rides its quality request and a later viewer pick does not`() = runTest {
        var failures = 0
        val harness = harness(backgroundScope, onBufferingQualityReplanFailed = { failures += 1 })
        val replan = BufferingQualityReplan(
            qualityPreference = "auto",
            bandwidthEstimateKbps = 5_600,
            bandwidthEstimateSource = "observed_rebuffer",
        )

        // Auto stepping down under an estimate: the quality itself is unchanged.
        harness.adapter.selectQuality("auto", bufferingQuality = replan)
        runCurrent()
        val lowered = harness.port.requests.single()
        assertEquals(replan, lowered.bufferingQuality)
        assertFalse(lowered.qualityFromMenu)
        assertEquals("quality_changed", lowered.classification)
        assertFalse(lowered.qualityChanged)

        harness.port.completeStage(candidate("lowered", 3, qualityPreference = "auto"))
        runCurrent()
        confirmPendingPlayerBoundary(harness, "lowered-mounted")
        runCurrent()
        // Committed: nothing reports it as failed, a reset included.
        harness.adapter.resetContent(context(sessionId = "s-lowered"), committedIdentity = sidecar(3))
        assertEquals(0, failures)

        harness.adapter.selectQuality("720p")
        runCurrent()
        assertNull(harness.port.requests.last().bufferingQuality)
        assertTrue(harness.port.requests.last().qualityFromMenu)
    }

    @Test
    fun `a failed buffering replan reports once and a failed viewer pick does not`() = runTest {
        var failures = 0
        val harness = harness(backgroundScope, onBufferingQualityReplanFailed = { failures += 1 })

        harness.adapter.selectQuality("480p", bufferingQuality = BufferingQualityReplan(qualityPreference = "480p"))
        runCurrent()
        harness.port.failStage(ApiResult.NetworkError(IllegalStateException("replan failed")))
        runCurrent()
        assertEquals(1, failures)
        assertEquals("auto", harness.adapter.snapshot.transition.committed.qualityPreference)

        harness.adapter.selectQuality("720p")
        runCurrent()
        harness.port.failStage(ApiResult.NetworkError(IllegalStateException("pick failed")))
        runCurrent()
        assertEquals(1, failures)
    }

    @Test
    fun `syncing an unchanged output route generation during an active transaction keeps subsequent picks aligned`() = runTest {
        val harness = harness(backgroundScope)

        harness.adapter.select(sidecar(4))
        runCurrent()
        assertTrue(harness.adapter.hasActiveTransaction)
        assertEquals(0L, harness.port.requests.single().outputRouteGeneration)

        val updatedContext = context(outputRouteGeneration = 7L).copy(
            clientPlaybackContext = ClientPlaybackContext(
                formFactor = "tv",
                appVersion = "test",
                output = PlaybackOutputContext(outputContextId = "7"),
            ),
        )
        harness.adapter.updatePlaybackContext(updatedContext)
        harness.adapter.syncUnchangedOutputRouteGeneration(7L)

        harness.port.completeStage(candidate("sub-4", 4, outputRouteGeneration = 0L))
        runCurrent()
        confirmPendingPlayerBoundary(harness, "sub-4-mounted")
        runCurrent()

        assertFalse(harness.adapter.hasPendingOutputRouteChange)
        assertEquals(7L, harness.adapter.snapshot.committedOutputRouteGeneration)
        assertEquals(7L, harness.adapter.snapshot.desiredOutputRouteGeneration)

        harness.adapter.select(sidecar(5))
        runCurrent()

        val nextRequest = harness.port.requests.last()
        assertEquals(5, nextRequest.subtitleTrackIndex)
        assertEquals("subtitle_track_changed", nextRequest.classification)
        assertEquals(7L, nextRequest.outputRouteGeneration)
        assertTrue(nextRequest.toManagerStageInput() is ApiResult.Success)
    }

    @Test
    fun `material route change after an unchanged sync during an active transaction still replans`() = runTest {
        val harness = harness(backgroundScope)

        harness.adapter.select(sidecar(4))
        runCurrent()

        val unchangedContext = context(outputRouteGeneration = 7L).copy(
            clientPlaybackContext = ClientPlaybackContext(
                formFactor = "tv",
                appVersion = "test",
                output = PlaybackOutputContext(outputContextId = "7"),
            ),
        )
        harness.adapter.updatePlaybackContext(unchangedContext)
        harness.adapter.syncUnchangedOutputRouteGeneration(7L)

        val materialContext = context(outputRouteGeneration = 9L).copy(
            clientPlaybackContext = ClientPlaybackContext(
                formFactor = "tv",
                appVersion = "test",
                output = PlaybackOutputContext(outputContextId = "9"),
            ),
        )
        harness.adapter.updatePlaybackContext(materialContext)
        harness.adapter.updateOutputRouteGeneration(9L)

        harness.port.completeStage(candidate("sub-4-stale", 4, outputRouteGeneration = 0L))
        runCurrent()

        val replanRequest = harness.port.requests.last()
        assertEquals(4, replanRequest.subtitleTrackIndex)
        assertEquals("output_route_changed", replanRequest.classification)
        assertEquals(9L, replanRequest.outputRouteGeneration)
        assertTrue(replanRequest.toManagerStageInput() is ApiResult.Success)
    }

    @Test
    fun `adoption exception abandons replacement and the worker survives`() = runTest {
        val adoption = AdoptionControl(failure = IllegalStateException("adoption failed"))
        val harness = harness(backgroundScope, adoption = adoption)

        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("failed-adoption", 4, sessionId = "replacement"))
        runCurrent()

        assertEquals(listOf("replacement"), harness.port.abandoned)
        adoption.failure = null
        harness.adapter.select(sidecar(5))
        runCurrent()
        harness.port.completeStage(candidate("next", 5, sessionId = "replacement-2"))
        runCurrent()
        confirmPendingPlayerBoundary(harness, "adoption-recovery-mounted")
        runCurrent()
        assertEquals(sidecar(5), harness.adapter.snapshot.committedIdentity)
    }

    @Test
    fun `backend rejection rolls fresh restore back without committed or persisted false success`() = runTest {
        val harness = harness(backgroundScope)

        harness.adapter.restoreFreshPreference(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("fresh-rejected", 4))
        runCurrent()
        harness.adapter.reportMountedSelection(
            identity = sidecar(4),
            selected = false,
            snapshotKey = "fresh-sidecar-rejected",
            settled = true,
        )
        runCurrent()

        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertEquals(sidecar(3), harness.adapter.snapshot.pendingIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
        assertEquals("The selected subtitle could not be mounted.", harness.adapter.snapshot.failureMessage)

        harness.port.completeStage(candidate("fresh-restore-a", 3))
        runCurrent()
        assertEquals(sidecar(3), harness.adapter.snapshot.localMountIdentity)
        harness.adapter.reportMountedSelection(
            identity = sidecar(3),
            selected = true,
            snapshotKey = "fresh-prior-a-restored",
            settled = true,
        )
        runCurrent()
        assertNull(harness.adapter.snapshot.pendingIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
    }

    @Test
    fun `failed in-place switch puts back the subtitle the server still has`() = runTest {
        val harness = harness(backgroundScope, canSwitchInPlace = { _, _ -> true })
        harness.adapter.resetContent(context(), committedIdentity = SubtitleIdentity.Off)
        val rendition = SubtitleIdentity.Embedded(
            4,
            SubtitleMediaIdentity(language = "eng"),
            hlsRendition = SubtitleHlsRendition("subs", "English", index = 2),
        )

        harness.adapter.select(rendition)
        runCurrent()
        harness.adapter.reportMountedSelection(rendition, selected = true, snapshotKey = "switched", settled = true)
        runCurrent()
        harness.port.failStage(ApiResult.Error(503, "unavailable", "The server is unavailable."))
        runCurrent()

        assertEquals(SubtitleIdentity.Off, harness.adapter.snapshot.committedIdentity)
        assertEquals(SubtitleIdentity.Off, harness.adapter.snapshot.localMountIdentity)
        harness.adapter.reportMountedSelection(SubtitleIdentity.Off, selected = true, snapshotKey = "off", settled = true)
        runCurrent()
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
        assertTrue(harness.committedPlaybacks.isEmpty())
    }

    @Test
    fun `failed native restore clears only the unmounted committed subtitle`() = runTest {
        for (timeout in listOf(false, true)) {
            val failures = mutableListOf<Int>()
            val harness = harness(backgroundScope, onEmbeddedFailure = failures::add)
            val native = SubtitleIdentity.Embedded(4, SubtitleMediaIdentity(language = "eng", codecFamily = "mov_text"), "19")
            harness.adapter.resetContent(context(), committedIdentity = native)
            val prior = harness.adapter.snapshot.transition.committed
            harness.adapter.restoreCommittedLocalMount()
            if (timeout) {
                advanceTimeBy(5_000)
            } else {
                repeat(2) {
                    harness.adapter.reportMountedSelection(native, selected = false, snapshotKey = "missing-native", settled = true)
                }
            }
            runCurrent()

            assertEquals(listOf(4), failures)
            assertEquals(prior.copy(identity = SubtitleIdentity.Off), harness.adapter.snapshot.transition.committed)
            assertNull(harness.adapter.snapshot.localMountIdentity)
            assertFalse(harness.adapter.hasActiveTransaction)
            assertTrue(harness.persistence.persisted.isEmpty())
            assertTrue(harness.committedPlaybacks.isEmpty())
        }
    }

    @Test
    fun `native fallback waits for rollback before replanning the failed track`() = runTest {
        val failures = mutableListOf<Int>()
        val harness = harness(backgroundScope, onEmbeddedFailure = failures::add)
        harness.port.abandonGate = kotlinx.coroutines.CompletableDeferred()
        val native = SubtitleIdentity.Embedded(4, SubtitleMediaIdentity(language = "eng", codecFamily = "mov_text"), "19")
        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("native", 4, hasSidecar = false, selectedSubtitleIdentity = native, sessionId = "s2"))
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(failures.isEmpty())
        assertTrue(harness.port.abandoned.isEmpty())
        harness.port.abandonGate!!.complete(Unit)
        runCurrent()
        assertEquals(listOf("s2"), harness.port.abandoned)
        assertEquals(listOf(4), failures)
        assertEquals(sidecar(3), harness.adapter.snapshot.committedIdentity)
        assertTrue(harness.persistence.persisted.isEmpty())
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

    @Test
    fun `a seek while an unconfirmed change rolls back carries over to the next pick`() = runTest {
        val harness = harness(backgroundScope)
        harness.adapter.select(sidecar(4))
        runCurrent()
        harness.port.completeStage(candidate("b", 4))
        runCurrent()

        val rollback = CompletableDeferred<Unit>()
        harness.port.abandonGate = rollback
        harness.adapter.select(sidecar(5))
        runCurrent()
        harness.adapter.moveTo(600.0)
        rollback.complete(Unit)
        runCurrent()

        assertEquals(listOf("s-b"), harness.port.abandoned)
        assertEquals(listOf(4 to 42.0, 5 to 600.0), harness.port.requests.map { it.subtitleTrackIndex to it.positionSeconds })
    }

    private fun harness(
        scope: CoroutineScope,
        sessionId: String? = "s1",
        adoption: AdoptionControl = AdoptionControl(),
        durablePersistenceScope: CoroutineScope = scope,
        onEmbeddedFailure: (Int) -> Unit = {},
        isLocallyMountable: (SubtitleIdentity) -> Boolean = { identity ->
            identity !is SubtitleIdentity.ServerSidecar
        },
        persistenceCoordinator: PlaybackTrackSelectionWriteCoordinator =
            PlaybackTrackSelectionWriteCoordinator(),
        persistence: RecordingPersistence = RecordingPersistence(),
        qualityPreference: String? = "auto",
        onBufferingQualityReplanFailed: () -> Unit = {},
        canSwitchInPlace: (SubtitleIdentity, SubtitleIdentity) -> Boolean = { _, _ -> false },
    ): Harness {
        val port = FakeStagedPort()
        val committedPlaybacks = mutableListOf<TvSubtitleCommittedPlayback>()
        val adoptedPositions = mutableListOf<Double>()
        val adapter = TvSubtitleTransactionAdapter(
            scope = scope,
            stagedPort = port,
            persistencePort = persistence,
            durablePersistenceScope = durablePersistenceScope,
            onEmbeddedSubtitleFailure = onEmbeddedFailure,
            persistenceCoordinator = persistenceCoordinator,
            onCommittedPlayback = { adoptionRequest ->
                adoption.failure?.let { throw it }
                if (!adoptionRequest.isCurrent()) {
                    TvSubtitleAdoptionResult.Superseded
                } else {
                    committedPlaybacks += adoptionRequest.playback
                    adoptedPositions += adoptionRequest.requestedSourcePositionSeconds
                    TvSubtitleAdoptionResult.Adopted
                }
            },
            isLocallyMountable = isLocallyMountable,
            onBufferingQualityReplanFailed = onBufferingQualityReplanFailed,
            canSwitchInPlace = canSwitchInPlace,
        )
        adapter.resetContent(
            context(sessionId = sessionId, qualityPreference = qualityPreference),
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

    private class AdoptionControl(var failure: Throwable? = null)

    private fun context(
        contentId: String = "content-1",
        mediaFileId: Int = 11,
        versionId: String = "version-1",
        sessionId: String? = "s1",
        outputRouteGeneration: Long = 0L,
        qualityPreference: String? = "auto",
    ): TvSubtitlePlaybackContext = TvSubtitlePlaybackContext(
        contentId = contentId,
        mediaFileId = mediaFileId,
        versionId = versionId,
        sessionId = sessionId,
        positionSeconds = 42.0,
        audioTrackIndex = 2,
        qualityPreference = qualityPreference,
        subtitleTracks = emptyList(),
        outputRouteGeneration = outputRouteGeneration,
        writeScope = tvTestPlaybackWriteScope,
    )

    private fun candidate(
        id: String,
        selectedIndex: Int?,
        selectedAudioIndex: Int? = null,
        mode: PlaybackSubtitleModeV3 = PlaybackSubtitleModeV3.RENDER,
        hasSidecar: Boolean = mode == PlaybackSubtitleModeV3.RENDER ||
            mode == PlaybackSubtitleModeV3.CONVERT,
        sessionId: String = "s-$id",
        qualityPreference: String = "auto",
        outputRouteGeneration: Long = 0L,
        effectiveMediaFileId: Int? = null,
        selectedSubtitleIdentity: SubtitleIdentity? = null,
        timeline: PlaybackTimeline? = null,
    ): TvStagedSubtitleCandidate = TvStagedSubtitleCandidate(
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
        qualityPreference = qualityPreference,
        outputRouteGeneration = outputRouteGeneration,
    )

    private fun clientOwnedCandidate(
        id: String,
        audioIndex: Int,
    ): TvStagedSubtitleCandidate = candidate(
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
        forced: Boolean? = null,
    ): SubtitleMediaIdentity = SubtitleMediaIdentity(
        trackId = trackId,
        label = label,
        language = language,
        codecFamily = codec,
        forced = forced,
        hearingImpaired = false,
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
        val adapter: TvSubtitleTransactionAdapter,
        val port: FakeStagedPort,
        val persistence: RecordingPersistence,
        val committedPlaybacks: MutableList<TvSubtitleCommittedPlayback>,
        val adoptedPositions: List<Double>,
    )

    private fun confirmPendingPlayerBoundary(harness: Harness, snapshotKey: String) {
        val identity = requireNotNull(harness.adapter.snapshot.localMountIdentity)
        harness.adapter.reportMountedSelection(
            identity = identity,
            selected = true,
            snapshotKey = snapshotKey,
            settled = true,
        )
    }

    private class FakeStagedPort : TvSubtitleStagedReplanPort {
        private sealed interface StageOutcome {
            data class Result(
                val value: ApiResult<TvStagedSubtitleCandidate>,
            ) : StageOutcome

            data class Failure(val error: Throwable) : StageOutcome
        }

        val requests = mutableListOf<TvSubtitleStageRequest>()
        val committed = mutableListOf<String>()
        val commitStarted = mutableListOf<String>()
        val discarded = mutableListOf<String>()
        val abandoned = mutableListOf<String>()
        var suspendCommits = false
        var commitFailure: ApiResult<TvSubtitleCommittedPlayback>? = null
        private val stageResults = Channel<StageOutcome>(Channel.UNLIMITED)
        private val commitResults = Channel<String>(Channel.UNLIMITED)

        override suspend fun stage(request: TvSubtitleStageRequest): ApiResult<TvStagedSubtitleCandidate> {
            requests += request
            return when (val outcome = stageResults.receive()) {
                is StageOutcome.Result -> outcome.value
                is StageOutcome.Failure -> throw outcome.error
            }
        }

        override suspend fun commit(
            candidate: TvStagedSubtitleCandidate,
        ): ApiResult<TvSubtitleCommittedPlayback> {
            commitStarted += candidate.id
            if (suspendCommits) {
                val committedId = commitResults.receive()
                check(committedId == candidate.id)
            }
            commitFailure?.let { return it }
            committed += candidate.id
            return ApiResult.Success(
                TvSubtitleCommittedPlayback(
                    sessionId = candidate.sessionId,
                    subtitleTracks = candidate.subtitleTracks,
                    effectiveMediaFileId = candidate.effectiveMediaFileId,
                    outputRouteGeneration = candidate.outputRouteGeneration,
                ),
            )
        }

        override suspend fun discard(candidate: TvStagedSubtitleCandidate) {
            discarded += candidate.id
        }

        var abandonGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        override suspend fun abandonCommitted(playback: TvSubtitleCommittedPlayback) {
            abandonGate?.await()
            abandoned += playback.sessionId
        }

        suspend fun completeStage(candidate: TvStagedSubtitleCandidate) {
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

    private class RecordingPersistence : TvSubtitlePersistencePort {
        val persisted = mutableListOf<CommittedSubtitle>()
        val persistedContexts = mutableListOf<Pair<String, Int>>()
        var suspendEveryWrite = false
        var throwFirst = false
        private var attempts = 0

        override suspend fun persist(
            committed: CommittedSubtitle,
            context: TvSubtitlePlaybackContext,
        ): Boolean {
            val call = attempts++
            if (throwFirst && call == 0) {
                throw IllegalStateException("first persistence write failed")
            }
            if (suspendEveryWrite) awaitCancellation()
            persisted += committed
            persistedContexts += context.contentId to context.mediaFileId
            return true
        }
    }
}
