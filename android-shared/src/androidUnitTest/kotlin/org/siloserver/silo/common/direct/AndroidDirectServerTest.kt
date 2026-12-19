package org.siloserver.silo.common.direct

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.siloserver.direct.ConnectionPath
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.DirectConnectionsV2Api
import org.siloserver.silo.repository.AuthRepository

class AndroidDirectServerTest {

    private val account = DirectAccount(
        entryId = "entry-1",
        localAccountId = "local-1",
        baseUrl = "https://silo.example",
        deviceId = "device-1",
        serverId = "server-1",
        userId = "user-1",
        profileId = "profile-1",
        signedIn = true,
    )
    private val own = AuthScopeSnapshot(
        serverId = "entry-1",
        profileId = "profile-1",
        serverUrl = "https://silo.example",
        profileToken = null,
        accountId = "local-1",
    )
    private var inUse: AuthScopeSnapshot? = own
    private var login = "login-1"
    private val requests = mutableListOf<String>()

    private val http = HttpClient(
        MockEngine { request ->
            requests += "${request.method.value} ${request.url.encodedPath}"
            if (request.method == HttpMethod.Delete) respond("", HttpStatusCode.NoContent) else respond("{}", HttpStatusCode.OK)
        },
    )
    private val auth = AuthRepository(
        AuthApi(http, ApiV2Gate.Unrestricted),
        object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = inUse
            override suspend fun loginSessionId(serverId: String) = login
        },
    )
    private val server = AndroidDirectServer(
        api = DirectConnectionsV2Api(http, ApiV2Gate()),
        authorities = object : DurableLoginAuthorityProvider {
            override suspend fun snapshotDurableLoginAuthority() = inUse?.let { DurableLoginAuthority(login, it) }
        },
        probeIdentity = { null },
    )

    @AfterTest fun tearDown() = http.close()

    @Test
    fun `the account's own login sends its calls`() = runTest {
        assertTrue(server.isOwnLogin(account))
        assertTrue(server.capability(account) is CapabilityAnswer.Document)
        assertEquals(WithdrawAnswer.DONE, server.withdraw(account, auth.captureSignOutTarget()))
        assertEquals(2, requests.size, "$requests")
    }

    @Test
    fun `a withdrawal cannot use a replacement login on the same account`() = runTest {
        val leaving = auth.captureSignOutTarget()
        assertFalse(server.hasReplacementLogin(account, leaving))
        login = "login-2"
        assertTrue(server.isOwnLogin(account))
        assertTrue(server.hasReplacementLogin(account, leaving))
        assertEquals(WithdrawAnswer.NOT_SENT, server.withdraw(account, leaving))
        assertEquals(WithdrawAnswer.NOT_SENT, server.withdraw(account, null))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `no call goes out under a borrowed login, another account or another server`() = runTest {
        val leaving = auth.captureSignOutTarget()
        val others = listOf(
            null,
            own.copy(credentialGenerationId = "borrowed-1"),
            own.copy(accountId = "local-2"),
            own.copy(serverId = "entry-2"),
        )
        for (other in others) {
            inUse = other
            assertFalse(server.isOwnLogin(account), "$other")
            assertFalse(server.hasReplacementLogin(account, leaving), "$other")
            assertEquals(CapabilityAnswer.NoLogin, server.capability(account), "$other")
            assertEquals(EnrollAnswer.NoLogin, server.enroll(account, "nodekey:1", ConnectionPath.AUTOMATIC), "$other")
            assertEquals(WithdrawAnswer.NOT_SENT, server.withdraw(account, leaving), "$other")
        }
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `a different account signing out cannot establish a replacement login`() = runTest {
        inUse = own.copy(accountId = "local-2")
        val leaving = auth.captureSignOutTarget()
        inUse = own
        login = "login-2"
        assertTrue(server.isOwnLogin(account))
        assertFalse(server.hasReplacementLogin(account, leaving))
    }
}
