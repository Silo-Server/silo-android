package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloDeviceMetadata
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl

/**
 * Contract v1 step 6: every start and replan names the device in
 * `X-Silo-Device-Id`, the ID the Silo Direct client was created with (both
 * read from the one [DeviceMetadataProvider]), also under the attempt's
 * pinned scope while another server is active.
 */
class PlaybackDeviceHeaderTest {
    private val device = object : DeviceMetadataProvider {
        override suspend fun current() = SiloDeviceMetadata(id = "device-1", name = "Phone", platform = "android")
    }

    @Test
    fun startAndReplanNameTheDeviceUnderTheAttemptsPinnedScope() = runTest {
        val sent = mutableListOf<Pair<String, List<String>?>>()
        val tokens = TokenManagerImpl().apply {
            // Another server is the active one: the attempt's pin decides where it goes.
            setServerUrl("https://active.example")
            saveTokens(accessToken = "ACCESS-A", refreshToken = "REFRESH-A", expiresIn = 3600)
        }
        val client = HttpClient(
            MockEngine { request ->
                sent += request.url.toString() to request.headers.getAll("X-Silo-Device-Id")
                respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) {
                tokenManager = tokens
                deviceMetadataProvider = device
            }
        }
        val pinned = AuthScopeSnapshot(serverId = "server-a", profileId = "profile-a", serverUrl = "https://a.example", profileToken = null)
        val api = PlaybackV2Api(client, ApiV2Gate.Unrestricted)

        api.start(pinned, JsonObject(emptyMap()))
        api.replan(pinned, "session-1", JsonObject(emptyMap()))

        assertEquals<List<Pair<String, List<String>?>>>(
            listOf(
                "https://a.example/api/v2/playback/start" to listOf("device-1"),
                "https://a.example/api/v2/playback/session-1/replan" to listOf("device-1"),
            ),
            sent,
        )
        client.close()
    }
}
