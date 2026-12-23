package org.siloserver.silo.common.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.siloserver.silo.common.diagnostics.DiagnosticsRedactor
import org.siloserver.silo.common.player.cast.requireCastUrlCredentialCompatibility

/** Contract v1 steps 7.7 and 9: a gateway URL reaches no receiver and no log with its token. */
class SiloDirectGuardsTest {
    private val gateway = "http://127.0.0.1:41234/d/GATEWAYTOKEN/api/v2/stream/s1"

    @Test
    fun `the Cast preparer refuses a loopback URL`() {
        assertFailsWith<IllegalArgumentException> { requireCastUrlCredentialCompatibility(gateway) }
        assertFailsWith<IllegalArgumentException> { requireCastUrlCredentialCompatibility("http://localhost:41234/d/T/x") }
        requireCastUrlCredentialCompatibility("https://silo.example/api/v2/stream/s1?token=t")
    }

    @Test
    fun `the diagnostics redactor removes the gateway token from a loopback URL`() {
        val redacted = DiagnosticsRedactor().sanitizeUrl(gateway)
        assertFalse("GATEWAYTOKEN" in redacted, redacted)
        assertEquals("http://127.0.0.1:41234/d/{token}/api/v2/stream/s1", redacted)
    }
}
