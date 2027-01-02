package org.siloserver.silo.android.ui.screens.player

import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

/**
 * Hands [mount] every state the ViewModel publishes, so a stream it asks for is
 * mounted as soon as it is ready. Composition stops while the phone is locked
 * or another app is in front, but playback goes on: a seek from the lock
 * screen, a recovery and the next episode all need their stream mounted then,
 * so this collects the states instead of keying an effect on them.
 *
 * [waitForScreen] holds the mount until the screen is started again. A Watch
 * Party sets it, since it is suspended while its screen is away.
 */
internal suspend fun mountStreams(
    states: StateFlow<PlayerViewModel.PlayerUiState>,
    lifecycle: Lifecycle,
    waitForScreen: Boolean,
    mount: (PlayerViewModel.PlayerUiState) -> Unit,
) {
    states.collectLatest { state ->
        if (waitForScreen) lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
        mount(state)
    }
}
