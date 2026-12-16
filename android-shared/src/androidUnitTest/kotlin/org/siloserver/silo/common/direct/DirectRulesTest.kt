package org.siloserver.silo.common.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import java.io.IOException
import org.siloserver.direct.ConnectionPath
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.DirectCapabilityReadV2
import org.siloserver.silo.network.apiv2.DirectEnrollmentV2

class DirectRulesTest {

    @Test
    fun `the storage key spells each value's UTF-8 byte length before it`() {
        assertEquals(
            "silo-direct-v1:36:5f0c3c4e-8f43-4b8b-9a51-0d6e1f2a3b4c7:user-42",
            directStorageKey("5f0c3c4e-8f43-4b8b-9a51-0d6e1f2a3b4c", "user-42"),
        )
        // "é" is two bytes, "猫" three.
        assertEquals("silo-direct-v1:3:sé3:猫", directStorageKey("sé", "猫"))
    }

    @Test
    fun `the storage key cannot be read two ways`() {
        assertNotEquals(directStorageKey("ab", "c"), directStorageKey("a", "bc"))
        assertNotEquals(directStorageKey("1:a", "b"), directStorageKey("1", "a1:b"))
    }

    @Test
    fun `no client while any part of its identity is missing`() {
        val full = DirectAccount("entry", "local", "https://silo.example/base", "device", "server", "user", "profile", true)
        assertEquals("no_server", clientKeyOf(null).second)
        assertEquals("signed_out", clientKeyOf(full.copy(signedIn = false)).second)
        assertEquals("missing_device_id", clientKeyOf(full.copy(deviceId = " ")).second)
        assertEquals("missing_server_id", clientKeyOf(full.copy(serverId = null)).second)
        assertEquals("missing_account_id", clientKeyOf(full.copy(userId = "")).second)
        val key = clientKeyOf(full).first
        // The saved URL is passed as stored, path included.
        assertEquals(DirectClientKey("https://silo.example/base", "device", directStorageKey("server", "user")), key)
    }

    @Test
    fun `the connection path setting reads anything unknown as automatic`() {
        assertEquals(ConnectionPath.DIRECT_ONLY, connectionPathOf("direct_only"))
        assertEquals(ConnectionPath.AUTOMATIC, connectionPathOf("automatic"))
        assertEquals(ConnectionPath.AUTOMATIC, connectionPathOf("something_new"))
        assertEquals(ConnectionPath.AUTOMATIC, connectionPathOf(null))
    }

    @Test
    fun `expires_at reads with and without fractional seconds`() {
        assertEquals(1_796_983_200_000L, rfc3339UtcMillis("2026-12-11T10:00:00Z"))
        assertEquals(1_796_983_200_123L, rfc3339UtcMillis("2026-12-11T10:00:00.123456789Z"))
        assertEquals(1_796_983_200_500L, rfc3339UtcMillis("2026-12-11T10:00:00.5Z"))
        assertNull(rfc3339UtcMillis("tomorrow"))
    }

    @Test
    fun `a 200 answers with the ticket and its expiry`() {
        val answer = enrollAnswerOf(ApiResult.Success(DirectEnrollmentV2("ticket-1", "2026-12-11T10:00:00Z")))
        assertIs<EnrollAnswer.Ticket>(answer)
        assertEquals("ticket-1", answer.ticket)
        assertEquals(1_796_983_200_000L, answer.expiresAtUnixMs)
        // An expiry that can't be read is no ticket.
        assertEquals(EnrollAnswer.NoResponse, enrollAnswerOf(ApiResult.Success(DirectEnrollmentV2("ticket-1", "soon"))))
    }

    @Test
    fun `a problem answers with its code`() {
        for ((status, code) in listOf(
            409 to "direct_device_limit",
            409 to "direct_node_key_conflict",
            409 to "capability_disabled",
            403 to "permission_denied",
            401 to "session_expired",
            503 to "dependency_unavailable",
        )) {
            assertEquals(EnrollAnswer.Problem(code), enrollAnswerOf(ApiResult.Error(status, code, "detail")))
        }
        // A problem body that could not be read still came from the server.
        assertEquals(EnrollAnswer.Problem(""), enrollAnswerOf(ApiResult.Error(502, "", "")))
    }

    @Test
    fun `no response answers with an empty code`() {
        assertEquals(EnrollAnswer.NoResponse, enrollAnswerOf(ApiResult.NetworkError(IOException("reset"))))
        // Status 0: the app refused before or after the exchange.
        assertEquals(EnrollAnswer.NoResponse, enrollAnswerOf(ApiResult.Error(0, "identity_changed", "")))
    }

    @Test
    fun `only a 503 with Retry-After asks for a retry`() {
        assertEquals(CapabilityAnswer.RetryAfter(5), capabilityAnswerOf(DirectCapabilityReadV2.Refused(503, "dependency_unavailable", 5)))
        assertEquals(CapabilityAnswer.Failed("dependency_unavailable"), capabilityAnswerOf(DirectCapabilityReadV2.Refused(503, "dependency_unavailable", null)))
        assertEquals(CapabilityAnswer.Failed("status_500"), capabilityAnswerOf(DirectCapabilityReadV2.Refused(500, "", 5)))
        assertEquals(CapabilityAnswer.Failed("unreachable"), capabilityAnswerOf(DirectCapabilityReadV2.Unreachable))
        val document = capabilityAnswerOf(DirectCapabilityReadV2.Document("{\"state\":\"available\"}"))
        assertIs<CapabilityAnswer.Document>(document)
        assertEquals("{\"state\":\"available\"}", document.body)
    }
}
