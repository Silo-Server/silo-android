package org.siloserver.silo.common.remote

import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A visible player can stay in a group, but only a resumed activity may open another title. A phone
 * that is put away while a room still changes sees that through first, as long as [unfinished] says
 * so and the system lets it. Otherwise the old room and the new one would both play on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun Lifecycle.whileRemoteAppVisible(
    unfinished: Flow<Boolean>,
    connect: suspend (canReceive: () -> Boolean) -> Unit,
) {
    currentStateFlow
        .takeWhile { it != Lifecycle.State.DESTROYED }
        .map { it.isAtLeast(Lifecycle.State.STARTED) }
        .distinctUntilChanged()
        .transformLatest { visible ->
            if (!visible) withTimeoutOrNull(SEE_THROUGH_MS) { unfinished.first { !it } }
            emit(visible)
        }
        .onCompletion { emit(false) }
        .distinctUntilChanged()
        .collectLatest { connected ->
            if (connected) connect { currentState.isAtLeast(Lifecycle.State.RESUMED) }
        }
}

/** As long as a screen has to start. */
private const val SEE_THROUGH_MS = 90_000L
