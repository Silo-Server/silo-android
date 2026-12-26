package org.siloserver.silo.common.livetv

import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTvForegroundStarterTest {
    private class Rig(scope: TestScope) {
        val server = LiveTvTestServer()
        val store = LiveTvStore(server, NoTvSettings, scope.backgroundScope, { 0L }, { emptyFlow() })
        val profileSwitches = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val identity = DefaultIdentityTransitionBarrier()
        val starter = LiveTvForegroundStarter(store, profileSwitches, identity, scope.backgroundScope)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }

        /** In front, with the capability read and the lists loaded. */
        fun TestScope.watching() {
            starter.onStart(owner)
            runCurrent()
            store.ensureLineup()
            runCurrent()
            assertTrue(store.available.value)
            assertEquals(1, store.lineup.value.channelCount)
        }
    }

    @Test
    fun aProfileSwitchInTheBackgroundDropsTheOldProfilesChannelsAtOnce() = runTest {
        val rig = Rig(this)
        with(rig) { watching() }
        rig.starter.onStop(rig.owner)
        val readsInFront = rig.server.capabilityReads

        rig.profileSwitches.emit(Unit)
        runCurrent()

        // Nothing of the profile before is held, and nothing is asked while in the background.
        assertFalse(rig.store.available.value)
        assertNull(rig.store.lineup.value.first)
        assertEquals(readsInFront, rig.server.capabilityReads)

        // Back in front: the capability is read for the new profile.
        rig.starter.onStart(rig.owner)
        runCurrent()
        assertEquals(readsInFront + 1, rig.server.capabilityReads)
        assertTrue(rig.store.available.value)
    }

    @Test
    fun aSignOutOrServerSwitchInTheBackgroundDropsThemToo() = runTest {
        val rig = Rig(this)
        with(rig) { watching() }
        rig.starter.onStop(rig.owner)

        rig.identity.changing(IdentityTransitionKind.SIGN_OUT) { }
        runCurrent()

        assertFalse(rig.store.available.value)
        assertNull(rig.store.lineup.value.first)
    }

    @Test
    fun foregroundProbeWaitsForServerSwitchToFinish() = runTest {
        val rig = Rig(this)
        with(rig) { watching() }
        val reads = rig.server.capabilityReads
        rig.identity.changing(IdentityTransitionKind.SERVER_SWITCH) {
            runCurrent()
            assertFalse(rig.store.available.value)
            assertEquals(reads, rig.server.capabilityReads)
        }
        runCurrent()
        assertEquals(reads + 1, rig.server.capabilityReads)
        assertTrue(rig.store.available.value)
    }

    @Test
    fun aSwitchWhileInFrontReadsTheCapabilityForTheNewProfile() = runTest {
        val rig = Rig(this)
        with(rig) { watching() }
        val reads = rig.server.capabilityReads

        rig.profileSwitches.emit(Unit)
        runCurrent()

        assertEquals(reads + 1, rig.server.capabilityReads)
        assertTrue(rig.store.available.value)
        // The lists are the new profile's to load; none are carried over.
        assertFalse(rig.store.lineup.value.loaded)
    }
}
