package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.RequireSiloAuthAttributeKey
import org.siloserver.silo.network.SingleAttemptAttributeKey
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.getOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TrailerRefreshV2Test {
    private val owner = AuthScopeSnapshot("server", "viewer", "https://example.invalid", "proof")
    private var current = owner
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = current
    }

    @Test
    fun onlyAnAcceptedQueueReceiptStartsPolling() = runTest {
        var status = HttpStatusCode.Accepted
        var receipt = "queued"
        val client = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/v2/catalog/items/movie1/trailers/refresh", request.url.encodedPath)
            assertEquals(owner, request.attributes[AuthScopeAttributeKey])
            assertTrue(request.attributes[RequireSiloAuthAttributeKey])
            assertTrue(request.attributes[SingleAttemptAttributeKey])
            respond("""{"status":"$receipt"}""", status)
        })
        try {
            val api = CatalogV2Api(client, ApiV2Gate.Unrestricted, tokens)
            assertEquals(TrailerRefresh.Queued, api.refreshTrailers("movie1", owner).getOrNull())
            status = HttpStatusCode.OK
            assertIs<ApiResult.Error>(api.refreshTrailers("movie1", owner))
            receipt = "cooldown"
            assertEquals(TrailerRefresh.Cooldown, api.refreshTrailers("movie1", owner).getOrNull())
            receipt = "disabled"
            assertEquals(TrailerRefresh.Disabled, api.refreshTrailers("movie1", owner).getOrNull())
            status = HttpStatusCode.TooManyRequests
            assertEquals(429, assertIs<ApiResult.Error>(api.refreshTrailers("movie1", owner)).code)
        } finally {
            client.close()
        }
    }

    @Test
    fun changedProfileDiscardsTheReceiptAndPreventsFurtherReads() = runTest {
        var sends = 0
        val client = HttpClient(MockEngine {
            sends++
            current = owner.copy(profileId = "other")
            respond("""{"status":"queued"}""", HttpStatusCode.Accepted)
        })
        try {
            val api = CatalogV2Api(client, ApiV2Gate.Unrestricted, tokens)
            assertEquals("identity_changed", assertIs<ApiResult.Error>(api.refreshTrailers("movie1", owner)).error)
            assertEquals("identity_changed", assertIs<ApiResult.Error>(api.itemDetail("movie1", owner = owner)).error)
            assertEquals(1, sends)
        } finally {
            client.close()
        }
    }
}
