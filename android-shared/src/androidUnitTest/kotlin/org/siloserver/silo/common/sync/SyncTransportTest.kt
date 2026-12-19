package org.siloserver.silo.common.sync

import java.io.IOException
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.siloserver.silo.common.network.TestCertificate
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.CleartextOriginNotApprovedException

class SyncTransportTest {
    private val now = stamp()
    private fun server(url: String, pin: String? = null, reached: Boolean = true): JsonObject {
        val row = emptyBody.set("url", url).set("source", if (reached) "reached" else "reported").set("seen_at", now)
        val server = emptyBody.set("server_id", "home").set("added_at", now).with("addresses" to JsonArray(listOf(row)))
        return if (pin != null) server.stamped("tls_pin", JsonPrimitive(pin), now) else server
    }

    @Test
    fun fallbackRequiresMatchingIdentityAndReportedHttpsCannotEnroll() = runBlocking {
        val preferred = "https://home.test"
        val alternate = "https://provider.test/silo"
        val server = server(preferred, random().b64()).replaceRow("addresses",
            emptyBody.set("url", alternate).set("source", "reported")) { it.str("url") }
        var identity = "home"
        val transport = SyncTransport { request ->
            if (request.url.host == "home.test") throw IOException()
            SyncResponse(emptyBody.set("server_id", identity), 200, null)
        }
        val route = transport.selectRoute(server, preferred, false, null)
        assertEquals(alternate, route.base)
        assertFailsWith<IOException> { transport.selectRoute(server, preferred, true, null) }
        identity = "other"
        assertFailsWith<IllegalArgumentException> { transport.selectRoute(server, preferred, false, null) }
        Unit
    }

    @Test
    fun samePortUpgradeBindsAllRequestsAndRefusesOtherLeafBeforeHttp() = runBlocking {
        val certificate = TestCertificate("home")
        MockWebServer().use { listener ->
            listener.useHttps(certificate.serverSocketFactory(), false)
            listener.start(InetAddress.getByName("127.0.0.1"), 0)
            val base = "http://127.0.0.1:${listener.port}/prefix"
            val http = SyncHttp()
            assertFailsWith<SyncPinMismatch> { http.route(base, server(base, random().b64()), false, true, null) }
            assertEquals(0, listener.requestCount)
            listener.enqueue(MockResponse().setBody("""{"server_id":"home"}"""))
            listener.enqueue(MockResponse().setBody("{}"))
            val route = http.route(base, server(base, certificate.pin.routePin(), false), false, true, null)
            assertEquals(certificate.pin.routePin(), route.presented)
            route.request("$base/api/v2/auth/keys/capability")
            assertEquals("/prefix/api/v2/system/identity", listener.takeRequest().path)
            val call = listener.takeRequest()
            assertEquals("/prefix/api/v2/auth/keys/capability", call.path)
            assertTrue(call.handshake != null)
            listener.enqueue(MockResponse().setBody("""{"server_id":"home"}"""))
            val tls = http.route(route.endpoint, null, true, true, null)
            assertEquals(route.presented, tls.presented)
        }
    }

    @Test
    fun plainHttpNeedsExplicitConsentAndReportedAddressNeverCarriesSecrets() = runBlocking {
        val url = "http://nas:8090"
        val transport = SyncTransport { SyncResponse(emptyBody.set("server_id", "home"), 200, null) }
        val consent = object : CleartextOriginConsent {
            override suspend fun isApproved(origin: String) = origin == url
        }
        assertFailsWith<CleartextOriginNotApprovedException> { transport.route(url, null, true, false, null) }
        assertFailsWith<IOException> { transport.route(url, server(url, reached = false), false, false, consent) }
        assertEquals(url, transport.route(url, null, true, true, consent).endpoint)
        assertFailsWith<IllegalArgumentException> { httpsAddress(url) }
        Unit
    }

