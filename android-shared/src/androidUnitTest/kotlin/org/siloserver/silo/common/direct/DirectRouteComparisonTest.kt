package org.siloserver.silo.common.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.net.InetAddress
import kotlin.test.assertNotEquals
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.common.player.networkLinkKey
import org.siloserver.silo.common.profiles.InMemoryPrefs
import org.siloserver.silo.common.store.AccountScopedKeys

/** When the regular path is much faster than the direct one, for how long that stands, and where it is kept. */
class DirectRouteComparisonTest {
    private val measured = 1_760_000_000_000L
    private val day = 24 * 60 * 60 * 1000L
    private val first = "11111111-1111-4111-8111-111111111111"
    private val second = "22222222-2222-4222-8222-222222222222"

    private fun comparison(regular: Int, direct: Int, lowerBound: Boolean = false, at: Long = measured) =
        DirectRouteComparison(regular, direct, lowerBound, at)

    @Test
    fun `regular has to be twice as fast as a slow direct result`() {
        assertTrue(comparison(120_000, 60_000).prefersRegular)
        assertFalse(comparison(119_999, 60_000).prefersRegular)
        assertTrue(comparison(900_000, 99_999).prefersRegular)
        assertFalse(comparison(900_000, 100_000).prefersRegular, "fast enough for any video")
        assertFalse(comparison(900_000, 60_000, lowerBound = true).prefersRegular, "how fast direct is was never seen")
        assertTrue(comparison(1_000_000, 100).prefersRegular)
    }

    @Test
    fun `a comparison stands for a day when it chose regular and a week otherwise`() {
        val regular = comparison(400_000, 50_000)
        assertTrue(regular.isCurrent(measured + day - 1))
        assertFalse(regular.isCurrent(measured + day))
        val direct = comparison(100_000, 100_000)
        assertTrue(direct.isCurrent(measured + 7 * day - 1))
        assertFalse(direct.isCurrent(measured + 7 * day))
        assertFalse(direct.isCurrent(measured - 1), "a clock set back")
    }

    @Test
    fun `each account keeps its own comparison of each network, across restarts`() {
        val prefs = InMemoryPrefs()
        fun store() = DirectRouteComparisonStore(nowEpochMs = { measured }) { prefs }
        store().record(first, "home", comparison(484_000, 160_000))
        store().record(first, "office", comparison(328_000, 442_000))

        assertEquals(comparison(484_000, 160_000), store().current(first, "home"))
        assertEquals(comparison(328_000, 442_000), store().current(first, "office"))
        assertNull(store().current(first, "elsewhere"))
        assertNull(store().current(second, "home"))
        // The key carries the account's token, so the account's sign-out purge removes it.
        assertEquals(setOf(first), AccountScopedKeys.accountIdsIn(prefs.all.keys.single()))
    }

    @Test
    fun `an outdated comparison is not given, and a new one replaces it`() {
        var now = measured
        val store = DirectRouteComparisonStore(nowEpochMs = { now }, prefs = InMemoryPrefs().let { { it } })
        store.record(first, "home", comparison(484_000, 60_000))
        now += day
        assertNull(store.current(first, "home"))
        store.record(first, "home", comparison(100_000, 160_000, at = now))
        assertEquals(false, store.current(first, "home")?.prefersRegular)
    }

    @Test
    fun `the newest networks are kept, and the oldest makes room`() {
        val limit = DirectRouteComparisonStore.NETWORK_LIMIT
        val prefs = InMemoryPrefs()
        val store = DirectRouteComparisonStore(nowEpochMs = { measured + 60 }) { prefs }
        for (index in 0..limit) store.record(first, "network-$index", comparison(100_000, 100_000, at = measured + index))
        assertNull(store.current(first, "network-0"))
        for (index in 1..limit) assertEquals(measured + index, store.current(first, "network-$index")?.measuredAtEpochMs)
    }

    @Test
    fun `a value that cannot be read is no comparison`() {
        val prefs = InMemoryPrefs()
        prefs.edit().putString(DirectRouteComparisonStore.key(first), "not json").commit()
        val store = DirectRouteComparisonStore(nowEpochMs = { measured }) { prefs }
        assertNull(store.current(first, "home"))
        store.record(first, "home", comparison(100_000, 100_000))
        assertEquals(comparison(100_000, 100_000), store.current(first, "home"))
    }

    @Test
    fun `a network keeps its comparison through a reconnect, and another router is another network`() {
        fun wifi(connection: Long, vararg routers: String) = PlaybackNetworkSnapshot(
            connected = true, transport = "wifi", networkId = connection,
            linkKey = networkLinkKey("wlan0", routers.map(InetAddress::getByName)),
        )
        val home = comparisonNetworkKey(wifi(1, "192.168.1.1", "fe80::1"))
        assertEquals(home, comparisonNetworkKey(wifi(2, "fe80::1", "192.168.1.1")))
        assertNotEquals(home, comparisonNetworkKey(wifi(1, "192.168.50.1")))
        assertNotEquals(home, comparisonNetworkKey(wifi(1, "192.168.1.1", "fe80::1").copy(metered = true)))
        // With no link to go by, each connection is a network of its own.
        assertNotEquals(
            comparisonNetworkKey(wifi(1).copy(linkKey = null)),
            comparisonNetworkKey(wifi(2).copy(linkKey = null)),
        )
    }
}
