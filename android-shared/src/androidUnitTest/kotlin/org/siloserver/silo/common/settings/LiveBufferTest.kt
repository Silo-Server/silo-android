package org.siloserver.silo.common.settings

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveBufferTest {
    @Test
    fun theServersDefaultIsNamedOnlyWhereItApplies() {
        assertTrue(LiveBuffer(seconds = 5, own = false, serverDefault = 5).followsServer)
        // The profile's value.
        assertFalse(LiveBuffer(seconds = 5, own = false, serverDefault = 0).followsServer)
        // This device's own, which can hide one of the profile, also when it equals the default.
        assertFalse(LiveBuffer(seconds = 10, own = true, serverDefault = 0).followsServer)
        assertFalse(LiveBuffer(seconds = 5, own = true, serverDefault = 5).followsServer)
    }
}