    @Test
    fun invitationRequiresValidatedTlsOrAPreviouslyKnownPinBeforeAuthenticationStarts() = runBlocking {
        val calls = mutableListOf<String>()
        val transport = SyncTransport { request ->
            calls += request.url.toString()
            throw SyncProblem(503, null, null)
        }
        val device = SyncSigningKey.fromSeed(SyncSigningKey.seed())
        val person = SyncSigningKey.fromSeed(SyncSigningKey.seed())
        val code = random().b64()
        val pin = random().b64()
        val plain = "http://media.test:8090"
        val secure = "https://media.test:8090"
        suspend fun attempt(base: String, presented: String?, held: String?) {
            val route = SyncRoute(base, "home", true, presented, transport)
            SyncSignIn(route, "Phone").authenticate(base, "home", device, person, code, expectedPin = held)
        }
        assertFailsWith<SyncPinMismatch> {
            SyncSignIn(transport, "Phone").authenticate(secure, "home", device, person, code)
        }
        assertFailsWith<SyncPinMismatch> { attempt(plain, null, null) }
        assertFailsWith<SyncPinMismatch> { attempt(plain, null, pin) }
        assertFailsWith<SyncPinMismatch> { attempt(secure, pin, null) }
        assertFailsWith<SyncPinMismatch> { attempt(secure, pin, random().b64()) }
        assertTrue(calls.isEmpty())

        assertFailsWith<SyncProblem> { attempt(secure, null, null) }
        assertFailsWith<SyncProblem> { attempt(plain, pin, pin) }
        assertEquals(List(2) { "$secure/api/v2/auth/keys/capability" }, calls)
    }

    @Test
    fun savedCredentialsRequireOriginalValidatedAddressOrMatchingDeploymentPin() = runBlocking {
        val preferred = "https://home.test"
        val other = "https://alternate.test"
        val pin = random().b64()
        val transport = SyncTransport { SyncResponse(emptyBody.set("server_id", "home"), 200, null) }
        val server = server(other, pin, reached = false)
        assertEquals(other, transport.selectRoute(server, other, false, null, credentials = true).base)
        assertFailsWith<IOException> { transport.selectRoute(server, preferred, false, null, credentials = true) }
        assertTrue(SyncRoute(other, "home", false, pin, transport).permitsCredential(preferred, pin))
        assertTrue(!SyncRoute(preferred, "home", true, pin, transport).permitsCredential(preferred, null))
    }

    @Test
    fun refusedOrFailedTlsAllowsConsentedDiscoveryButNeverSavedCredentials() = runBlocking {
        val consent = object : CleartextOriginConsent {
            override suspend fun isApproved(origin: String) = true
        }
        val seen = mutableListOf<String>()
        val discovery = SyncTransport { request ->
            assertEquals(null, request.header("Authorization"))
            seen += request.url.encodedPath
            SyncResponse(emptyBody.set("server_id", "home"), 200, null)
        }
        MockWebServer().use { listener ->
            listener.useHttps(TestCertificate("home").serverSocketFactory(), false)
            listener.start(InetAddress.getByName("127.0.0.1"), 0)
            val url = "http://127.0.0.1:" + listener.port
            val server = server(url, random().b64())
            for (refused in listOf(false, true)) {
                if (refused) listener.shutdown()
                else listener.enqueue(MockResponse().setSocketPolicy(SocketPolicy.FAIL_HANDSHAKE))
                val route = discovery.route(url, server, false, false, consent)
                assertTrue(!route.permitsCredential(url, server.str("tls_pin")))
                assertEquals(null, route.connections(server, "synthetic"))
                assertFailsWith<IOException> {
                    route.request("$url/api/v2/auth/sessions", headers = mapOf("Authorization" to "Bearer synthetic"))
                }
            }
            assertEquals(listOf("/api/v2/system/identity", "/api/v2/system/identity"), seen)
        }
    }

    @Test
    fun onlyTrustedConnectionsMayRotateAndReplayNeverMovesPinToAnotherJoin() = runBlocking {
        val url = "https://media.test/with/base"
        val before = random().b64()
        val next = TestCertificate("next").pin
        val server = server(url, before)
        val doc = initialList("id", "phone", now).with("servers" to JsonArray(listOf(server)))
        val body = """{"state":"available","server_id":"home","local_route":{"spki_sha256":"$next","url":"http://nas:8090"},
            "endpoints":[{"kind":"provider","state":"connected","url":"https://other.test/path"}]}""".encodeToByteArray().json()
        val transport = SyncTransport { SyncResponse(body, 200, null) }
        assertFailsWith<SyncPinMismatch> { SyncRoute(url, "home", false, null, transport).connections(server, "test") }
        val edit = requireNotNull(SyncRoute(url, "home", true, null, transport).connections(server, "test"))
        val updated = requireNotNull(doc.applyConnections(edit).server("home"))
        assertEquals(next.routePin(), updated.str("tls_pin"))
        assertTrue(updated.value("changed").str("tls_pin") > now)
        assertEquals(setOf("http://nas:8090", "https://other.test/path"),
            updated.rows("addresses").filter { it.str("source") == "reported" }.map { it.str("url") }.toSet())
        assertEquals(doc, doc.applyConnections(edit.set("join", stamp(0))))
        assertEquals(doc, doc.applyConnections(edit.set("old", random().b64())))
        Unit
    }
}
