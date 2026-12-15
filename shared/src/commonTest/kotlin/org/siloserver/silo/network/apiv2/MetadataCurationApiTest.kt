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
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = owner
    }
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
                "/api/v2/admin/catalog/capabilities" -> """{"episode_stills":true,"image_slot_locks":true}"""
                else -> error("Unexpected request")
            }
            respond(body, HttpStatusCode.OK)
        })
        try {
            val api = api(client)
            assertNull(api.connect(owner))
            profile = "p"
            assertTrue(assertNotNull(api.connect(owner)).admin)
            primary = false
            assertNull(api.connect(owner))
            role = "user"
            assertNull(api.connect(owner))
            grants = """["metadata_curation"]"""
            val delegated = assertNotNull(api.connect(owner))
            assertFalse(delegated.admin)
            assertFailsWith<IllegalStateException> { delegated.images("a") }
            profile = "wrong"
            assertNull(api.connect(owner))
        } finally { client.close() }
    }

    @Test fun authorityRecoversAfterTransientFailuresButStopsOnDenialOrProfileChange() = runTest {
        var accounts = 0
        var profiles = 0
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v2/account/me" -> when (++accounts) {
                    1 -> respond("", HttpStatusCode.ServiceUnavailable)
                    4 -> respond("", HttpStatusCode.Forbidden)
                    5 -> {
                        owner = owner.copy(profileId = "other")
                        respond("", HttpStatusCode.ServiceUnavailable)
                    }
                    else -> respond("""{"id":"1","username":"demo","email":"","role":"user","permissions":["metadata_curation"]}""")
                }
                "/api/v2/profiles" -> {
                    if (++profiles == 1) throw kotlinx.io.IOException("offline")
                    respond("""{"items":[{"id":"p","name":"A","created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z","is_primary":true}]}""")
                }
                else -> error("Unexpected request")
            }
        })
        try {
            val api = api(client)
            assertFalse(assertNotNull(api.connect(owner)).admin)
            assertNull(api.connect(owner))
            assertNull(api.connect(owner))
            assertEquals(5, accounts)
            assertEquals(2, profiles)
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
            val session = api(client).Session(owner, true, null)
            assertFailsWith<CurationException> { session.refresh("a", "12", "reset") }
            assertFailsWith<CurationException> { session.job("123") }
            assertFailsWith<CurationException> { session.upload("a", "poster", byteArrayOf(1), "image/png") }
            assertEquals(1, writes)
        } finally { client.close() }
    }

    @Test fun artworkPaginationRejectsLoopsAndKeepsProviderErrors() = runTest {
        var loop = true
        val client = HttpClient(MockEngine { request ->
            val more = loop || request.url.parameters["cursor"] == null
            val errors = if (request.url.parameters["cursor"] == null) """{"one":"unavailable"}""" else "{}"
            respond("""{"current":{},"items":[],"provider_errors":$errors,"page":{"has_more":$more,"next_cursor":"next"}}""", HttpStatusCode.OK)
        })
        try {
            val session = api(client).Session(owner, true, null)
            assertFailsWith<IllegalArgumentException> { session.images("a") }
            loop = false
            assertEquals(setOf("one"), session.images("a").errors.keys)
        } finally { client.close() }
    }
    @Test fun matchUsesSelectedScopeAndRejectsProviderNoOp() = runTest {
        var updated = false
        val client = HttpClient(MockEngine { request ->
            assertTrue(request.attributes[SingleAttemptAttributeKey])
            val body = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString())
            assertEquals(Json.parseToJsonElement("""{"provider_ids":{"tmdb":"42"},"library_id":"9"}"""), body)
            respond("""{"content_id":"new","updated":$updated}""", HttpStatusCode.OK)
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val session = api(client).Session(owner, false, null)
            val candidate = MatchCandidate("Example", 2020, mapOf("tmdb" to "42"))
            assertFailsWith<IllegalArgumentException> { session.apply("old", "9", candidate) }
            updated = true
            assertEquals("new", session.apply("old", "9", candidate))
        } finally { client.close() }
    }

    @Test fun translationTracksTheAcceptedJobAmongOverlappingJobs() = runTest {
        fun job(id: String, status: String) =
            """{"id":"$id","content_id":"series","target_kind":"series","target_language":"de","status":"$status"}"""
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v2/admin/items/series/metadata-translation" -> {
                    assertTrue(request.attributes[SingleAttemptAttributeKey])
                    val body = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                    assertEquals(Json.parseToJsonElement("""{"target_language":"de","include_children":true,"force":false}"""), body)
                    respond(job("7", "pending"), HttpStatusCode.Accepted)
                }
                "/api/v2/admin/items/series/metadata-translation/jobs" -> {
                    respond("""{"jobs":[${job("9", "failed")},${job("7", "completed")}]}""", HttpStatusCode.OK)
                }
                else -> error("Unexpected request")
            }
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val session = api(client).Session(owner, false, null)
            val accepted = session.translate("series", "de", children = true, force = false)
            assertEquals("completed", session.translation(accepted)?.status)
        } finally { client.close() }
    }
}
