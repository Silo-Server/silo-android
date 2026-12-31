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

    /** A burst of 404s for "not on the list" can get the viewer's address banned. */
    @Test fun membershipIsReadWithoutA404() = runTest {
        val paths = mutableListOf<String>()
        val result = readBoth(paths) { path ->
            when (path) {
                "/api/v2/capabilities/personal-lists" -> """{"state":"available","membership_supported":true}"""
                "/api/v2/favorites/item/membership" ->
                    """{"item_id":"item","is_member":true,"added_at":"2026-12-01T00:00:00.000Z"}"""
                "/api/v2/watchlist/item/membership" -> """{"item_id":"item","is_member":false}"""
                else -> null
            }
        }
        assertEquals(ApiResult.Success(true) to ApiResult.Success(false), result)
        assertEquals(
            listOf(
                "/api/v2/capabilities/personal-lists", "/api/v2/favorites/item/membership", "/api/v2/watchlist/item/membership",
            ),
            paths,
        )
    }

    @Test fun aServerWithoutTheMembershipReadIsAskedForTheEntry() = runTest {
        val paths = mutableListOf<String>()
        val result = readBoth(paths) { path ->
            """{"item_id":"item","added_at":"2026-12-01T00:00:00.000Z"}""".takeIf { path == "/api/v2/favorites/item" }
        }
        assertEquals(ApiResult.Success(true) to ApiResult.Success(false), result)
        assertEquals(
            listOf("/api/v2/capabilities/personal-lists", "/api/v2/favorites/item", "/api/v2/watchlist/item"),
            paths,
        )
    }

    @Test fun explicitLackOfSupportUsesEntryReads() = runTest {
        val paths = mutableListOf<String>()
        val results = readBoth(paths) { path ->
            """{"membership_supported":false}""".takeIf { path == "/api/v2/capabilities/personal-lists" }
        }
        assertEquals(ApiResult.Success(false) to ApiResult.Success(false), results)
        assertEquals(listOf("/api/v2/capabilities/personal-lists", "/api/v2/favorites/item", "/api/v2/watchlist/item"), paths)
    }

    @Test fun missingMembershipIsNotANegativeAnswer() = runTest {
        val results = readBoth(mutableListOf()) { path ->
            """{"membership_supported":true}""".takeIf { path == "/api/v2/capabilities/personal-lists" }
        }
        assertEquals(listOf(404, 404), results.toList().map { (it as? ApiResult.Error)?.code })
    }

    @Test fun failedDiscoveryDoesNotProbeLegacyEntries() = runTest {
        val paths = mutableListOf<String>()
        val results = readBoth(paths, HttpStatusCode.ServiceUnavailable) { null }
        assertEquals(listOf(503, 503), results.toList().map { (it as? ApiResult.Error)?.code })
        assertTrue(paths.all { it == "/api/v2/capabilities/personal-lists" }, paths.toString())
    }

    private suspend fun readBoth(
        paths: MutableList<String>,
        failure: HttpStatusCode = HttpStatusCode.NotFound,
        answer: (String) -> String?,
    ): Pair<ApiResult<Boolean>, ApiResult<Boolean>> {
        val owner = AuthScopeSnapshot("server", "p1", "https://example.invalid", null)
        val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
        val client = HttpClient(MockEngine { request ->
            paths += request.url.encodedPath
            val body = answer(request.url.encodedPath)
            respond(
                body ?: "{}",
                if (body == null) failure else HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val api = MembershipV2Api(client, ApiV2Gate.Unrestricted, tokens)
            return api.isFavorite("item", owner) to api.isOnWatchlist("item", owner)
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
