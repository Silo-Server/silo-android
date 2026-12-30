package org.siloserver.silo.android.ui.navigation

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.server.ServerEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhonePinLinkTest {
    private val code = "Ab3_-".repeat(8) + "xyz"
    private fun link(
        server: String = "server=S-HOME&",
        url: String = "https%3A%2F%2Fhome.example%2Fsilo%2F",
        code: String = this.code,
    ) = "silo://pin?${server}url=$url&code=$code"

    @Test
    fun aCompleteLinkIsReadAndPrintsNoSecret() {
        val parsed = assertNotNull(phonePinLinkOrNull(link()))
        assertEquals("S-HOME", parsed.serverId)
        assertEquals("https://home.example/silo", parsed.serverUrl)
        assertEquals(code, parsed.code)
        assertEquals("https://home.example/silo/unlock#$code", parsed.browserUrl)
        assertFalse(code in parsed.toString())
        assertNull(assertNotNull(phonePinLinkOrNull(link(server = ""))).serverId)
    }

    @Test
    fun theSavedServerIsFoundByIdentityWithNoneActive() = runTest {
        val home = ServerEntry(id = "a", url = "http://192.168.1.5:8090", verifiedServerId = "S-HOME")
        val other = ServerEntry(id = "b", url = "https://other.example", verifiedServerId = "S-OTHER")
        suspend fun find(raw: String, active: ServerEntry?, entries: List<ServerEntry> = listOf(other, home)) = savedServerFor(
            assertNotNull(phonePinLinkOrNull(raw)), active, entries,
            identityOf = { it.verifiedServerId },
            entriesWithIdentity = { id, among -> among.filter { it.verifiedServerId == id } },
        )
        for (active in listOf(null, home, other)) assertEquals(home, find(link(), active))
        // A server at the same address but another deployment isn't it.
        assertNull(find(link(server = "server=S-ELSE&", url = "https%3A%2F%2Fother.example"), other))
        assertEquals(other, find(link(server = "", url = "https%3A%2F%2Fother.example"), home))
        assertNull(find(link(server = ""), home))
        assertNull(find(link(), null, emptyList()))
    }

    @Test
    fun anythingElseIsRefused() {
        val bad = listOf(
            link(code = code.dropLast(1)),
            link(code = code + "a"),
            link(code = code.dropLast(1) + "%2B"),
            link(url = "javascript%3Aalert(1)"),
            link(url = "https%3A%2F%2Fuser%3Apw%40home.example"),
            link(url = "https%3A%2F%2Fhome.example%2F%3Fa%3Db"),
            link(url = "file%3A%2F%2F%2Fetc"),
            link(url = ""),
            link() + "&code=$code",
            link() + "#x",
            "silo://pin/extra?url=https%3A%2F%2Fhome.example&code=$code",
            "silo://pin?url=https%3A%2F%2Fhome.example",
            "silo://pin",
        )
        bad.forEach { assertNull(phonePinLinkOrNull(it), it) }
        // Still this feature's, so MainActivity handles them rather than routing them on.
        bad.forEach { assertTrue(isPhonePinLink(it), it) }
        listOf("silo://pinned?code=$code", "silo://device?code=1", "https://home.example/unlock", null)
            .forEach { assertFalse(isPhonePinLink(it)) }
    }
}
