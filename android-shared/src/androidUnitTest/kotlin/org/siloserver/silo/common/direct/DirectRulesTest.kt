package org.siloserver.silo.common.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import java.io.IOException
import org.siloserver.silo.network.ApiResult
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
    fun `a 200 answers with the ticket and its expiry`() {
        val answer = enrollAnswerOf(ApiResult.Success(DirectEnrollmentV2("ticket-1", "2026-12-11T10:00:00Z")))
        assertIs<EnrollAnswer.Ticket>(answer)
        assertEquals("ticket-1", answer.ticket)
        assertEquals(1_796_983_200_000L, answer.expiresAtUnixMs)
        // An expiry that can't be read is no ticket.
        assertEquals(EnrollAnswer.NoResponse, enrollAnswerOf(ApiResult.Success(DirectEnrollmentV2("ticket-1", "soon"))))
    }

    @Test
    fun `no response answers with an empty code`() {
        assertEquals(EnrollAnswer.NoResponse, enrollAnswerOf(ApiResult.NetworkError(IOException("reset"))))
        // Status 0: the app refused before or after the exchange.
        assertEquals(EnrollAnswer.NoResponse, enrollAnswerOf(ApiResult.Error(0, "identity_changed", "")))
    }

    @Test
    fun `a client is made only for a document that is available and allowed`() {
        assertNull(capabilityRefusal("""{"revision":"r","state":"available","allowed":true,"hosts":[]}"""))
        assertEquals("capability_unavailable", capabilityRefusal("""{"state":"disabled","allowed":false}"""))
        assertEquals("capability_unavailable", capabilityRefusal("""{"state":"something_new","allowed":true}"""))
        assertEquals("capability_unavailable", capabilityRefusal("""{"allowed":true}"""))
        assertEquals("capability_not_allowed", capabilityRefusal("""{"state":"available","allowed":false}"""))
        assertEquals("capability_not_allowed", capabilityRefusal("""{"state":"available"}"""))
        assertEquals("capability_unreadable", capabilityRefusal("[]"))
        assertEquals("capability_unreadable", capabilityRefusal(""))
    }
}
