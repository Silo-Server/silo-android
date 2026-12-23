package org.siloserver.silo.common.direct

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.siloserver.silo.common.diagnostics.DiagnosticsRedactor
import org.siloserver.silo.common.player.DirectGatewayRoutes
import org.siloserver.silo.common.player.cast.requireCastUrlCredentialCompatibility
import org.siloserver.silo.common.player.prewarmMediaConnections

/** Contract v1 steps 7.7 and 9: a gateway URL reaches no receiver, no prewarm and no log with its token. */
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

    @Test
    fun `no prewarm is sent to a gateway origin`() = runTest {
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("".toResponseBody(null)).build()
        }.build()
        DirectGatewayRoutes.register("route", gateway) { true }
        try {
            prewarmMediaConnections(client, gateway, path = "/", useHead = true)
            assertEquals(0, calls.get())
            prewarmMediaConnections(client, "https://media.example/stream", path = "/", useHead = true)
            assertTrue(calls.get() > 0, "an ordinary origin is still warmed")
        } finally {
            DirectGatewayRoutes.clearForTest()
            client.dispatcher.executorService.shutdown()
        }
    }
}
