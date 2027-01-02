package org.siloserver.silo.common.downloads

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.network.ServerRegistry

/**
 * Keeps downloads that are waiting or running on the "Wi-Fi only" setting of
 * the profile they belong to. It follows the setting itself, so a change made
 * on any screen counts, and downloads left with an old rule are corrected when
 * the app opens or their profile becomes active.
 */
class DownloadNetworkRuleStarter(
    private val registry: ServerRegistry,
    private val settings: PlayerSettingsStore,
    private val enqueuer: DownloadEnqueuer,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            registry.activeEntry
                .map { entry -> entry?.profileId?.let { DownloadEnqueuer.CancelScope(entry.id, it, entry.accountId.orEmpty()) } }
                .distinctUntilChanged()
                .flatMapLatest { scope ->
                    if (scope == null) emptyFlow()
                    else settings.downloadsWifiOnlyFlow.distinctUntilChanged()
                        .onEach { enqueuer.applyNetworkRule(scope) }
                        // Without another try, a job queued for any network would start
                        // and stop again for as long as this profile allows Wi-Fi only.
                        .retryWhen { cause, attempt ->
                            if (cause !is Exception) return@retryWhen false
                            Log.w(TAG, "could not update downloads, trying again", cause)
                            delay(FIRST_PAUSE_MS shl attempt.coerceAtMost(MAX_DOUBLINGS).toInt())
                            true
                        }
                }
                .collect()
        }
    }

    private companion object {
        const val TAG = "DownloadNetworkRule"

        /** Two seconds before the second try, then twice as long each time, up to about four minutes. */
        const val FIRST_PAUSE_MS = 2_000L
        const val MAX_DOUBLINGS = 7L
    }
}
