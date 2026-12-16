package org.siloserver.silo.common.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.math.BigInteger
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okio.Buffer
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.pairing.RegistryCompanionPairingServerStore
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl

@RunWith(RobolectricTestRunner::class)
class SyncInvitationConsentTest {
    private val url = "https://media.example.com"
    private val device = SyncKey.fromScalar(SyncKey.scalar())
    private val pin = random()
    private val challenge = random()
    private val target = SyncAccount("deployment", "saved", "media.example.com", "Saved")

    private fun reply(envelope: JsonObject, signer: String): JsonObject {
        check(envelope.str("kid") == signer)
        val reply = envelope.str("payload").raw().json().str("reply_key").raw(65)
        val scalar = SyncKey.scalar()
        val ephemeral = SyncKey.fromScalar(scalar).point
        val curve = CustomNamedCurves.getByName("secp256r1")
        val secret = curve.curve.decodePoint(reply).multiply(BigInteger(1, scalar)).normalize().affineXCoord.encoded
        val key = (secret + ephemeral + reply).derive(challenge, "silo-sync-v1.reply")
        val user = emptyBody.set("id", "saved").set("username", "Saved").set("email", "s@example.com").set("role", "user")
        val tokens = emptyBody.set("access_token", "fresh").set("refresh_token", "rotated").set("expires_in", 3600).with("user" to user)
        val data = emptyBody.set("status", "signed_in").set("account_id", "saved").with("tokens" to tokens,
            "local_route" to emptyBody.set("spki_sha256", Base64.getEncoder().encodeToString(pin)))
        val sealed = key.seal(data.toString().encodeToByteArray(), byteArrayOf())
        return emptyBody.set("epk", ephemeral.b64()).set("nonce", sealed.copyOf(12).b64())
            .set("ciphertext", sealed.copyOfRange(12, sealed.size).b64())
    }

    @Test
    fun redeemReturnsTheAuthenticatedAccountWithoutChoosingProfileSharing() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("sync-join-review", Context.MODE_PRIVATE)
        check(prefs.edit().clear().commit())
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val vault = object : RecordVault {
            var state = emptyBody
            override fun read() = state
            override fun write(doc: JsonObject) { state = doc }
            override fun signingKey(id: String, create: Boolean) = device
            override fun lockAppKey(item: String) = error("Unexpected")
            override fun newWrapKey() = error("Unexpected")
            override fun wrapKey(info: JsonObject) = error("Unexpected")
        }
        val code = random().b64()
        val transport = SyncTransport { request ->
            val body = when (request.url.pathSegments.last()) {
                "identity" -> emptyBody.set("server_id", target.serverId)
                "capability" -> """{"server_id":"deployment","state":"available","protocol":"silo-sync-v1",
                    "signature_suites":["ES256"],"sealed_reply_suites":["P256-HKDF-SHA256-AES256GCM"],"app_codes":true}""".encodeToByteArray().json()
                "challenge" -> emptyBody.set("server_id", target.serverId).set("challenge", challenge.b64()).set("server_time", 1)
                "redeem" -> {
                    val requestBody = Buffer().also { request.body!!.writeTo(it) }.readByteArray().json()
                    val message = requestBody.value("message")
                    assertEquals(code, message.str("payload").raw().json().str("code"))
                    reply(message, requestBody.str("person_key").raw(65).kid())
                }
                "connections" -> emptyBody
                else -> error("Unexpected request")
            }
            SyncResponse(body, 200, null)
        }
        val phone = PhoneSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry),
            RegistryCompanionPairingServerStore(registry, tokens, barrier), object : CompanionDeviceLoginApprover {
                override suspend fun lookup(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun approve(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("Unexpected")
            }, barrier, object : CleartextOriginConsent {
                override suspend fun isApproved(origin: String) = false
            }, vault = vault, http = transport)
        val joined = phone.join(SyncJoin.parse(code, url))
        assertEquals(target, joined)
        assertEquals(joined, phone.state.value.accounts.single())
        val member = checkNotNull(vault.read().book().server(target.serverId)?.account(target.accountId))
        // Redeeming the invitation does not answer the profile choice.
        assertFalse("uses_profiles" in member)
        assertFalse(joined in phone.state.value.profileSharing)
    }
}
