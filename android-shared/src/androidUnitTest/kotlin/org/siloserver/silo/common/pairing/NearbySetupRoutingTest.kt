package org.siloserver.silo.common.pairing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.sync.*
import org.siloserver.silo.model.auth.DeviceLoginDecisionResponse
import org.siloserver.silo.model.auth.DeviceLoginLookupResponse
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.pairing.PairingMessage
import org.siloserver.silo.pairing.PairingReceiverState
import org.siloserver.silo.pairing.PairingServerStatus

@RunWith(RobolectricTestRunner::class)
class NearbySetupRoutingTest {
    private val local = CompanionPairingServer("local", "http://192.168.1.20:8096", "Studio", isActive = true)
    private val secure = "https://media.example.com"
    private val binding = random().b64()
    private val received = Channel<PairingMessage>(Channel.UNLIMITED)
    private val sent = mutableListOf<PairingMessage>()
    private val confirmations = mutableListOf<CompanionPairingApproval>()
    private val approvals = mutableListOf<String>()

    private fun reply(type: String, seq: Long, ack: Long, fields: JsonObject = emptyBody) {
        val message = fields.set("type", type).set("v", 2).set("seq", seq).set("ack", ack)
        received.trySend(PairingMessage.Found(message)).getOrThrow()
    }

    private val transport = object : PairingTransport {
        override val incoming = received.consumeAsFlow()
        override suspend fun send(message: PairingMessage) {
            sent += message
            when (message) {
                is PairingMessage.PushServer -> received.send(PairingMessage.DeviceStarted(message.serverURL, "CODE", "MATCH"))
                is PairingMessage.Found -> when (message.fields.str("type")) {
                    "pushServer" -> reply("deviceStarted", 2, 2, emptyBody.set("serverURL", secure)
                        .set("binding", binding).set("userCode", "CODE").set("matchCode", "MATCH"))
                    "done" -> reply("done", 4, 3)
                }
                else -> Unit
            }
        }
        override fun close() { received.close() }
    }

    private val approver = object : CompanionDeviceLoginApprover {
        override suspend fun lookup(destination: CompanionPairingDestination, code: String) = ApiResult.Success(
            DeviceLoginLookupResponse(status = "pending", userCode = code, matchCode = "MATCH", binding = binding))
        override suspend fun approve(destination: CompanionPairingDestination, code: String): ApiResult<DeviceLoginDecisionResponse> {
            approvals += destination.server.url
            if (destination.server.id == local.id) {
                received.send(PairingMessage.ServerResult(local.url, PairingServerStatus.SignedIn, null))
            } else reply("serverResult", 3, 2, emptyBody.set("serverURL", secure).set("status", "signedIn"))
            return ApiResult.Success(DeviceLoginDecisionResponse("approved"))
        }
        override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("unexpected")
    }

    private suspend fun setup(mixed: Boolean, consented: Boolean, localIdentity: String?) = withTimeout(10_000) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("nearby-routing", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val server = registry.addOrUpdate(secure, "Home")
        registry.setVerifiedServerId(server, "home")
        tokens.replaceAccountSession(serverId = server, accessToken = "access", refreshToken = "refresh",
            expiresIn = 3600, account = AccountSignIn("sam", "Sam"))
        val store = RegistryCompanionPairingServerStore(registry, tokens, barrier)
        val source = object : CompanionPairingServerStore {
            override suspend fun snapshot() = CompanionPairingServerSnapshot(local.id,
                listOf(local) + if (mixed) store.snapshot().servers else emptyList())
        }
        val identities = object : CompanionServerIdentitySource {
            override suspend fun identity(server: CompanionPairingServer) = if (server.id == local.id) localIdentity else "home"
            override suspend fun endpoints(server: CompanionPairingServer) = null
        }
        val id = random(16).b64()
        val now = stamp()
        val membership = emptyBody.set("server_id", "home").set("account_id", "sam").set("server_name", "Home")
            .set("address", secure).set("at", now).set("device_kid", random(16).b64()).set("tls_pin", random().b64())
        val vault = object : RecordVault {
            var state = emptyBody.set("id", id).with("doc" to initialList(id, "Phone", now).applyAccount(membership, id))
            override fun read() = state
            override fun write(doc: JsonObject) { state = doc }
            override fun lockAppKey(item: String) = error("unexpected")
            override fun newWrapKey() = error("unexpected")
            override fun wrapKey(info: JsonObject) = error("unexpected")
        }
        val phone = PhoneSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry),
            source, approver, barrier, object : CleartextOriginConsent {
                override suspend fun isApproved(origin: String) = consented && origin == local.url
            }, vault = vault, http = SyncTransport { request ->
                when (request.url.toString()) {
                    "$secure/api/v2/system/identity" -> SyncResponse(emptyBody.set("server_id", "home"), 200, null)
                    "$secure/api/v2/auth/device/capability" -> SyncResponse(emptyBody.set("state", "available")
                        .with("session_binding" to kotlinx.serialization.json.JsonPrimitive(true)), 200, null)
                    else -> error("Unexpected request")
                }
            })
        received.send(PairingMessage.Hello("TV", "tv", PairingReceiverState.Setup, listOf(1, 2), "androidtv"))
        CompanionPairingCoordinator(source, approver, { transport }, identities, phone).pair(
            CompanionPairingTarget("tv", "TV", "127.0.0.1", 9999, acceptsAccounts = true),
            chooseAccounts = { choice -> choice.destinations.map { it.key }.toSet() },
            confirmMatch = { confirmations += it; true },
        )
    }

    @Test
    fun approvedPrivateServerOutsideSyncStartsWithLegacyPush() = runBlocking {
        val result = setup(mixed = false, consented = true, localIdentity = "studio")
        assertEquals(CompanionPairingResult.Completed(1), result)
        assertEquals(local.url, assertIs<PairingMessage.PushServer>(sent.first()).serverURL)
        assertEquals(PairingMessage.Done, sent.last())
        assertEquals(listOf(local.url), approvals)
    }

    @Test
    fun membershipForcesV2AndOnlyTheEligibleServerIsApproved() = runBlocking {
        val result = assertIs<CompanionPairingResult.Completed>(setup(mixed = true, consented = true, localIdentity = "studio"))
        assertEquals(1, result.serverCount)
        assertEquals(local.displayName, result.failures.single().serverName)
        assertEquals(listOf("select", "pushServer", "done"), sent.map { assertIs<PairingMessage.Found>(it).fields.str("type") })
        assertEquals(secure, (sent[1] as PairingMessage.Found).fields.str("serverURL"))
        val prompt = confirmations.single()
        assertEquals("Home", prompt.serverName)
        assertEquals(1, prompt.total)
        assertEquals(1, prompt.position)
        assertFalse(prompt.isFollowUp)
        assertEquals(listOf(secure), approvals)
    }

    @Test
    fun unknownIdentityLeavesNoRouteAndSendsNothing() = runBlocking {
        assertIs<CompanionPairingResult.Failed>(setup(mixed = false, consented = true, localIdentity = null))
        assertTrue(sent.isEmpty() && confirmations.isEmpty() && approvals.isEmpty())
    }

    @Test
    fun privateAddressStillRequiresPriorConsent() = runBlocking {
        assertIs<CompanionPairingResult.Failed>(setup(mixed = false, consented = false, localIdentity = "studio"))
        assertTrue(sent.isEmpty() && confirmations.isEmpty() && approvals.isEmpty())
    }
}
