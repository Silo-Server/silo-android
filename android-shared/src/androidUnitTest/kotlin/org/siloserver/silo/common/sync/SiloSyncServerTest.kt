package org.siloserver.silo.common.sync

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

class SiloSyncServerTest {
    /** Use a disposable user on SILO_SYNC_TEST_SERVER_ONE. The code stays out of Gradle arguments. */
    @Test
    fun sharedDevRedeemIntroduceAndSignIn() = runBlocking {
        val file = System.getenv("SILO_SYNC_ANDROID_CODE_FILE")
        assumeTrue(!file.isNullOrBlank())
        val address = serviceOrigin(requireNotNull(System.getenv("SILO_SYNC_TEST_SERVER_ONE")))
        val join = SyncJoin.parse(File(requireNotNull(file)).readText(), address)
        require(join.address == address) { "The invitation belongs to another server" }
        val http = SyncHttp()
        val route = http.route(address, null, reached = true, key = true, consent = null)
        val first = SyncSignIn(route, "Android development test")
        val server = route.serverId
        val device = SyncSigningKey.fromSeed(SyncSigningKey.seed())
        val person = SyncSigningKey.fromSeed(SyncSigningKey.seed())
        val signed = first.authenticate(address, server, device, person, code = join.code)
        assertNotNull(signed.login)
        assertTrue(signed.personKeyId == person.kid)
        assertTrue(signed.login.user.id == signed.accountId)
        assertNotNull(signed.tlsPin)
        val second = SyncSignIn(http, "Android development second device")
        val other = SyncSigningKey.fromSeed(SyncSigningKey.seed())
        val introduced = second.authenticate(address, server, other, person,
            expectedAccount = signed.accountId, expectedPin = signed.tlsPin)
        assertNotNull(introduced.login)
        val again = second.authenticate(address, server, other, null,
            expectedAccount = signed.accountId, expectedPin = signed.tlsPin)
        assertNotNull(again.login)
        assertTrue(again.login.user.id == signed.accountId)
        assertEquals(2, http.request("$address/api/v2/auth/keys",
            headers = mapOf("Authorization" to "Bearer ${again.login.accessToken}")).body.objects("devices")
            .count { it.str("kid") == device.kid || it.str("kid") == other.kid })
    }
}
