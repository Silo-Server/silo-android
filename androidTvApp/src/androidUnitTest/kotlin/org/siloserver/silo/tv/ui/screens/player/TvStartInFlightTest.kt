package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.player.video.VideoPlayerUiState
import org.siloserver.silo.model.playback.PlayMethod

class TvStartInFlightTest {
    @Test
    fun `a newer load or an exit cancels the start the previous load is making`() = runTest {
        val starts = TvStartInFlight()
        val sent = mutableListOf<String>()
        val pathFound = CompletableDeferred<Unit>()
        val ownership = TvUnpublishedLoadSessionOwnership { error("No session was adopted") }
        suspend fun start(id: String) = starts.run(ownership::acquire) {
            if (id == "first") pathFound.await()
            sent += id
            VideoPlayerUiState.Loading(id)
        }
        val first = async {
            runCatching { start("first") }
        }
        runCurrent()

        starts.cancel()
        runCurrent()
        assertTrue(first.await().exceptionOrNull() is CancellationException, "the waiting start ends as cancelled")

        // The next start runs at once; the first one's wait ending later sends nothing.
        start("second")
        pathFound.complete(Unit)
        runCurrent()
        assertEquals(listOf("second"), sent)

        // Cancelling with nothing in flight is harmless.
        starts.cancel()
        assertEquals("third", start("third").contentId)
    }

    @Test
    fun `cancellation after start completes before await resumes rolls back Ready exactly once`() = runTest {
        val starts = TvStartInFlight()
        val rolledBack = mutableListOf<String>()
        val ownership = TvUnpublishedLoadSessionOwnership { rolledBack += it }
        val started = CompletableDeferred<Unit>()
        var published = false
        val load = launch {
            try {
                starts.run(ownership::acquire) {
                    // Queue the test's cancellation before the waiting load resumes.
                    started.complete(Unit)
                    VideoPlayerUiState.Ready(
                        contentId = "movie",
                        fileId = 1,
                        sessionId = "replacement",
                        streamUrl = "https://example.test/stream",
                        playMethod = PlayMethod.DIRECT,
                        title = "Movie",
                        subtitle = null,
                        artworkUrl = null,
                        startPositionSeconds = 0.0,
                    )
                }
                published = ownership.transferConfirmed("replacement")
            } finally {
                ownership.rollbackIfOwned()
            }
        }
        started.await()
        load.cancel()
        load.join()
        ownership.rollbackIfOwned()
        assertFalse(published)
        assertEquals(listOf("replacement"), rolledBack)
    }
}
