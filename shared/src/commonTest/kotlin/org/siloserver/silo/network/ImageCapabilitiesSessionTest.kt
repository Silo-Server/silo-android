package org.siloserver.silo.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngineConfig
import kotlinx.coroutines.test.StandardTestDispatcher
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import io.ktor.client.request.HttpRequestBuilder
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.api.ImageCapabilitiesApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.ApiV2Fixtures
import org.siloserver.silo.repository.ArtworkLayout
import org.siloserver.silo.repository.ArtworkSizing
import org.siloserver.silo.repository.ArtworkSurface
import org.siloserver.silo.repository.ImageCapabilitiesSession
import org.siloserver.silo.repository.RecommendationRepository
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.network.api.RecommendationApi
import org.siloserver.silo.network.api.SectionApi
import org.siloserver.silo.network.apiv2.DiscoverV2Api
import org.siloserver.silo.network.apiv2.HomeSectionsV2Api
import org.siloserver.silo.network.apiv2.SimilarCardsV2Api
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ImageCapabilitiesSessionTest {
    /**
     * A server without per-slot widths answers 422 to any width parameter, so
     * reads send them only when the capability lists slot_width_params, and
     * recommendation reads never send image_size.
     */
    @Test
    fun readsSendWidthsOnlyToAServerThatAdvertisesThem() = runTest {
        suspend fun readsAgainst(capabilities: String): Map<String, Map<String, String>> {
            val barrier = DefaultIdentityTransitionBarrier()
            val tokens = ImageTokens()
            val sent = mutableMapOf<String, Map<String, String>>()
            val client = HttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    val path = request.url.encodedPath
                    val body = when {
                        path == "/api/v2/images/capabilities" -> capabilities
                        path == "/api/v2/home/sections" -> """{"sections":[]}"""
                        else -> """{"items":[]}"""
                    }
                    if (path != "/api/v2/images/capabilities") {
                        sent[path] = request.url.parameters.names()
                            .filter { it.endsWith("_width") || it == "image_size" }
                            .associateWith { request.url.parameters[it]!! }
                    }
                    respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            })) { install(SiloAuthPlugin) { tokenManager = tokens } }
            val session = ImageCapabilitiesSession(ImageCapabilitiesApi(client, tokens, ApiV2Gate.Unrestricted), tokens, barrier)
            val sizing = ArtworkSizing(ArtworkLayout { _, _ -> ArtworkWidths(poster = 176, backdrop = 1344, logo = 880) }, session)
            val gate = ApiV2Gate.Unrestricted
            val recommendations = RecommendationRepository(RecommendationApi(client,
                similar = SimilarCardsV2Api(client, tokens, gate), discover = DiscoverV2Api(client, tokens, gate)), sizing)
            val sections = SectionRepository(SectionApi(client,
                home = HomeSectionsV2Api(client, tokens, gate, StandardTestDispatcher(testScheduler))), artwork = sizing)
            val job = session.start(backgroundScope)
            try {
                runCurrent()
                val owner = tokens.owner!!
                recommendations.getDiscover(owner)
                recommendations.loadSimilarCards("m", owner, { true }) {}
                sections.getHomeSections(owner)
            } finally { job.cancel(); client.close() }
            return sent
        }

        val older = readsAgainst("""{"storage_backend":"local","delivery":"server","state":"available","sizes":["small","medium","large","original"]}""")
        assertEquals(setOf("/api/v2/recommendations/discover", "/api/v2/recommendations/similar/m", "/api/v2/home/sections"), older.keys)
        older.forEach { (path, params) -> assertEquals(emptyMap(), params, path) }

        val current = readsAgainst(ApiV2Fixtures.body("get_image_capabilities_ok"))
        val hero = mapOf("poster_width" to "176", "backdrop_width" to "1344", "logo_width" to "880")
        assertEquals(hero, current["/api/v2/recommendations/discover"])
        assertEquals(hero, current["/api/v2/recommendations/similar/m"])
        assertEquals(hero, current["/api/v2/home/sections"])
    }

    /**
     * A server switch swaps the tokens before the probe for the new server
     * starts. Widths sized for the old server must not reach the new one,
     * which may reject them.
     */
    @Test
    fun widthsNeverFollowAServerSwitch() = runTest {
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = ImageTokens()
        val releaseB = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { request ->
                val body = if (request.url.host == "a.test") {
                    """{"state":"available","slot_width_params":{"poster":"poster_width"}}"""
                } else {
                    releaseB.await()
                    """{"storage_backend":"local","delivery":"server"}"""
                }
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        })) { install(SiloAuthPlugin) { tokenManager = tokens } }
        val session = ImageCapabilitiesSession(ImageCapabilitiesApi(client, tokens, ApiV2Gate.Unrestricted), tokens, barrier)
        val sizing = ArtworkSizing(ArtworkLayout { _, _ -> ArtworkWidths(poster = 176) }, session)
        val job = session.start(backgroundScope)
        try {
            runCurrent()
            val forA = sizing.request(ArtworkSurface.HOME)
            assertEquals("poster_width=176", forA?.key)
            // A token refresh moves the credential epoch but not the server; widths stay, without waiting.
            tokens.owner = tokens.owner!!.copy(credentialEpoch = 7)
            val refreshStart = testScheduler.currentTime
            assertEquals("poster_width=176", sizing.request(ArtworkSurface.HOME)?.key)
            assertEquals(refreshStart, testScheduler.currentTime)

            // The tokens point at B before B's probe has answered.
            barrier.changing(IdentityTransitionKind.SERVER_SWITCH) {
                tokens.owner = tokens.owner!!.copy(serverId = "b", serverUrl = "https://b.test", identityGeneration = 1)
            }
            // A read for B neither reuses A's answer nor waits past the timeout.
            assertNull(sizing.request(ArtworkSurface.HOME))
            // Widths A advertised are dropped from a request made for B.
            val sent = HttpRequestBuilder().apply { artworkWidths(forA, tokens.owner) }
            assertEquals(null, sent.url.parameters["poster_width"])
            val toA = HttpRequestBuilder().apply { artworkWidths(forA, tokens.owner!!.copy(serverId = "a")) }
            assertEquals("176", toA.url.parameters["poster_width"])

            releaseB.complete(Unit)
            runCurrent()
            assertNull(sizing.request(ArtworkSurface.HOME))
        } finally { job.cancel(); client.close() }
    }
}

private class ImageTokens : TokenManager {
    var owner: AuthScopeSnapshot? = AuthScopeSnapshot("a", null, "https://a.test/base", null, isIdentityGenerationStamped = true)
    override suspend fun snapshotCurrentScope() = owner
    override suspend fun getAccessToken(): String? = owner?.let { "test-access" }
    override suspend fun getAccessTokenForScope(scope: AuthScopeSnapshot): String? = if (scope.isSameIdentityAs(owner)) "test-access" else null
    override suspend fun getRefreshToken(): String? = null
    override suspend fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long) = Unit
    override suspend fun clearTokens() = Unit
    override suspend fun invalidateSession() = Unit
    override suspend fun getProfileId(): String? = null
    override suspend fun setProfileId(profileId: String?) = Unit
    override suspend fun getProfileToken(): String? = null
    override suspend fun setProfileToken(token: String?) = Unit
    override suspend fun getServerUrl(): String = owner?.serverUrl.orEmpty()
    override suspend fun setServerUrl(url: String) = Unit
    override suspend fun getCurrentServerId(): String? = owner?.serverId
    override suspend fun switchActiveServer(serverId: String?) = Unit
    override suspend fun signOutCurrentServer() = Unit
    override val sessionExpired = MutableSharedFlow<Unit>()
}
