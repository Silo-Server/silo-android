package org.siloserver.silo.android.ui.screens.player

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals

/** A phone that is locked, or behind another app, has a screen below STARTED. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MountStreamsTest {
    private val screen = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }
    private val states = MutableStateFlow(stream(1))
    private val mounted = mutableListOf<Long>()

    @Test
    fun aStreamAskedForWhileThePhoneIsLockedMountsRightAway() = runTest(UnconfinedTestDispatcher()) {
        screen.lifecycle.currentState = Lifecycle.State.STARTED
        backgroundScope.launch {
            mountStreams(states, screen.lifecycle, waitForScreen = false) { mounted += it.mediaMountGeneration }
        }

        screen.lifecycle.currentState = Lifecycle.State.CREATED
        states.value = stream(2)

        assertEquals(listOf(1L, 2L), mounted)
    }

    private fun stream(generation: Long) = PlayerViewModel.PlayerUiState(mediaMountGeneration = generation)
}
