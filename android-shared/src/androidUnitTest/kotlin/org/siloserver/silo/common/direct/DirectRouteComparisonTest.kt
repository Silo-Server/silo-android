package org.siloserver.silo.common.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.siloserver.silo.common.profiles.InMemoryPrefs
import org.siloserver.silo.common.store.AccountScopedKeys

/** Where the comparison of the regular path with the direct one is kept. */
class DirectRouteComparisonTest {
    private val measured = 1_760_000_000_000L
    private val first = "11111111-1111-4111-8111-111111111111"
    private val second = "22222222-2222-4222-8222-222222222222"

    private fun comparison(regular: Int, direct: Int) = DirectRouteComparison(regular, direct, false, measured)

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
}
