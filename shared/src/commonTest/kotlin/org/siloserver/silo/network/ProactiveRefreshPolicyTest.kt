package org.siloserver.silo.network

import kotlin.test.Test
import kotlin.test.assertFalse

/**
 * The half-life clamp. A fixed margin against a token shorter than the margin
 * puts every request inside the refresh window, and every refresh rotates the
 * refresh token.
 */
class ProactiveRefreshPolicyTest {

    private val margin = 60_000L

    /**
     * Credentials stored before the lifetime field existed load with a null
     * lifetime. Guessing with the full margin is exactly how the storm starts -
     * and because a 5xx refresh never persists a lifetime, every request would
     * retry it for the whole outage. Stay reactive until an issuance says more.
     */
    @Test
    fun anUnknownLifetimeStaysReactive() {
        assertFalse(
            shouldRefreshProactively(30_000, lifetimeMs = null, marginMs = margin),
            "an upgraded install must not refresh on a lifetime it never recorded",
        )
        assertFalse(shouldRefreshProactively(90_000, lifetimeMs = null, marginMs = margin))
    }
}
