package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.localroute.LocalRouteHeaders

/** Contract v1 step 7: the player reaches a live gateway route, sends it nothing, and refreshes it on a 401. */
@RunWith(RobolectricTestRunner::class)
class DirectGatewayTransportTest {
    private val gatewayStream = "http://127.0.0.1:41234/d/GATEWAYTOKEN/api/v2/stream/session-1"
    private val clients = mutableListOf<OkHttpClient>()
    private val authorized = mutableListOf<String>()
    private var authorizes = true

    @BeforeTest
    fun setUp() = DirectGatewayRoutes.clearForTest()

    @AfterTest
    fun tearDown() {
        DirectGatewayRoutes.clearForTest()
        clients.forEach { it.dispatcher.executorService.shutdown(); it.connectionPool.evictAll() }
    }

    /** The identity the route was opened for: the route reads its bearer, never the request's. */
    private var routeTokens: TokenManagerImpl? = null

    private fun register() = DirectGatewayRoutes.register("route", gatewayStream, sessionId = "session-1") {
        authorized += routeTokens?.getAccessToken().orEmpty()
        authorizes
    }

    private val refusesEveryOrigin = object : CleartextOriginConsent {
        override suspend fun isApproved(origin: String): Boolean = false
    }

    @Test
    fun `only the loopback origin of a live gateway route is approved`() {
        val tokens = TokenManagerImpl()
        val session = MediaAuthSession(tokens, client(), cleartextOriginConsent = refusesEveryOrigin)
        assertFalse(runBlocking { session.isTransportApproved(gatewayStream) })

        assertNotNull(register())
        assertTrue(runBlocking { session.isTransportApproved(gatewayStream) })
        assertTrue(runBlocking { session.isTransportApproved("http://127.0.0.1:41234/d/GATEWAYTOKEN/api/v2/stream/session-1/subtitles/2") })
        // No other loopback port, and no other cleartext address.
        assertFalse(runBlocking { session.isTransportApproved("http://127.0.0.1:41235/d/GATEWAYTOKEN/api/v2/stream/session-1") })
        assertFalse(runBlocking { session.isTransportApproved("http://192.168.1.5:41234/d/GATEWAYTOKEN/api/v2/stream/session-1") })

        DirectGatewayRoutes.unregister("route")
        assertFalse(runBlocking { session.isTransportApproved(gatewayStream) })
    }

    @Test
    fun `nothing off the IPv4 loopback or outside the gateway's path is registered`() {
        assertNull(DirectGatewayRoutes.register("a", "http://10.0.0.2:41234/d/TOKEN/api/v2/stream/s") { true })
        assertNull(DirectGatewayRoutes.register("b", "https://127.0.0.1:41234/d/TOKEN/api/v2/stream/s") { true })
        assertNull(DirectGatewayRoutes.register("c", "http://127.0.0.1:41234/api/v2/stream/s") { true })
        assertNull(DirectGatewayRoutes.register("d", "/api/v2/stream/s") { true })
        assertFalse(DirectGatewayRoutes.approves("http://10.0.0.2:41234/"))
        // The token is the route's own: a request under another token belongs to no route.
        register()
        assertNull(DirectGatewayRoutes.routeFor("http://127.0.0.1:41234/d/OTHERTOKEN/api/v2/stream/session-1"))
        assertFalse(register().toString().contains("GATEWAYTOKEN"))
    }

