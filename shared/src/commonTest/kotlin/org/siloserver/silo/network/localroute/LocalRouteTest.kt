package org.siloserver.silo.network.localroute

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.siloserver.silo.network.HttpOrigin

class LocalRouteTest {

    @Test
    fun localOriginsArePrivateIPv4OverHttpsOnTheSamePort() {
        assertEquals(HttpOrigin("https", "192.168.1.20", 8080), LocalRoute.localOriginForAddress("http://192.168.1.20:8080"))
        assertEquals(HttpOrigin("https", "10.0.0.5", 443), LocalRoute.localOriginForAddress("https://10.0.0.5"))
        assertEquals(HttpOrigin("https", "172.16.0.9", 80), LocalRoute.localOriginForAddress("http://172.16.0.9"))
        // Host names, public, CGNAT/tailnet, loopback and link-local addresses never qualify.
        listOf(
            "http://nas.local:8080",
            "https://media.example.com",
            "http://100.64.1.2:8080",
            "http://127.0.0.1:8080",
            "http://169.254.1.1:8080",
            "http://172.32.0.1:8080",
            "http://8.8.8.8:8080",
            "http://[fd00::1]:8080",
            "ftp://192.168.1.20",
        ).forEach { assertNull(LocalRoute.localOriginForAddress(it), it) }
    }

    @Test
    fun droppingTakesOnlyTheRouteThatFailed() {
        val state = LocalRouteState()
        val saved = HttpOrigin("https", "media.example.com", 443)
        val first = LocalRoute("server", saved, HttpOrigin("https", "192.168.1.20", 8080), generation = 1)
        val second = first.copy(generation = 2)
        state.publish(second)
        state.reportFailure(first)
        assertEquals(second, state.active.value)
        state.reportFailure(second)
        assertNull(state.active.value)
    }
}
