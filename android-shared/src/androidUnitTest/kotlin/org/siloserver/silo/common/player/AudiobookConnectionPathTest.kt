package org.siloserver.silo.common.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
}
