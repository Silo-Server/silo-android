package org.siloserver.silo.network.apiv2

import io.ktor.http.HttpProtocolVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The HTTP version a probe download negotiated, as a Silo Direct reading records it. */
class ProbeHttpProtocolTest {
    @Test
    fun theStackNamesEachVersionOrNone() {
        assertEquals(ProbeHttpProtocol.H1, HttpProtocolVersion.HTTP_1_0.probeProtocol())
        assertEquals(ProbeHttpProtocol.H1, HttpProtocolVersion.HTTP_1_1.probeProtocol())
        assertEquals(ProbeHttpProtocol.H2, HttpProtocolVersion.HTTP_2_0.probeProtocol())
        assertEquals(ProbeHttpProtocol.H3, HttpProtocolVersion.QUIC.probeProtocol())
        assertNull(HttpProtocolVersion.SPDY_3.probeProtocol())
    }
}
