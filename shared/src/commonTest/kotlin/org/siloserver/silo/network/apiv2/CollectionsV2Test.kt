package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.personal.Collection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.RequireSiloAuthAttributeKey
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SingleAttemptAttributeKey
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.CollectionApi
import org.siloserver.silo.network.api.CollectionEditor
import org.siloserver.silo.network.api.CollectionOrder
import kotlin.test.*

class CollectionsV2Test {
    private val owner = AuthScopeSnapshot("server", "viewer", "https://example.invalid", "proof")
    private var current = owner
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = current
        override suspend fun getAccessTokenForScope(scope: AuthScopeSnapshot) = "access"
        override suspend fun getRefreshTokenForScope(scope: AuthScopeSnapshot) = "refresh"
    }

    @Test fun pickerCreateUsesOnePinnedPostEvenOnRefusalOrConnectionLoss() = runTest {
        val client = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/v2/collections/capabilities" -> respond("""{"contains_item":true}""")
                "/api/v2/collections" -> respond("""{"items":[]}""")
                else -> error("Unexpected request")
            }
        })
        var sends = 0
        val createClient = HttpClient(MockEngine { request ->
            sends++
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/v2/collections", request.url.encodedPath)
            assertEquals(owner, request.attributes[AuthScopeAttributeKey])
            assertEquals("Bearer access", request.headers[HttpHeaders.Authorization])
            assertTrue(request.attributes[RequireSiloAuthAttributeKey])
            assertTrue(request.attributes[SingleAttemptAttributeKey])
            if (sends == 1) respond("", HttpStatusCode.Unauthorized)
            else throw kotlinx.io.IOException("Lost response")
        }) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) { tokenManager = tokens }
        }
        try {
            val api = CollectionApi(client, ApiV2Gate.Unrestricted, tokens, nonReplayingClient = createClient)
            val picker = assertNotNull(CollectionRepository(api).picker("movie:1"))
            assertNotNull(picker.load().getOrNull())
            assertEquals(401, assertIs<ApiResult.Error>(picker.create("Films")).code)
            assertEquals(1, sends)
            assertIs<ApiResult.NetworkError>(picker.create("Films"))
            assertEquals(2, sends)
        } finally {
            createClient.close()
            client.close()
        }
    }

    @Test fun pickerOnlyEditsOwnedManualCollectionsAndStaysWithTheOpeningProfile() = runTest {
        val writes = mutableListOf<HttpMethod>()
        val client = HttpClient(MockEngine { request ->
            assertEquals(owner, request.attributes[AuthScopeAttributeKey])
            when (request.url.encodedPath) {
                "/api/v2/collections/capabilities" -> respond(
                    """{"groups":true,"imports":true,"artwork":true,"item_reorder":true,"contains_item":true}""",
                )
                "/api/v2/collections" -> {
                    assertEquals("movie:1", request.url.parameters["contains_item"])
                    respond("""{"items":[
                        {"id":"mine","name":"Films","creator_profile_id":"viewer","contains":true},
                        {"id":"shared","name":"Family","creator_profile_id":"other","is_shared":true},
                        {"id":"smart","name":"Recent","creator_profile_id":"viewer","collection_type":"smart",
                         "query_definition":{"match":"all","groups":[{"match":"all","rules":[{"field":"year","op":"gte","value":1990}]}]}}
                    ]}""")
                }
                "/api/v2/collections/mine/items/movie:1" -> {
                    writes += request.method
                    respond("", HttpStatusCode.NoContent)
                }
                else -> error("Unexpected collection request")
            }
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val repository = CollectionRepository(CollectionApi(client, ApiV2Gate.Unrestricted, tokens))
            val picker = assertNotNull(repository.picker("movie:1"))
            val row = assertNotNull(picker.load().getOrNull()).single()
            assertEquals("mine", row.id)
            assertEquals(listOf(true, false), listOf("viewer", "other").map { repository.isOwn(row.copy(creatorProfileId = it)) })
            assertEquals(true, row.contains)
            assertIs<ApiResult.Success<Unit>>(picker.setMembership(row, false))
            assertIs<ApiResult.Success<Unit>>(picker.setMembership(row, true))
            current = owner.copy(profileId = "next")
            assertEquals("identity_changed", assertIs<ApiResult.Error>(picker.setMembership(row, false)).error)
            assertEquals(listOf(HttpMethod.Delete, HttpMethod.Put), writes)
        } finally {
            client.close()
        }
    }

    @Test fun canonicalReadAndConflictKeepOriginalTagWithoutReplay() = runTest {
        var calls = 0
        val client = HttpClient(MockEngine { request ->
            calls++
            assertEquals("/api/v2/collections/c1", request.url.encodedPath)
            if (request.method == HttpMethod.Get) {
                respond("""{"id":"c1","name":"Films"}""", headers = headersOf(HttpHeaders.ETag to listOf("\"original\""), HttpHeaders.ContentType to listOf("application/json")))
            } else {
                assertEquals(HttpMethod.Delete, request.method)
                assertEquals("\"original\"", request.headers[HttpHeaders.IfMatch])
                respond("""{"type":"https://siloserver.org/docs/api/v2/problems/precondition_failed","title":"Changed","status":412,"instance":"urn:test","code":"precondition_failed","detail":"Changed"}""", HttpStatusCode.PreconditionFailed, headersOf(HttpHeaders.ETag to listOf("\"new\""), HttpHeaders.ContentType to listOf("application/problem+json")))
            }
        })
        val api = CollectionApi(client, ApiV2Gate.Unrestricted)
        val editor = assertIs<ApiResult.Success<CollectionEditor<Collection>>>(api.getCollection("c1")).data
        assertEquals(412, assertIs<ApiResult.Error>(api.deleteCollection("c1", editor)).code)
        assertEquals("\"original\"", editor.etag)
        assertEquals(2, calls)
        client.close()
    }

    @Test fun refusesMissingValidatorAndOversizedOrder() = runTest {
        var calls = 0
        val client = HttpClient(MockEngine {
            calls++
            respond("""{"id":"c1","name":"Films"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val api = CollectionApi(client, ApiV2Gate.Unrestricted)
        assertEquals("missing_etag", assertIs<ApiResult.Error>(api.getCollection("c1")).error)
        assertIs<ApiResult.NetworkError>(api.reorderItems("c1", emptyList(), CollectionEditor(CollectionOrder(emptyList(), hasMore = true), "\"tag\"", null)))
        assertEquals(1, calls)
        client.close()
    }
    @Test fun rejectsLostViewerBeforeGuardedWrite() = runTest {
        var calls = 0
        val client = HttpClient(MockEngine { calls++; respond("", HttpStatusCode.NoContent) })
        val scope = org.siloserver.silo.network.AuthScopeSnapshot("server", "profile", "https://example.invalid", null)
        val editor = CollectionEditor(Collection("c1", name = "Films"), "\"tag\"", scope)
        assertEquals("identity_changed", assertIs<ApiResult.Error>(CollectionApi(client, ApiV2Gate.Unrestricted).deleteCollection("c1", editor)).error)
        assertEquals(0, calls)
        client.close()
    }

}
