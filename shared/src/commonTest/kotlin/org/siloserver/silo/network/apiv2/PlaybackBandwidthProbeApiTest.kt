package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The bandwidth probe download and its report, from the buffering-quality
 * spec's *Probe on Android and Apple*: the advertised URL is the server's own
 * and authenticated, and the short-lived proxy URL it redirects to gets none
 * of this app's credentials.
 */
class PlaybackBandwidthProbeApiTest {
    private data class Seen(val url: String, val authorization: String?, val profileId: String?)

    private val scope = AuthScopeSnapshot(
        serverId = "server-a",
        profileId = "profile-a",
        serverUrl = "https://silo.example",
        profileToken = "ptoken-a",
    )

    private suspend fun api(seen: MutableList<Seen>, answer: (String) -> Triple<HttpStatusCode, String, Map<String, String>>): PlaybackV2Api {
        val tokens = TokenManagerImpl().apply { saveTokens(accessToken = "ACCESS-A", refreshToken = "REFRESH-A", expiresIn = 3600) }
        val client = HttpClient(
            MockEngine { request ->
                seen += Seen(
                    request.url.toString(),
                    request.headers[HttpHeaders.Authorization],
                    request.headers["X-Profile-Id"],
                )
                val (status, body, headers) = answer(request.url.toString())
                respond(body, status, headersOf(*headers.map { it.key to listOf(it.value) }.toTypedArray()))
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) { tokenManager = tokens }
        }
        return PlaybackV2Api(client, ApiV2Gate.Unrestricted)
    }

    private suspend fun readAll(response: BandwidthProbeResponseV2): Any = when (response) {
        is BandwidthProbeResponseV2.Body -> {
            val buffer = ByteArray(16)
            var total = 0
            while (true) {
                val count = response.read(buffer)
                if (count < 0) break
                total += count
            }
            total
        }
        else -> response
    }

    @Test
    fun theProbeUrlCarriesAuthAndTheProxyItRedirectsToDoesNot() = runTest {
        val seen = mutableListOf<Seen>()
        val probe = "https://silo.example/api/v2/playback/bandwidth-probe?media_path=true&size=40000000"
        val proxy = "https://node.example:8443/stream/bandwidth-probe/opaque?size=40000000"
        val api = api(seen) { url ->
            if (url == probe) Triple(HttpStatusCode.TemporaryRedirect, "", mapOf(HttpHeaders.Location to proxy))
            else Triple(HttpStatusCode.OK, "0123456789abcdef0123", emptyMap())
        }

        assertEquals(20, api.bandwidthProbe(scope, probe, ::readAll))

        assertEquals(listOf(probe, proxy), seen.map { it.url })
        assertEquals("Bearer ACCESS-A", seen[0].authorization)
        assertEquals("profile-a", seen[0].profileId)
        assertNull(seen[1].authorization)
        assertNull(seen[1].profileId)
    }

    @Test
    fun theReceiptOfTheHostThatServedTheBytesIsKept() = runTest {
        val probe = "https://silo.example/api/v2/playback/bandwidth-probe?size=100"
        val proxy = "https://node.example:8443/stream/bandwidth-probe/opaque?size=100"
        suspend fun PlaybackV2Api.receipt() =
            bandwidthProbe(scope, probe) { assertIs<BandwidthProbeResponseV2.Body>(it).connectionReceipt }

        val served = api(mutableListOf()) { Triple(HttpStatusCode.OK, "bytes", mapOf("Silo-Connection-Receipt" to "receipt-api")) }
        assertEquals("receipt-api", served.receipt())

        // A proxy that serves the bytes sends its own; the redirect's is not the measured host's.
        val redirected = api(mutableListOf()) { url ->
            if (url == probe) {
                Triple(HttpStatusCode.TemporaryRedirect, "", mapOf(HttpHeaders.Location to proxy, "Silo-Connection-Receipt" to "receipt-api"))
            } else {
                Triple(HttpStatusCode.OK, "bytes", mapOf("Silo-Connection-Receipt" to "receipt-proxy"))
            }
        }
        assertEquals("receipt-proxy", redirected.receipt())

        val longest = "r".repeat(2_048)
        for ((header, kept) in listOf(null to null, longest to longest, longest + "r" to null)) {
            val api = api(mutableListOf()) {
                Triple(HttpStatusCode.OK, "bytes", header?.let { mapOf("Silo-Connection-Receipt" to it) }.orEmpty())
            }
            assertEquals(kept, api.receipt(), "${header?.length}")
        }
    }
}
