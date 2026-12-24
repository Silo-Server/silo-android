package org.siloserver.silo.common.discovery

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * The servers the setup screens list under "Found nearby": those on the local
 * network and those on an overlay network such as Tailscale. A server found
 * both ways has a row for each, since the two addresses work in different places.
 */
class ServerDiscovery(
    private val local: LanServerDiscovery,
    private val overlay: OverlayServerDiscovery,
) {
    val servers: Flow<List<DiscoveredServer>> = combine(local.servers, overlay.servers) { onLan, onOverlay ->
        (onLan + onOverlay).sortedWith(
            compareBy(String.CASE_INSENSITIVE_ORDER, DiscoveredServer::name).thenBy { it.route }.thenBy { it.url },
        )
    }

    fun start() {
        local.start()
        overlay.start()
    }

    fun stop() {
        local.stop()
        overlay.stop()
    }
}

/**
 * The servers to list in [rows] rows, in the same order: every server gets one
 * before any gets a second for its other address.
 */
fun List<DiscoveredServer>.fittingIn(rows: Int): List<DiscoveredServer> {
    val listed = (distinctBy { it.serverId } + this).distinct().take(rows)
    return filter { it in listed }
}
