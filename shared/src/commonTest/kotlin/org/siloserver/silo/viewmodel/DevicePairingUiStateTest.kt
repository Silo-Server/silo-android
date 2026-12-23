package org.siloserver.silo.viewmodel

import kotlin.test.Test
import kotlin.test.assertFalse

/**
 * Approving a device login is an irreversible grant of access to someone else's
 * session, so what makes it available is worth pinning down.
 */
class DevicePairingUiStateTest {

    @Test
    fun `a deep link cannot be approved before its lookup resolves`() {
        // The regression this pins: a silo://device?token=… link arrives with
        // the token already set and starts its lookup automatically. Gating on
        // "there is an identifier to submit" made Approve live from the first
        // frame — before the device name, IP or match code existed to show, so
        // the viewer would have been approving a request they could not see.
        val state = DevicePairingUiState(token = "tok_abc")
        assertFalse(state.canDecide)
    }
}
