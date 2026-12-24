package org.siloserver.silo.tv.ui.screens.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.playback.CommittedSubtitle
import org.siloserver.silo.model.playback.PlaybackOutputContext
import org.siloserver.silo.model.playback.PlaybackSubtitleModeV3
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TvSubtitleSettlementOwnershipTest {
    @Test
    fun `retained sidecar waits for mount proof before series and item preferences can change`() = runTest {
        val harness = harness(backgroundScope)
        harness.adapter.resetContent(context(sessionId = "session-1"), SubtitleIdentity.Off)
        harness.mountUnpublished(sidecarB)
        harness.port.retainCommit = true
        val reservation = requireNotNull(harness.adapter.reserveDurableFinalPersistence())
        harness.adapter.reportMountedSelection(sidecarB, selected = false, snapshotKey = "failed", settled = true)
        runCurrent()

        fun screen() = harness.adapter.snapshot.let { snapshot ->
            TvPlayerViewModel.UiState(
                committedSubtitleIdentity = snapshot.committedIdentity,
                pendingSubtitleIdentity = snapshot.pendingIdentity,
                subtitleSelectionConfirmed = snapshot.committedSelectionConfirmed,
            )
        }
        assertEquals(sidecarB, screen().committedSubtitleIdentity)
        assertNull(screen().pendingSubtitleIdentity)
        assertFalse(screen().canSaveSubtitlePreference)
        harness.adapter.persistCommittedSelection()
        assertFalse(harness.adapter.persistCommittedSelectionAndFlush())
        harness.adapter.requestDurableFinalPersistence(reservation)
        assertNull(harness.adapter.reserveDurableFinalPersistence())
        harness.adapter.reportMountedSelection(sidecarA, selected = true, snapshotKey = "old")
        runCurrent()
        assertFalse(screen().canSaveSubtitlePreference)
        assertTrue(harness.persistence.isEmpty())

        harness.adapter.reportMountedSelection(sidecarB, selected = true, snapshotKey = "retained")
        harness.adapter.reportMountedSelection(sidecarB, selected = true, snapshotKey = "again")
        runCurrent()
        assertTrue(screen().canSaveSubtitlePreference)
        assertEquals(listOf(sidecarB), harness.persistence.map { it.identity })
    }

    @Test
    fun `new subtitle rolls back unpublished B before C stages and stale B ack is inert`() =
        runTest {
            val harness = harness(backgroundScope)
            harness.mountUnpublished(sidecarB)

            harness.adapter.select(sidecarC)
            runCurrent()

            harness.assertRollbackBeforeStage(
                nextClassification = "subtitle_track_changed",
                nextSubtitleIndex = 5,
            )
            val beforeStaleAck = harness.events.toList()
            harness.adapter.reportMountedSelection(
                identity = sidecarB,
                selected = true,
                snapshotKey = "stale-b",
                settled = true,
            )
            runCurrent()

            assertEquals(beforeStaleAck, harness.events)
            assertFalse(harness.events.any { it == "manager-confirm:session-1" })
            assertTrue(harness.persistence.isEmpty())
        }

    @Test
    fun `newer replan during blocked load invalidation revokes obsolete discard`() = runTest {
        val harness = harness(backgroundScope)
        harness.mountUnpublished(sidecarB)
        harness.port.suspendNextRollback()

        val invalidation = backgroundScope.async {
            harness.adapter.invalidateAndSettle()
        }
        runCurrent()
        harness.port.awaitRollbackStarted()

        harness.adapter.updatePlaybackContext(
            context(
                sessionId = "session-1",
                outputRouteGeneration = 9,
            ),
        )
        harness.adapter.select(sidecarC)
        harness.adapter.selectQuality("720p")
        harness.adapter.updateOutputRouteGeneration(9)
        harness.port.releaseRollback()
        runCurrent()

        assertTrue(invalidation.await())
        // The quality pick merged with the output change is a quality change.
        harness.assertRollbackBeforeStage(
            nextClassification = "quality_changed",
            nextSubtitleIndex = 5,
            outputRouteGeneration = 9,
            qualityPreference = "720p",
        )
        assertTrue(harness.persistence.isEmpty())
    }

    @Test
    fun `mutation during suspended confirm stages from confirmed B`() = runTest {
        val harness = harness(backgroundScope)
        harness.mountUnpublished(sidecarB)
        harness.port.suspendNextConfirm()
        harness.port.suspendNextStage()

        harness.adapter.reportMountedSelection(
            identity = sidecarB,
            selected = true,
            snapshotKey = "mounted-b",
            settled = true,
        )
        runCurrent()
        harness.port.awaitConfirmStarted()

        harness.adapter.selectQuality("720p")
        harness.port.releaseConfirm()
        runCurrent()
        harness.port.awaitStageStarted()

        assertEquals(sidecarB, harness.adapter.snapshot.committedIdentity)
        assertEquals(sidecarB, harness.adapter.snapshot.pendingIdentity)
        harness.port.failNextStage = true
        harness.port.releaseStage()
        runCurrent()
        assertEquals(sidecarB, harness.adapter.snapshot.committedIdentity)
        assertEquals(listOf(sidecarB), harness.persistence.map { it.identity })
        assertEquals(listOf("session-1"), harness.persistedSessionIds)
    }

    @Test
    fun `reset during suspended burn in confirm cannot persist stale content`() = runTest {
        val harness = harness(backgroundScope)
        val burnIn = SubtitleIdentity.ServerBurnIn(8)
        harness.port.nextSubtitleMode = PlaybackSubtitleModeV3.BURN_IN
        harness.port.suspendNextConfirm()

        harness.adapter.select(burnIn)
        runCurrent()
        harness.port.awaitConfirmStarted()

        harness.adapter.resetContent(
            context = context(sessionId = "session-new"),
            committedIdentity = sidecarA,
        )
        harness.port.releaseConfirm()
        runCurrent()

        assertEquals(sidecarA, harness.adapter.snapshot.committedIdentity)
        assertTrue(harness.persistence.none { it.identity == burnIn })
        harness.adapter.select(sidecarC)
        runCurrent()
        assertTrue(harness.port.requests.any { it.subtitleTrackIndex == 5 })
    }

    @Test
    fun `failed mount rollback failure retains B owner and never rewrites A`() = runTest {
        val harness = harness(backgroundScope)
        harness.mountUnpublished(sidecarB)
        harness.port.failRollback = true

        harness.adapter.reportMountedSelection(
            identity = sidecarB,
            selected = false,
            snapshotKey = "failed-b",
            settled = true,
        )
        runCurrent()

        assertEquals(sidecarB, harness.adapter.snapshot.localMountIdentity)
        assertTrue(
            harness.adapter.snapshot.failureMessage
                ?.contains("roll", ignoreCase = true) == true,
        )
        assertEquals(1, harness.port.requests.size)
    }

    @Test
    fun `confirm failure completion waits for compensation and drains invalidation`() = runTest {
        val harness = harness(backgroundScope)
        harness.mountUnpublished(sidecarB)
        harness.port.failConfirm = true
        harness.port.suspendNextConfirm()
        harness.port.suspendNextRollback()

        harness.adapter.reportMountedSelection(
            identity = sidecarB,
            selected = true,
            snapshotKey = "mounted-b",
            settled = true,
        )
        runCurrent()
        harness.port.awaitConfirmStarted()
        val invalidation = backgroundScope.async {
            harness.adapter.invalidateAndSettle()
        }
        runCurrent()

        harness.port.releaseConfirm()
        runCurrent()
        harness.port.awaitRollbackStarted()
        assertFalse(invalidation.isCompleted)
        harness.port.releaseRollback()
        runCurrent()

        assertTrue(invalidation.await())
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertEquals(1, harness.events.count { it == "manager-rollback:session-1" })
    }

    @Test
    fun `reset during suspended commit retains B when manager rollback fails then retries`() =
        runTest {
            val harness = harness(backgroundScope)
            harness.port.suspendNextCommit()
            harness.port.failRollback = true

            harness.adapter.select(sidecarB)
            runCurrent()
            harness.port.awaitCommitStarted()
            harness.adapter.resetContent(
                context = context(sessionId = "session-reset"),
                committedIdentity = sidecarA,
            )
            harness.port.releaseCommit()
            runCurrent()

            assertEquals(sidecarB, harness.adapter.snapshot.pendingIdentity)
            assertNull(harness.adapter.snapshot.localMountIdentity)
            assertEquals(1, harness.port.requests.size)
            assertTrue(harness.adapter.invalidateAndSettle())
            val fresh = SubtitleIdentity.ServerSidecar(6)
            harness.adapter.select(fresh)
            runCurrent()
            assertTrue(
                harness.port.requests.any {
                    it.sessionId == "session-reset" && it.subtitleTrackIndex == 6
                },
            )
        }

    @Test
    fun `clear contains settlement outside the cancelled adapter scope then stops A`() = runTest {
        val adapterJob = SupervisorJob()
        val adapterScope = CoroutineScope(StandardTestDispatcher(testScheduler) + adapterJob)
        val harness = harness(
            adapterScope = adapterScope,
            durableScope = backgroundScope,
        )
        harness.mountUnpublished(sidecarB)

        harness.adapter.invalidate()
        adapterScope.cancel()
        runCurrent()
        harness.lifecycle.stopCurrent()

        assertEquals(
            listOf(
                "stage:subtitle_track_changed:4:0:auto",
                "commit:session-1",
                "lifecycle-adopt:session-1",
                "manager-rollback:session-1",
                "lifecycle-rollback:session-1",
                "lifecycle-stop:session-a",
            ),
            harness.events,
        )
        assertEquals(listOf("session-a"), harness.lifecycle.stoppedSessions)
        assertTrue(harness.persistence.isEmpty())
    }

    @Test
    fun `parent cancellation during commit still settles and invokes clear callback once`() =
        runTest {
            val adapterJob = SupervisorJob()
            val adapterScope = CoroutineScope(StandardTestDispatcher(testScheduler) + adapterJob)
            val harness = harness(
                adapterScope = adapterScope,
                durableScope = backgroundScope,
            )
            harness.port.suspendNextCommit()
            var afterSettlementCalls = 0

            harness.adapter.select(sidecarB)
            runCurrent()
            harness.port.awaitCommitStarted()
            harness.adapter.invalidateAndSettleAsync(restoreUi = false) {
                afterSettlementCalls += 1
            }
            runCurrent()

            adapterScope.cancel()
            harness.port.releaseCommit()
            runCurrent()

            assertEquals(1, afterSettlementCalls)
            assertEquals(
                1,
                harness.events.count { it == "manager-rollback:session-1" },
            )
            assertNull(harness.port.pendingPlayback)
        }

    private suspend fun TestScope.mountUnpublished(
        harness: Harness,
        identity: SubtitleIdentity,
    ) {
        harness.adapter.select(identity)
        runCurrent()
        assertEquals(identity, harness.adapter.snapshot.localMountIdentity)
        assertEquals("session-1", harness.lifecycle.currentSessionId)
        assertEquals("session-1", harness.port.pendingPlayback?.sessionId)
    }

    private suspend fun Harness.mountUnpublished(identity: SubtitleIdentity) {
        testScope.mountUnpublished(this, identity)
    }

    private fun TestScope.harness(
        adapterScope: CoroutineScope,
        durableScope: CoroutineScope = adapterScope,
    ): Harness {
        val events = mutableListOf<String>()
        val port = PendingPublicationPort(events)
        val lifecycle = LifecycleSettlementProbe(events)
        val persistence = mutableListOf<CommittedSubtitle>()
        val persistedSessionIds = mutableListOf<String?>()
        val adapter = TvSubtitleTransactionAdapter(
            scope = adapterScope,
            stagedPort = port,
            persistencePort = object : TvSubtitlePersistencePort {
                override suspend fun persist(
                    committed: CommittedSubtitle,
                    context: TvSubtitlePlaybackContext,
                ): Boolean {
                    events += "persist:${committed.identity}"
                    persistence += committed
                    persistedSessionIds += context.sessionId
                    return true
                }
            },
            durablePersistenceScope = durableScope,
            settlementScope = durableScope,
            isLocallyMountable = { identity -> identity == port.mountedSidecarIdentity },
            onCommittedPlayback = { adoption ->
                lifecycle.adopt(adoption.playback.sessionId)
                TvSubtitleAdoptionResult.Adopted
            },
            onCommittedPlaybackConfirmed = { playback ->
                lifecycle.confirm(playback.sessionId)
            },
            onCommittedPlaybackRollback = { playback, _ ->
                lifecycle.rollback(playback.sessionId)
            },
        )
        adapter.resetContent(context(), sidecarA)
        return Harness(
            testScope = this,
            adapter = adapter,
            port = port,
            lifecycle = lifecycle,
            persistence = persistence,
            persistedSessionIds = persistedSessionIds,
            events = events,
        )
    }

    private fun context(
        sessionId: String? = "session-a",
        outputRouteGeneration: Long = 0,
    ): TvSubtitlePlaybackContext {
        val playbackContext = org.siloserver.silo.model.playback.ClientPlaybackContext(
            formFactor = "tv",
            appVersion = "test",
            output = PlaybackOutputContext(
                outputContextId = outputRouteGeneration.toString(),
            ),
        )
        return TvSubtitlePlaybackContext(
            contentId = "movie",
            mediaFileId = 11,
            versionId = "version-11",
            sessionId = sessionId,
            positionSeconds = 42.0,
            audioTrackIndex = 1,
            qualityPreference = "auto",
            subtitleTracks = emptyList(),
            outputRouteGeneration = outputRouteGeneration,
            clientPlaybackContext = playbackContext,
            writeScope = tvTestPlaybackWriteScope,
        )
    }

    private data class Harness(
        val testScope: TestScope,
        val adapter: TvSubtitleTransactionAdapter,
        val port: PendingPublicationPort,
        val lifecycle: LifecycleSettlementProbe,
        val persistence: List<CommittedSubtitle>,
        val persistedSessionIds: List<String?>,
        val events: MutableList<String>,
    ) {
        fun assertRollbackBeforeStage(
            nextClassification: String,
            nextSubtitleIndex: Int,
            outputRouteGeneration: Long = 0,
            qualityPreference: String = "auto",
        ) {
            val rollbackManager = events.indexOf("manager-rollback:session-1")
            val rollbackLifecycle = events.indexOf("lifecycle-rollback:session-1")
            val nextStage = events.indexOf(
                "stage:$nextClassification:$nextSubtitleIndex:" +
                    "$outputRouteGeneration:$qualityPreference",
            )

            assertTrue(rollbackManager >= 0, "The manager publication must be rolled back.")
            assertTrue(
                rollbackLifecycle > rollbackManager,
                "Lifecycle rollback must follow manager rollback.",
            )
            assertTrue(
                nextStage > rollbackLifecycle,
                "The next request must stage only after joint rollback. Events: $events",
            )
            assertEquals(2, port.requests.size)
        }
    }

    private class PendingPublicationPort(
        private val events: MutableList<String>,
    ) : TvSubtitleStagedReplanPort {
        val requests = mutableListOf<TvSubtitleStageRequest>()
        var pendingPlayback: TvSubtitleCommittedPlayback? = null
            private set
        var mountedSidecarIdentity: SubtitleIdentity? = null
            private set
        private var settlement = CompletableDeferred<Unit>().apply { complete(Unit) }
        private var sessionSequence = 0
        private var stageStarted: CompletableDeferred<Unit>? = null
        private var stageRelease: CompletableDeferred<Unit>? = null
        private var commitStarted: CompletableDeferred<Unit>? = null
        private var commitRelease: CompletableDeferred<Unit>? = null
        private var confirmStarted: CompletableDeferred<Unit>? = null
        private var confirmRelease: CompletableDeferred<Unit>? = null
        private var rollbackStarted: CompletableDeferred<Unit>? = null
        private var rollbackRelease: CompletableDeferred<Unit>? = null
        var nextSubtitleMode: PlaybackSubtitleModeV3? = null
        var failRollback = false
        var retainCommit = false
        var failConfirm = false
        var failNextStage = false

        override suspend fun stage(
            request: TvSubtitleStageRequest,
        ): ApiResult<TvStagedSubtitleCandidate> {
            settlement.await()
            stageStarted?.complete(Unit)
            stageRelease?.await()
            stageStarted = null
            stageRelease = null
            when (val validated = request.toManagerStageInput()) {
                is ApiResult.Error -> return validated
                is ApiResult.NetworkError -> return validated
                is ApiResult.Success -> Unit
            }
            if (failNextStage) {
                failNextStage = false
                return ApiResult.Error(
                    code = 500,
                    error = "stage_failed",
                    message = "stage failed",
                )
            }
            requests += request
            events += "stage:${request.classification}:${request.subtitleTrackIndex}:" +
                "${request.outputRouteGeneration}:${request.qualityPreference}"
            val sessionId = "session-${++sessionSequence}"
            val off = request.subtitleTrackIndex < 0
            val subtitleMode = nextSubtitleMode ?: if (off) {
                PlaybackSubtitleModeV3.OFF
            } else {
                PlaybackSubtitleModeV3.RENDER
            }
            nextSubtitleMode = null
            return ApiResult.Success(
                TvStagedSubtitleCandidate(
                    id = sessionId,
                    sessionId = sessionId,
                    selectedAudioIndex = request.audioTrackIndex,
                    selectedSubtitleIndex = request.subtitleTrackIndex,
                    subtitleMode = subtitleMode,
                    hasSidecar = subtitleMode != PlaybackSubtitleModeV3.OFF &&
                        subtitleMode != PlaybackSubtitleModeV3.BURN_IN,
                    subtitleTracks = emptyList(),
                    qualityPreference = request.qualityPreference,
                    outputRouteGeneration = request.outputRouteGeneration,
                ),
            )
        }

        override suspend fun commit(
            candidate: TvStagedSubtitleCandidate,
        ): ApiResult<TvSubtitleCommittedPlayback> {
            commitStarted?.complete(Unit)
            commitRelease?.await()
            commitStarted = null
            commitRelease = null
            events += "commit:${candidate.sessionId}"
            val playback = TvSubtitleCommittedPlayback(
                sessionId = candidate.sessionId,
                subtitleTracks = candidate.subtitleTracks,
                outputRouteGeneration = candidate.outputRouteGeneration,
            )
            mountedSidecarIdentity = candidate.selectedSubtitleIndex
                ?.takeIf { it >= 0 }
                ?.let(SubtitleIdentity::ServerSidecar)
            pendingPlayback = playback
            settlement = CompletableDeferred()
            return ApiResult.Success(playback)
        }

        override suspend fun discard(candidate: TvStagedSubtitleCandidate) {
            events += "discard:${candidate.sessionId}"
        }

        override suspend fun confirmCommitted(playback: TvSubtitleCommittedPlayback) {
            events += "manager-confirm:${playback.sessionId}"
            confirmStarted?.complete(Unit)
            confirmRelease?.await()
            confirmStarted = null
            confirmRelease = null
            if (failConfirm) {
                failConfirm = false
                throw IllegalStateException("confirm failed")
            }
            if (pendingPlayback?.sessionId == playback.sessionId) {
                pendingPlayback = null
                settlement.complete(Unit)
            }
        }

        override suspend fun rollBackCommitted(playback: TvSubtitleCommittedPlayback): TvSubtitleCommittedRollback {
            abandonCommitted(playback)
            return if (retainCommit) TvSubtitleCommittedRollback.CommitRetained else TvSubtitleCommittedRollback.RolledBack
        }

        override suspend fun abandonCommitted(playback: TvSubtitleCommittedPlayback) {
            events += "manager-rollback:${playback.sessionId}"
            rollbackStarted?.complete(Unit)
            rollbackRelease?.await()
            rollbackStarted = null
            rollbackRelease = null
            if (failRollback) {
                failRollback = false
                throw IllegalStateException("rollback failed")
            }
            if (pendingPlayback?.sessionId == playback.sessionId) {
                pendingPlayback = null
                settlement.complete(Unit)
            }
        }

        fun suspendNextRollback() {
            rollbackStarted = CompletableDeferred()
            rollbackRelease = CompletableDeferred()
        }

        suspend fun awaitRollbackStarted() {
            requireNotNull(rollbackStarted).await()
        }

        fun releaseRollback() {
            requireNotNull(rollbackRelease).complete(Unit)
        }

        fun suspendNextStage() {
            stageStarted = CompletableDeferred()
            stageRelease = CompletableDeferred()
        }

        suspend fun awaitStageStarted() {
            requireNotNull(stageStarted).await()
        }

        fun releaseStage() {
            requireNotNull(stageRelease).complete(Unit)
        }

        fun suspendNextConfirm() {
            confirmStarted = CompletableDeferred()
            confirmRelease = CompletableDeferred()
        }

        suspend fun awaitConfirmStarted() {
            requireNotNull(confirmStarted).await()
        }

        fun releaseConfirm() {
            requireNotNull(confirmRelease).complete(Unit)
        }

        fun suspendNextCommit() {
            commitStarted = CompletableDeferred()
            commitRelease = CompletableDeferred()
        }

        suspend fun awaitCommitStarted() {
            requireNotNull(commitStarted).await()
        }

        fun releaseCommit() {
            requireNotNull(commitRelease).complete(Unit)
        }
    }

    private class LifecycleSettlementProbe(
        private val events: MutableList<String>,
    ) {
        var currentSessionId: String? = "session-a"
            private set
        private var predecessorSessionId: String? = null
        val stoppedSessions = mutableListOf<String>()

        fun adopt(sessionId: String) {
            predecessorSessionId = currentSessionId
            currentSessionId = sessionId
            events += "lifecycle-adopt:$sessionId"
        }

        fun confirm(sessionId: String): Boolean {
            if (currentSessionId != sessionId) return false
            events += "lifecycle-confirm:$sessionId"
            predecessorSessionId = null
            return true
        }

        fun rollback(sessionId: String): Boolean {
            if (currentSessionId != sessionId) return false
            events += "lifecycle-rollback:$sessionId"
            currentSessionId = predecessorSessionId
            predecessorSessionId = null
            return true
        }

        fun stopCurrent() {
            val sessionId = currentSessionId ?: return
            events += "lifecycle-stop:$sessionId"
            stoppedSessions += sessionId
            currentSessionId = null
        }
    }

    private companion object {
        val sidecarA: SubtitleIdentity = SubtitleIdentity.ServerSidecar(3)
        val sidecarB: SubtitleIdentity = SubtitleIdentity.ServerSidecar(4)
        val sidecarC: SubtitleIdentity = SubtitleIdentity.ServerSidecar(5)
    }
}
