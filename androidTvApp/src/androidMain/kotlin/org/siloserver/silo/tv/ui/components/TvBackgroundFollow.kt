package org.siloserver.silo.tv.ui.components

import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/**
 * Runs [block] for each new [value], away from the main thread, dropping the
 * run before it. For work that follows focus without showing anything itself:
 * starting and dropping a handful of requests on the main thread takes longer
 * than is left of the frame in which a press has to show.
 */
internal suspend fun <T> followInBackground(value: () -> T, block: suspend CoroutineScope.(T) -> Unit) =
    withContext(Dispatchers.Default) {
        snapshotFlow(value).collectLatest { coroutineScope { block(it) } }
    }
