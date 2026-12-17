package org.siloserver.silo.common.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.R
import org.siloserver.silo.common.direct.DirectState
import org.siloserver.silo.common.settings.AccountPaths
import org.siloserver.silo.common.settings.CONNECTION_PATH_AUTOMATIC
import org.siloserver.silo.common.settings.CONNECTION_PATH_DIRECT_ONLY
import org.siloserver.silo.common.settings.DIRECT_DEVICE_LIMIT
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR
import org.siloserver.silo.repository.PLAYBACK_UNAVAILABLE_MESSAGE

/** The Direct-unavailable stop's text and its Switch to Automatic, shared by the phone and TV players. */
class DirectUnavailableStopTest {

    private fun state(directOnly: Boolean, refusal: String? = null) =
        DirectState(hasClient = true, reason = null, status = null, enrollRefusal = refusal, directOnly = directOnly)

    @Test
    fun `Switch to Automatic sets the active account's path and returns once Silo Direct has taken it`() = runTest {
        val store = AccountPaths()
        store.setConnectionPath("account-1", CONNECTION_PATH_DIRECT_ONLY)
        store.setConnectionPath("account-2", CONNECTION_PATH_DIRECT_ONLY)
        val states = MutableStateFlow<DirectState?>(state(directOnly = true))
        val switched = async { switchConnectionPathToAutomatic(store, MutableStateFlow("account-1"), states) }
        runCurrent()
        assertEquals(CONNECTION_PATH_AUTOMATIC, store.values()["account-1"])
        assertEquals(CONNECTION_PATH_DIRECT_ONLY, store.values()["account-2"], "another account keeps its value")
        // It waits for the coordinator, so the restart is not refused on the old value.
        assertFalse(switched.isCompleted)
        states.value = state(directOnly = false)
        runCurrent()
        assertTrue(switched.await())
    }

    @Test
    fun `Switch to Automatic plays on after its wait even when Silo Direct never answers, and does nothing with no account`() = runTest {
        val store = AccountPaths()
        val states = MutableStateFlow<DirectState?>(state(directOnly = true))
        val switched = async { switchConnectionPathToAutomatic(store, MutableStateFlow("account-1"), states) }
        advanceTimeBy(SWITCH_TO_AUTOMATIC_WAIT_MS + 1)
        assertTrue(switched.await())

        assertFalse(switchConnectionPathToAutomatic(store, MutableStateFlow(null), states))
        assertEquals(setOf("account-1"), store.values().keys)
    }

    @Test
    fun `the restart plays from where the session had got to, or where the failed load asked`() {
        assertEquals(754.5, directStopRestartPosition(playedSeconds = 754.5, requested = 120.0))
        assertEquals(120.0, directStopRestartPosition(playedSeconds = 0.0, requested = 120.0))
        assertEquals(null, directStopRestartPosition(playedSeconds = 0.0, requested = null))
    }

    @Test
    fun `the stop says the device limit when that is why, else that Direct is unavailable`() {
        assertEquals(R.string.error_direct_device_limit, directUnavailableMessageRes(state(true, DIRECT_DEVICE_LIMIT)))
        assertEquals(R.string.player_error_directUnavailable, directUnavailableMessageRes(state(true, "direct_node_key_conflict")))
        assertEquals(R.string.player_error_directUnavailable, directUnavailableMessageRes(null))
    }

    @Test
    fun `only the manager's direct_unavailable answer is the stop`() {
        assertTrue(ApiResult.Error(0, DIRECT_UNAVAILABLE_ERROR, PLAYBACK_UNAVAILABLE_MESSAGE).isDirectUnavailable())
        assertFalse(ApiResult.Error(0, "playback_unavailable", PLAYBACK_UNAVAILABLE_MESSAGE).isDirectUnavailable())
        assertFalse(ApiResult.NetworkError(DirectPlanNotOpenedException()).isDirectUnavailable())
    }

    @Test
    fun `the path label is Direct through the gateway, Local on the live Local route it started on, else Regular`() {
        assertEquals(ConnectionPathLabel.DIRECT, connectionPathLabelOf(gateway = true, mountedRouteGeneration = null, activeRouteGeneration = 3))
        assertEquals(ConnectionPathLabel.LOCAL, connectionPathLabelOf(gateway = false, mountedRouteGeneration = 3, activeRouteGeneration = 3))
        assertEquals(ConnectionPathLabel.REGULAR, connectionPathLabelOf(gateway = false, mountedRouteGeneration = null, activeRouteGeneration = 3))
        // The Local route it started on failed, or was replaced: its requests go to the saved address.
        assertEquals(ConnectionPathLabel.REGULAR, connectionPathLabelOf(gateway = false, mountedRouteGeneration = 3, activeRouteGeneration = null))
        assertEquals(ConnectionPathLabel.REGULAR, connectionPathLabelOf(gateway = false, mountedRouteGeneration = 3, activeRouteGeneration = 4))
    }

    @Test
    fun `the path label follows each mount, so a fallback to regular reads Regular, and the Local route under it`() = runTest {
        val mounts = MutableStateFlow<MountedStreamPath?>(null)
        val routes = MutableStateFlow<org.siloserver.silo.network.localroute.LocalRoute?>(null)
        val seen = mutableListOf<ConnectionPathLabel?>()
        backgroundScope.launch { connectionPathLabels(mounts, routes).collect { seen += it } }
        runCurrent()
        // A gateway plan mounts its loopback URL.
        mounts.value = MountedStreamPath(1, isLoopbackMediaUrl("http://127.0.0.1:41234/d/T1/api/v2/playback/transcode/s1/master.m3u8"), null)
        runCurrent()
        // The bundle moved the session to regular: the fallback plan mounts the server's URL.
        mounts.value = MountedStreamPath(2, isLoopbackMediaUrl("https://example.invalid/api/v2/playback/transcode/s1/master.m3u8"), null)
        runCurrent()
        // A stream that starts on the Local route, which then fails.
        val route = org.siloserver.silo.network.localroute.LocalRoute(
            "server-1",
            checkNotNull(org.siloserver.silo.network.httpOrigin("https://example.invalid")),
            org.siloserver.silo.network.HttpOrigin("https", "192.168.1.10", 443),
            generation = 7,
        )
        routes.value = route
        runCurrent()
        mounts.value = MountedStreamPath(3, gateway = false, routeGeneration = 7)
        runCurrent()
        routes.value = null
        runCurrent()
        assertEquals(
            listOf(null, ConnectionPathLabel.DIRECT, ConnectionPathLabel.REGULAR, ConnectionPathLabel.REGULAR, ConnectionPathLabel.LOCAL, ConnectionPathLabel.REGULAR),
            seen,
        )
    }
}
