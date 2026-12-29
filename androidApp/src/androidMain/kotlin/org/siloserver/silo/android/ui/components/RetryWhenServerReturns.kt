package org.siloserver.silo.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
    var wasUnreachable by rememberSaveable { mutableStateOf(false) }
    val currentFailed by rememberUpdatedState(failed)
    val currentOnRetry by rememberUpdatedState(onRetry)
    LaunchedEffect(monitor) {
        monitor.state.collect { reachability ->
            when (reachability.status) {
                ServerReachabilityStatus.Unreachable -> wasUnreachable = true
                ServerReachabilityStatus.Reachable -> if (wasUnreachable) {
                    wasUnreachable = false
                    if (currentFailed) currentOnRetry()
                }
                ServerReachabilityStatus.Unknown -> Unit
            }
        }
    }
}
