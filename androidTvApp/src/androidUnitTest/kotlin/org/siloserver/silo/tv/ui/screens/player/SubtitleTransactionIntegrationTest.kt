package org.siloserver.silo.tv.ui.screens.player

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.siloserver.silo.common.player.PlaybackQualityPair
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.SessionState
import org.siloserver.silo.common.player.StartParams
import org.siloserver.silo.common.player.VideoSessionStartV3
import org.siloserver.silo.common.player.subtitleArtifactTrackId
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.personal.SyncProgressItem
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.CommittedSubtitle
import org.siloserver.silo.model.playback.PLAYBACK_PLAN_V3_FEATURE
import org.siloserver.silo.model.playback.PLAYBACK_QUALITY_AUTO
import org.siloserver.silo.model.playback.NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.model.playback.PlaybackDecisionOutcome
import org.siloserver.silo.model.playback.PlaybackDecisionResponseV3
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackEffectiveRecipeV3
import org.siloserver.silo.model.playback.PlaybackOutputContext
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackStreamProtocol
import org.siloserver.silo.model.playback.PlaybackStreamV3
import org.siloserver.silo.model.playback.PlaybackSubtitleArtifactV3
import org.siloserver.silo.model.playback.PlaybackSubtitleDecisionV3
import org.siloserver.silo.model.playback.PlaybackSubtitleHlsRenditionV3
import org.siloserver.silo.model.playback.PlaybackSubtitleInventoryHlsRenditionV3
import org.siloserver.silo.model.playback.PlaybackSubtitleInventoryItemV3
import org.siloserver.silo.model.playback.PlaybackSubtitleModeV3
import org.siloserver.silo.model.playback.PlaybackTrackIdentityV3
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SelectedPlaybackTracksV3
import org.siloserver.silo.model.playback.SUBTITLE_DELIVERY_BURN_IN_ONLY
import org.siloserver.silo.model.playback.SUBTITLE_DELIVERY_SIDECAR
import org.siloserver.silo.model.playback.SubtitleFidelityPreference
import org.siloserver.silo.model.playback.SubtitleHlsRendition
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import org.siloserver.silo.model.playback.videoQualityPreference
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.playback.downloadedSubtitleArtifactTrackId
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.network.api.HealthStatus
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.SEQUENCED_PROGRESS_FEATURE
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PlaybackJournalEntry
import org.siloserver.silo.repository.PlaybackJournalStore
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.SequencedPlayback
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private suspend fun awaitHarnessCondition(
    transactionScheduler: TestCoroutineScheduler,
    cleanupScheduler: TestCoroutineScheduler,
    timeoutMillis: Long,
    condition: suspend () -> Boolean,
) {
    val started = TimeSource.Monotonic.markNow()
    while (!condition()) {
        // runTest already owns and drives its transaction scheduler. Driving it
        // again from another thread can execute nominally single-threaded test
        // tasks concurrently. Only a genuinely separate manager-cleanup
        // scheduler needs manual progress here.
        if (cleanupScheduler !== transactionScheduler) {
            cleanupScheduler.runCurrent()
        }
        if (started.elapsedNow() >= timeoutMillis.milliseconds) {
            throw AssertionError("Timed out waiting for subtitle transaction cleanup")
        }
        yield()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
class SubtitleTransactionIntegrationTest {
    @Test
    fun `sidecar replacement remains unpublished until exact typed Media3 mount`() = runTest {
        val harness = harness(
            replanResponse = { _, _ -> response(sidecarPlan("s1", FILE_ID, B_INDEX).asReplan("s2")) },
        )
        harness.start(sidecarA)

        harness.adapter.select(sidecarB)
        runCurrent()
        harness.awaitReplans(1)
        harness.awaitAdoptions(1)
        runCurrent()

        assertEquals(listOf("s1"), harness.replanBaseSessions)
        assertReplan(harness.replanBodies.single(), audioIndex = 0, subtitleIndex = B_INDEX)
        harness.assertActiveSession("s1")
        assertTrue(harness.stoppedSessions.isEmpty())
        assertTrue(harness.persistence.isEmpty())

        harness.mountPending(
            expectedSessionId = "s1",
            tracks =
            listOf(
                media3Track(
                    index = 6,
                    trackId = "label-decoy",
                    label = "English",
                ),
                harness.sidecarMountedTrack(
                    expectedSessionId = "s1",
                    serverIndex = B_INDEX,
                    playerIndex = 9,
                ),
            ),
        )
        runCurrent()
        harness.awaitPersistence(1)
        runCurrent()

        assertEquals(listOf(Harness.MountedSelection("s1", 9)), harness.media3Selections)
        harness.assertActiveSession("s1")
        // A v2 replan replaces the plan inside the session; nothing is stopped.
        assertEquals(emptyMap(), harness.stopCounts())
        val persistedSidecar = assertIs<SubtitleIdentity.ServerSidecar>(
            harness.persistence.single().first.identity,
        )
        assertEquals(B_INDEX, persistedSidecar.serverIndex)
        assertEquals("file:$FILE_ID:subtitle:$B_INDEX", persistedSidecar.media?.trackId)
        assertEquals("s1", harness.persistence.single().second.sessionId)
        harness.assertNoOrphans()
    }

    @Test
    fun `an every-track rendition switch is shown at once and adopted on the same stream`() = runTest {
        // Holds the server's answer until the player has mounted the switch.
        // MockEngine answers on its own thread, so without the hold the replan
        // could be adopted before the first mount report.
        val replanAnswer = CompletableDeferred<Unit>()
        val harness = harness(
            replanResponse = { _, _ ->
                replanAnswer.await()
                response(everyTrackRenditionPlan("s1", FILE_ID, B_INDEX).asReplan("b"))
            },
            startPlan = everyTrackRenditionPlan("s1", FILE_ID, A_INDEX),
            canSwitchInPlace = { committed, target -> target != committed },
        )
        // The rows the session projects for that plan: every track is its rendition.
        // `forced` is false as projected, so the picked identity equals the one
        // the adopted plan carries, whichever the snapshot holds when checked.
        val rows = (0..4).map { index ->
            PlayerSubtitleInfo(
                index = index,
                language = "en",
                codec = "subrip",
                forced = false,
                label = "Subtitle $index",
                source = "embedded",
                url = "",
                catalogLabel = "Subtitle $index",
                catalogSource = "embedded",
                serverTrackId = "file:$FILE_ID:subtitle:$index",
                serverDelivery = SUBTITLE_DELIVERY_SIDECAR,
                hlsRendition = SubtitleHlsRendition("subs", "Subtitle $index", index + 1),
            )
        }
        val renditionA = tvSubtitleIdentity(rows.single { it.index == A_INDEX })
        val renditionB = assertIs<SubtitleIdentity.Embedded>(tvSubtitleIdentity(rows.single { it.index == B_INDEX }))
        harness.start(renditionA, subtitleTracks = rows)
        val tracks = rows.map { row ->
            media3Track(index = row.index, trackId = row.hlsRendition!!.media3TrackId, label = row.hlsRendition!!.name)
        }

        harness.adapter.select(renditionB)
        runCurrent()
        // Selected on the player before the server answers, with the replan out.
        assertEquals(renditionB, harness.adapter.snapshot.localMountIdentity)
        harness.awaitReplans(1)
        harness.mountPending(expectedSessionId = "s1", tracks = tracks)
        replanAnswer.complete(Unit)
        harness.awaitAdoptions(1)
        runCurrent()

        assertReplan(harness.replanBodies.single(), audioIndex = 0, subtitleIndex = B_INDEX)
        assertEquals(listOf(true), harness.adoptedInPlace)
        harness.mountPending(expectedSessionId = "s1", tracks = tracks)
        runCurrent()
        harness.awaitPersistence(1)
        runCurrent()

        assertEquals(listOf(B_INDEX, B_INDEX), harness.media3Selections.map { it.trackIndex })
        harness.assertActiveSession("s1")
        assertEquals(emptyMap(), harness.stopCounts())
        val persisted = assertIs<SubtitleIdentity.Embedded>(harness.persistence.single().first.identity)
        assertEquals(renditionB.hlsRendition, persisted.hlsRendition)
        harness.assertNoOrphans()
    }

    @Test
    fun `a subtitle change keeps the session's cap under an Auto preference`() = runTest {
        // The committed quality is "original", which reads as Auto.
        val harness = harness(
            replanResponse = { _, _ -> response(sidecarPlan("s1", FILE_ID, B_INDEX).asReplan("s2")) },
            inPlayerQuality = ::savedAutoPair,
        )
        harness.start(sidecarA)

        harness.adapter.select(sidecarB)
        runCurrent()
        harness.awaitReplans(1)

        val cap = harness.replanBodies.single()["bandwidth_cap_kbps"]
        assertTrue(cap == null || cap is JsonNull, "the session started uncapped and stays so: $cap")
    }

    @Test
    fun `picking Auto in the player sends the saved cap`() = runTest {
        val harness = harness(
            replanResponse = { _, _ -> response(basePlan("s1", FILE_ID, audioIndex = 0).asReplan("s2")) },
            inPlayerQuality = ::savedAutoPair,
        )
        harness.start(sidecarA)

        harness.adapter.selectQuality("auto")
        runCurrent()
        harness.awaitReplans(1)

        val body = harness.replanBodies.single()
        assertEquals("auto", body.getValue("quality_preference").jsonPrimitive.content)
        assertEquals(2_000, body.getValue("bandwidth_cap_kbps").jsonPrimitive.int)
    }

    @Test
    fun `cleanup wait never drives the shared transaction scheduler concurrently`() = runTest {
        val firstTaskRunning = AtomicBoolean(false)
        val overlapObserved = AtomicBoolean(false)
        val completed = AtomicBoolean(false)

        backgroundScope.launch {
            firstTaskRunning.set(true)
            Thread.sleep(100)
            firstTaskRunning.set(false)
        }
        backgroundScope.launch {
            overlapObserved.set(firstTaskRunning.get())
            completed.set(true)
        }

        awaitHarnessCondition(
            transactionScheduler = testScheduler,
            cleanupScheduler = testScheduler,
            timeoutMillis = EVENT_TIMEOUT_MS,
            condition = completed::get,
        )

        assertFalse(overlapObserved.get())
    }

    @Test
    fun `off supersedes an in-flight sidecar and replans from the committed session`() = runTest {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val harness = harness(
            replanResponse = { index, _ ->
                if (index == 0) {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                    response(sidecarPlan("s1", FILE_ID, B_INDEX).asReplan("s2"))
                } else {
                    response(basePlan("s1", FILE_ID, audioIndex = 0).asReplan("s3"))
                }
            },
        )
        harness.start(sidecarA)

        harness.adapter.select(sidecarB)
        firstEntered.await()
        harness.adapter.select(SubtitleIdentity.Off)
        releaseFirst.complete(Unit)
        runCurrent()
        harness.awaitReplans(2)
        harness.awaitAdoptions(1)
        assertTrue(
            testScheduler.currentTime < EVENT_TIMEOUT_MS,
            "Adoption reached the pending Media3 mount deadline before the test could mount it.",
        )
        runCurrent()

        assertEquals(listOf("s1", "s1"), harness.replanBaseSessions)
        assertReplan(harness.replanBodies[0], audioIndex = 0, subtitleIndex = B_INDEX)
        assertReplan(harness.replanBodies[1], audioIndex = 0, subtitleIndex = -1)
        harness.assertActiveSession("s1")
        // The superseded candidate shared the live session, so discarding it stops nothing.
        assertEquals(emptyMap(), harness.stopCounts())
        assertTrue(harness.persistence.isEmpty())

        harness.mountPending(expectedSessionId = "s1", tracks = emptyList())
        runCurrent()
        harness.awaitPersistence(1)
        runCurrent()

        assertEquals(listOf(Harness.MountedSelection("s1", -1)), harness.media3Selections)
        harness.assertActiveSession("s1")
        assertEquals(emptyMap(), harness.stopCounts())
        assertEquals(listOf(SubtitleIdentity.Off), harness.persistence.map { it.first.identity })
        assertEquals("s1", harness.persistence.single().second.sessionId)
        harness.assertNoOrphans()
    }

    @Test
    fun `burn-in commits without a Media3 text selection`() = runTest {
        val burnIn = SubtitleIdentity.ServerBurnIn(B_INDEX)
        val harness = harness(
            replanResponse = { _, _ -> response(burnInPlan("s1", FILE_ID, B_INDEX).asReplan("s2")) },
        )
        harness.start(sidecarA)

        harness.adapter.select(burnIn)
        runCurrent()
        harness.awaitReplans(1)
        harness.awaitAdoptions(1)
        harness.awaitPersistence(1)
        runCurrent()

        assertEquals(listOf("s1"), harness.replanBaseSessions)
        assertReplan(harness.replanBodies.single(), audioIndex = 0, subtitleIndex = B_INDEX)
        harness.assertActiveSession("s1")
        assertEquals(emptyMap(), harness.stopCounts())
        assertTrue(harness.media3Selections.isEmpty())
        assertNull(harness.adapter.snapshot.localMountIdentity)
        val persistedBurnIn = assertIs<SubtitleIdentity.ServerBurnIn>(
            harness.persistence.single().first.identity,
        )
        assertEquals(B_INDEX, persistedBurnIn.serverIndex)
        assertEquals("file:$FILE_ID:subtitle:$B_INDEX", persistedBurnIn.media?.trackId)
        assertEquals("s1", harness.persistence.single().second.sessionId)
        harness.assertNoOrphans()
    }

    @Test
    fun `audio replan keeps the downloaded subtitle and waits for exact download mount`() = runTest {
        val downloaded = downloadedIdentity(DOWNLOAD_ID)
        val originalDownloaded = downloadedRow(
            index = 40,
            downloadId = DOWNLOAD_ID,
            url = "/api/v2/stream/s1/subtitles/$DOWNLOAD_ID.vtt",
        )
        val harness = harness(
            replanResponse = { _, _ -> response(basePlan("s1", FILE_ID, audioIndex = 2).asReplan("s2")) },
        )
        harness.start(
            committedIdentity = downloaded,
            subtitleTracks = listOf(originalDownloaded),
            audioTracks = listOf(AudioTrack(index = 0), AudioTrack(index = 2)),
        )
        assertStart(harness.startBodies.single(), audioIndex = 0, subtitleIndex = -1)
        harness.assertActiveSession("s1")
        assertTrue(harness.adapter.snapshot.subtitleTracks.none { it.source == "server_artifact" })
        harness.adapter.restoreCommittedLocalMount()
        assertEquals(downloaded, harness.adapter.snapshot.localMountIdentity)
        harness.mountPending(
            expectedSessionId = "s1",
            tracks = listOf(
                harness.downloadedMountedTrack(
                    expectedSessionId = "s1",
                    downloadId = DOWNLOAD_ID,
                    playerIndex = 7,
                ),
            ),
        )
        runCurrent()
        assertEquals(downloaded, harness.adapter.snapshot.committedIdentity)
        assertNull(harness.adapter.snapshot.pendingIdentity)
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertTrue(harness.persistence.isEmpty())
        assertEquals(
            listOf(Harness.MountedSelection("s1", 7)),
            harness.media3Selections,
        )

        harness.adapter.selectAudio(2)
        runCurrent()
        harness.awaitReplans(1)
        harness.awaitAdoptions(1)
        runCurrent()

        assertEquals(listOf("s1"), harness.replanBaseSessions)
        assertReplan(harness.replanBodies.single(), audioIndex = 2, subtitleIndex = -1)
        harness.assertActiveSession("s1")
        assertTrue(harness.stoppedSessions.isEmpty())
        assertTrue(harness.persistence.isEmpty())
        // A server-minted v2 artifact stays on its session across an in-place replan.
        assertEquals(
            "/api/v2/stream/s1/subtitles/$DOWNLOAD_ID.vtt",
            harness.adapter.snapshot.subtitleTracks.single { it.downloadId == DOWNLOAD_ID }.url,
        )

        harness.mountPending(
            expectedSessionId = "s1",
            tracks =
            listOf(
                media3Track(3, "download-decoy", "English"),
                harness.downloadedMountedTrack(
                    expectedSessionId = "s1",
                    downloadId = DOWNLOAD_ID,
                    playerIndex = 8,
                ),
            ),
        )
        runCurrent()
        harness.awaitPersistence(1)
        runCurrent()

        assertEquals(
            listOf(
                Harness.MountedSelection("s1", 7),
                Harness.MountedSelection("s1", 8),
            ),
            harness.media3Selections,
        )
        harness.assertActiveSession("s1")
        assertEquals(emptyMap(), harness.stopCounts())
        assertEquals(1, harness.persistence.size)
        assertEquals(downloaded, harness.persistence.single().first.identity)
        assertEquals(2, harness.persistence.single().first.audioTrackIndex)
        assertEquals("s1", harness.persistence.single().second.sessionId)
        harness.assertNoOrphans()
    }

    @Test
    fun `refresh owner cannot cross a content reset and a fresh owner remains live`() = runTest {
        val harness = harness(replanResponse = { _, _ -> error("No replan expected") })
        harness.start(sidecarA)
        val staleOwner = harness.adapter.beginRefresh(TvSubtitleRefreshSource.Download)
        val staleRow = downloadedRow(50, 501, "/stream/s1/subtitles/downloaded/501.vtt")

        val resetContext = harness.replaceContent(
            contentId = "content-2",
            mediaFileId = 84,
            versionId = "version-84",
            subtitleTracks = emptyList(),
        )
        harness.adapter.resetContent(resetContext, SubtitleIdentity.Off)
        harness.awaitStopped("s1")
        runCurrent()
        val afterReset = harness.adapter.snapshot
        val persistenceBefore = harness.persistence.toList()
        val selectionsBefore = harness.media3Selections.toList()

        assertFalse(harness.adapter.applyRefresh(staleOwner, listOf(staleRow), 501))
        assertFalse(harness.adapter.selectFromRefresh(staleOwner, downloadedIdentity(501)))
        runCurrent()

        assertEquals(afterReset, harness.adapter.snapshot)
        assertEquals(persistenceBefore, harness.persistence)
        assertEquals(selectionsBefore, harness.media3Selections)
        assertTrue(harness.replanBodies.isEmpty())
        harness.assertActiveSession("s2")
        assertEquals(mapOf("s1" to 1), harness.stopCounts())
        harness.assertNoOrphans()

        val freshOwner = harness.adapter.beginRefresh(TvSubtitleRefreshSource.Download)
        val freshRow = downloadedRow(51, 502, "/stream/s2/subtitles/downloaded/502.vtt")
        assertTrue(harness.adapter.applyRefresh(freshOwner, listOf(freshRow), null))

        assertEquals(afterReset.subtitleRefreshNonce + 1, harness.adapter.snapshot.subtitleRefreshNonce)
        assertEquals(
            "/stream/s2/subtitles/downloaded/502.vtt",
            harness.adapter.snapshot.subtitleTracks.single { it.downloadId == 502 }.url,
        )
        assertEquals(SubtitleIdentity.Off, harness.adapter.snapshot.committedIdentity)
        assertNull(harness.adapter.snapshot.pendingIdentity)
        assertNull(harness.adapter.snapshot.localMountIdentity)
        assertEquals(persistenceBefore, harness.persistence)
        assertTrue(harness.replanBodies.isEmpty())
    }

    @Test
    fun `a stop while a committed change waits for its mount lets the next load run`() = runTest {
        val harness = harness(
            replanResponse = { _, _ -> response(sidecarPlan("s1", FILE_ID, B_INDEX).asReplan("s2")) },
        )
        harness.start(sidecarA)
        harness.adapter.select(sidecarB)
        runCurrent()
        harness.awaitReplans(1)
        harness.awaitAdoptions(1)
        runCurrent()
        assertEquals(B_INDEX, (harness.adapter.snapshot.localMountIdentity as? SubtitleIdentity.ServerSidecar)?.serverIndex)

        // Use the TV screen's staged stop path for this case.
        assertTrue(
            harness.lifecycle.stopTerminalSessionIfCurrent(
                expectedSessionId = "s1",
                isCurrent = { true },
                endStaged = true,
            ),
        )
        harness.awaitStopped("s1")
        harness.screen = STOP_SCREEN

        // The load behind Retry or Switch to Automatic asks first.
        assertTrue(harness.adapter.invalidateAndAwaitSettlement())

        harness.assertNothingPending()
        assertEquals(sidecarA, harness.adapter.snapshot.committedIdentity)
        assertEquals(listOf("s1" to false), harness.rollbacks)
        assertEquals(STOP_SCREEN, harness.screen)
        assertTrue(harness.persistence.isEmpty())
        assertTrue(harness.adapter.invalidateAndAwaitSettlement())
        assertEquals(1, harness.replanBodies.size)
    }

    @Test
    fun `a stop that outlives the mount deadline settles without a restore on the stopped session`() = runTest {
        val harness = harness(
            replanResponse = { _, _ -> response(sidecarPlan("s1", FILE_ID, B_INDEX).asReplan("s2")) },
        )
        harness.start(sidecarA)
        harness.adapter.select(sidecarB)
        runCurrent()
        harness.awaitReplans(1)
        harness.awaitAdoptions(1)
        runCurrent()

        assertTrue(harness.lifecycle.stop(expectedSessionId = "s1"))
        harness.awaitStopped("s1")
        harness.screen = STOP_SCREEN
        advanceTimeBy(MOUNT_DEADLINE_MS)
        runCurrent()

        harness.assertNothingPending()
        assertEquals(sidecarA, harness.adapter.snapshot.committedIdentity)
        assertEquals(listOf("s1" to false), harness.rollbacks)
        assertEquals(STOP_SCREEN, harness.screen)
        // No compensating replan goes to the stopped session.
        assertEquals(1, harness.replanBodies.size)
        assertTrue(harness.adapter.invalidateAndAwaitSettlement())
    }

    @Test
    fun `a queued selection is not replayed on a session that stopped before settlement`() = runTest {
        val harness = harness(
            replanResponse = { _, _ -> response(sidecarPlan("s1", FILE_ID, B_INDEX).asReplan("s2")) },
        )
        harness.start(sidecarA)
        harness.adapter.select(sidecarB)
        harness.awaitAdoptions(1)
        assertTrue(harness.lifecycle.stop(expectedSessionId = "s1"))
        harness.screen = STOP_SCREEN

        // Another intent arrives while the adapter still awaits the old mount.
        harness.adapter.select(SubtitleIdentity.Off)
        runCurrent()

        harness.assertNothingPending()
        assertEquals(sidecarA, harness.adapter.snapshot.committedIdentity)
        assertEquals(STOP_SCREEN, harness.screen)
        assertEquals(1, harness.replanBodies.size)
        assertTrue(harness.persistence.isEmpty())
        assertTrue(harness.adapter.invalidateAndAwaitSettlement())
    }

    @Test
    fun `a stop after commit and before adoption cannot remount the ended session or block the next load`() = runTest {
        val harness = harness(
            replanResponse = { _, _ -> response(sidecarPlan("s1", FILE_ID, B_INDEX).asReplan("s2")) },
        )
        harness.start(sidecarA)
        // The manager has committed the new plan for s1, but the lifecycle
        // still owns the old plan. Stop before the lifecycle checks ownership.
        val stopped = CompletableDeferred<Boolean>()
        harness.beforeAdoption = {
            val current = harness.lifecycle.stopTerminalSessionIfCurrent(
                expectedSessionId = "s1",
                isCurrent = { true },
                endStaged = true,
            )
            harness.screen = STOP_SCREEN
            stopped.complete(current)
        }
        harness.adapter.select(sidecarB)
        harness.awaitReplans(1)
        assertTrue(stopped.await())
        runCurrent()

        assertFalse(harness.manager.holdsVideoSession("s1"))
        assertFalse(harness.lifecycle.holdsSession("s1"))
        assertEquals(STOP_SCREEN, harness.screen)
        assertEquals(listOf("s1" to false), harness.rollbacks)
        harness.assertNothingPending()
        assertEquals(sidecarA, harness.adapter.snapshot.committedIdentity)
        assertTrue(harness.adapter.invalidateAndAwaitSettlement())
        assertTrue(harness.adapter.invalidateAndAwaitSettlement())
        assertEquals(mapOf("s1" to 1), harness.stopCounts())
        assertEquals(1, harness.replanBodies.size)
        assertTrue(harness.persistence.isEmpty())
    }

    @Test
    fun `a replacement still held when its rollback fails keeps the settlement failing`() = runTest {
        val harness = harness(
            replanResponse = { _, _ -> response(sidecarPlan("s1", FILE_ID, B_INDEX).asReplan("s2")) },
        )
        harness.start(sidecarA)
        harness.adapter.select(sidecarB)
        runCurrent()
        harness.awaitReplans(1)
        harness.awaitAdoptions(1)
        runCurrent()
        // The manager settles its half alone and still plays s1, so there is
        // no publication left to roll back and the lifecycle keeps its own.
        assertTrue(harness.manager.confirmVideoSessionPublication("s1"))

        assertFalse(harness.adapter.invalidateAndAwaitSettlement())

        assertTrue(harness.adapter.hasActiveTransaction)
        assertEquals(TvSubtitleFailure.RollbackFailed.english, harness.adapter.snapshot.failureMessage)
        assertTrue(harness.rollbacks.isEmpty())
        assertEquals("s1", harness.screen.sessionId)
        harness.assertActiveSession("s1")
        assertTrue(harness.lifecycle.holdsSession("s1"))
    }

    /** The pair an Auto picked in the player sends with a saved 2 Mbps cap. */
    private suspend fun savedAutoPair(preference: String?): PlaybackQualityPair? =
        PlaybackQualityPair(PLAYBACK_QUALITY_AUTO, 2_000)
            .takeIf { videoQualityPreference(preference) == PLAYBACK_QUALITY_AUTO }

    private fun TestScope.harness(
        replanResponse: suspend (Int, JsonObject) -> PlaybackDecisionResponseV3,
        committedSessionCleanupScope: CoroutineScope = backgroundScope,
        committedSessionCleanupScheduler: TestCoroutineScheduler = testScheduler,
        inPlayerQuality: suspend (String?) -> PlaybackQualityPair? = { null },
        startPlan: PlaybackPlanV3? = null,
        canSwitchInPlace: (SubtitleIdentity, SubtitleIdentity) -> Boolean = { _, _ -> false },
    ): Harness = Harness(
        scope = backgroundScope,
        transactionScheduler = testScheduler,
        committedSessionCleanupScope = committedSessionCleanupScope,
        committedSessionCleanupScheduler = committedSessionCleanupScheduler,
        replanResponse = replanResponse,
        inPlayerQuality = inPlayerQuality,
        startPlan = startPlan,
        canSwitchInPlace = canSwitchInPlace,
    )

    private class Harness(
        private val scope: CoroutineScope,
        private val transactionScheduler: TestCoroutineScheduler,
        committedSessionCleanupScope: CoroutineScope,
        private val committedSessionCleanupScheduler: TestCoroutineScheduler,
        private val replanResponse: suspend (Int, JsonObject) -> PlaybackDecisionResponseV3,
        private val inPlayerQuality: suspend (String?) -> PlaybackQualityPair?,
        private val startPlan: PlaybackPlanV3? = null,
        private val canSwitchInPlace: (SubtitleIdentity, SubtitleIdentity) -> Boolean = { _, _ -> false },
    ) {
        /** The playback fields the TV screen shows, as its adoption and rollback write them. */
        data class Screen(val sessionId: String?, val streamUrl: String?, val error: String?)

        var screen = Screen(sessionId = "s1", streamUrl = "/api/v2/stream/s1/master.m3u8", error = null)
        var beforeAdoption: suspend () -> Unit = {}
        private val unpublishedScreens = mutableMapOf<String, Screen>()

        /** Each rollback the adapter asked of the screen: the session and whether to restore it. */
        val rollbacks: MutableList<Pair<String, Boolean>> = Collections.synchronizedList(mutableListOf())

        /** Whether each adopted candidate was marked to keep the playing transport. */
        val adoptedInPlace: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
        val stoppedSessions: MutableList<String> =
            Collections.synchronizedList(mutableListOf())
        val replanBodies: MutableList<JsonObject> =
            Collections.synchronizedList(mutableListOf())
        val startBodies: MutableList<JsonObject> =
            Collections.synchronizedList(mutableListOf())
        val replanBaseSessions: MutableList<String> =
            Collections.synchronizedList(mutableListOf())
        val persistence: MutableList<Pair<CommittedSubtitle, TvSubtitlePlaybackContext>> =
            Collections.synchronizedList(mutableListOf())
        private val adoptedPlaybackRows: MutableMap<String, List<PlayerSubtitleInfo>> =
            Collections.synchronizedMap(mutableMapOf())
        private var mountedSubtitleIdentity: SubtitleIdentity? = null
        val media3Selections = mutableListOf<MountedSelection>()
        private val adoptions = AtomicInteger()

        private val replanEvents = Channel<Unit>(Channel.UNLIMITED)
        private val persistenceEvents = Channel<Unit>(Channel.UNLIMITED)
        private val startIndex = AtomicInteger()
        private val replanIndex = AtomicInteger()
        private val remount = SubtitleRemountReselection()
        private var mountGeneration = 0L
        private val client = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                var status = HttpStatusCode.OK
                val payload = when {
                    path == "/api/v2/playback/capabilities" -> {
                        return@MockEngine respond(
                            """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1"],"deliveries":["server_remux_hls"]}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                    path == "/api/v2/account/me" -> {
                        return@MockEngine respond(
                            """{"id":"account-1","username":"test","email":"","role":"user"}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                    path == "/api/v2/playback/route-events" -> {
                        val sent = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        return@MockEngine respond(
                            """{"event_id":${sent["event_id"]},"outcome":"accepted"}""",
                            HttpStatusCode.Accepted,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                    path == "/api/v2/playback/start" -> {
                        status = HttpStatusCode.Created
                        val body = SiloJson.parseToJsonElement(
                            request.body.toByteArray().decodeToString(),
                        ).jsonObject
                        startBodies += body
                        when (startIndex.getAndIncrement()) {
                            0 -> if (startPlan != null) {
                                response(startPlan)
                            } else if (
                                (body["subtitle_track_index"]?.jsonPrimitive?.intOrNull ?: -1) == -1
                            ) {
                                response(basePlan("s1", FILE_ID, audioIndex = 0))
                            } else {
                                response(sidecarPlan("s1", FILE_ID, A_INDEX))
                            }
                            1 -> response(basePlan("s2", 84, audioIndex = 0))
                            else -> error("Unexpected playback start")
                        }
                    }
                    path.endsWith("/replan") -> {
                        replanBaseSessions += path
                            .substringBeforeLast("/replan")
                            .substringAfterLast('/')
                        val body = SiloJson.parseToJsonElement(
                            request.body.toByteArray().decodeToString(),
                        ).jsonObject
                        replanBodies += body
                        replanEvents.send(Unit)
                        replanResponse(replanIndex.getAndIncrement(), body)
                    }
                    request.method == HttpMethod.Delete &&
                        path.startsWith("/api/v2/playback/") -> {
                        val sessionId = path.substringAfterLast('/')
                        stoppedSessions += sessionId
                        val sent = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        return@MockEngine respond(
                            """{"stop_id":${sent["stop_id"]},"outcome":"stopped"}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                    else -> null
                }
                respond(
                    content = payload?.let(::wireDecision) ?: "{}",
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        private val sequenced = SequencedPlayback(
            PlaybackV2Api(client, ApiV2Gate.Unrestricted), IntegrationTokenManager, IntegrationTokenManager, IntegrationPlaybackJournal(),
        ) { java.util.UUID.randomUUID().toString() }
        val manager = PlaybackSessionManager(
            playbackRepository = PlaybackRepository(sequenced),
            tokenManager = IntegrationTokenManager,
            committedSessionCleanupScope = committedSessionCleanupScope,
        )
        val lifecycle = PlaybackSessionLifecycle(
            sessionManager = manager,
            healthApi = IntegrationHealthApi(),
            personalDataRepository = IntegrationPersonalDataRepository(),
            scope = scope,
        )
        lateinit var adapter: TvSubtitleTransactionAdapter
            private set

        suspend fun start(
            committedIdentity: SubtitleIdentity,
            subtitleTracks: List<PlayerSubtitleInfo> = emptyList(),
            audioTracks: List<AudioTrack> = listOf(AudioTrack(index = 0)),
        ) {
            val initialSubtitleIndex = committedIdentity.serverTrackIndex()
            val startResult = manager.startVideoSessionV3(
                        fileId = FILE_ID,
                        profileId = PROFILE_ID,
                        capabilities = capabilities,
                        clientPlaybackContext = playbackContext,
                        audioTrackIndex = 0,
                        subtitleTrackIndex = initialSubtitleIndex,
                        qualityPreference = "original",
                        startPosition = 42.0,
                        subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
                    )
            val success = assertIs<ApiResult.Success<VideoSessionStartV3>>(
                startResult,
                (startResult as? ApiResult.NetworkError)?.exception?.stackTraceToString(),
            )
            val ready = assertIs<VideoSessionStartV3.Ready>(
                success.data,
            )
            if (committedIdentity is SubtitleIdentity.Downloaded) {
                assertEquals(PlaybackSubtitleModeV3.OFF, ready.plan.subtitle.mode)
                assertNull(ready.plan.subtitle.artifact)
                assertNull(ready.plan.selectedTracks.subtitle)
                assertTrue(ready.session.subtitleUrls.isNullOrEmpty())
            }
            lifecycle.adoptActiveSession(
                params = startParams(
                    contentId = CONTENT_ID,
                    fileId = FILE_ID,
                    audioTrackIndex = 0,
                    subtitleTrackIndex = initialSubtitleIndex,
                ),
                session = ready.session,
                manageProgress = false,
            )
            mountedSubtitleIdentity = committedIdentity
            adapter = TvSubtitleTransactionAdapter(
                scope = scope,
                stagedPort = PlaybackSessionManagerTvSubtitleStagedReplanPort(manager, lifecycle, inPlayerQuality),
                persistencePort = object : TvSubtitlePersistencePort {
                    override suspend fun persist(
                        committed: CommittedSubtitle,
                        context: TvSubtitlePlaybackContext,
                    ): Boolean {
                        persistence += committed to context
                        persistenceEvents.send(Unit)
                        return true
                    }
                },
                durablePersistenceScope = scope,
                settlementScope = scope,
                isLocallyMountable = { identity ->
                    identity == mountedSubtitleIdentity ||
                        canSwitchInPlace(mountedSubtitleIdentity ?: SubtitleIdentity.Off, identity)
                },
                canSwitchInPlace = canSwitchInPlace,
                onCommittedPlayback = { adoption ->
                    val candidate = requireNotNull(adoption.playback.ready)
                    adoptedInPlace += candidate.inPlace
                    beforeAdoption()
                    val adopted = lifecycle.adoptActiveSessionIfCurrent(
                        params = startParams(
                            contentId = CONTENT_ID,
                            fileId = candidate.session.mediaFileId,
                            audioTrackIndex = adoption.committed.audioTrackIndex,
                            subtitleTrackIndex = adoption.committed.identity.serverTrackIndex(),
                        ),
                        session = candidate.session,
                        manageProgress = false,
                        deferPublication = true,
                        isCurrent = adoption::isCurrent,
                    )
                    if (adopted && adoption.isCurrent()) {
                        adoptedPlaybackRows[candidate.session.sessionId] =
                            adoption.playback.subtitleTracks
                        mountedSubtitleIdentity = adoption.committed.identity
                        unpublishedScreens[candidate.session.sessionId] = screen
                        screen = Screen(candidate.session.sessionId, candidate.plan.stream.url, error = null)
                        adoptions.incrementAndGet()
                        TvSubtitleAdoptionResult.Adopted
                    } else {
                        TvSubtitleAdoptionResult.Superseded
                    }
                },
                onCommittedPlaybackConfirmed = { playback ->
                    unpublishedScreens.remove(playback.sessionId)
                    true
                },
                onCommittedPlaybackRollback = { playback, restoreUi ->
                    rollbacks += playback.sessionId to restoreUi
                    val predecessor = unpublishedScreens.remove(playback.sessionId)
                    if (restoreUi && predecessor != null) screen = predecessor
                    true
                },
            )
            adapter.resetContent(
                context = context(
                    subtitleTracks = subtitleTracks,
                    audioTracks = audioTracks,
                ),
                committedIdentity = committedIdentity,
            )
        }

        suspend fun replaceContent(
            contentId: String,
            mediaFileId: Int,
            versionId: String,
            subtitleTracks: List<PlayerSubtitleInfo>,
        ): TvSubtitlePlaybackContext {
            val ready = assertIs<VideoSessionStartV3.Ready>(
                assertIs<ApiResult.Success<VideoSessionStartV3>>(
                    manager.startVideoSessionV3(
                        fileId = mediaFileId,
                        profileId = PROFILE_ID,
                        capabilities = capabilities,
                        clientPlaybackContext = playbackContext,
                        audioTrackIndex = 0,
                        subtitleTrackIndex = -1,
                        qualityPreference = "original",
                        startPosition = 0.0,
                        subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
                    ),
                ).data,
            )
            lifecycle.adoptActiveSession(
                params = startParams(
                    contentId = contentId,
                    fileId = mediaFileId,
                    audioTrackIndex = 0,
                    subtitleTrackIndex = -1,
                ),
                session = ready.session,
                manageProgress = false,
            )
            assertIs<ApiResult.Success<Unit>>(manager.stopSession("s1"))
            return context(
                contentId = contentId,
                mediaFileId = mediaFileId,
                versionId = versionId,
                sessionId = ready.session.sessionId,
                subtitleTracks = subtitleTracks,
            )
        }

        fun context(
            contentId: String = CONTENT_ID,
            mediaFileId: Int = FILE_ID,
            versionId: String = "version-$FILE_ID",
            sessionId: String = "s1",
            subtitleTracks: List<PlayerSubtitleInfo> = emptyList(),
            audioTracks: List<AudioTrack> = listOf(AudioTrack(index = 0)),
        ): TvSubtitlePlaybackContext = TvSubtitlePlaybackContext(
            contentId = contentId,
            mediaFileId = mediaFileId,
            versionId = versionId,
            sessionId = sessionId,
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            qualityPreference = "original",
            subtitleTracks = subtitleTracks,
            audioTracks = audioTracks,
            outputRouteGeneration = OUTPUT_GENERATION,
            capabilities = capabilities,
            clientPlaybackContext = playbackContext,
            writeScope = tvTestPlaybackWriteScope,
        )

        fun mountPending(
            expectedSessionId: String,
            tracks: List<PlayerTrackEntry>,
        ) {
            assertActiveSession(expectedSessionId)
            val identity = requireNotNull(adapter.snapshot.localMountIdentity)
            mountGeneration += 1
            remount.arm(identity, mountGeneration)
            val event = assertIs<TvSubtitleRemountEvent.Select>(
                remount.consume(
                    subtitleTracks = tracks,
                    snapshotKey = "mount-$mountGeneration",
                    settled = true,
                ),
            )
            media3Selections += MountedSelection(expectedSessionId, event.trackIndex)
            adapter.reportMountedSelection(
                identity = event.owner.identity,
                selected = true,
                snapshotKey = "mount-$mountGeneration",
                settled = true,
            )
        }

        fun sidecarMountedTrack(
            expectedSessionId: String,
            serverIndex: Int,
            playerIndex: Int,
        ): PlayerTrackEntry {
            val row = mountedRow(expectedSessionId) {
                it.index == serverIndex &&
                    it.serverTrackId == "file:$FILE_ID:subtitle:$serverIndex" &&
                    it.serverDelivery == SUBTITLE_DELIVERY_SIDECAR
            }
            assertEquals("/api/v2/stream/$expectedSessionId/subtitles/$serverIndex.vtt", row.url)
            val artifactTrackId = subtitleArtifactTrackId(row.index)
            assertEquals(subtitleArtifactTrackId(serverIndex), artifactTrackId)
            return media3Track(
                index = playerIndex,
                trackId = artifactTrackId,
                label = row.label ?: error("Adopted sidecar row omitted its label"),
            )
        }

        fun downloadedMountedTrack(
            expectedSessionId: String,
            downloadId: Int,
            playerIndex: Int,
        ): PlayerTrackEntry {
            val row = mountedRow(expectedSessionId) { it.downloadId == downloadId }
            assertEquals("/api/v2/stream/$expectedSessionId/subtitles/$downloadId.vtt", row.url)
            val artifactTrackId = downloadedSubtitleArtifactTrackId(
                requireNotNull(row.downloadId),
            )
            assertEquals(downloadedSubtitleArtifactTrackId(downloadId), artifactTrackId)
            return media3Track(
                index = playerIndex,
                trackId = artifactTrackId,
                label = row.label ?: error("Downloaded row omitted its label"),
            )
        }

        private fun mountedRow(
            expectedSessionId: String,
            predicate: (PlayerSubtitleInfo) -> Boolean,
        ): PlayerSubtitleInfo {
            assertActiveSession(expectedSessionId)
            val snapshotRow = adapter.snapshot.subtitleTracks.single(predicate)
            adoptedPlaybackRows[expectedSessionId]?.let { adoptedRows ->
                assertEquals(snapshotRow, adoptedRows.single(predicate))
            }
            return snapshotRow
        }

        suspend fun awaitStopped(sessionId: String) {
            if (sessionId in stoppedSessions) return
            awaitHarnessCondition(
                transactionScheduler = transactionScheduler,
                cleanupScheduler = committedSessionCleanupScheduler,
                timeoutMillis = EVENT_TIMEOUT_MS,
                condition = { sessionId in stoppedSessions },
            )
        }

        suspend fun awaitReplans(count: Int) {
            while (replanBodies.size < count) {
                withContext(Dispatchers.Default) {
                    withTimeout(AWAIT_POLL_TIMEOUT_MS) { replanEvents.receive() }
                }
            }
        }

        /** A v2 replan is adopted in place, so adoption is counted rather than keyed by session. */
        suspend fun awaitAdoptions(count: Int) {
            awaitHarnessCondition(
                transactionScheduler = transactionScheduler,
                cleanupScheduler = transactionScheduler,
                timeoutMillis = EVENT_TIMEOUT_MS,
                condition = { adoptions.get() >= count },
            )
        }

        suspend fun awaitPersistence(count: Int) {
            while (persistence.size < count) {
                withContext(Dispatchers.Default) {
                    withTimeout(AWAIT_POLL_TIMEOUT_MS) { persistenceEvents.receive() }
                }
            }
        }

        fun assertNothingPending() {
            val snapshot = adapter.snapshot
            assertFalse(adapter.hasActiveTransaction)
            assertNull(snapshot.pendingIdentity)
            assertNull(snapshot.localMountIdentity)
            assertNull(snapshot.failureMessage)
        }

        fun stopCounts(): Map<String, Int> =
            stoppedSessions.groupingBy { it }.eachCount()

        fun assertActiveSession(expectedSessionId: String) {
            assertEquals(expectedSessionId, manager.activeSessionIdForTest())
            assertEquals(expectedSessionId, lifecycle.activeSessionId())
        }

        suspend fun assertNoOrphans() {
            awaitHarnessCondition(
                transactionScheduler = transactionScheduler,
                cleanupScheduler = committedSessionCleanupScheduler,
                timeoutMillis = EVENT_TIMEOUT_MS,
                condition = { manager.orphanedSessionIdsForTest().isEmpty() },
            )
            assertEquals(emptySet(), manager.orphanedSessionIdsForTest())
        }

        data class MountedSelection(
            val sessionId: String,
            val trackIndex: Int,
        )
    }

    private companion object {
        // Publication cleanup, orphan drainage, replan, adoption, and
        // persistence are all owned by this harness's structured scope. Keep a
        // short deadlock backstop: hosted scheduling must not require a wider
        // wall-clock allowance.
        const val EVENT_TIMEOUT_MS = 5_000L

        /** Past the adapter's mount deadline once tracks are there. */
        const val MOUNT_DEADLINE_MS = 5_001L

        val STOP_SCREEN = Harness.Screen(sessionId = null, streamUrl = null, error = "Playback is unavailable right now.")

        const val CONTENT_ID = "content-1"
        const val FILE_ID = 42
        const val PROFILE_ID = "profile-1"
        const val A_INDEX = 3
        const val B_INDEX = 4
        const val DOWNLOAD_ID = 312
        const val OUTPUT_GENERATION = 7L
        const val OUTPUT_CONTEXT_ID = "7"

        val sidecarA = SubtitleIdentity.ServerSidecar(A_INDEX)
        val sidecarB = SubtitleIdentity.ServerSidecar(
            B_INDEX,
            SubtitleMediaIdentity(label = "English", language = "en", codecFamily = "webvtt"),
        )
        val capabilities = ClientCodecCapabilities(
            codecsVideo = listOf("hevc"),
            codecsAudio = listOf("eac3"),
            containers = listOf("mkv"),
        )
        val playbackContext = ClientPlaybackContext(
            formFactor = "tv",
            appVersion = "integration-test",
            output = PlaybackOutputContext(outputContextId = OUTPUT_CONTEXT_ID),
        )

        fun startParams(
            contentId: String,
            fileId: Int,
            audioTrackIndex: Int?,
            subtitleTrackIndex: Int?,
        ) = StartParams(
            contentId = contentId,
            fileId = fileId,
            capabilities = capabilities,
            audioTrackIndex = audioTrackIndex,
            subtitleTrackIndex = subtitleTrackIndex,
            qualityPreference = "original",
            startPosition = 42.0,
            clientPlaybackContext = playbackContext,
        )

        fun response(plan: PlaybackPlanV3) = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = listOf(
                PLAYBACK_PLAN_V3_FEATURE,
                NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE,
                SEQUENCED_PROGRESS_FEATURE,
            ),
            outcome = PlaybackDecisionOutcome.PLAYABLE,
            sessionId = plan.sessionId,
            playbackPlan = plan,
        )

        /** A replacement plan for the same session carries its own plan identity. */
        fun PlaybackPlanV3.asReplan(key: String) = copy(planId = "plan-$key", planAttemptKey = "v3:test:$key")

        fun basePlan(
            sessionId: String,
            fileId: Int,
            audioIndex: Int,
        ) = PlaybackPlanV3(
            planId = "plan-$sessionId",
            planAttemptKey = "v3:test:$sessionId",
            sessionId = sessionId,
            delivery = PlaybackDelivery.SERVER_REMUX_HLS,
            stream = PlaybackStreamV3(
                url = "/api/v2/stream/$sessionId/master.m3u8",
                protocol = PlaybackStreamProtocol.HLS,
                container = "mpegts",
                mimeType = "application/x-mpegURL",
            ),
            selectedTracks = SelectedPlaybackTracksV3(
                audio = PlaybackTrackIdentityV3("file:$fileId:audio:$audioIndex", audioIndex),
            ),
            effectiveRecipe = PlaybackEffectiveRecipeV3(
                videoCodec = "hevc",
                audioCodec = "eac3",
            ),
            decisionReason = "integration-test",
            requestedMediaFileId = fileId,
            effectiveMediaFileId = fileId,
        )

        fun sidecarPlan(
            sessionId: String,
            fileId: Int,
            subtitleIndex: Int,
        ) = basePlan(sessionId, fileId, audioIndex = 0).copy(
            selectedTracks = SelectedPlaybackTracksV3(
                audio = PlaybackTrackIdentityV3("file:$fileId:audio:0", 0),
                subtitle = PlaybackTrackIdentityV3(
                    "file:$fileId:subtitle:$subtitleIndex",
                    subtitleIndex,
                ),
            ),
            subtitle = PlaybackSubtitleDecisionV3(
                mode = PlaybackSubtitleModeV3.CONVERT,
                trackId = "file:$fileId:subtitle:$subtitleIndex",
                artifact = PlaybackSubtitleArtifactV3(
                    url = "/api/v2/stream/$sessionId/subtitles/$subtitleIndex.vtt",
                    mimeType = "text/vtt",
                    format = "webvtt",
                ),
                inventory = subtitleInventory(
                    sessionId = sessionId,
                    fileId = fileId,
                    lastIndex = subtitleIndex,
                ),
            ),
        )

        /** An HLS plan that lists embedded tracks 0..4 as renditions and selects [subtitleIndex]. */
        fun everyTrackRenditionPlan(
            sessionId: String,
            fileId: Int,
            subtitleIndex: Int,
        ) = basePlan(sessionId, fileId, audioIndex = 0).copy(
            selectedTracks = SelectedPlaybackTracksV3(
                audio = PlaybackTrackIdentityV3("file:$fileId:audio:0", 0),
                subtitle = PlaybackTrackIdentityV3("file:$fileId:subtitle:$subtitleIndex", subtitleIndex),
            ),
            subtitle = PlaybackSubtitleDecisionV3(
                mode = PlaybackSubtitleModeV3.RENDER,
                trackId = "file:$fileId:subtitle:$subtitleIndex",
                hlsRendition = PlaybackSubtitleHlsRenditionV3(
                    groupId = "subs",
                    name = "Subtitle $subtitleIndex",
                    format = "vtt",
                    mimeType = "text/vtt",
                    index = subtitleIndex + 1,
                ),
                inventory = (0..4).map { index ->
                    PlaybackSubtitleInventoryItemV3(
                        trackId = "file:$fileId:subtitle:$index",
                        combinedIndex = index,
                        source = "embedded",
                        codec = "subrip",
                        language = "en",
                        label = "Subtitle $index",
                        delivery = SUBTITLE_DELIVERY_SIDECAR,
                        url = "/api/v2/stream/$sessionId/subtitles/$index.vtt",
                        streamIndex = index + 2,
                        containerTrackId = "${index + 3}",
                        hlsRendition = PlaybackSubtitleInventoryHlsRenditionV3("subs", "Subtitle $index", index + 1),
                    )
                },
            ),
        )

        fun burnInPlan(
            sessionId: String,
            fileId: Int,
            subtitleIndex: Int,
        ) = basePlan(sessionId, fileId, audioIndex = 0).copy(
            selectedTracks = SelectedPlaybackTracksV3(
                audio = PlaybackTrackIdentityV3("file:$fileId:audio:0", 0),
                subtitle = PlaybackTrackIdentityV3(
                    "file:$fileId:subtitle:$subtitleIndex",
                    subtitleIndex,
                ),
            ),
            subtitle = PlaybackSubtitleDecisionV3(
                mode = PlaybackSubtitleModeV3.BURN_IN,
                trackId = "file:$fileId:subtitle:$subtitleIndex",
                inventory = subtitleInventory(
                    sessionId = sessionId,
                    fileId = fileId,
                    lastIndex = subtitleIndex,
                    burnInIndex = subtitleIndex,
                ),
            ),
        )

        private fun subtitleInventory(
            sessionId: String,
            fileId: Int,
            lastIndex: Int,
            burnInIndex: Int? = null,
        ): List<PlaybackSubtitleInventoryItemV3> = (0..lastIndex).map { index ->
            val burnIn = index == burnInIndex
            PlaybackSubtitleInventoryItemV3(
                trackId = "file:$fileId:subtitle:$index",
                combinedIndex = index,
                source = "external",
                codec = if (burnIn) "pgs" else "webvtt",
                language = "en",
                label = "Subtitle $index",
                delivery = if (burnIn) {
                    SUBTITLE_DELIVERY_BURN_IN_ONLY
                } else {
                    SUBTITLE_DELIVERY_SIDECAR
                },
                url = if (burnIn) null else "/api/v2/stream/$sessionId/subtitles/$index.vtt",
            )
        }

        /**
         * Output identity is nested under the playback context in the neutral
         * contract: there is no top-level output field on either request.
         */
        fun assertOutputContext(body: JsonObject) {
            assertEquals(
                OUTPUT_CONTEXT_ID,
                body.getValue("client_playback_context").jsonObject
                    .getValue("output").jsonObject
                    .getValue("output_context_id").jsonPrimitive.content,
            )
        }

        fun assertReplan(body: JsonObject, audioIndex: Int, subtitleIndex: Int) {
            val selected = body.getValue("selected_tracks").jsonObject
            assertEquals(audioIndex, selected.getValue("audio").jsonObject.getValue("index").jsonPrimitive.int)
            if (subtitleIndex < 0) {
                assertTrue(selected["subtitle"] == null || selected["subtitle"].toString() == "null")
            } else {
                assertEquals(
                    subtitleIndex,
                    selected.getValue("subtitle").jsonObject.getValue("index").jsonPrimitive.int,
                )
            }
            assertOutputContext(body)
        }

        fun assertStart(body: JsonObject, audioIndex: Int, subtitleIndex: Int) {
            assertEquals(audioIndex, body.getValue("audio_track_index").jsonPrimitive.int)
            assertEquals(
                subtitleIndex,
                body["subtitle_track_index"]?.jsonPrimitive?.intOrNull ?: -1,
            )
            assertOutputContext(body)
        }

        fun downloadedIdentity(downloadId: Int) = SubtitleIdentity.Downloaded(
            downloadId = downloadId,
            media = SubtitleMediaIdentity(
                trackId = downloadedSubtitleArtifactTrackId(downloadId),
                label = "English",
                language = "en",
                codecFamily = "webvtt",
                forced = false,
                hearingImpaired = false,
            ),
        )

        fun downloadedRow(index: Int, downloadId: Int, url: String) = PlayerSubtitleInfo(
            index = index,
            language = "en",
            codec = "webvtt",
            label = "English",
            source = "downloaded",
            forced = false,
            url = url,
            downloadId = downloadId,
        )

        fun media3Track(index: Int, trackId: String, label: String) = PlayerTrackEntry(
            index = index,
            trackId = trackId,
            label = label,
            displayLabel = label,
            language = "en",
            codecOrMime = "text/vtt",
            isSelected = false,
        )
    }
}

private fun PlaybackSessionLifecycle.activeSessionId(): String? =
    (state.value as? SessionState.Active)?.session?.sessionId

private fun SubtitleIdentity.serverTrackIndex(): Int = when (this) {
    SubtitleIdentity.Off -> -1
    is SubtitleIdentity.ServerSidecar -> serverIndex
    is SubtitleIdentity.ServerBurnIn -> serverIndex
    is SubtitleIdentity.Embedded -> serverIndex
    is SubtitleIdentity.Downloaded,
    is SubtitleIdentity.LocalMedia3,
    -> -1
}

private class IntegrationHealthApi : HealthApi(HttpClient()) {
    override suspend fun checkHealth(): ApiResult<HealthStatus> =
        ApiResult.Success(HealthStatus(status = "ok"))
}

private class IntegrationPersonalDataRepository : PersonalDataRepository(
    personalDataApi = PersonalDataApi(HttpClient()),
) {
    override suspend fun syncProgress(items: List<SyncProgressItem>): ApiResult<Unit> =
        ApiResult.Success(Unit)
}

/** v2 serves file identities as strings; the fixtures above build them as ints. */
private fun wireDecision(response: PlaybackDecisionResponseV3): String {
    fun wire(value: JsonElement, key: String = ""): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { (name, child) -> wire(child, name) })
        is JsonArray -> JsonArray(value.map { wire(it) })
        is JsonPrimitive -> if (key in setOf("requested_media_file_id", "effective_media_file_id", "media_file_id"))
            JsonPrimitive(value.content) else value
    }
    return wire(SiloJson.parseToJsonElement(SiloJson.encodeToString(response))).toString()
}

private class IntegrationPlaybackJournal : PlaybackJournalStore {
    var entries = emptyList<PlaybackJournalEntry>()
    override suspend fun read() = entries
    override suspend fun write(entries: List<PlaybackJournalEntry>) {
        this.entries = SiloJson.decodeFromString(SiloJson.encodeToString(entries))
    }
}

private object IntegrationTokenManager : TokenManager, DurableLoginAuthorityProvider {
    private val scope = AuthScopeSnapshot(
        "server-1", "profile-1", "https://example.invalid", "proof",
        identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1,
    )
    override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority("login-1", scope)
    override val sessionExpired: SharedFlow<Unit> = MutableSharedFlow()
    override suspend fun getAccessToken(): String? = null
    override suspend fun getRefreshToken(): String? = null
    override suspend fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long) {}
    override suspend fun clearTokens() {}
    override suspend fun invalidateSession() {}
    override suspend fun getProfileId(): String? = null
    override suspend fun setProfileId(profileId: String?) {}
    override suspend fun getProfileToken(): String? = null
    override suspend fun setProfileToken(token: String?) {}
    override suspend fun getServerUrl(): String = ""
    override suspend fun setServerUrl(url: String) {}
    override suspend fun getCurrentServerId(): String? = null
    override suspend fun switchActiveServer(serverId: String?) {}
    override suspend fun signOutCurrentServer() {}
    override suspend fun snapshotCurrentScope(): AuthScopeSnapshot = scope
}

/**
 * Wall-clock backstop for the awaits above.
 *
 * These wait on signals and spins whose progress depends on getting scheduled,
 * while the deadline counts real seconds regardless — so on a loaded CI runner
 * a merely-slow test failed as if it had raced. The deadline exists to turn a
 * hang into a failure, not to police latency.
 */
private const val AWAIT_POLL_TIMEOUT_MS = 30_000L
