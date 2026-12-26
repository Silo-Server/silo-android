package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.ProfileApi
import kotlin.test.*

class MetadataCurationApiTest {
    private var owner = AuthScopeSnapshot("server", "p", "https://example.invalid", "proof", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
    private val gate = ApiV2Gate.Unrestricted
    private fun api(client: HttpClient) = MetadataCurationApi(client, tokens, gate, ProfileApi(client, gate, tokens))

    @Test fun authorityRequiresTheCurrentAccountsProfileAndDistinguishesArtwork() = runTest {
        var role = "admin"
        var primary = true
        var profile = "wrong"
        var grants = "[]"
        val client = HttpClient(MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/api/v2/account/me" -> """{"id":"1","username":"demo","email":"","role":"$role","permissions":$grants}"""
                "/api/v2/profiles" -> """{"items":[{"id":"$profile","name":"A","created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z","is_primary":$primary}]}"""
                "/api/v2/admin/catalog/capabilities" -> """{"episode_stills":true,"image_slot_locks":true,"lock_changes":true}"""
                else -> error("Unexpected request")
            }
            respond(body, HttpStatusCode.OK)
        })
        try {
            val api = api(client)
            assertNull(api.connect(owner))
            profile = "p"
            val admin = assertNotNull(api.connect(owner))
            assertTrue(admin.admin)
            assertTrue(assertNotNull(admin.capabilities()).lockChanges)
            primary = false
            assertNull(api.connect(owner))
            role = "user"
            assertNull(api.connect(owner))
            grants = """["metadata_curation"]"""
            val delegated = assertNotNull(api.connect(owner))
            assertFalse(delegated.admin)
            assertNull(delegated.capabilities())
            assertFailsWith<IllegalStateException> { delegated.images("a") }
            profile = "wrong"
            assertNull(api.connect(owner))
        } finally { client.close() }
    }

    @Test fun resetIsOneScopedRequestAndLaterWorkCannotFollowAProfileSwitch() = runTest {
        var writes = 0
        val client = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/v2/admin/items/a/refresh-metadata", request.url.encodedPath)
            assertEquals(owner, request.attributes[AuthScopeAttributeKey])
            assertTrue(request.attributes[SingleAttemptAttributeKey])
            val body = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString())
            assertEquals(Json.parseToJsonElement("""{"mode":"reset","library_id":"12"}"""), body)
            writes++
            owner = owner.copy(profileToken = "new proof")
            respond("""{"id":"123","state":"queued","terminal":false}""", HttpStatusCode.Accepted)
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val session = api(client).Session(owner, true)
            assertFailsWith<CurationException> { session.refresh("a", "12", "reset") }
            assertFailsWith<CurationException> { session.job("123") }
            assertFailsWith<CurationException> { session.upload("a", "poster", byteArrayOf(1), "image/png") }
            assertEquals(1, writes)
        } finally { client.close() }
    }
}
