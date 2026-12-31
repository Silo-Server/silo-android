package org.siloserver.silo.common.livetv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import org.siloserver.silo.livetv.LiveTvHomeRow
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.RECOVERY_RETRY_MS
import org.siloserver.silo.livetv.earliestChangeMs

/**
 * The live rows of Home by the section they follow. A null anchor places a row at the top, including when
 * its section is absent on this client.
 */
class LiveTvHomeRows(
    val placements: Map<String?, List<LiveTvHomeRow>>,
    /** The first answer is still on its way, so a row can come in above the others. */
    val pending: Boolean,
)

@Composable
fun rememberLiveTvHomeRows(
    store: LiveTvStore,
    identity: Any?,
    sectionIds: List<String>,
    initialRows: (Long) -> List<LiveTvHomeRow> = { emptyList() },
): LiveTvHomeRows {
    val available by store.homeRowsAvailable.collectAsState()
    if (!available || identity == null) return LiveTvHomeRows(emptyMap(), pending = false)
    val generation by store.homeRowsGeneration.collectAsState()
    // Null until the first answer.
    var rows by remember(store, identity, generation) {
        mutableStateOf(initialRows(generation).ifEmpty { null })
    }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    LaunchedEffect(store, identity, generation, lifecycleState) {
        if (lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        merge(store.guideReloads, store.networkReturns).onStart { emit(Unit) }.collectLatest {
            var failures = 0
            while (store.homeRowsAvailable.value) {
                val answer = store.homeRows(rows.orEmpty())
                rows = answer.rows
                if (answer.failed) {
                    delay(RECOVERY_RETRY_MS[minOf(failures++, RECOVERY_RETRY_MS.lastIndex)])
                    continue
                }
                failures = 0
                val now = System.currentTimeMillis()
                val untilChange = answer.rows.minOfOrNull {
                    val next = it.onNow.items.earliestChangeMs()
                    if (next == null) IDLE_REFRESH_MS else next - now - it.onNow.clockOffsetMs
                }
                delay((untilChange ?: IDLE_REFRESH_MS).coerceIn(15_000L, IDLE_REFRESH_MS))
            }
        }
    }
    return remember(rows, sectionIds) {
        val visible = sectionIds.toSet()
        LiveTvHomeRows(
            placements = rows.orEmpty().groupBy { it.row.after?.takeIf(visible::contains) },
            pending = rows == null,
        )
    }
}

private const val IDLE_REFRESH_MS = 5 * 60_000L
