package org.siloserver.silo.android.push

import kotlin.test.Test
import kotlin.test.assertNull

/**
 * A notification must be attributed to its issuer completely or not at all — a
 * missing component is a wildcard at delivery, so a half-attributed
 * notification can act under an identity that never generated it.
 */
class PushNotificationAttributionTest {

    /**
     * The original misattribution: a push issued by A arriving while B is active
     * misses its lookup, and falling back to the active profile stamped it as
     * B's and navigated into B's library.
     */
    @Test
    fun `a lookup miss does not fall back to the active profile`() {
        assertNull(
            pushNotificationAttribution(
                rowProfileId = null,
                serverIdBefore = "server-b",
                identityGenerationBefore = 7L,
                serverIdAfter = "server-b",
                identityGenerationAfter = 7L,
            ),
        )
    }

    /**
     * A→B→A leaves the server id looking untouched, which is why generations
     * are compared rather than ids alone.
     */
    @Test
    fun `an A to B to A round trip is detected`() {
        assertNull(
            pushNotificationAttribution(
                rowProfileId = "kids",
                serverIdBefore = "server-a",
                identityGenerationBefore = 7L,
                serverIdAfter = "server-a",
                identityGenerationAfter = 9L,
            ),
        )
    }
}
