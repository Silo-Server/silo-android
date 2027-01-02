package org.siloserver.silo.common.profiles

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * When the TV looks at its Watch Next row again. A time already past would
 * set the alarm off at once, over and over, for as long as playback goes on.
 */
class ProfileAwayExpiryCheckTest {
    private val hour = 60 * 60 * 1000L
    private val start = 1_000_000_000L

    @Test
    fun `a check that finds playback still going is followed by one a full interval later`() {
        val held = ProfileLaunchState(behavior = ProfileLaunchBehavior.AfterOneHour).away(start, stillInUse = true)
        assertEquals(start + hour, held.expiryCheckDueAtMs(start))

        val later = start + 5 * hour
        assertTrue(held.allowsWatchNext(later))
        assertEquals(later + hour, held.expiryCheckDueAtMs(later))
    }
}
