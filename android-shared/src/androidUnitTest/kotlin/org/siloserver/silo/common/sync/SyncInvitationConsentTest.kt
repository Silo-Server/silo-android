package org.siloserver.silo.common.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okio.Buffer
import java.security.SecureRandom
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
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
    private val deviceSeed = SyncSigningKey.seed()
    private val device = SyncSigningKey.fromSeed(deviceSeed)
    private val pin = random()
    private val challenge = random()
    private val target = SyncAccount("deployment", "saved", "media.example.com", "Saved")

    private fun reply(envelope: JsonObject, signer: String): JsonObject {
        check(envelope.str("kid") == signer)
        val reply = envelope.str("payload").raw().json().str("reply_key").raw(KEM_PUBLIC_KEY_LENGTH)
        val enc = MLKEMGenerator(SecureRandom()).generateEncapsulated(MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, reply))
        val epk = enc.encapsulation
        val key = (enc.secret + epk + reply).derive(challenge, "$SYNC_PROTOCOL_VERSION.reply")
        val user = emptyBody.set("id", "saved").set("username", "Saved").set("email", "s@example.com").set("role", "user")
        val tokens = emptyBody.set("access_token", "fresh").set("refresh_token", "rotated").set("expires_in", 3600).with("user" to user)
        val data = emptyBody.set("status", "signed_in").set("account_id", "saved").with("tokens" to tokens,
            "local_route" to emptyBody.set("spki_sha256", Base64.getEncoder().encodeToString(pin)))
        val sealed = key.seal(data.toString().encodeToByteArray(), byteArrayOf())
        return emptyBody.set("epk", epk.b64()).set("nonce", sealed.copyOf(12).b64())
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
            override fun signingKey(id: String, create: Boolean) = SyncSigningKey.fromSeed(deviceSeed)
            override fun lockAppKey(item: String) = error("Unexpected")
            override fun newWrapKey() = error("Unexpected")
            override fun wrapKey(info: JsonObject) = error("Unexpected")
        }
        val code = random().b64()
        val transport = SyncTransport { request ->
            val body = when (request.url.pathSegments.last()) {
                "identity" -> emptyBody.set("server_id", target.serverId)
                "capability" -> """{"server_id":"deployment","state":"available","protocol":"silo-sync-v2",
                    "signature_suites":["ML-DSA-44-SHA256-KID"],"sealed_reply_suites":["MLKEM768-HKDF-SHA256-AES256GCM"],"app_codes":true}""".encodeToByteArray().json()
                "challenge" -> emptyBody.set("server_id", target.serverId).set("challenge", challenge.b64()).set("server_time", 1)
                "redeem" -> {
                    val requestBody = Buffer().also { request.body!!.writeTo(it) }.readByteArray().json()
                    val message = requestBody.value("message")
                    assertEquals(code, message.str("payload").raw().json().str("code"))
                    reply(message, requestBody.str("person_key").raw(SIGNING_COMMITMENT_LENGTH).kid())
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
