package org.siloserver.silo.android.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DeviceLoginRouteParserTest {

    @Test
    fun serverHttpsDeviceTokenUrlRoutesToPairDevice() {
        // The issuing origin rides along so the pairing screen can refuse a
        // code that belongs to a server the user is not currently on.
        assertEquals(
            "pair_device?token=t1&serverOrigin=https%3A%2F%2Fsilo.example",
            deviceLoginPairRouteOrNull("https://silo.example/device?token=t1"),
        )
    }

    /**
     * A device-SHAPED link whose origin cannot be read must not parse at all.
     * It used to produce a route with no origin, which downstream reads as
     * "names no server" and pairs against whichever server is active — the
     * exact bypass the origin check exists to stop.
     */
    @Test
    fun `an https device link with no host does not parse`() {
        assertEquals(DeviceLoginScope.Invalid, deviceLoginScope("https:///device?code=ABCD"))
        assertNull(deviceLoginPairRouteOrNull("https:///device?code=ABCD"))
    }
}
