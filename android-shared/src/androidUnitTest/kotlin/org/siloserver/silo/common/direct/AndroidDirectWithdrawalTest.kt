package org.siloserver.silo.common.direct

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.DirectConnectionsV2Api
import org.siloserver.silo.repository.AuthRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class AndroidDirectWithdrawalTest {
    @Test
    fun aReplacementBetweenTheAuthorityCheckAndBearerReadStopsTheDelete() = runTest {
        val prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("direct-withdrawal", Context.MODE_PRIVATE)
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val url = "https://silo.example"
        val entry = registry.addOrUpdate(url)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        suspend fun signIn(login: String) = tokens.replaceAccountSession(
            serverId = entry,
            accessToken = "$login-access",
            refreshToken = "$login-refresh",
            expiresIn = 3600,
            profileId = "profile",
            account = AccountSignIn("user", "name"),
        )
        val accountId = signIn("first")
        val account = DirectAccount(entry, accountId, url, "device", "server", "user", "profile", true)
        val first = assertNotNull(tokens.snapshotDurableLoginAuthority())
        var replace = true
        val atBearerRead = object : TokenManager by tokens {
            override suspend fun getAccessTokenForScope(scope: AuthScopeSnapshot): String? {
                // The adapter already admitted the old login. Replace exactly its saved slot.
                if (replace) {
                    replace = false
                    assertEquals(accountId, signIn("second"))
                }
                return tokens.getAccessTokenForScope(scope)
            }
        }
        val requests = mutableListOf<String?>()
        val http = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Delete, request.method)
            assertEquals("/api/v2/direct-connections/enrollment", request.url.encodedPath)
            requests += request.headers[HttpHeaders.Authorization]
            respond("", HttpStatusCode.NoContent)
        }) {
            install(SiloAuthPlugin) { tokenManager = atBearerRead }
        }
        try {
            val auth = AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), tokens, registry)
            val server = AndroidDirectServer(DirectConnectionsV2Api(http, ApiV2Gate.Unrestricted), tokens) { null }
            val leaving = auth.captureSignOutTarget()
            assertEquals(WithdrawAnswer.REFUSED, server.withdraw(account, leaving))
            assertFalse(replace)
            assertTrue(requests.isEmpty())
            assertNull(tokens.getAccessTokenForScope(first.scope))
            assertNull(tokens.getRefreshTokenForScope(first.scope))
            assertTrue(server.hasReplacementLogin(account, leaving))

            assertEquals(WithdrawAnswer.DONE, server.withdraw(account, auth.captureSignOutTarget()))
            assertEquals("Bearer second-access", requests.single())
        } finally {
            http.close()
        }
    }
}
