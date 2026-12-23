package org.siloserver.silo.common.player

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.repository.port.PlaybackWriteScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FinalPlaybackPositionWriterTest {
    private val scopeA = PlaybackWriteScope("server", "profile-a", null, 4L)
    private val scopeB = PlaybackWriteScope("server", "profile-b", null, 5L)

    @Test
    fun aFailedWriteIsRetriedInsteadOfDiscarded() = runTest {
        // The drain removes the batch from `pending` before writing, so a
        // swallowed failure lost the user's final position outright — and this
        // queue is the durable record that survives a server-side session reset.
        val written = mutableListOf<FinalPlaybackPosition>()
        var failuresLeft = 1
        val writer = FinalPlaybackPositionWriter(
            scope = backgroundScope,
            scopeProvider = { null },
            write = {
                if (failuresLeft > 0) {
                    failuresLeft--
                    error("room write failed")
                }
                written += it
            },
        )

        assertTrue(writer.submit(FinalPlaybackPosition(scopeA, "movie", 7, 42.0, 100.0)))
        runCurrent()
        assertEquals(emptyList(), written, "first attempt fails")

        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(1, written.size, "the position must be rewritten, not dropped")
        assertEquals(42.0, written.single().positionSeconds)
    }

    @Test
    fun aNewerSubmissionWinsOverARequeuedFailure() = runTest {
        val written = mutableListOf<FinalPlaybackPosition>()
        var failuresLeft = 1
        val writer = FinalPlaybackPositionWriter(
            scope = backgroundScope,
            scopeProvider = { null },
            write = {
                if (failuresLeft > 0) {
                    failuresLeft--
                    error("room write failed")
                }
                written += it
            },
        )

        assertTrue(writer.submit(FinalPlaybackPosition(scopeA, "movie", 7, 42.0, 100.0)))
        runCurrent()
        // The user kept watching while that write was failing.
        assertTrue(writer.submit(FinalPlaybackPosition(scopeA, "movie", 7, 90.0, 100.0)))
        advanceTimeBy(6_000)
        runCurrent()

        assertEquals(
            listOf(90.0),
            written.map { it.positionSeconds },
            "the retry must not resurrect a position older than the newest intent",
        )
    }

    @Test
    fun eachDownloadedRunKeepsItsOwnFinalPosition() = runTest {
        val written = mutableListOf<FinalPlaybackPosition>()
        val writer = FinalPlaybackPositionWriter(
            scope = backgroundScope,
            scopeProvider = { null },
            write = { written += it },
        )

        // A finished run, then a rewatch of the same file before the queue drains.
        writer.submit(FinalPlaybackPosition(scopeA, "movie", 7, 100.0, 100.0, runStartedAtMs = 1_000))
        writer.submit(FinalPlaybackPosition(scopeA, "movie", 7, 10.0, 100.0, runStartedAtMs = 2_000))
        runCurrent()

        assertEquals(listOf(1_000L to 100.0, 2_000L to 10.0), written.map { it.runStartedAtMs to it.positionSeconds })
    }

    @Test
    fun pendingSnapshotsFromDifferentProfilesNeverCoalesce() = runTest {
        val written = mutableListOf<FinalPlaybackPosition>()
        val writer = FinalPlaybackPositionWriter(
            scope = backgroundScope,
            scopeProvider = { null },
            write = { written += it },
        )

        writer.submit(FinalPlaybackPosition(scopeA, "movie", 7, 10.0, 100.0))
        writer.submit(FinalPlaybackPosition(scopeB, "movie", 7, 20.0, 100.0))
        runCurrent()

        assertEquals(listOf(scopeA, scopeB), written.map { it.scope })
    }
}
