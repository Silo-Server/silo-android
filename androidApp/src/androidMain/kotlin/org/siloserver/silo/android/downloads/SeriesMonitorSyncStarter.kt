package org.siloserver.silo.android.downloads

import android.content.Context
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.downloads.DownloadSubscriptionWorker
import org.siloserver.silo.common.downloads.SeriesMonitors
import org.siloserver.silo.common.downloads.downloadOwner
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.network.ServerRegistry

/**
 * Syncs monitored series when the app opens or another profile becomes active.
 * The periodic [DownloadSubscriptionWorker] covers the time in between.
 */
class SeriesMonitorSyncStarter(
    private val context: Context,
    private val monitors: SeriesMonitors,
    private val registry: ServerRegistry,
    private val notifier: NewEpisodesNotifier,
    private val settings: PlayerSettingsStore,
) {
    private var lastOwner: DownloadEnqueuer.CancelScope? = null
    private var lastSyncMs = 0L

    fun start(owner: LifecycleOwner) {
        owner.lifecycleScope.launch(Dispatchers.Default) { monitors.startHeldBackEpisodes() }
        owner.lifecycleScope.launch(Dispatchers.IO) {
            settings.downloadsWifiOnlyFlow.distinctUntilChanged()
                .onEach { wifiOnly -> if (!wifiOnly) DownloadSubscriptionWorker.stopWaitingForWifi(context) }
                .catch { Log.w("SeriesMonitorSync", "a sync may still wait for Wi-Fi", it) }
                .collect()
        }
        owner.lifecycleScope.launch(Dispatchers.Default) {
            // The first one is who used the app last time; anyone after them must not read what was posted.
            registry.activeEntry.map { it.downloadOwner() }.distinctUntilChanged().dropWhile { it == null }.drop(1).collect { notifier.clear() }
        }
        owner.lifecycleScope.launch(Dispatchers.IO) {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                registry.activeEntry.map { it.downloadOwner() }
                    .distinctUntilChanged()
                    .collectLatest { active ->
                        if (active == null) return@collectLatest
                        val now = System.currentTimeMillis()
                        // Switching between apps shouldn't ask the server each time.
                        if (active == lastOwner && now - lastSyncMs < MIN_INTERVAL_MS) return@collectLatest
                        // Counted once done: one cut short, or made offline, is due again next time.
                        runCatching { if (monitors.sync()) { lastOwner = active; lastSyncMs = now } }.onFailure {
                            if (it is CancellationException) throw it
                            Log.w("SeriesMonitorSync", "sync on open failed", it)
                        }
                    }
            }
        }
    }

    private companion object {
        const val MIN_INTERVAL_MS = 15 * 60 * 1000L
    }
}
