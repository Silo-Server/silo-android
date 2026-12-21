package org.siloserver.silo.common.remote

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
                owner.lifecycle.whileRemoteAppVisible { allowed ->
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
}
