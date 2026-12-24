package org.siloserver.silo.common.network

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.InetAddress
import java.net.Socket

/**
 * Whether [socket] runs over an overlay network's own tunnel: both ends are
 * overlay addresses, and this device's end belongs to the VPN the app's
 * traffic takes. Neither address is proof by itself. A local network can
 * resolve a bare name to an overlay address and route it to itself, and
 * mobile networks number phones from the same shared range.
 */
fun ConnectivityManager.isOverlayConnection(socket: Socket): Boolean {
    val local = socket.localAddress ?: return false
    val remote = socket.inetAddress ?: return false
    return isOverlayAddress(remote) && local in overlayAddresses()
}

/** Whether this app's traffic takes an overlay network's VPN. */
fun ConnectivityManager.isOnOverlay(): Boolean = overlayAddresses().isNotEmpty()

/** This device's own addresses on the overlay whose VPN the app's traffic takes; empty without one. */
@SuppressLint("MissingPermission") // Both apps declare ACCESS_NETWORK_STATE.
private fun ConnectivityManager.overlayAddresses(): List<InetAddress> {
    // A VPN that carries this app's traffic is its active network.
    val network = activeNetwork ?: return emptyList()
    if (getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return emptyList()
    return getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }.filter(::isOverlayAddress)
}

/** The shared range 100.64/10 (Tailscale and NetBird peers), or Tailscale's own IPv6 prefix, `fd7a:115c:a1e0`. */
internal fun isOverlayAddress(address: InetAddress): Boolean {
    val bytes = address.address.map { it.toInt() and 0xFF }
    return if (bytes.size == 4) {
        bytes[0] == 100 && bytes[1] and 0xC0 == 64
    } else {
        bytes.take(6) == listOf(0xFD, 0x7A, 0x11, 0x5C, 0xA1, 0xE0)
    }
}
