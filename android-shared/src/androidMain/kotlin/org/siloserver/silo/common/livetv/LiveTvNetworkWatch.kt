package org.siloserver.silo.common.livetv

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.annotation.RequiresPermission
import org.siloserver.silo.livetv.LiveTvStore

/**
 * Tells Live TV when the device has a network again, or another one, so what
 * waits out a failed read, or hangs on the network before, is tried at once.
 *
 * Registered once per process by each app, for the life of the process.
 */
@RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
fun watchNetworkForLiveTv(context: Context, store: LiveTvStore) {
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
    connectivity.registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
            // The callback opens with the network that is already there.
            private var current: Network? = connectivity.activeNetwork

            // Data Saver and battery limits take the network from the app without losing it.
            private var blocked = false

            override fun onAvailable(network: Network) {
                if (network != current) store.networkReturned()
                current = network
            }

            override fun onLost(network: Network) {
                if (network == current) current = null
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (this.blocked && !blocked) store.networkReturned()
                this.blocked = blocked
            }
        },
    )
}
