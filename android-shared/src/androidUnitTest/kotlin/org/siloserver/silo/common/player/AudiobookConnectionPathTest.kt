package org.siloserver.silo.common.player

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.StubPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.R
import org.siloserver.silo.common.player.AudiobookConnectionPath.Access
import org.siloserver.silo.common.settings.AccountPaths
import org.siloserver.silo.common.settings.CONNECTION_PATH_AUTOMATIC
import org.siloserver.silo.common.settings.CONNECTION_PATH_DIRECT_ONLY
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.server.ServerEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AudiobookConnectionPathTest {
    private val viewer = ServerEntry("server", "https://example.invalid", accountId = "listener", profileId = "reader")
    private val active = MutableStateFlow<ServerEntry?>(viewer)
    private val settings = AccountPaths()

    @Test
    fun coldStartWaitsForTheSavedPathEvenWithoutADirectClient() = runTest {
        val saved = CompletableDeferred<String>()
        val delayed = object : PlayerSettingsStore by settings {
            override fun connectionPathFlow(accountId: String) = flow { emit(saved.await()) }
        }
        val path = AudiobookConnectionPath(delayed, active, backgroundScope)
        val start = async { path.current() }
        runCurrent()
        assertFalse(start.isCompleted)
        saved.complete(CONNECTION_PATH_DIRECT_ONLY)
        assertEquals(Access.DIRECT_ONLY, start.await())
    }

    @Test
    fun changingThePathStopsOngoingAndPendingStreamsButLeavesDownloadsAlone() = runTest {
        val path = AudiobookConnectionPath(settings, active, backgroundScope)
        val changes = mutableListOf<Access>()
        backgroundScope.launch { path.changes.collect { changes += it } }
        val stream = AudiobookPlayerUiState(isLoading = false, streamUrl = "https://example.invalid/book", sessionId = "one")
        val crossingParts = stream.copy(sessionId = null)
        val download = stream.copy(sessionId = null, streamUrl = "content://local/book")
        assertFalse(stream.needsStreamStop(path.current(), hasOnlineTimeline = false))
        settings.setConnectionPath("listener", CONNECTION_PATH_DIRECT_ONLY)
        runCurrent()
        // The plan pending adoption has to read the setting again.
        assertEquals(Access.DIRECT_ONLY, path.current())
        assertTrue(stream.needsStreamStop(path.current(), hasOnlineTimeline = false))
        assertTrue(crossingParts.needsStreamStop(path.current(), hasOnlineTimeline = true))
        assertFalse(download.needsStreamStop(path.current(), hasOnlineTimeline = false))
        assertTrue(path.switchToAutomatic())
        runCurrent()
        assertEquals(listOf(Access.AUTOMATIC, Access.DIRECT_ONLY, Access.AUTOMATIC), changes)
        assertEquals(CONNECTION_PATH_AUTOMATIC, settings.values()["listener"])
    }

    @Test
    fun theSwitchWaitsForThePlayerToSeeTheWriteBeforeRetrying() = runTest {
        val observed = MutableStateFlow(CONNECTION_PATH_DIRECT_ONLY)
        val delayed = object : PlayerSettingsStore by settings {
            override fun connectionPathFlow(accountId: String) = observed
        }
        val path = AudiobookConnectionPath(delayed, active, backgroundScope)
        assertEquals(Access.DIRECT_ONLY, path.current())
        val switched = async { path.switchToAutomatic() }
        runCurrent()
        assertEquals(CONNECTION_PATH_AUTOMATIC, settings.values()["listener"])
        assertFalse(switched.isCompleted)
        observed.value = CONNECTION_PATH_AUTOMATIC
        assertTrue(switched.await())
        assertEquals(Access.AUTOMATIC, path.current())

        observed.value = CONNECTION_PATH_DIRECT_ONLY
        runCurrent()
        assertFalse(path.switchToAutomatic(), "a write that never takes effect times out")
    }

    @Test
    fun aStalePlayerCannotSwitchAnotherAccountOrProfileToAutomatic() = runTest {
        settings.setConnectionPath("listener", CONNECTION_PATH_DIRECT_ONLY)
        settings.setConnectionPath("other", CONNECTION_PATH_DIRECT_ONLY)
        val path = AudiobookConnectionPath(settings, active, backgroundScope)
        assertEquals(Access.DIRECT_ONLY, path.current())
        for (replacement in listOf(viewer.copy(profileId = "other"), viewer.copy(accountId = "other"), null)) {
            active.value = replacement
            assertFalse(path.switchToAutomatic())
            assertEquals(Access.VIEWER_CHANGED, path.current())
        }
        assertTrue(settings.values().values.all { it == CONNECTION_PATH_DIRECT_ONLY })
    }

    @Test
    fun aViewerSwitchDuringTheWriteCancelsTheRestart() = runTest {
        val store = object : PlayerSettingsStore by settings {
            override suspend fun setConnectionPath(accountId: String, value: String) {
                active.value = viewer.copy(accountId = "other")
                settings.setConnectionPath(accountId, value)
            }
        }
        settings.setConnectionPath("listener", CONNECTION_PATH_DIRECT_ONLY)
        val path = AudiobookConnectionPath(store, active, backgroundScope)
        assertEquals(Access.DIRECT_ONLY, path.current())
        assertFalse(path.switchToAutomatic())
        assertEquals(mapOf("listener" to CONNECTION_PATH_AUTOMATIC), settings.values())
    }

    @Test
    fun onlyAnActualDirectStopOffersToChangeTheSetting() {
        val playing = AudiobookPlayerUiState(
            isLoading = false, isPlaying = true, positionSeconds = 123.0,
            streamUrl = "https://example.invalid/book", sessionId = "one", selectedFileId = 42,
        )
        val stopped = playing.stopped(
            checkNotNull(Access.DIRECT_ONLY.stopMessage), sessionEndedByServer = false, stoppedForDirectOnly = true,
        )
        assertEquals(123.0, stopped.positionSeconds)
        assertEquals(42, stopped.selectedFileId)
        assertTrue(stopped.isPaused && !stopped.isPlaying)
        assertTrue(stopped.streamUrl == null && stopped.sessionId == null)
        assertTrue(stopped.offerSwitchToAutomatic)
        assertEquals(R.string.player_error_directUnavailable, stopped.errorRes)
        assertFalse(stopped.copy(stoppedForDirectOnly = false).offerSwitchToAutomatic)
        // Changing the setting manually leaves Play enabled, with the stop dismissed.
        val automatic = stopped.copy(error = Access.AUTOMATIC.stopMessage)
        assertFalse(automatic.offerSwitchToAutomatic)
        assertTrue(automatic.canRetryPlayback)
        assertFalse(automatic.copy(sessionEndedByServer = true).canRetryPlayback)
    }

    @UnstableApi
    @Test
    fun theSharedPlayerDropsTheStoppedBookAndNeverADifferentItem() {
        val calls = mutableListOf<String>()
        val player = object : ForwardingPlayer(StubPlayer()) {
            override fun getCurrentMediaItem() = MediaItem.Builder().setMediaId("book-2").build()
            override fun pause() { calls += "pause" }
            override fun stop() { calls += "stop" }
            override fun clearMediaItems() { calls += "clear" }
        }
        val holder = ActivePlayerHolder()
        holder.set(player)
        holder.clearAudiobook("book-1")
        assertTrue(calls.isEmpty())
        holder.clearAudiobook("book-2")
        assertEquals(listOf("pause", "stop", "clear"), calls)
    }
}
