package org.siloserver.silo.android.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.siloserver.silo.common.cast.SiloCastPairingLink
import org.siloserver.silo.common.cast.SiloCastTarget
import org.siloserver.silo.common.cast.SiloCastTransport

class SiloCastRememberedRokuTest {
    private val link = checkNotNull(
        SiloCastPairingLink.parse(
            "silo://cast?v=2&host=192.168.1.20&port=52817&id=roku-1&name=Den%20Roku&server=c3J2&security=sealed&key=AAAQEAYEAUDAOCAJBIFQYDIOB4",
        ),
    )

    @Test
    fun aPlainAdvertisementDoesNotDowngradeAPairedRoku() {
        val found = SiloCastTarget(deviceId = "roku-1", name = "Den Roku", host = "192.168.1.66", port = 52817, version = 2, transport = SiloCastTransport.Plain)
        val merged = SiloCastRememberedRoku.merge(listOf(found), listOf(SiloCastRememberedRoku.from(link))).single()
        assertEquals(SiloCastTransport.Sealed, merged.transport)
        assertEquals("be45cb26", merged.keyId)
        assertEquals("192.168.1.66", merged.host)
    }

    @Test
    fun thePairingKeyNeverReachesALogLine() {
        val roku = SiloCastRememberedRoku.from(link)
        assertFalse("AAAQ" in roku.toString())
    }
}
