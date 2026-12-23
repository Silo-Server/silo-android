package org.siloserver.silo.player

import org.siloserver.silo.player.DolbyVisionPolicy.Snapshot
import kotlin.test.Test
import kotlin.test.assertEquals

/** Mirrors silo-apple's DolbyVisionPolicyTests — Apple is authoritative. */
class DolbyVisionPolicyTest {

    @Test
    fun advertisableProfilesKeepsOnlyProfile5WhenOff() {
        val off = Snapshot(dolbyVisionEnabled = false)
        assertEquals(listOf(5), DolbyVisionPolicy.advertisableProfiles(listOf(5, 7, 8), off))
        assertEquals(listOf(5, 7, 8), DolbyVisionPolicy.advertisableProfiles(listOf(5, 7, 8), Snapshot()))
    }
}
