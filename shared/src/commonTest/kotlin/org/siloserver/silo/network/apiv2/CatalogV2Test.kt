package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.ApiResult
import kotlin.test.*

class CatalogV2Test {
    private fun body(next: String? = null) = """{"items":[{"content_id":"m1","type":"movie","title":"Film"}],"page":{"has_more":${next != null}${next?.let { ",\"next_cursor\":\"$it\"" } ?: ""}},"total":10,"total_exact":false,"window_cursor":"window"}"""

    @Test fun getSortAndOpaqueContinuationKeepQuery() = runTest {
        var count = 0
        val client = HttpClient(MockEngine { request ->
            assertEquals("/api/v2/catalog", request.url.encodedPath)
            assertEquals("-year", request.url.parameters["sort"])
            assertEquals("p1", request.url.parameters["person_id"])
            assertNull(request.url.parameters["order"])
            assertNull(request.url.parameters["offset"])
            assertNull(request.url.parameters["snapshot"])
            assertEquals(if (count++ == 0) null else "next", request.url.parameters["cursor"])
            respond(body(if (count == 1) "next" else null), headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val api = CatalogV2Api(client, ApiV2Gate.Unrestricted)
        val query = CatalogQueryV2(source = "person", personId = "p1", sort = "year", order = "desc")
        val first = assertIs<ApiResult.Success<CatalogPageV2<*>>>(api.browse(query)).data
        assertEquals("window", first.windowCursor)
        assertFalse(first.totalExact)
        assertIs<ApiResult.Error>(api.browse(query.copy(q = "changed"), first.continuation))
        val second = assertIs<ApiResult.Success<CatalogPageV2<*>>>(api.browse(query, first.continuation)).data
        assertNull(second.continuation)
        assertEquals(2, count)
        client.close()
    }

    @Test fun malformedAndRepeatedContinuationFailWithoutRestart() = runTest {
        var count = 0
        val client = HttpClient(MockEngine {
            count++
            respond(body("same"), headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val api = CatalogV2Api(client, ApiV2Gate.Unrestricted)
        val first = assertIs<ApiResult.Success<CatalogPageV2<*>>>(api.browse(CatalogQueryV2())).data
        assertEquals("invalid_cursor", assertIs<ApiResult.Error>(api.browse(CatalogQueryV2(), first.continuation)).error)
        assertEquals(2, count)
        client.close()
    }

    @Test fun viewerChangeRejectsContinuationBeforeSending() = runTest {
        var identity = org.siloserver.silo.network.AuthScopeSnapshot("server", "p1", "https://example.invalid", null, identityGeneration = 1)
        val tokens = object : org.siloserver.silo.network.TokenManager by org.siloserver.silo.network.TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = identity
        }
        var calls = 0
        val client = HttpClient(MockEngine {
            calls++
            respond(body("next"), headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val api = CatalogV2Api(client, ApiV2Gate.Unrestricted, tokens)
        val first = assertIs<ApiResult.Success<CatalogPageV2<*>>>(api.browse(CatalogQueryV2())).data
        identity = identity.copy(profileId = "p2", identityGeneration = 2)
        assertEquals("identity_changed", assertIs<ApiResult.Error>(api.browse(CatalogQueryV2(), first.continuation)).error)
        assertEquals(1, calls)
        client.close()
    }

}