    @Test
    fun `a gateway request carries no credential, profile, plan or local-route header and reads one range`() {
        register()
        val tokens = TokenManagerImpl()
        runBlocking {
            tokens.setServerUrl("https://silo.example")
            tokens.saveTokens("access", "refresh", 3_600)
            tokens.setProfileIdentity("profile-1", "profile-token")
        }
        val transport = FakeHttpDataSource()
        val source = RefreshingHttpDataSource(
            factory = Factory(transport),
            authSession = MediaAuthSession(tokens, client(), cleartextOriginConsent = refusesEveryOrigin),
            isResumableDirectPlayUri = { true },
            rangeFactory = RangeDataSourceFactory { error("Gateway requests must not use ranges") },
        )
        source.open(DataSpec(Uri.parse(gatewayStream)))

        val headers = transport.opened.single().httpRequestHeaders
        assertEquals(emptyMap(), headers.filterKeys { it != "If-Range" })
        assertFalse(LocalRouteHeaders.MEDIA in headers)
        // Parallel range reads are for ordinary remote origins: the gateway gets one connection.
        assertFalse(Uri.parse(gatewayStream).isRemoteMediaUri())
        assertFalse(DataSpec(Uri.parse(gatewayStream)).canSplitRanges())
        // The session's headers stay off the gateway whatever the plan listed.
        assertEquals(
            emptyMap(),
            authenticatedHeadersFor(
                serverUrl = "https://silo.example",
                requestUrl = gatewayStream,
                sessionHeaders = mapOf("Authorization" to "Bearer access", "X-Profile-Id" to "profile-1", "X-Profile-Token" to "t"),
                explicitHeaders = emptyMap(),
            ),
        )
    }

    @Test
    fun `a 401 from a gateway refreshes the token, hands the route the new one and retries once`() {
        register()
        val (tokens, source, transports) = refreshingGateway()
        source.open(DataSpec(Uri.parse(gatewayStream)))

        assertEquals(listOf("fresh-access"), authorized)
        assertEquals("fresh-access", runBlocking { tokens.getAccessToken() })
        // Neither try sent the bearer itself: the gateway attaches the route's.
        assertTrue(transports.all { t -> t.opened.all { "Authorization" !in it.httpRequestHeaders } })
        assertEquals(listOf(1, 1), transports.map { it.opened.size })
    }

    @Test
    fun `a gateway 401 is final when the route does not take the new bearer or is gone`() {
        register()
        authorizes = false
        val (_, refused, _) = refreshingGateway()
        assertFailsWith<HttpDataSource.InvalidResponseCodeException> { refused.open(DataSpec(Uri.parse(gatewayStream))) }

        DirectGatewayRoutes.unregister("route")
        authorizes = true
        authorized.clear()
        val (_, closed, _) = refreshingGateway(consent = null)
        assertFailsWith<HttpDataSource.InvalidResponseCodeException> { closed.open(DataSpec(Uri.parse(gatewayStream))) }
        assertEquals(emptyList(), authorized)
    }

    @Test
    fun `a load error from a replaced route starts no recovery, a live or ended route's still does`() {
        fun notFound(url: String) = HttpDataSource.InvalidResponseCodeException(
            404, "Not Found", null, emptyMap(), DataSpec(Uri.parse(url)), byteArrayOf(),
        )
        assertNotNull(register())
        assertFalse(isRetiredDirectRouteError(notFound(gatewayStream), gatewayStream))
        // A newer open of the session replaced it: the player reads it only until the newer plan mounts.
        DirectGatewayRoutes.unregister("route", replaced = true)
        assertTrue(isRetiredDirectRouteError(notFound(gatewayStream), mountedStreamUrl = null))
        assertTrue(isRetiredDirectRouteError(IllegalStateException("wrapped", notFound(gatewayStream)), null))
        assertTrue(isRetiredDirectRouteError(IllegalStateException("no request"), gatewayStream))
        assertFalse(isRetiredDirectRouteError(notFound("https://silo.example/api/v2/stream/session-1"), null))
        // A route closed because its playback ended is a failure as before.
        DirectGatewayRoutes.clearForTest()
        assertNotNull(register())
        DirectGatewayRoutes.unregister("route")
        assertFalse(isRetiredDirectRouteError(notFound(gatewayStream), gatewayStream))
    }

