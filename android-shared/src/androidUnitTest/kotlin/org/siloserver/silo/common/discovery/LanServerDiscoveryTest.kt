package org.siloserver.silo.common.discovery

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.api.ServerIdentityProbe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LanServerDiscoveryTest {
    private val dispatcher = StandardTestDispatcher()

    private class FakeBrowser : LanServiceBrowser {
        var events: LanServiceBrowser.Events? = null
        var starts = 0

        override fun start(events: LanServiceBrowser.Events) {
            starts++
            this.events = events
        }

        override fun stop() {
            events = null
        }

        override fun refresh() = Unit
    }

    /** Identity answers by URL; anything missing is unreachable. */
    private val identities = mutableMapOf<String, String>()
    private val names = mutableMapOf<String, String>()
    private val probed = mutableListOf<String>()
    private val browser = FakeBrowser()

    private fun discovery() = LanServerDiscovery(
        browser = browser,
        probeIdentity = { url ->
            probed += url
            identities[url]?.let { ServerIdentityProbe.Identity(it) } ?: ServerIdentityProbe.Unreachable
        },
        fetchName = { names[it] },
        dispatcher = dispatcher,
    )

    private fun ad(id: String?, vararg addresses: String, port: Int = 8090, name: String = "Silo") = LanAdvertisement(
        instanceName = name,
        addresses = addresses.toList(),
        port = port,
        attributes = buildMap {
            put("v", "1".encodeToByteArray())
            put("future", "x".encodeToByteArray())
            if (id != null) put("id", id.encodeToByteArray())
        },
    )

    private fun TestScope.resolve(key: String, advertisement: LanAdvertisement) {
        browser.events!!.resolved(key, advertisement)
        runCurrent()
    }

    @Test
    fun listsAnAdvertisementOnlyWhenItsAddressConfirmsTheAdvertisedId() = runTest(dispatcher) {
        identities["http://192.168.1.5:8090"] = "srv-a"
        identities["http://192.168.1.6:8090"] = "srv-b"
        names["http://192.168.1.5:8090"] = "Den"
        val discovery = discovery()
        discovery.start()

        resolve("a", ad("srv-a", "192.168.1.5"))
        // Advertises one deployment's id, but its address answers as another.
        resolve("spoof", ad("srv-a", "192.168.1.6", name = "Den"))
        advanceTimeBy(LanServerDiscovery.RETRY_DELAY_MS + 1)

        assertEquals(
            listOf(DiscoveredServer(serverId = "srv-a", name = "Den", url = "http://192.168.1.5:8090")),
            discovery.servers.value,
        )
        discovery.stop()
    }

    @Test
    fun originsPreferIpv4AndBracketRoutableIpv6() {
        assertEquals(
            listOf("http://192.168.1.5:8091", "http://[fd00::5]:8091"),
            lanOrigins(listOf("fd00::5%eth0", "fe80::abcd%wlan0", "/192.168.1.5", "192.168.1.5"), 8091),
        )
        assertTrue(lanOrigins(listOf("fe80::1"), 8090).isEmpty())
        assertTrue(lanOrigins(listOf("192.168.1.5"), 0).isEmpty())
        assertTrue(lanOrigins(listOf("silo-abc.local"), 8090).isEmpty())
        assertTrue(lanOrigins(listOf("127.0.0.1", "0.0.0.0", "224.0.0.251", "::1", "::", "ff02::fb"), 8090).isEmpty())
    }
}
