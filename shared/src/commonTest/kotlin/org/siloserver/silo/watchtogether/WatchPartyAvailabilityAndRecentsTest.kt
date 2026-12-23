package org.siloserver.silo.watchtogether

import org.siloserver.silo.model.watchtogether.WatchTogetherCapabilitiesV2
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.apiv2.PlaybackCapabilitiesV2
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class WatchPartyAvailabilityAndRecentsTest {
    private val scopeA = AuthScopeSnapshot(serverId = "s", profileId = "p1", serverUrl = "https://a", profileToken = null, identityGeneration = 1)
    private val roomCaps = WatchTogetherCapabilitiesV2(
        state = "available", allowed = true, stagedSelection = true, lobbyReady = true, connectionReplaced = true,
        socketProtocol = "silo.room.v2",
    )
    private val playbackCaps = PlaybackCapabilitiesV2(
        state = "available", allowed = true, protocolVersions = listOf(3),
        features = listOf(WatchPartyPlaybackFeatures.Coordinator, WatchPartyPlaybackFeatures.FixedMediaFile),
    )

    private class Probe(var room: ApiResult<WatchTogetherCapabilitiesV2>, var playback: ApiResult<PlaybackCapabilitiesV2>) {
        var calls = 0
    }

    private fun availability(probe: Probe, scope: () -> AuthScopeSnapshot?) = WatchPartyAvailabilityRepository(
        roomCapabilities = { probe.calls++; probe.room },
        playbackCapabilities = { probe.playback },
        authScopeProvider = { scope() },
    )

    @Test
    fun `a profile change discards the cached answer`() = runTest {
        var scope = scopeA
        val probe = Probe(ApiResult.Success(roomCaps), ApiResult.Success(playbackCaps))
        val repo = availability(probe) { scope }
        repo.refresh()

        scope = scopeA.copy(profileId = "p2")
        probe.playback = ApiResult.Success(playbackCaps.copy(allowed = false))

        assertEquals(WatchPartyAvailability.NotAllowed, repo.refresh())
        assertEquals(2, probe.calls)
    }

    // ---- recent party ------------------------------------------------------------

    private class MemoryStorage : RecentWatchPartyStorage {
        var value: String? = null
        override fun read() = value
        override fun write(value: String?) { this.value = value }
    }

    private val ownerA = RecentPartyOwner("server", "login-1", "profile-1")

    @Test
    fun `recent party is shown only to its owner and only for a day`() = runTest {
        var owner: RecentPartyOwner? = ownerA
        var now = 1_000L
        val storage = MemoryStorage()
        val recents = RecentWatchParties(storage, owner = { owner }, nowEpochMs = { now })

        recents.remember("room-1", "K7PQ2M4X", wasHost = true)
        assertEquals("K7PQ2M4X", recents.current()?.code)
        assertFalse(storage.value!!.contains("token"))

        owner = ownerA.copy(profileId = "profile-2")
        assertNull(recents.current())
        owner = ownerA
        now += 24 * 60 * 60_000L + 1
        assertNull(recents.current())
        assertNull(storage.value)
    }

    @Test
    fun `sign out clears the recent party before the identity changes`() = runTest {
        val storage = MemoryStorage()
        val recents = RecentWatchParties(storage, owner = { ownerA }, nowEpochMs = { 5L })
        val barrier = DefaultIdentityTransitionBarrier()
        WatchPartyRecentsRecorder(recents, MutableStateFlow(null), MutableStateFlow(null), backgroundScope, barrier)
        recents.remember("room-1", "K7PQ2M4X", wasHost = false)

        barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) {}
        assertEquals("room-1", recents.current()?.roomId)
        barrier.changing(IdentityTransitionKind.SIGN_OUT) { assertNull(storage.value) }
    }
}
