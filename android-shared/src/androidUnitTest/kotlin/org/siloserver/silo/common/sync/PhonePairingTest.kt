package org.siloserver.silo.common.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.pairing.RegistryCompanionPairingServerStore
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.model.auth.DeviceLoginDecisionResponse
import org.siloserver.silo.model.auth.DeviceLoginLookupResponse
import org.siloserver.silo.model.auth.User
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl

@RunWith(RobolectricTestRunner::class)
class PhonePairingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("qr-approval", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
    private val barrier = DefaultIdentityTransitionBarrier()
    private val registry = AndroidServerRegistry(prefs, barrier)
    private val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
    private val url = "https://home.example"
    private val binding = random().b64()
    private val approved = CompletableDeferred<Unit>()
    private var bindingAvailable = true
    private val vault = object : RecordVault {
        var state = emptyBody
        override fun read() = state
        override fun write(doc: JsonObject) { state = doc }
        override fun lockAppKey(item: String) = error("Unexpected key access")
        override fun newWrapKey() = error("Unexpected key creation")
        override fun wrapKey(info: JsonObject) = error("Unexpected key access")
    }
    private val transport = SyncTransport { request ->
        when (request.url.toString()) {
            "$url/api/v2/system/identity" -> SyncResponse(emptyBody.set("server_id", "home"), 200, null)
            "$url/api/v2/auth/device/capability" -> SyncResponse(emptyBody.set("state", "available")
                .with("session_binding" to kotlinx.serialization.json.JsonPrimitive(bindingAvailable)), 200, null)
            else -> error("Unexpected request")
        }
    }
    private val approver = object : CompanionDeviceLoginApprover {
        override suspend fun lookup(destination: CompanionPairingDestination, code: String) = ApiResult.Success(
            DeviceLoginLookupResponse("pending", code, "match", serverId = "home", binding = binding))
        override suspend fun approve(destination: CompanionPairingDestination, code: String): ApiResult<DeviceLoginDecisionResponse> {
            val device = vault.read().book().objects("devices").single { it.str("kind") == "tv" }
            assertEquals(binding, device.rows("tv_bindings").single().str("binding"))
            approved.complete(Unit)
            return ApiResult.Success(DeviceLoginDecisionResponse("approved"))
        }
        override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("Unexpected denial")
    }
    private val phone = PhoneSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry),
        RegistryCompanionPairingServerStore(registry, tokens, barrier), approver, barrier, object : CleartextOriginConsent {
            override suspend fun isApproved(origin: String) = false
        }, vault = vault, http = transport)

    private suspend fun connect(
        purpose: String,
        receiver: suspend (SyncRelay) -> Unit,
        sender: suspend (String) -> Unit,
    ) = withTimeout(10_000) {
        SyncLanListener(InetAddress.getByName("127.0.0.1")).use { listener ->
            val key = PairCode(endpoint = listener.endpoint)
            coroutineScope {
                val remote = async {
                    listener.accept().use { socket ->
                        val peer = SyncRelay(transport, key, receiver = true, direct = socket)
                        val select = peer.receive()
                        assertEquals("select", select.str("type"))
                        peer.send("hello", emptyBody.set("intent", purpose).set("selectNonce", select.str("nonce"))
                            .set("tvName", "Office").set("tvDeviceId", "tv").set("state", "setup"))
                        receiver(peer)
                    }
                }
                sender(key.link)
                remote.await()
            }
        }
    }

    private suspend fun receiveLocalSignIn(peer: SyncRelay) {
        val push = peer.receive()
        assertEquals("pushServer", push.str("type"))
        assertEquals("sam", push.str("accountId"))
        assertEquals(EARLIEST, push.str("joinId"))
        assertFalse("storeURL" in push)
        peer.send("deviceStarted", emptyBody.set("serverURL", url).set("binding", binding)
            .set("userCode", "1234-5678").set("matchCode", "match"))
        approved.await()
        peer.send("serverResult", emptyBody.set("serverURL", url).set("status", "signedIn"))
        assertEquals("done", peer.receive().str("type"))
        peer.send("done")
    }

    @Test
    fun upgradedSavedSignInComparesAndCheckpointsOnTheOriginalSocketWithoutSync() = runBlocking {
        val server = registry.addOrUpdate(url, "Home")
        tokens.replaceAccountSession(serverId = server, accessToken = "access", refreshToken = "refresh",
            expiresIn = 3600, account = AccountSignIn("sam", "Sam"))
        connect("tv", ::receiveLocalSignIn) { link ->
            val request = assertIs<TvPairingRequest>(phone.preparePairing(link))
            val choice = phone.tvChoice(request)
            val selected = choice.resolve(choice.approvalSelection())
            var compared = false
            val results = phone.pairTv(request, selected) { approval ->
                assertFalse(approved.isCompleted)
                assertEquals("Office", approval.targetName)
                assertEquals("Sam", approval.accountName)
                assertEquals("1234-5678", approval.userCode)
                compared = true
                true
            }
            assertTrue(compared)
            assertEquals(mapOf(selected.single().key to TvOutcome.SignedIn), results)
            assertEquals(listOf("Sam · Home"), phone.state.value.devices.single().memberships)
            assertEquals("home", registry.entries.value.single().verifiedServerId)
            assertFalse(phone.state.value.enabled)
            assertTrue(phone.state.value.accounts.isEmpty())
            assertEquals("access", tokens.getAccessToken())
        }
    }

    @Test
    fun lostReceiptPreservesCleanupAndShowsUnconfirmedAccess() = runBlocking {
        val server = registry.addOrUpdate(url, "Home")
        tokens.replaceAccountSession(serverId = server, accessToken = "access", refreshToken = "refresh",
            expiresIn = 3600, account = AccountSignIn("sam", "Sam"))
        connect("tv", { peer ->
            assertEquals("pushServer", peer.receive().str("type"))
            peer.send("deviceStarted", emptyBody.set("serverURL", url).set("binding", binding)
                .set("userCode", "1234-5678").set("matchCode", "match"))
            approved.await()
            // The TV disconnects before returning serverResult.
        }) { link ->
            val request = assertIs<TvPairingRequest>(phone.preparePairing(link))
            val result = phone.pairTv(request, phone.tvAccounts()) { true }
            assertEquals(TvOutcome.Unconfirmed, result.values.single())
            val device = phone.state.value.devices.single()
            assertTrue(device.memberships.isEmpty())
            assertEquals(listOf("Sam · Home"), device.uncertainMemberships)
            val doc = vault.read().book()
            assertEquals(binding, doc.publicDevice(device.id).pendingSavedPairings(doc).single().str("binding"))
            assertFalse("tv_receipts" in doc)
        }
    }

    @Test
    fun legacyIdentityUsesItsOwnSavedScopeAndRejectsReplacementDuringLookup() = runBlocking {
        val server = registry.addOrUpdate(url, "Home")
        tokens.replaceAccountSession(serverId = server, accessToken = "legacy", refreshToken = "old", expiresIn = 3600)
        val store = RegistryCompanionPairingServerStore(registry, tokens, barrier)
        val before = store.snapshot().servers.single()
        val me = User("sam", "Sam", "", "user")
        assertFalse(before.accounts.single().hasServerUserId)
        val stale = before.resolveTvAccounts(registry, tokens, barrier) {
            tokens.replaceAccountSession(serverId = server, accessToken = "replacement", refreshToken = "fresh", expiresIn = 3600)
            me
        }
        assertFalse(stale.accounts.single().hasServerUserId)
        val resolved = before.resolveTvAccounts(registry, tokens, barrier) { scope ->
            assertEquals(server, scope.serverId)
            assertEquals(before.accounts.single().id, scope.accountId)
            assertEquals(null, scope.profileId)
            me
        }
        assertTrue(resolved.accounts.single().hasServerUserId)
        assertEquals("Sam", phone.tvAccounts().single().account.username)
        assertEquals("replacement", tokens.getAccessToken())
    }

    @Test
    fun anUnrelatedHostedRecordDoesNotCreateAnInboxForALocalLogin() = runBlocking {
        val server = registry.addOrUpdate(url, "Home")
        registry.setVerifiedServerId(server, "home")
        tokens.replaceAccountSession(serverId = server, accessToken = "access", refreshToken = "refresh",
            expiresIn = 3600, account = AccountSignIn("sam", "Sam"))
        val id = random(16).b64()
        val local = emptyBody.set("id", id).set("record", random(16).b64()).set("store", "https://store.example")
            .with("doc" to initialList(id, "Phone", stamp()))
        connect("tv", ::receiveLocalSignIn) { link ->
            val request = assertIs<TvPairingRequest>(phone.preparePairing(link))
            val selected = phone.tvAccounts().single()
            val outcomes = mutableListOf<TvOutcome>()
            SyncTvSender(transport, registry, approver).send(local, request, listOf(selected),
                { vault.write(local.queueTvCheckpoint(it, request)) }, { _, _ -> true }) { _, error -> outcomes += error }
            assertEquals(listOf<TvOutcome>(TvOutcome.SignedIn), outcomes)
            assertTrue(request.awaitingInbox.isEmpty())
            assertTrue(vault.read().rows("pending_tv_inboxes").isEmpty())
        }
    }

    @Test
    fun unsupportedServerEndsBeforeSendingAnyAccountDetails() = runBlocking {
        val server = registry.addOrUpdate(url, "Home")
        tokens.replaceAccountSession(serverId = server, accessToken = "access", refreshToken = "refresh",
            expiresIn = 3600, account = AccountSignIn("sam", "Sam"))
        bindingAvailable = false
        connect("tv", { peer ->
            assertEquals("done", peer.receive().str("type"))
            peer.send("done")
        }) { link ->
            val request = assertIs<TvPairingRequest>(phone.preparePairing(link, PairPurpose.Tv))
            val choice = phone.tvChoice(request)
            val selected = choice.resolve(choice.approvalSelection())
            val result = phone.pairTv(request, selected) { error("Unexpected approval") }
            assertEquals(mapOf(selected.single().key to TvOutcome.Unsupported), result)
            assertFalse(approved.isCompleted)
            assertTrue(phone.state.value.devices.isEmpty())
        }
    }

    @Test
    fun generalLinksRouteWithoutSharingAndSpecificScannersRejectMismatchedHellos() = runBlocking {
        for ((purpose, expected) in listOf("tv" to PairPurpose.Device, "device" to PairPurpose.Tv,
            "page" to PairPurpose.Tv, "tv" to PairPurpose.Page, "unknown" to null, "app" to null)) {
            connect(purpose, { peer -> assertFailsWith<IOException> { peer.receive() } }) { link ->
                assertFailsWith<WrongPairPurpose> { phone.preparePairing(link, expected) }
            }
        }
        connect("device", { peer ->
            peer.send("deviceInfo", emptyBody.set("kind", "tablet").set("name", "Tablet")
                .set("tokenHash", random().b64()).set("wrapKey", SyncKemKey.fromSeed(SyncKemKey.seed()).publicKey.b64()))
            assertFailsWith<IOException> { peer.receive() }
        }) { link ->
            val request = assertIs<DevicePairRequest>(phone.preparePairing(link))
            assertEquals("Tablet", request.name)
            request.disconnect()
        }
        connect("page", { peer -> assertFailsWith<IOException> { peer.receive() } }) { link ->
            val request = assertIs<PagePairRequest>(phone.preparePairing(link))
            var reviewed = false
            phone.openPage(request, object : PageReview {
                override suspend fun confirm(change: PagePrompt.Change): Boolean {
                    assertEquals(PageAction.Share, change.action)
                    reviewed = true
                    return false
                }
                override suspend fun choose(access: PagePrompt.Access) = error("Unexpected access")
            })
            assertTrue(reviewed)
        }
    }
}
