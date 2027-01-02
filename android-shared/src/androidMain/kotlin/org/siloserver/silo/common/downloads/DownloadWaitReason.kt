package org.siloserver.silo.common.downloads

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.annotation.StringRes
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.siloserver.silo.common.R

/** Why a download isn't moving, when that is something the viewer can see and act on. */
enum class DownloadWaitReason(@StringRes val message: Int) {
    StorageLimit(R.string.downloads_device_storageFull),
    SeriesStorageLimit(R.string.downloads_wait_storageLimit),
    Connection(R.string.downloads_wait_connection),
    Wifi(R.string.downloads_wait_wifi),
}

/** The default network, as WorkManager judges it for a job's network rule. */
internal data class DownloadNetwork(val connected: Boolean, val unmetered: Boolean)

/**
 * What a transfer waiting to run waits for, or null when only its turn or its
 * retry delay is left. [rule] is the network rule the job itself carries.
 */
internal fun downloadWaitReason(rule: NetworkType, network: DownloadNetwork): DownloadWaitReason? = when {
    !network.connected -> DownloadWaitReason.Connection
    rule == NetworkType.UNMETERED && !network.unmetered -> DownloadWaitReason.Wifi
    else -> null
}

/** Live [DownloadWaitReason]s by download id. Watches the network and WorkManager only while collected. */
class DownloadWaitReasons private constructor(private val appContext: Context, defaultNetwork: Flow<DownloadNetwork>) {
    val byId: StateFlow<Map<String, DownloadWaitReason>> =
        combine(waitingRules(), defaultNetwork, DownloadStorageLimit.waiting, DownloadStorageLimit.waitingForSeries) { rules, network, overLimit, overSeriesLimit ->
            buildMap {
                rules.forEach { (id, rule) -> downloadWaitReason(rule, network)?.let { put(id, it) } }
                // A limit holds a download back whatever the network is.
                overLimit.forEach { put(it, DownloadWaitReason.StorageLimit) }
                // Last: without room in its series an episode has no job that could wait for the device's limit.
                overSeriesLimit.forEach { put(it, DownloadWaitReason.SeriesStorageLimit) }
            }
        }.stateIn(
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
            SharingStarted.WhileSubscribed(STOP_AFTER_MS),
            emptyMap(),
        )

    /** The network rule of every transfer that is queued but not running. */
    private fun waitingRules(): Flow<Map<String, NetworkType>> =
        WorkManager.getInstance(appContext)
            .getWorkInfosFlow(WorkQuery.fromStates(WorkInfo.State.ENQUEUED))
            .map { infos ->
                infos.mapNotNull { info ->
                    val id = info.tags.firstNotNullOfOrNull(DownloadWorker::downloadIdFromTag) ?: return@mapNotNull null
                    id to info.constraints.requiredNetworkType
                }.toMap()
            }
            .distinctUntilChanged()

    companion object {
        private const val STOP_AFTER_MS = 5_000L

        /** The apps declare the permission. */
        @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
        fun create(context: Context): DownloadWaitReasons =
            context.applicationContext.let { DownloadWaitReasons(it, defaultNetwork(it)) }
    }
}

@RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
private fun defaultNetwork(context: Context): Flow<DownloadNetwork> = callbackFlow {
    val none = DownloadNetwork(connected = false, unmetered = false)
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trySend(
                DownloadNetwork(
                    connected = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    unmetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                ),
            )
        }

        override fun onLost(network: Network) {
            trySend(none)
        }
    }
    runCatching {
        connectivity.registerDefaultNetworkCallback(callback)
        // It reports the current network at once, and nothing at all without one.
        // Read after registering, so a network lost in between isn't missed.
        if (connectivity.activeNetwork == null) trySend(none)
    }.onFailure {
        // Android refuses one too many. The rows then name no network reason.
        Log.w("DownloadWaitReasons", "no network callback", it)
        trySend(DownloadNetwork(connected = true, unmetered = true))
    }
    awaitClose { runCatching { connectivity.unregisterNetworkCallback(callback) } }
}.conflate().distinctUntilChanged()
