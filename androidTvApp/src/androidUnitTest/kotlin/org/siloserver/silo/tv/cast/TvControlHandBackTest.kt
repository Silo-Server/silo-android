package org.siloserver.silo.tv.cast

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvControlHandBackTest {
    private var now = 0L
    private val policy = TvControlHandBack { now }

    @Test
    fun backRejectsAnActiveHandshakeButKeepsSilentResumeEvenWithoutAnExistingController() {
        val beforeBack = policy.generation
        policy.takeControl(emptyList())
        assertFalse(policy.reject("silent", passive = true, beforeBack))
        assertTrue(policy.reject("active", passive = false, beforeBack))
        assertFalse(policy.reject("active", passive = false, policy.generation))
    }

    @Test
    fun missedGoodbyeAndLinkLostBeforeBackEachRejectOneActiveRetry() {
        policy.lost("roaming")
        now += 4_000
        policy.takeControl(listOf("unreachable"))
        assertFalse(policy.reject("other", false, policy.generation))
        for (phone in listOf("roaming", "unreachable")) {
            assertFalse(policy.reject(phone, true, policy.generation))
            assertTrue(policy.reject(phone, false, policy.generation))
            assertFalse(policy.reject(phone, false, policy.generation))
        }
    }

    @Test
    fun retryOutsideTheWindowOrAfterServerChangeIsAllowed() {
        policy.lost("old")
        now += 20_000
        policy.takeControl(listOf("recent"))
        assertFalse(policy.reject("old", false, policy.generation))
        now += 20_000
        assertFalse(policy.reject("recent", false, policy.generation))
        policy.takeControl(listOf("previous-server"))
        policy.reset()
        assertFalse(policy.reject("previous-server", false, policy.generation))
    }

    @Test
    fun recoveredLinkDoesNotLeaveARefusalForALaterBack() {
        policy.lost("phone")
        assertFalse(policy.reject("phone", false, policy.generation))
        policy.takeControl(emptyList())
        assertFalse(policy.reject("phone", false, policy.generation))
    }
}
