package org.siloserver.silo.common.player.watchparty

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchPartyPlayerSupportTest {
    @Test
    fun `seeks this screen issued stay ours until they expire`() {
        var now = 0L
        val tracker = IssuedSeekTracker { now }
        tracker.note(30_000L)
        assertFalse(tracker.isExternal(30_000L))
        assertFalse(tracker.isExternal(30_400L), "Media3 may land slightly off the target")
        // The session reports the controller's seek a second time; still ours.
        assertFalse(tracker.isExternal(30_400L))
        // A headset skip that lands nowhere near an issued target.
        assertTrue(tracker.isExternal(40_000L))
        // Issued targets expire.
        now = IssuedSeekTracker.EXPIRY_MS + 1
        assertTrue(tracker.isExternal(30_000L))
    }
}