    @Test
    fun `a replaced route's errors are ignored only while its successor's mount is on its way`() {
        fun notFound(url: String) = HttpDataSource.InvalidResponseCodeException(
            404, "Not Found", null, emptyMap(), DataSpec(Uri.parse(url)), byteArrayOf(),
        )
        var now = 0L
        DirectGatewayRoutes.clock = { now }
        // Marked before the open that replaces it, while it is still live.
        assertNotNull(register())
        DirectGatewayRoutes.replacing("route")
        assertTrue(isRetiredDirectRouteError(notFound(gatewayStream), null))
        // The open did not replace it after all.
        DirectGatewayRoutes.notReplacing("route")
        assertFalse(isRetiredDirectRouteError(notFound(gatewayStream), null))

        // Replaced: ignored until the successor mounts, its own session's only.
        DirectGatewayRoutes.replacing("route")
        DirectGatewayRoutes.unregister("route", replaced = true)
        assertTrue(isRetiredDirectRouteError(notFound(gatewayStream), null))
        DirectGatewayRoutes.mounted("session-2")
        assertTrue(isRetiredDirectRouteError(notFound(gatewayStream), null), "another session's mount ends no grace")
        DirectGatewayRoutes.mounted("session-1")
        assertFalse(isRetiredDirectRouteError(notFound(gatewayStream), null))

        // Or until no mount came in time.
        assertNotNull(register())
        DirectGatewayRoutes.unregister("route", replaced = true)
        now += DirectGatewayRoutes.RETIRED_GRACE_MS - 1
        assertTrue(isRetiredDirectRouteError(notFound(gatewayStream), null))
        now += 1
        assertFalse(isRetiredDirectRouteError(notFound(gatewayStream), null))

        // A close with no successor clears a mark the open had made.
        assertNotNull(register())
        DirectGatewayRoutes.replacing("route")
        DirectGatewayRoutes.unregister("route")
        assertFalse(isRetiredDirectRouteError(notFound(gatewayStream), null))
    }

    private fun refreshingGateway(
        consent: CleartextOriginConsent? = refusesEveryOrigin,
    ): Triple<TokenManagerImpl, RefreshingHttpDataSource, List<FakeHttpDataSource>> {
        val tokens = TokenManagerImpl()
        runBlocking {
            tokens.setServerUrl("https://silo.example")
            tokens.saveTokens("expired-access", "refresh-token", 3_600)
        }
        routeTokens = tokens
        val unauthorized = FakeHttpDataSource { spec ->
            throw HttpDataSource.InvalidResponseCodeException(401, "Unauthorized", null, emptyMap(), spec, byteArrayOf())
        }
        val retried = FakeHttpDataSource()
        val refreshClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"access_token":"fresh-access","refresh_token":"fresh-refresh","expires_in":3600}""".toResponseBody(null))
                    .build()
            }
            .build().also { clients += it }
        val source = RefreshingHttpDataSource(
            Factory(unauthorized, retried),
            MediaAuthSession(tokens, refreshClient, cleartextOriginConsent = consent),
        )
        return Triple(tokens, source, listOf(unauthorized, retried))
    }

    private fun client() = OkHttpClient().also { clients += it }

    private class Factory(vararg sources: FakeHttpDataSource) : HttpDataSource.Factory {
        private val queue = ArrayDeque(sources.toList())
        override fun createDataSource(): HttpDataSource = queue.removeFirst()
        override fun setDefaultRequestProperties(defaultRequestProperties: Map<String, String>): HttpDataSource.Factory = this
    }

    private class FakeHttpDataSource(private val onOpen: (DataSpec) -> Long = { C.LENGTH_UNSET.toLong() }) : HttpDataSource {
        val opened = mutableListOf<DataSpec>()
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            opened += dataSpec
            return onOpen(dataSpec)
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = C.RESULT_END_OF_INPUT
        override fun getUri(): Uri? = opened.lastOrNull()?.uri
        override fun getResponseCode(): Int = 200
        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
        override fun setRequestProperty(name: String, value: String) = Unit
        override fun clearRequestProperty(name: String) = Unit
        override fun clearAllRequestProperties() = Unit
        override fun close() = Unit
    }
}
