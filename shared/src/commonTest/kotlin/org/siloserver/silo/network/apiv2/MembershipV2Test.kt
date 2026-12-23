package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.*
import kotlin.test.*

class MembershipV2Test {
    @Test fun writesAreEmpty204SingleAttemptsAndAcknowledgementsRetainAuthority() = runTest {
        var scope = AuthScopeSnapshot("server", "p1", "https://example.invalid", null, identityGeneration = 1)
        val captured = scope
        val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = scope }
        val calls = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            assertEquals(true, request.attributes.getOrNull(SingleAttemptAttributeKey))
            assertEquals(captured, request.attributes.getOrNull(AuthScopeAttributeKey))
            calls += "${request.method.value} ${request.url.encodedPath}"
            if (calls.size == 4) scope = scope.copy(profileId = "p2", identityGeneration = 2)
            respond("", HttpStatusCode.NoContent)
        })
        try {
            val api = MembershipV2Api(client, ApiV2Gate.Unrestricted, tokens)
            assertIs<ApiResult.Success<*>>(api.addFavorite("item", captured))
            assertIs<ApiResult.Success<*>>(api.removeFavorite("item", captured))
            assertIs<ApiResult.Success<*>>(api.addToWatchlist("item", captured))
            assertIs<ApiResult.Success<Unit>>(api.removeFromWatchlist("item", captured))
            assertEquals("identity_changed", assertIs<ApiResult.Error>(api.addFavorite("item", captured)).error)
            assertEquals(listOf("PUT /api/v2/favorites/item", "DELETE /api/v2/favorites/item", "PUT /api/v2/watchlist/item", "DELETE /api/v2/watchlist/item"), calls)
        } finally { client.close() }
    }

    @Test fun expiredTokenIsRefreshedBeforeTheOnlyMembershipWrite() = runTest {
        val owner = AuthScopeSnapshot("server", "p1", "https://example.invalid", null)
        val saved = TokenManagerImpl().apply {
            setServerUrl(owner.serverUrl)
            saveTokens("expired", "refresh", 0)
        }
        val tokens = object : TokenManager by saved {
            override suspend fun snapshotCurrentScope() = owner
            override suspend fun accessTokenExpiresWithin(scope: AuthScopeSnapshot, marginMs: Long) =
                scope == owner && saved.accessTokenExpiresWithin(marginMs)
        }
        val paths = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            paths += request.url.encodedPath
            when {
                request.url.encodedPath == "/api/v2/auth/refresh" -> respond(
                    """{"access_token":"fresh","refresh_token":"rotated","expires_in":3600}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
                request.headers[HttpHeaders.Authorization] == "Bearer fresh" -> respond("", HttpStatusCode.NoContent)
                else -> respond("", HttpStatusCode.Unauthorized)
            }
        }) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) { tokenManager = tokens }
        }
        try {
            val api = MembershipV2Api(client, ApiV2Gate.Unrestricted, tokens)
            val result = api.addToWatchlist("item", owner)
            assertEquals(listOf("/api/v2/auth/refresh", "/api/v2/watchlist/item"), paths)
            assertIs<ApiResult.Success<Unit>>(result)
        } finally { client.close() }
    }

    @Test fun realAuthPluginRetriesDefaultReadButNeverMembershipMutation() = runTest {
        for (mutating in listOf(false, true)) {
            val tokens = TokenManagerImpl().apply {
                setServerUrl("https://example.invalid")
                setProfileId("p1")
                saveTokens("old-access", "refresh", 3600)
            }
            val paths = mutableListOf<String>()
            val client = HttpClient(MockEngine { request ->
                paths += request.url.encodedPath
                when {
                    request.url.encodedPath.endsWith("/auth/refresh") -> respond("""{"access_token":"new-access","refresh_token":"new-refresh","expires_in":3600}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                    request.headers[HttpHeaders.Authorization] == "Bearer new-access" -> respond("""{"item_id":"item","added_at":"date"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                    else -> respond("""{"type":"https://siloserver.org/problems/unauthorized","title":"Unauthorized","status":401}""", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/problem+json"))
                }
            }) {
                install(ContentNegotiation) { json(SiloJson) }
                install(SiloAuthPlugin) { tokenManager = tokens }
            }
            try {
                val api = MembershipV2Api(client, ApiV2Gate.Unrestricted, tokens)
                if (mutating) {
                    val result = assertIs<ApiResult.Error>(api.addFavorite("item"))
                    assertEquals(401, result.code); assertEquals("unauthorized", result.error)
                    assertEquals(listOf("/api/v2/favorites/item"), paths)
                } else {
                    assertIs<ApiResult.Success<*>>(api.favorite("item"))
                    assertEquals(listOf("/api/v2/favorites/item", "/api/v2/auth/refresh", "/api/v2/favorites/item"), paths)
                }
            } finally { client.close() }
        }
    }
}
