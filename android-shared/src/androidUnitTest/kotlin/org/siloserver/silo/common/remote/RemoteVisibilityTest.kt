package org.siloserver.silo.common.remote

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteVisibilityTest {
    @Test fun pictureInPictureKeepsTheSameConnectionWithoutAcceptingNewPlayback() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val owner = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry.createUnsafe(this)
            }
            var connections = 0
            var connected = false
            var canReceive = { false }
            val job = launch {
                owner.lifecycle.whileRemoteAppVisible(flowOf(false)) { allowed ->
                    connections++
                    canReceive = allowed
                    connected = true
                    try {
                        awaitCancellation()
                    } finally {
                        connected = false
                    }
                }
            }
            fun transition(state: Lifecycle.State): Pair<Boolean, Boolean> {
                owner.lifecycle.currentState = state
                runCurrent()
                return connected to (connected && canReceive())
            }
            val foreground = transition(Lifecycle.State.RESUMED)
            val pictureInPicture = transition(Lifecycle.State.STARTED)
            val restored = transition(Lifecycle.State.RESUMED)
            val hidden = transition(Lifecycle.State.CREATED)
            transition(Lifecycle.State.DESTROYED)
            job.join()

            assertEquals(true to true, foreground)
            assertEquals(true to false, pictureInPicture, "PiP should keep group commands but decline new playback")
            assertEquals(foreground, restored)
            assertEquals(1, connections)
            assertEquals(false to false, hidden)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun aPhoneThatIsPutAwaySeesARoomChangeThroughButNotForever() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val owner = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry.createUnsafe(this)
            }
            val unfinished = MutableStateFlow(false)
            var connections = 0
            var connected = false
            val job = launch {
                owner.lifecycle.whileRemoteAppVisible(unfinished) {
                    connections++
                    connected = true
                    try {
                        awaitCancellation()
                    } finally {
                        connected = false
                    }
                }
            }
            fun show(visible: Boolean) {
                owner.lifecycle.currentState = if (visible) Lifecycle.State.RESUMED else Lifecycle.State.CREATED
                runCurrent()
            }
            show(true)
            unfinished.value = true
            show(false)
            advanceTimeBy(20_000)
            assertEquals(true, connected, "the old room still plays")
            show(true)
            show(false)
            assertEquals(1, connections, "it is the same connection")
            unfinished.value = false
            runCurrent()
            assertEquals(false, connected)

            show(true)
            unfinished.value = true
            show(false)
            advanceTimeBy(100_000)
            assertEquals(false, connected, "a screen that never starts does not keep the phone busy")
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            job.join()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
