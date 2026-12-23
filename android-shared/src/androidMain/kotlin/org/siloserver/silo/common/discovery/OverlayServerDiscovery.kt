package org.siloserver.silo.common.discovery

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.network.SecureOriginResolver.OverlayServer

/**
 * Lists the Silo servers this device reaches over an overlay network such as
 * Tailscale while the setup screen is visible (silo-server
 * `docs/architecture/server-discovery.md`, silo-apple `ServerDiscovery`).
 *
 * An overlay carries no multicast, so its servers are found by the names they
 * take by default ([NAMES]). [resolve] confirms each one's identity at its
 * HTTPS address. A server with another name is reached by typing it.
 *
 * Off an overlay nothing is looked up: those names mean nothing to any other
 * network.
 */
class OverlayServerDiscovery(
    private val resolve: suspend (name: String) -> OverlayServer?,
    /** The server's display name from its branding, or null. */
    private val fetchName: suspend (String) -> String?,
    /** Whether this app's traffic runs over an overlay now. */
    private val onOverlay: () -> Boolean,
    /** This device's network changed, as when Tailscale connects while the screen is open. */
    private val networkChanges: Flow<Unit>,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private class Row(val server: DiscoveredServer, val misses: Int)

    private val _servers = MutableStateFlow<List<DiscoveredServer>>(emptyList())
    val servers: StateFlow<List<DiscoveredServer>> = _servers.asStateFlow()

    private var scope: CoroutineScope? = null
    private var rows = emptyList<Row>()

    @OptIn(FlowPreview::class)
    fun start() {
        if (scope != null) return
        scope = CoroutineScope(SupervisorJob() + dispatcher).also {
            it.launch {
                // A VPN coming up reports several changes in a row. A newer
                // probe replaces one still running, which then counts nothing.
                networkChanges.debounce(SETTLE_MS).collectLatest {
                    while (onOverlay()) {
                        probe()
                        delay(LanServerDiscovery.REFRESH_INTERVAL_MS)
                    }
                    show(emptyList())
                }
            }
        }
    }

    fun stop() {
        scope?.cancel()
        scope = null
        show(emptyList())
    }

    private fun show(rows: List<Row>) {
        this.rows = rows
        _servers.value = rows.map { it.server }
    }

    private suspend fun probe() {
        val found = coroutineScope {
            NAMES.map { name -> async { resolve(name)?.let { row(it) } } }.awaitAll().filterNotNull()
        }.distinctBy { it.serverId }
        // A server that didn't answer keeps its row through a few probes: a
        // tunnel can still be shaking hands right after a network change. Not
        // when it answered elsewhere, or another one answered at its address.
        val quiet = rows.filter { row -> found.none { it.serverId == row.server.serverId || it.url == row.server.url } }
            .map { Row(it.server, it.misses + 1) }
            .filter { it.misses < LanServerDiscovery.MAX_MISSES }
        show(found.map { Row(it, misses = 0) } + quiet)
    }

    private suspend fun row(found: OverlayServer) = DiscoveredServer(
        serverId = found.serverId,
        name = displayName(found.origin) ?: "Silo",
        url = found.origin,
        route = DiscoveredServer.Route.PrivateNetwork,
    )

    private suspend fun displayName(origin: String): String? = try {
        withTimeoutOrNull(LanServerDiscovery.PROBE_TIMEOUT_MS) { fetchName(origin) }
    } catch (_: CancellationException) {
        // A late Ktor timeout can escape as a cancellation, which would end
        // the lookups for the rest of the visit.
        currentCoroutineContext().ensureActive()
        null
    }

    internal companion object {
        /** The Tailscale plugin's default machine name, and those a second and third server on one tailnet get. */
        val NAMES = listOf("silo", "silo-1", "silo-2")
        const val SETTLE_MS = 500L
    }
}

/** Emits whenever the network this app uses by default connects, changes or goes. */
@SuppressLint("MissingPermission") // Both apps declare ACCESS_NETWORK_STATE.
fun defaultNetworkChanges(context: Context): Flow<Unit> = callbackFlow {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            trySend(Unit)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            trySend(Unit)
        }

        override fun onLost(network: Network) {
            trySend(Unit)
        }
    }
    val registered = runCatching { connectivity.registerDefaultNetworkCallback(callback) }.isSuccess
    awaitClose { if (registered) connectivity.unregisterNetworkCallback(callback) }
}
