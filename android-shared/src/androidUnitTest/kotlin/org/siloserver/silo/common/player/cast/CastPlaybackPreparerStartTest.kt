package org.siloserver.silo.common.player.cast

import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.io.File
import java.util.Collections
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.model.playback.AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE
import org.siloserver.silo.model.playback.HEADER_AUTHENTICATED_MEDIA_V1_FEATURE
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.repository.PlaybackJournalEntry
import org.siloserver.silo.repository.PlaybackJournalStore
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.SequencedPlayback

/**
 * A Cast receiver gets a URL and nothing else, and the audiobook player mounts
 * no per-stream header scope. Neither can send the account header with its
 * media requests, so neither asks for credential-free media URLs.
 */
@RunWith(RobolectricTestRunner::class)
class CastPlaybackPreparerStartTest {
    private class Identity : TokenManager by TokenManagerImpl(), DurableLoginAuthorityProvider {
        val scope = AuthScopeSnapshot("server-1", "profile-1", SERVER, "proof",
            identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1)
        override suspend fun snapshotCurrentScope() = scope
        override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority("login-1", scope)
    }

    private class Journal : PlaybackJournalStore {
        var entries = emptyList<PlaybackJournalEntry>()
        override suspend fun read() = entries
        override suspend fun write(entries: List<PlaybackJournalEntry>) { this.entries = entries }
    }

    @Test
    fun `a cast start asks for signed urls from a server that offers credential free media`() = runTest {
        val startBodies: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())
        val client = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                suspend fun body() = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                val (status, content) = when {
                    path == "/api/v2/playback/capabilities" -> HttpStatusCode.OK to CAPABILITIES
                    path == "/api/v2/account/me" -> HttpStatusCode.OK to """{"id":"account-1","username":"test","email":"","role":"user"}"""
                    path == "/api/v2/playback/start" -> {
                        startBodies += body()
                        HttpStatusCode.Created to SIGNED_HLS_DECISION
                    }
                    path == "/api/v2/playback/route-events" ->
                        HttpStatusCode.Accepted to """{"event_id":${body()["event_id"]},"outcome":"accepted"}"""
                    request.method == HttpMethod.Delete && path.startsWith("/api/v2/playback/") ->
                        HttpStatusCode.OK to """{"stop_id":${body()["stop_id"]},"outcome":"stopped"}"""
                    else -> error("Unexpected request ${request.method.value} $path")
                }
                respond(content, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        val identity = Identity().apply {
            runBlocking {
                setServerUrl(SERVER)
                saveTokens("account-access", "account-refresh", 3_600)
            }
        }
        val sequenced = SequencedPlayback(PlaybackV2Api(client, ApiV2Gate.Unrestricted), identity, identity, Journal()) {
            UUID.randomUUID().toString()
        }
        try {
            val spec = CastPlaybackPreparer(
                context = ApplicationProvider.getApplicationContext(),
                playbackRepository = PlaybackRepository(sequenced),
                tokenManager = identity,
            ).prepareCastMedia(
                CastPrepareRequest(
                    fileId = 42,
                    profileId = "profile-1",
                    startPositionSeconds = 0.0,
                    audioTrackIndex = null,
                    subtitleTrackIndex = null,
                    title = "Title",
                    posterUrl = null,
                    appVersion = "test",
                    buildIdentity = SiloClientBuildIdentity(buildNumber = "5", channel = "release"),
                ),
            )

            val start = startBodies.single()
            val features = start.getValue("client_features").jsonArray.map { it.jsonPrimitive.content }
            assertFalse(HEADER_AUTHENTICATED_MEDIA_V1_FEATURE in features, "$features")
            assertFalse(AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE in features, "$features")
            assertEquals(
                "cast",
                start.getValue("client_playback_context").jsonObject.getValue("output").jsonObject
                    .getValue("sink_type").jsonPrimitive.content,
            )
            // The receiver plays the URL the plan signed.
            assertEquals("$SERVER/api/v2/playback/transcode/session-1/master.m3u8?st=signed-token", assertNotNull(spec).streamUrl)
        } finally {
            client.close()
        }
    }

    @Test
    fun `the audiobook start does not ask for credential free media`() {
        // AudiobookPlayerViewModel builds its own MediaItems, with no header scope for a
        // proxy origin, so its one start must keep the default.
        val start = File("src/androidMain/kotlin/org/siloserver/silo/common/player/AudiobookPlayerViewModel.kt")
            .readText()
            .substringAfter("playbackSessionManager.startVideoSessionV3(")
            .substringBefore("\n        )")
        assertTrue(start.contains("progressPersistence = ProgressPersistenceV3.CLIENT"), start)
        assertFalse(start.contains("headerAuthenticatedMedia"), start)
    }

    private companion object {
        const val SERVER = "https://silo.example"
        const val CAPABILITIES =
            """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,""" +
                """"protocol_versions":[3],"features":["sequenced_progress_v1","header_authenticated_media_v1",""" +
                """"authorized_media_origins_v1"],"deliveries":["server_transcode_hls"]}"""
        const val SIGNED_HLS_DECISION =
            """{"protocol_version":3,"server_features":["playback_plan_v3","neutral_playback_v3_contract_v1",""" +
                """"sequenced_progress_v1","header_authenticated_media_v1","authorized_media_origins_v1"],""" +
                """"outcome":"playable","session_id":"session-1","playback_plan":{"plan_id":"plan-1",""" +
                """"plan_attempt_key":"v3:00000000000000a1","session_id":"session-1","delivery":"server_transcode_hls",""" +
                """"stream":{"url":"/api/v2/playback/transcode/session-1/master.m3u8?st=signed-token","protocol":"hls",""" +
                """"container":"mpegts","mime_type":"application/x-mpegURL"},""" +
                """"effective_recipe":{"video_codec":"h264","audio_codec":"aac","width":1920,"height":1080},""" +
                """"decision_reason":"cast_profile","requested_media_file_id":"42","effective_media_file_id":"42",""" +
                """"source":{"media_file_id":"42"}}}"""
    }
}
