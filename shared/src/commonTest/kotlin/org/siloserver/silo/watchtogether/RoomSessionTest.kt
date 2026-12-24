package org.siloserver.silo.watchtogether

import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class RoomSessionTest {
    @Test
    fun `lobby and player adoption of the same room reuses one socket`() = runTest {
        val repository = FakeRoomSessionRepository()
        val session = RoomSession(repository, backgroundScope, DefaultIdentityTransitionBarrier())

        session.adopt("room-a").join()
        session.adopt("room-a").join()
        runCurrent()

        assertEquals(listOf("room-a"), repository.started)
        session.leave()
    }

    @Test
    fun `replacement cancels and joins room A before room B starts`() = runTest {
        val repository = FakeRoomSessionRepository()
        val finalizerGate = CompletableDeferred<Unit>()
        repository.finalizerGates["room-a"] = finalizerGate
        val session = RoomSession(repository, backgroundScope, DefaultIdentityTransitionBarrier())
        session.enter("room-a")
        runCurrent()

        repository.membership = 2L
        val replacement = launch { session.enter("room-b") }
        runCurrent()
        assertEquals(listOf("room-a"), repository.started)
        assertEquals(listOf("room-a"), repository.canceling)

        finalizerGate.complete(Unit)
        replacement.join()
        runCurrent()

        assertEquals(listOf("room-a", "room-b"), repository.started)
        session.leave()
    }

    @Test
    fun `durable departure survives cancellation of the initiating screen`() = runTest {
        val repository = FakeRoomSessionRepository()
        val finalizerGate = CompletableDeferred<Unit>()
        repository.finalizerGates["room-a"] = finalizerGate
        val session = RoomSession(repository, backgroundScope, DefaultIdentityTransitionBarrier())
        session.adopt("room-a").join()

        val screen = launch {
            session.depart()
        }
        screen.join()
        screen.cancel()
        runCurrent()
        assertEquals(0, repository.resetCount)

        finalizerGate.complete(Unit)
        runCurrent()

        assertEquals(1, repository.resetCount)
        assertTrue(!session.isActive())
    }

    @Test
    fun `explicit rejoin of the same room replaces the obsolete connection`() = runTest {
        val repository = FakeRoomSessionRepository()
        val session = RoomSession(repository, backgroundScope, DefaultIdentityTransitionBarrier())
        session.adopt("room-a").join()
        runCurrent()

        // A fresh join of the same room installs a new membership.
        repository.membership = 2L
        session.adopt("room-a").join()
        runCurrent()

        assertEquals(listOf("room-a", "room-a"), repository.started)
        assertEquals(listOf("room-a"), repository.canceling)
        assertTrue(session.isActive())
        session.leave()
    }

    @Test
    fun `identity mutation waits for socket finalizer and reset`() = runTest {
        val repository = FakeRoomSessionRepository()
        val finalizerGate = CompletableDeferred<Unit>()
        repository.finalizerGates["room-a"] = finalizerGate
        val barrier = DefaultIdentityTransitionBarrier()
        val session = RoomSession(repository, backgroundScope, barrier)
        session.enter("room-a")
        var mutationStarted = false

        val transition = launch {
            barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) {
                mutationStarted = true
            }
        }
        runCurrent()

        assertTrue(!mutationStarted)
        assertEquals(0, repository.resetCount)
        finalizerGate.complete(Unit)
        transition.join()

        assertTrue(mutationStarted)
        assertEquals(1, repository.resetCount)
    }

    @Test
    fun `an identity change finishes while this device ends the party`() = runTest {
        val repository = FakeRoomSessionRepository()
        val barrier = DefaultIdentityTransitionBarrier()
        val session = RoomSession(repository, backgroundScope, barrier)
        session.adopt("room-a").join()
        val closing = CompletableDeferred<Unit>()
        val changing = CompletableDeferred<Unit>()
        repository.onClose = {
            closing.complete(Unit)
            changing.await()
            // What the request's sign-in needs.
            barrier.withCurrentGeneration(0L) { }
        }

        val departure = session.depart(closeRoom = true)
        closing.await()
        val transition = launch { barrier.changing(IdentityTransitionKind.SIGN_OUT) { } }
        changing.complete(Unit)

        withTimeout(5.seconds) {
            transition.join()
            departure.join()
        }
        assertEquals(1, repository.resetCount)
    }

    private class FakeRoomSessionRepository : RoomSessionRepository {
        override val roomSnapshot = MutableStateFlow<RoomSnapshot?>(null)
        override val roomClosedReason = MutableStateFlow<String?>(null)
        val started = mutableListOf<String>()
        val canceling = mutableListOf<String>()
        val finalizerGates = mutableMapOf<String, CompletableDeferred<Unit>>()
        var resetCount = 0
        /** The live membership; a join bumps it. Null means no membership. */
        var membership: Long? = 1L

        override suspend fun membershipGeneration(): Long? = membership

        override suspend fun connect(roomId: String) {
            started += roomId
            try {
                awaitCancellation()
            } finally {
                canceling += roomId
                withContext(NonCancellable) {
                    finalizerGates[roomId]?.await()
                }
            }
        }

        override suspend fun reset() {
            resetCount++
            roomSnapshot.value = null
        }

        var onClose: suspend () -> Unit = {}

        override suspend fun closeRoom(): ApiResult<Unit> {
            onClose()
            return ApiResult.Success(Unit)
        }
    }
}
