package org.siloserver.silo.common.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.network.TestCertificate
import org.siloserver.silo.common.player.audio.DelayAudioProcessor
import org.siloserver.silo.common.player.subtitle.SubtitleOffsetHolder
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.AuthorizedMediaOrigin
import org.siloserver.silo.network.apiv2.ProxyAuxiliaryRequestHeaders

/**
 * What a media request carries when a plan put the stream on a proxy origin
 * under `authorized_media_origins_v1`: the session's bearer, alone, and only
 * within the attempt's own session path.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class AuthorizedMediaOriginDataSourceTest {
    private val api = MockWebServer().apply { start() }
    private val certificate = TestCertificate("localhost")
    private val proxy = MockWebServer().apply {
        useHttps(certificate.serverSocketFactory(), false)
        start()
    }
    private val client: OkHttpClient = run {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("proxy", certificate.certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            .trustManagers.single() as X509TrustManager
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        buildPlayerOkHttpClient().newBuilder().sslSocketFactory(tls.socketFactory, trust)
            .hostnameVerifier { host, _ -> host == proxy.hostName }.build()
    }
    private val serverUrl = api.url("/").toString().trimEnd('/')
    private var current = AuthScopeSnapshot("server-1", "profile-1", serverUrl, "profile-token", accountId = "account-1")
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = current
    }
    private val auth = MediaAuthSession(tokens, client)
    private val stream = proxy.url("/stream/v3/session-1").toString()
    private val session = mapOf(
        "Authorization" to "Bearer session",
        "X-Profile-Id" to "profile-1",
        "X-Profile-Token" to "profile-token",
    )

    init {
        runBlocking {
            tokens.setServerUrl(serverUrl)
            tokens.saveTokens("first-access", "refresh-token", 3_600)
            tokens.setProfileIdentity("profile-1", "profile-token")
        }
    }

    @AfterTest
    fun tearDown() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        api.shutdown()
        proxy.shutdown()
    }

    private fun scope(streamUrl: String = stream, sessionId: String = "session-1", issuer: AuthScopeSnapshot? = current) =
        assertNotNull(AuthorizedMediaOrigin.of(streamUrl, sessionId, serverUrl, issuer))

    private fun dataSource(
        scope: AuthorizedMediaOrigin?,
        requestHeaders: (Uri) -> Map<String, String> = { emptyMap() },
    ): DataSource = AuthenticatedDataSourceFactory(
        context = ApplicationProvider.getApplicationContext(),
        httpDataSourceFactory = OkHttpDataSource.Factory(auxiliaryAwareCallFactory(client)),
        authSession = auth,
        serverUrlProvider = { serverUrl },
        requestHeadersProvider = requestHeaders,
        authorizedMediaOrigin = { scope },
    ).createDataSource()

    /** Opens [url] once and returns the request [from] received for it. */
    private fun DataSource.request(url: String, from: MockWebServer = proxy, response: MockResponse = ok()): RecordedRequest {
        from.enqueue(response)
        try {
            open(DataSpec(Uri.parse(url)))
        } finally {
            close()
        }
        return assertNotNull(from.takeRequest(1, TimeUnit.SECONDS))
    }

    private fun ok() = MockResponse().setBody("media")

    private fun RecordedRequest.sessionHeaders() =
        listOf("Authorization", "X-Profile-Id", "X-Profile-Token").associateWith(::getHeader)

    @Test
    fun `a covered proxy request carries the bearer and no profile header`() {
        val scope = AuthorizedMediaOrigin.of(
            "https://proxy.example/stream/v3/session-1", "session-1", "https://silo.example",
            current.copy(serverUrl = "https://silo.example"),
        )
        fun headers(requestUrl: String, explicit: Map<String, String> = emptyMap(), server: String = "https://silo.example") =
            authenticatedHeadersFor(server, requestUrl, session, explicit, scope, current.copy(serverUrl = server))

        for (covered in listOf(
            "https://proxy.example/stream/v3/session-1",
            "https://proxy.example/stream/v3/session-1?seek=30",
            "https://proxy.example/stream/v3/session-1/master.m3u8",
            "https://proxy.example/stream/v3/session-1/segment/seg-7.m4s",
        )) assertEquals(mapOf("Authorization" to "Bearer session"), headers(covered), covered)

        // The server's own origin is unchanged: every session header.
        assertEquals(session, headers("https://silo.example/api/v2/stream/session-1"))
        assertEquals(session, headers("/api/v2/playback/transcode/session-1/master.m3u8"))

        for (uncovered in listOf(
            "https://proxy.example/stream/v3/session-2",
            "https://proxy.example/stream/v3/session-1/extra",
            "https://proxy.example/stream/direct/signed-token",
            "https://other.example/stream/v3/session-1",
            "http://proxy.example/stream/v3/session-1",
        )) assertEquals(emptyMap(), headers(uncovered), uncovered)

        // A credential the plan supplied still wins, as it does on the server's origin.
        assertEquals(
            mapOf("authorization" to "Signed route-7"),
            headers("https://proxy.example/stream/v3/session-1", explicit = mapOf("authorization" to "Signed route-7")),
        )
        // The scope belongs to the server whose plan named it.
        assertEquals(emptyMap(), headers("https://proxy.example/stream/v3/session-1", server = "https://other-silo.example"))
        assertEquals(emptyMap(), headers("https://proxy.example/stream/v3/session-1", server = "https://proxy.example"))
        // Without a negotiated scope nothing crosses origins.
        assertEquals(
            emptyMap(),
            authenticatedHeadersFor("https://silo.example", "https://proxy.example/stream/v3/session-1", session, emptyMap()),
        )
    }

    @Test
    fun `only a 401 from a covered proxy request or the server is refreshed`() {
        val scope = AuthorizedMediaOrigin.of(
            "https://proxy.example/stream/v3/session-1", "session-1", "https://silo.example",
            current.copy(serverUrl = "https://silo.example"),
        )
        fun refresh(requestUrl: String, code: Int = 401, server: String = "https://silo.example") =
            shouldRefreshMediaRequest(server, requestUrl, code, scope, current.copy(serverUrl = server))

        assertTrue(refresh("https://proxy.example/stream/v3/session-1"))
        assertTrue(refresh("https://proxy.example/stream/v3/session-1/segment/seg-7.m4s"))
        assertTrue(refresh("https://silo.example/api/v2/stream/session-1"))
        // The proxy's session and availability answers are not an expired token.
        for (code in listOf(403, 404, 410, 503)) assertFalse(refresh("https://proxy.example/stream/v3/session-1", code))
        assertFalse(refresh("https://proxy.example/stream/v3/session-2"))
        assertFalse(refresh("https://proxy.example/stream/direct/signed-token"))
        assertFalse(refresh("https://proxy.example/stream/v3/session-1", server = "https://other-silo.example"))
        assertFalse(refresh("https://proxy.example/stream/v3/session-1", server = "https://proxy.example"))
        assertFalse(shouldRefreshMediaRequest("https://silo.example", "https://proxy.example/stream/v3/session-1", 401))
    }

    @Test
    fun `a covered proxy 401 refreshes the token and retries with the new one`() {
        val source = dataSource(scope())
        api.enqueue(MockResponse().setBody("""{"access_token":"second-access","refresh_token":"second-refresh","expires_in":3600}"""))
        proxy.enqueue(MockResponse().setResponseCode(401))
        proxy.enqueue(ok())

        source.open(DataSpec(Uri.parse(stream)))
        source.close()

        val expired = assertNotNull(proxy.takeRequest(1, TimeUnit.SECONDS))
        val retried = assertNotNull(proxy.takeRequest(1, TimeUnit.SECONDS))
        assertEquals(
            mapOf("Authorization" to "Bearer first-access", "X-Profile-Id" to null, "X-Profile-Token" to null),
            expired.sessionHeaders(),
        )
        assertEquals(
            mapOf("Authorization" to "Bearer second-access", "X-Profile-Id" to null, "X-Profile-Token" to null),
            retried.sessionHeaders(),
        )
        assertEquals("/stream/v3/session-1", retried.path)
        // One refresh, sent to the server and never to the proxy.
        assertEquals("/api/v2/auth/refresh", assertNotNull(api.takeRequest(1, TimeUnit.SECONDS)).path)
        assertEquals(1, api.requestCount)
        assertEquals(2, proxy.requestCount)

        // HLS children of the stream keep carrying the current bearer.
        val segment = source.request("$stream/segment/seg-1.m4s?silo_transport=t1")
        assertEquals("Bearer second-access", segment.getHeader("Authorization"))
        assertNull(segment.getHeader("X-Profile-Id"))
    }

    @Test
    fun `a redirect from the stream route carries no credential, even on the proxy`() {
        for (target in listOf("/stream/v3/session-2", "/admin/anything", "/stream/v3/session-1/master.m3u8")) {
            proxy.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target))
            proxy.enqueue(ok())
            val source = dataSource(scope())
            source.open(DataSpec(Uri.parse(stream)))
            source.close()

            val issued = assertNotNull(proxy.takeRequest(1, TimeUnit.SECONDS), target)
            val followed = assertNotNull(proxy.takeRequest(1, TimeUnit.SECONDS), target)
            assertEquals("Bearer first-access", issued.getHeader("Authorization"), target)
            assertEquals(target, followed.path, target)
            assertEquals(
                mapOf("Authorization" to null, "X-Profile-Id" to null, "X-Profile-Token" to null),
                followed.sessionHeaders(),
                target,
            )
        }

        // A redirect inside the server's own origin keeps the session, as before.
        api.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/api/v2/stream/session-1?seek=5"))
        api.enqueue(ok())
        val source = dataSource(scope())
        source.open(DataSpec(Uri.parse(api.url("/api/v2/stream/session-1").toString())))
        source.close()
        api.takeRequest(1, TimeUnit.SECONDS)
        val own = assertNotNull(api.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("Bearer first-access", own.getHeader("Authorization"))
        assertEquals("profile-1", own.getHeader("X-Profile-Id"))
    }

    @Test
    fun `a proxy that refuses a fresh token is refreshed for once, not on every open`() {
        val scope = scope()
        val source = dataSource(scope)
        api.enqueue(MockResponse().setBody("""{"access_token":"second-access","refresh_token":"second-refresh","expires_in":3600}"""))
        proxy.enqueue(MockResponse().setResponseCode(401))
        proxy.enqueue(MockResponse().setResponseCode(401))
        assertFalse(scope.refusesFreshTokens)
        assertFailsWith<HttpDataSource.InvalidResponseCodeException> { source.open(DataSpec(Uri.parse(stream))) }
        source.close()
        assertTrue(scope.refusesFreshTokens)
        assertEquals(1, api.requestCount)
        assertEquals(2, proxy.requestCount)

        // Later opens of this stream fail on the first 401 and ask the server for nothing.
        repeat(3) {
            proxy.enqueue(MockResponse().setResponseCode(401))
            assertFailsWith<HttpDataSource.InvalidResponseCodeException> {
                source.open(DataSpec(Uri.parse("$stream/segment/seg-$it.m4s")))
            }
            source.close()
        }
        assertEquals(1, api.requestCount)
        assertEquals(5, proxy.requestCount)

        // A 401 from the server's own origin still refreshes.
        api.enqueue(MockResponse().setResponseCode(401))
        api.enqueue(MockResponse().setBody("""{"access_token":"third-access","refresh_token":"third-refresh","expires_in":3600}"""))
        api.enqueue(ok())
        source.open(DataSpec(Uri.parse(api.url("/api/v2/stream/session-1").toString())))
        source.close()
        assertEquals(4, api.requestCount)
    }

    @Test
    fun `the bearer stays with the identity that requested the plan`() {
        fun identity(generation: Long) = AuthScopeSnapshot(
            serverId = "server-1", profileId = "profile-1", serverUrl = serverUrl, profileToken = null,
            identityGeneration = generation, isIdentityGenerationStamped = true, credentialEpoch = 1L,
        )
        fun headers(scope: AuthorizedMediaOrigin, who: AuthScopeSnapshot, url: String = stream) = authenticatedHeadersFor(
            serverUrl = serverUrl,
            requestUrl = url,
            sessionHeaders = session,
            explicitHeaders = emptyMap(),
            authorizedOrigin = scope,
            sessionScope = who,
        )
        val owner = identity(generation = 4)
        val scope = scope(issuer = owner)
        assertEquals(mapOf("Authorization" to "Bearer session"), headers(scope, owner))
        // The same identity again, as after a token refresh, which changes no part of it.
        assertEquals(mapOf("Authorization" to "Bearer session"), headers(scope, owner.copy(profileToken = "rotated")))
        // Another account on this server, or the TV's own login once a phone's borrowed one ends.
        val next = identity(generation = 5)
        assertEquals(emptyMap(), headers(scope, next))
        assertEquals(emptyMap(), headers(scope, next, "$stream/segment/seg-1.m4s"))
        assertFalse(shouldRefreshMediaRequest(serverUrl, stream, 401, scope, next))
        assertTrue(shouldRefreshMediaRequest(serverUrl, stream, 401, scope, owner))
        // Only a grant issued for the newcomer can use that account.
        assertEquals(mapOf("Authorization" to "Bearer session"), headers(scope, owner))
        assertEquals(mapOf("Authorization" to "Bearer session"), headers(scope(issuer = next), next))
    }

    @Test
    fun `an uncovered proxy request carries nothing and its 401 is final`() {
        val source = dataSource(scope())
        for (path in listOf("/stream/v3/session-2", "/stream/v3/session-1/extra", "/stream/direct/signed-token", "/")) {
            proxy.enqueue(MockResponse().setResponseCode(401))
            assertFailsWith<HttpDataSource.InvalidResponseCodeException>(path) {
                source.open(DataSpec(Uri.parse(proxy.url(path).toString())))
            }
            source.close()
            val request = assertNotNull(proxy.takeRequest(1, TimeUnit.SECONDS), path)
            assertEquals(mapOf("Authorization" to null, "X-Profile-Id" to null, "X-Profile-Token" to null), request.sessionHeaders(), path)
        }
        assertEquals(4, proxy.requestCount)
        assertEquals(0, api.requestCount)

        // An attempt that negotiated no proxy origin sends the stream URL nothing either.
        assertNull(dataSource(scope = null).request(stream).getHeader("Authorization"))
        // The server's own origin still gets the whole session.
        val own = dataSource(scope()).request(api.url("/api/v2/stream/session-1").toString(), from = api)
        assertEquals(
            mapOf("Authorization" to "Bearer first-access", "X-Profile-Id" to "profile-1", "X-Profile-Token" to "profile-token"),
            own.sessionHeaders(),
        )
    }

    @Test
    fun `a cleartext proxy cannot inherit captured subtitle credentials`() {
        MockWebServer().use { cleartext ->
            val url = cleartext.url("/stream/v3/session-1").toString()
            val subtitle = "$url/subtitles/0.ass?file_id=42"
            val captured = ProxyAuxiliaryRequestHeaders(url, "session-1", setOf(subtitle), session) { true }
            val scope = AuthorizedMediaOrigin.of(url, "session-1", serverUrl, current)
            assertNull(scope)
            val source = dataSource(scope) { scopedProxyRequestHeaders(it.toString(), captured, scope) }
            for (target in listOf(url, subtitle)) {
                cleartext.enqueue(ok())
                try {
                    assertFailsWith<IOException> { source.open(DataSpec(Uri.parse(target))) }
                } finally {
                    source.close()
                }
            }
            assertEquals(0, cleartext.requestCount)
        }
    }

    @Test
    fun `captured subtitle headers reach issued references but not an authorized stream`() {
        val playlist = "$stream/master.m3u8"
        val subtitle = "$stream/subtitles/0.ass?file_id=42&embedded_stream_index=0"
        var current = true
        val captured = ProxyAuxiliaryRequestHeaders(
            playlist, "session-1", setOf(subtitle),
            mapOf("Authorization" to "Bearer captured-at-start", "X-Profile-Id" to "captured-profile"),
        ) { current }
        val scope = scope(playlist)

        assertSame(captured, scopedProxyRequestHeaders(subtitle, captured, scope))
        assertTrue(scopedProxyRequestHeaders(stream, captured, scope).isEmpty())
        for (primary in listOf(playlist, "$stream/segment/seg-1.m4s")) {
            assertTrue(scopedProxyRequestHeaders(primary, captured, scope).isEmpty(), primary)
            // Without a negotiated scope the captured headers keep their old reach.
            assertSame(captured, scopedProxyRequestHeaders(primary, captured))
        }

        val source = dataSource(scope) { scopedProxyRequestHeaders(it.toString(), captured, scope) }
        assertEquals(
            mapOf("Authorization" to "Bearer first-access", "X-Profile-Id" to null, "X-Profile-Token" to null),
            source.request(playlist).sessionHeaders(),
        )
        assertEquals(
            mapOf("Authorization" to "Bearer captured-at-start", "X-Profile-Id" to "captured-profile", "X-Profile-Token" to null),
            source.request(subtitle).sessionHeaders(),
        )

        // A replan retires the captured headers. The stream reads on with the session's
        // bearer; the retired subtitle reference is refused before any request.
        current = false
        assertEquals("Bearer first-access", source.request("$stream/segment/seg-2.m4s").getHeader("Authorization"))
        assertFailsWith<IOException> { source.open(DataSpec(Uri.parse(subtitle))) }
        source.close()
        assertFailsWith<IOException> { scopedProxyRequestHeaders(playlist, captured) }
        assertEquals(3, proxy.requestCount)
    }

    private fun playerFactory(directOnly: () -> Boolean = { false }): SiloPlayerFactory {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val issuer = current.copy(profileToken = null)
        return SiloPlayerFactory(
            context = context,
            tokenManager = tokens,
            subtitleManager = SubtitleManager(),
            httpDataSourceFactory = OkHttpDataSource.Factory(auxiliaryAwareCallFactory(client)),
            mediaAuthSession = auth,
            bandwidthMeter = DefaultBandwidthMeter.Builder(context).build(),
            delayProcessor = DelayAudioProcessor(),
            subtitleOffsetHolder = SubtitleOffsetHolder(),
            libassBridge = LibassBridge(false),
            playbackAnalytics = PlaybackAnalyticsListener(),
            throughputMeter = PlaybackThroughputMeter(),
            mediaOwnerFor = { _, _ -> issuer },
            directOnly = directOnly,
        )
    }

    @Test
    fun `a gateway subtitle cannot reach the saved server in Direct only without a Local route`() {
        var directOnly = true
        val factory = playerFactory { directOnly }
        factory.buildMediaItem(
            streamUrl = "http://127.0.0.1:41234/d/test/api/v2/stream/s1",
            playMethod = PlayMethod.DIRECT,
            serverUrl = serverUrl,
            allowsLocalRoute = true,
        )
        val source = factory.sidecarDataSourceFactory.createDataSource()
        val subtitle = DataSpec(Uri.parse("/api/v2/subtitles/1.vtt"))
        api.enqueue(ok())
        try {
            assertFailsWith<IOException> { source.open(subtitle) }
        } finally {
            source.close()
        }
        assertEquals(0, api.requestCount)
        directOnly = false
        try {
            source.open(subtitle)
        } finally {
            source.close()
        }
        val allowed = assertNotNull(api.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("/api/v2/subtitles/1.vtt", allowed.path)
        assertEquals("Bearer first-access", allowed.getHeader("Authorization"))
    }

    @Test
    fun `a changed PIN proof cannot reopen an owned same-origin entity`() {
        val source = RefreshingHttpDataSource(
            factory = OkHttpDataSource.Factory(auxiliaryAwareCallFactory(client)),
            authSession = auth,
            isResumableDirectPlayUri = { true },
        )
        val url = api.url("/api/v2/stream/session-1").toString()
        assertEquals("profile-token", source.request(url, api).getHeader("X-Profile-Token"))
        current = current.copy(profileToken = "reverified")
        api.enqueue(ok())
        try {
            assertFailsWith<IOException> { source.open(DataSpec(Uri.parse(url))) }
        } finally {
            source.close()
        }
        assertEquals(1, api.requestCount)
    }

    @Test
    fun `the player factory scopes the bearer to the stream it mounted`() {
        val factory = playerFactory()
        fun mount(streamUrl: String, sessionId: String?) {
            factory.buildMediaItem(
                streamUrl = streamUrl,
                playMethod = PlayMethod.DIRECT,
                serverUrl = serverUrl,
                authorizedMediaOriginSessionId = sessionId,
            )
        }
        fun authorization(url: String) = factory.contentDataSourceFactory.createDataSource().request(url).getHeader("Authorization")

        mount(stream, "session-1")
        assertEquals("Bearer first-access", authorization(stream))
        assertEquals("Bearer first-access", authorization("$stream/segment/seg-1.m4s"))
        assertNull(authorization(proxy.url("/stream/v3/session-2").toString()))

        // A plan naming another session's grant gets no bearer.
        mount(stream, "session-2")
        assertNull(authorization(stream))

        // The next stream replaces the scope, and one without it clears it.
        mount(proxy.url("/stream/v3/session-9/master.m3u8").toString(), "session-9")
        assertNull(authorization(stream))
        assertEquals("Bearer first-access", authorization(proxy.url("/stream/v3/session-9/segment/a.m4s").toString()))
        mount(stream, null)
        assertNull(authorization(stream))
        mount("/api/v2/stream/session-1", "session-1")
        assertNull(authorization(stream))

        // A subtitle remount keeps the original owner, even when the new
        // login is on the same server and uses the same profile ID.
        mount(stream, "session-1")
        assertEquals("Bearer first-access", authorization(stream))
        current = current.copy(accountId = "account-2")
        runBlocking { tokens.saveTokens("other-access", "other-refresh", 3_600) }
        mount(stream, "session-1")
        assertNull(authorization(stream))
        assertNull(authorization("$stream/segment/next.m4s"))

        // A queued mount from the predecessor reaches its very first
        // request after the same-server switch.
        val pending = proxy.url("/stream/v3/session-8/master.m3u8").toString()
        mount(pending, "session-8")
        assertNull(authorization(pending))
        assertNull(authorization(proxy.url("/stream/v3/session-8/segment/late.m4s").toString()))
    }
}
