package org.siloserver.silo.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import org.koin.compose.koinInject
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.network.ServerReachabilityStatus

/**
 * Retries a tab's failed load once the server, unreachable while the tab was
 * shown, answers again, so the viewer doesn't have to find Retry.
 */
@Composable
fun RetryWhenServerReturns(failed: Boolean, onRetry: () -> Unit) {
    val monitor: ServerReachabilityMonitor = koinInject()
    val reachability by monitor.state.collectAsState()
    var wasUnreachable by rememberSaveable { mutableStateOf(false) }
    val currentOnRetry by rememberUpdatedState(onRetry)
    // Keyed on both: a load still running when the server answers can fail after that.
    LaunchedEffect(reachability.status, failed) {
        when (reachability.status) {
            ServerReachabilityStatus.Unreachable -> wasUnreachable = true
            ServerReachabilityStatus.Reachable -> if (wasUnreachable && failed) {
                wasUnreachable = false
                currentOnRetry()
            }
            ServerReachabilityStatus.Unknown -> Unit
        }
    }
}
