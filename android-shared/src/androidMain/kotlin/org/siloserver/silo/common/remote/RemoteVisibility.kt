package org.siloserver.silo.common.remote

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle

/** A visible player can stay in a group, but only a resumed activity may open another title. */
suspend fun Lifecycle.whileRemoteAppVisible(connect: suspend (canReceive: () -> Boolean) -> Unit) {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        connect { currentState.isAtLeast(Lifecycle.State.RESUMED) }
    }
}
