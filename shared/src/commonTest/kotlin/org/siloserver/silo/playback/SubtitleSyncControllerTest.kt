package org.siloserver.silo.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.subtitles.SubtitleSyncCapability
import org.siloserver.silo.model.subtitles.SubtitleSyncJob
import org.siloserver.silo.model.subtitles.SubtitleSyncState
import org.siloserver.silo.model.subtitles.SubtitleTiming
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.SubtitleSyncSource
import kotlin.test.Test
import org.siloserver.silo.common.i18n.english
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SubtitleSyncControllerTest {
    private val sidecar = "external-" + "a".repeat(64)
    private val corrected = SubtitleTiming(offsetMs = -3_010)

    private class FakeSource : SubtitleSyncSource {
        val states = linkedMapOf<String, SubtitleSyncState>()
        /** When set, a start request waits for it before answering. */
        var startGate: CompletableDeferred<Unit>? = null
        /** When set, the next read takes its answer, then waits for it before returning. */
        var readGate: CompletableDeferred<Unit>? = null
        var jobs = 0

        override suspend fun syncCapability() =
            ApiResult.Success(SubtitleSyncCapability(state = "available", autoSync = true, external = true, allowed = true))
        override suspend fun listSync(mediaFileId: Int) = ApiResult.Success(states.values.toList())
        override suspend fun readSync(mediaFileId: Int, key: String): ApiResult<SubtitleSyncState> {
            val response = states[key]?.let { ApiResult.Success(it) } ?: ApiResult.Error(404, "not_found", "")
            readGate?.also { readGate = null }?.await()
            return response
        }
        override suspend fun startSync(mediaFileId: Int, key: String): ApiResult<SubtitleSyncState> {
            val job = SubtitleSyncJob(id = "j${++jobs}", status = SubtitleSyncJob.PENDING, trigger = "manual", phase = "queued", progress = 0.0)
            val response = states.getValue(key).copy(sync = job).also { states[key] = it }
            startGate?.await()
            return ApiResult.Success(response)
        }
        override suspend fun resetTiming(mediaFileId: Int, key: String): ApiResult<SubtitleSyncState> =
            ApiResult.Success(states.getValue(key).copy(timing = SubtitleTiming()).also { states[key] = it })

        fun finish(key: String, status: String, timing: SubtitleTiming = states.getValue(key).timing) {
            val state = states.getValue(key)
            states[key] = state.copy(timing = timing, sync = state.sync?.copy(status = status, phase = null, progress = null, result = timing))
        }
    }

    private fun sidecarState(timing: SubtitleTiming = SubtitleTiming()) =
        SubtitleSyncState(key = sidecar, mediaFileId = "1", source = "external", language = "en", format = "srt", label = "a.en.srt", timing = timing)

    private fun TestScope.controller(source: FakeSource, changes: MutableList<String>) =
        SubtitleSyncController(source, backgroundScope, onTimingChanged = { changes += it }, pollIntervalMs = 3_000, pollLimitMs = 9_000)

    @Test
    fun followsAStartedSyncByPollingAndReportsTheTimingChangeOnce() = runTest {
        val source = FakeSource().apply { states[sidecar] = sidecarState() }
        val changes = mutableListOf<String>()
        val sync = controller(source, changes)
        sync.bind(1, setOf(sidecar))
        runCurrent()

        sync.requestSync(sidecar)
        runCurrent()
        val entry = sync.state.value.entries.getValue(sidecar)
        assertEquals("j1", entry.watchedJobId)
        assertTrue(entry.inProgress)
        assertEquals(0, sync.state.value.timingActionsFor(sidecar)?.percent)
        assertFalse(sync.state.value.timingActionsFor(sidecar)!!.actionsEnabled)

        source.finish(sidecar, SubtitleSyncJob.SYNCED, corrected)
        advanceTimeBy(3_001)
        val done = sync.state.value.entries.getValue(sidecar)
        assertEquals(SubtitleSyncJob.SYNCED, done.state.sync?.status)
        assertEquals("Synced −3.0 s", done.statusLabel?.english())
        assertEquals(listOf(sidecar), changes)

        // The realtime event that follows reads the same timing: no second reload.
        sync.timingChanged(sidecar)
        runCurrent()
        assertEquals(listOf(sidecar), changes)

        // Reset brings the original timing back, and its cues reload.
        sync.resetTiming(sidecar)
        runCurrent()
        assertEquals(listOf(sidecar, sidecar), changes)
        assertEquals("Original timing", sync.state.value.entries.getValue(sidecar).statusLabel?.english())
    }

    @Test
    fun aStartResponseThatArrivesAfterTheRealtimeOutcomeDoesNotRewindIt() = runTest {
        val source = FakeSource().apply { states[sidecar] = sidecarState() }
        val changes = mutableListOf<String>()
        val sync = controller(source, changes)
        sync.bind(1, setOf(sidecar))
        runCurrent()

        source.startGate = CompletableDeferred()
        sync.requestSync(sidecar)
        runCurrent()
        // The job ran on cached speech: its outcome arrives before the POST answers.
        val finished = SubtitleSyncJob(id = "j1", status = SubtitleSyncJob.SYNCED, trigger = "manual", result = corrected)
        sync.syncUpdated(update(finished, corrected))
        assertEquals(listOf(sidecar), changes)

        source.startGate!!.complete(Unit)
        runCurrent()
        val entry = sync.state.value.entries.getValue(sidecar)
        assertEquals(SubtitleSyncJob.SYNCED, entry.state.sync?.status)
        assertEquals(corrected, entry.state.timing)
        assertEquals("j1", entry.watchedJobId)
        assertEquals(listOf(sidecar), changes, "no second reload for the stale response")
    }

    @Test
    fun aReadSentBeforeANewerOneDoesNotRestoreItsTiming() = runTest {
        val source = FakeSource().apply { states[sidecar] = sidecarState() }
        val changes = mutableListOf<String>()
        val sync = controller(source, changes)
        sync.bind(1, setOf(sidecar))
        runCurrent()

        // Timing set to +0.5 s elsewhere; that event's read answers slowly.
        source.states[sidecar] = sidecarState(SubtitleTiming(offsetMs = 500))
        val slowRead = CompletableDeferred<Unit>().also { source.readGate = it }
        sync.timingChanged(sidecar)
        runCurrent()
        // Then reset; this event's read answers first.
        source.states[sidecar] = sidecarState()
        sync.timingChanged(sidecar)
        runCurrent()

        slowRead.complete(Unit)
        runCurrent()
        assertEquals(SubtitleTiming(), sync.state.value.entries.getValue(sidecar).state.timing)
        assertEquals(emptyList(), changes, "the cues on screen already have the current timing")
    }

    private fun update(job: SubtitleSyncJob, timing: SubtitleTiming = SubtitleTiming()) =
        PlaybackSubtitleSyncUpdated(sessionId = "s", mediaFileId = 1, syncKey = sidecar, subtitleId = null, timing = timing, job = job)
}
