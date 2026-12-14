package org.siloserver.silo.common.pairing

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.siloserver.silo.common.sync.SyncLanFound
import org.siloserver.silo.common.sync.emptyBody
import org.siloserver.silo.common.sync.set
import org.siloserver.silo.common.sync.str
import org.siloserver.silo.common.sync.with
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.pairing.PairingMessage
import org.siloserver.silo.pairing.PairingReceiverState

class NearbyProtocolTest {
    private val hello = PairingMessage.Hello("TV", "device", PairingReceiverState.Setup, listOf(1, 2))
    private val local = destination("local", "http://192.168.1.20:8096")
    private val remote = destination("hosted", "https://media.example")
    private val sent = mutableListOf<PairingMessage>()
    private val consent = object : CleartextOriginConsent {
        override suspend fun isApproved(origin: String) = origin == local.server.url
    }
    private val identities = object : CompanionServerIdentitySource {
        override suspend fun identity(server: CompanionPairingServer) = server.id
        override suspend fun endpoints(server: CompanionPairingServer) = null
    }

    private fun destination(id: String, url: String) =
        CompanionPairingDestination(CompanionPairingServer(id, url, id), CompanionPairingAccount(id, "viewer", hasServerUserId = true))

    private fun membership(id: String, url: String) = emptyBody.set("server_id", id)
        .with("addresses" to JsonArray(listOf(emptyBody.set("url", url))))

    private fun channel() = SyncLanFound(object : PairingTransport {
        override val incoming = emptyFlow<PairingMessage>()
        override suspend fun send(message: PairingMessage) { sent += message }
        override fun close() = Unit
    }, false) { error("The greeting is already available") }

    @Test
    fun approvedLocalSetupLeavesTheFirstFrameForLegacyPush() = runTest {
        val other = membership("other", "https://other.example")
        for (servers in listOf(emptyList(), listOf(other))) {
            assertNull(channel().selectNearby(hello, listOf(local), consent, identities) { servers })
            assertTrue(sent.isEmpty())
        }
    }

    @Test
    fun membershipOrUnknownIdentityKeepsV2OnlyForCompatibleTargets() = runTest {
        suspend fun checkV2(choices: List<CompanionPairingDestination>, member: JsonObject, source: CompanionServerIdentitySource?) {
            val channel = channel()
            val plan = requireNotNull(channel.selectNearby(hello, choices, consent, source) { listOf(member) })
            assertEquals(listOf(local), plan.blocked)
            assertEquals(choices - local, plan.eligible)
            if (plan.eligible.isEmpty()) assertTrue(sent.isEmpty())
            else assertEquals("select", assertIs<PairingMessage.Found>(sent.removeAt(0)).fields.str("type"))
        }
        checkV2(listOf(local), membership("local", "https://other.example"), identities)
        checkV2(listOf(local), membership("other", local.server.url), identities)
        checkV2(listOf(local, remote), membership("hosted", "https://different.example"), identities)
        checkV2(listOf(local), membership("other", "https://other.example"), null)
    }

    @Test
    fun blockedHttpNeverStartsEitherProtocolAndEligibleHttpsSelectsV2() = runTest {
        suspend fun checkV2(greeting: PairingMessage.Hello, choice: CompanionPairingDestination) {
            val channel = channel()
            val plan = requireNotNull(channel.selectNearby(greeting, listOf(choice), consent, identities) {
                error("No membership read needed")
            })
            if (choice == remote) {
                assertEquals(listOf(choice), plan.eligible)
                assertEquals("select", assertIs<PairingMessage.Found>(sent.removeAt(0)).fields.str("type"))
            } else {
                assertEquals(listOf(choice), plan.blocked)
                assertTrue(sent.isEmpty())
            }
        }
        checkV2(hello.copy(state = PairingReceiverState.Login), local)
        checkV2(hello.copy(supportedVersions = listOf(2)), local)
        checkV2(hello, destination("unapproved", "http://192.168.1.20:1234"))
        checkV2(hello, destination("public", "http://media.example"))
        checkV2(hello, remote)
    }

    @Test
    fun failedOrCancelledLookupDoesNotStartAnUnverifiedPairing() = runTest {
        assertFailsWith<IOException> { channel().selectNearby(hello, listOf(local), consent, identities) { throw IOException() } }
        assertFailsWith<CancellationException> {
            channel().selectNearby(hello, listOf(local), consent, identities) { throw CancellationException() }
        }
        assertTrue(sent.isEmpty())
    }
}
