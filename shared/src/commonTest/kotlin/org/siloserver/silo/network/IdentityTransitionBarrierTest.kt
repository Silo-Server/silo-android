package org.siloserver.silo.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
class IdentityTransitionBarrierTest {
    @Test
    fun allInstalledPrivacyGatesRunBeforeMutation() = runTest {
        val barrier = DefaultIdentityTransitionBarrier()
        val timeline = mutableListOf<String>()
        barrier.installGate { timeline += "diagnostics" }
        barrier.installGate { timeline += "room" }

        barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) {
            timeline += "mutation"
        }

        assertEquals(listOf("diagnostics", "room", "mutation"), timeline)
    }

    @Test
    fun didChangeIsEmittedWhenMutationFails() = runTest {
        val barrier = DefaultIdentityTransitionBarrier()
        val observed = mutableListOf<IdentityTransition>()
        barrier.installObserverForTests(observed::add)

        assertFailsWith<IllegalStateException> {
            barrier.changing(IdentityTransitionKind.SERVER_REMOVE) {
                error("failed")
            }
        }

        assertEquals(
            listOf(IdentityTransitionPhase.WILL_CHANGE, IdentityTransitionPhase.DID_CHANGE),
            observed.map(IdentityTransition::phase),
        )
        assertEquals(listOf(1L, 1L), observed.map(IdentityTransition::generation))
    }

    @Test
    fun currentGenerationFenceSerializesTheGuardedBoundaryWithMutation() = runTest {
        val barrier = DefaultIdentityTransitionBarrier()
        val guardedStarted = CompletableDeferred<Unit>()
        val releaseGuard = CompletableDeferred<Unit>()
        val mutationRequested = CompletableDeferred<Unit>()
        val mutationStarted = CompletableDeferred<Unit>()

        val guarded = async {
            barrier.withCurrentGeneration(0) {
                guardedStarted.complete(Unit)
                releaseGuard.await()
                "sent"
            }
        }
        guardedStarted.await()
        val mutation = async {
            mutationRequested.complete(Unit)
            barrier.changing(IdentityTransitionKind.SIGN_OUT) {
                mutationStarted.complete(Unit)
            }
        }
        mutationRequested.await()
        runCurrent()
        assertFalse(mutationStarted.isCompleted)

        releaseGuard.complete(Unit)
        assertEquals("sent", guarded.await())
        mutation.await()
        assertEquals(1, barrier.generation.value)
        assertEquals(null, barrier.withCurrentGeneration(0) { "must-not-run" })
    }
}
