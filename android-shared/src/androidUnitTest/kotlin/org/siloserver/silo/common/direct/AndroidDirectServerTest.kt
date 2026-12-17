package org.siloserver.silo.common.direct

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.siloserver.direct.ConnectionPath
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.DirectConnectionsV2Api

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
    private val requests = mutableListOf<String>()

    private val server = AndroidDirectServer(
        api = DirectConnectionsV2Api(
            HttpClient(
                MockEngine { request ->
                    requests += "${request.method.value} ${request.url.encodedPath}"
                    if (request.method == HttpMethod.Delete) respond("", HttpStatusCode.NoContent) else respond("{}", HttpStatusCode.OK)
                },
            ),
            ApiV2Gate(),
        ),
        authorities = object : DurableLoginAuthorityProvider {
            override suspend fun snapshotDurableLoginAuthority() = inUse?.let { DurableLoginAuthority("login-1", it) }
        },
        probeIdentity = { null },
    )

    @Test
    fun `the account's own login sends its calls`() = runTest {
        assertTrue(server.isOwnLogin(account))
        assertTrue(server.capability(account) is CapabilityAnswer.Document)
        assertEquals(WithdrawAnswer.DONE, server.withdraw(account))
        assertEquals(2, requests.size, "$requests")
    }

    @Test
    fun `no call goes out under a borrowed login, another account or another server`() = runTest {
        val others = listOf(
            null,
            own.copy(credentialGenerationId = "borrowed-1"),
            own.copy(accountId = "local-2"),
            own.copy(serverId = "entry-2"),
        )
        for (other in others) {
            inUse = other
            assertFalse(server.isOwnLogin(account), "$other")
            assertEquals(CapabilityAnswer.NoLogin, server.capability(account), "$other")
            assertEquals(EnrollAnswer.NoLogin, server.enroll(account, "nodekey:1", ConnectionPath.AUTOMATIC), "$other")
            assertEquals(WithdrawAnswer.NOT_SENT, server.withdraw(account), "$other")
        }
        assertEquals(emptyList(), requests)
    }
}
