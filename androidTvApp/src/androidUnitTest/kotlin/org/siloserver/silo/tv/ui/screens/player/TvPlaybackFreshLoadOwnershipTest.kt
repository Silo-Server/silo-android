package org.siloserver.silo.tv.ui.screens.player

import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.playback.encodeSubtitleIdentityPreference

class TvPlaybackFreshLoadOwnershipTest {
    @Test
    fun `a load published over an unpublished one inherits the last confirmed screen`() {
        val ownership = TvUnpublishedLoadUiOwnership<String, String>()

        ownership.register("session-b", state = "a", context = "context-a", predecessorSessionId = "session-a")
        ownership.register("session-c", state = "b", context = "context-b", predecessorSessionId = "session-b")

        assertEquals(
            "a",
            ownership.snapshotForRollback("session-c")?.state,
            "C must inherit authoritative A while unpublished B is rolling back.",
        )
    }

    @Test
    fun `confirmed Ready transfers ownership and cannot be rolled back by later cancellation`() =
        runTest {
            val ownership = TvUnpublishedLoadSessionOwnership {
                error("confirmed manager and lifecycle ownership must not be rolled back")
            }
            ownership.acquire("session-b")

            assertTrue(ownership.transferConfirmed("session-b"))
            ownership.rollbackIfOwned()

            assertFalse(ownership.transferConfirmed("session-b"))
        }

    @Test
    fun `fresh restore does not publish the server rows twice`() = runTest {
        // The hydrate lambda in TvPlayerViewModel calls mergeDownloadedSubtitles
        // with the server rows as `existing`, so it returns the FULL set, not
        // just the downloaded ones. Concatenating the retained rows onto that
        // duplicated every server row: 21 rows became 42, the sidecar builder
        // mounted each twice, and the picker listed every track twice.
        val registry = TvPlayerLoadOwnerRegistry()
        val owner = registry.begin("movie", 11, "original")
        val serverRows = listOf(
            sidecarRow(index = 0, label = "English"),
            sidecarRow(index = 1, label = "Forced"),
            sidecarRow(index = 2, label = "SDH"),
        )

        val result = resolveOwnedTvFreshSubtitleRestore(
            owner = owner,
            registry = registry,
            preference = null,
            catalogTracks = emptyList(),
            initialRows = serverRows,
            sessionId = "session-1",
            serverUrl = "https://silo.test",
            hydrateDownloadedRows = {
                // Exactly what the production lambda returns: existing + downloaded.
                ApiResult.Success(serverRows + downloadedRow(index = 3, downloadId = 91))
            },
        )

        val rows = requireNotNull(result).rows
        assertEquals(
            listOf(0, 1, 2, 3),
            rows.map { it.index },
            "every row must appear once, keyed by its combined index",
        )
        assertEquals(91, rows.single { it.index == 3 }.downloadId)
    }

    @Test
    fun `T21 stale hydration response cannot publish into a newer session`() = runTest {
        val registry = TvPlayerLoadOwnerRegistry()
        val oldOwner = registry.begin("movie", 11, "original")
        val hydration = CompletableDeferred<ApiResult<List<PlayerSubtitleInfo>>>()
        val stale = async {
            resolveOwnedTvFreshSubtitleRestore(
                owner = oldOwner,
                registry = registry,
                preference = encodeSubtitleIdentityPreference(SubtitleIdentity.Off),
                catalogTracks = emptyList(),
                initialRows = emptyList(),
                sessionId = "old-session",
                serverUrl = "https://silo.test",
                hydrateDownloadedRows = { hydration.await() },
            )
        }
        runCurrent()

        registry.begin("movie", 22, "720p")
        hydration.complete(ApiResult.Success(emptyList()))

        assertNull(stale.await())
    }

    @Test
    fun `T60 version switch stops a non cooperative stale Ready without publication`() = runTest {
        val registry = TvPlayerLoadOwnerRegistry()
        val oldOwner = registry.begin("movie", 11, "original")
        val starter = NonCooperativeReadyStarter()
        val published = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val oldLoad = launch {
            val sessionId = starter.start()
            registry.publishReadyIfOwned(
                owner = oldOwner,
                sessionId = sessionId,
                publish = { published += sessionId },
                stopStaleSession = { stopped += it },
            )
        }
        starter.awaitStarted()

        val newOwner = registry.begin("movie", 22, "720p")
        starter.complete("stale-session")
        runCurrent()

        assertTrue(registry.owns(newOwner))
        assertEquals(emptyList(), published)
        assertEquals(listOf("stale-session"), stopped)
        oldLoad.join()
    }

    private fun downloadedRow(index: Int, downloadId: Int) = PlayerSubtitleInfo(
        index = index,
        language = "en",
        codec = "vtt",
        label = "English",
        source = "downloaded",
        forced = false,
        url = "/subtitles/$downloadId.vtt",
        downloadId = downloadId,
        mediaTrackId = "silo-downloaded-subtitle:$downloadId",
    )

    private fun sidecarRow(index: Int, label: String) = PlayerSubtitleInfo(
        index = index,
        language = "en",
        codec = "srt",
        label = label,
        source = "server_artifact",
        forced = false,
        url = "/subtitles/$index.srt",
    )
}

private class NonCooperativeReadyStarter {
    private val started = CompletableDeferred<Unit>()
    private var continuation: Continuation<String>? = null

    suspend fun start(): String = suspendCoroutine { pending ->
        continuation = pending
        started.complete(Unit)
    }

    suspend fun awaitStarted() {
        started.await()
    }

    fun complete(sessionId: String) {
        requireNotNull(continuation).resume(sessionId)
    }
}
