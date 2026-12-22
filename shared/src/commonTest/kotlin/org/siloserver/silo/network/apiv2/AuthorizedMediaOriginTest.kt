package org.siloserver.silo.network.apiv2

import org.siloserver.silo.network.AuthScopeSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AuthorizedMediaOriginTest {
    private val server = "https://silo.example"
    private val progressive = "https://proxy.example/stream/v3/session-1"
    private val playlist = "$progressive/master.m3u8"
    private val viewer = AuthScopeSnapshot("server-1", "profile-1", server, null, accountId = "account-1")

    private fun scope(streamUrl: String = progressive, sessionId: String? = "session-1", serverUrl: String = server) =
        AuthorizedMediaOrigin.of(streamUrl, sessionId, serverUrl, viewer.copy(serverUrl = serverUrl))

    @Test fun theIssuedStreamAndItsHlsChildrenAreCovered() {
        for (issued in listOf(progressive, "$progressive?seek=42.5&remux_range=refuse", playlist, "$playlist?silo_transport=t1")) {
            val scope = assertNotNull(scope(issued), issued)
            for (request in listOf(
                issued,
                progressive,
                "$progressive?seek=7",
                playlist,
                "$playlist?silo_rendition=video&silo_transport=t1",
                "$progressive/segment/seg_00012.m4s",
                "$progressive/segment/init.mp4?silo_transport=t1",
                // The same origin, spelled as an HTTP client may print it.
                "HTTPS://PROXY.EXAMPLE:443/stream/v3/session-1/segment/a",
            )) assertTrue(scope.covers(request), "$issued covers $request")
        }
    }

    @Test fun anAttemptThatDidNotNegotiateHasNoScope() {
        assertNull(scope(sessionId = null))
        assertNull(scope(sessionId = ""))
        assertNull(scope(sessionId = "session/1"))
        assertNull(scope(sessionId = "session-1/segment"))
    }

    @Test fun onlyAProxyUrlOfTheAttemptsOwnSessionMakesAScope() {
        for (issued in listOf(
            // The server's own origin keeps the same-origin rule, whatever the path.
            "/api/v2/stream/session-1",
            "$server/stream/v3/session-1",
            "$server:443/stream/v3/session-1/master.m3u8",
            // Another session, or not one of the two issued shapes.
            "https://proxy.example/stream/v3/session-2",
            "https://proxy.example/stream/v3/session-1/",
            "https://proxy.example/stream/v3/session-1/segment/a",
            "https://proxy.example/stream/v3/session-1/subtitles/0.ass?file_id=42",
            "https://proxy.example/stream/v3/session-1/playlist.m3u8",
            "https://proxy.example/stream/v3",
            "https://proxy.example/stream/direct/signed-token",
            "https://proxy.example/api/v2/stream/session-1",
            "https://proxy.example",
            "https://proxy.example?x=/stream/v3/session-1",
            // Never where the address could be read two ways.
            "https://user@proxy.example/stream/v3/session-1",
            "https://user:secret@proxy.example/stream/v3/session-1",
            "https://proxy.example/stream/v3/session-1#fragment",
            "https://proxy.example/stream/v3/%73ession-1",
            "https://proxy.example/stream/v3/session-1/../session-1",
            "https://proxy.example\\stream\\v3\\session-1",
            "https://proxy.example/stream/v3/session-1 ",
            "wss://proxy.example/stream/v3/session-1",
            "ftp://proxy.example/stream/v3/session-1",
            "proxy.example/stream/v3/session-1",
            "",
        )) assertNull(scope(issued), issued)
    }

    @Test fun proxyBearersAlwaysRequireHttps() {
        val cleartext = "http://proxy.example/stream/v3/session-1"
        assertNull(scope(cleartext))
        assertNull(scope(cleartext, serverUrl = "http://silo.example"))
        assertNull(scope("http://silo.example:8080/stream/v3/session-1", serverUrl = "http://silo.example"))
        assertNotNull(scope(progressive, serverUrl = "http://silo.example"))
        // Same host, other scheme or port: a different origin, so a scope of its own.
        assertNotNull(scope("https://silo.example:8443/stream/v3/session-1"))
        assertNull(scope("http://silo.example/stream/v3/session-1"))
    }

    @Test fun nothingOutsideTheSessionsMediaPathIsCovered() {
        val scope = assertNotNull(scope(playlist))
        for (request in listOf(
            // Wrong session, wrong origin.
            "https://proxy.example/stream/v3/session-2",
            "https://proxy.example/stream/v3/session-2/master.m3u8",
            "https://proxy.example/stream/v3/session-2/segment/a",
            "https://proxy.example/stream/v3/session-10",
            "https://other.example/stream/v3/session-1",
            "https://proxy.example.evil.example/stream/v3/session-1",
            "https://proxy.example:8443/stream/v3/session-1",
            "http://proxy.example/stream/v3/session-1",
            "https://user@proxy.example/stream/v3/session-1",
            "https://proxy.example@evil.example/stream/v3/session-1",
            server + "/stream/v3/session-1",
            // Subtitles and every other route.
            "https://proxy.example/stream/v3/session-1/subtitles/0.ass?file_id=42&embedded_stream_index=0",
            "https://proxy.example/stream/v3/session-1/subtitles/0/fonts",
            "https://proxy.example/stream/v3/session-1/segment",
            "https://proxy.example/stream/v3/session-1/segment/",
            "https://proxy.example/stream/v3/session-1/segment/a/b",
            "https://proxy.example/stream/v3/session-1/segments/a",
            "https://proxy.example/stream/v3/session-1/master.m3u8/extra",
            "https://proxy.example/stream/v3/session-1/",
            "https://proxy.example/stream/v3/session-1//master.m3u8",
            "https://proxy.example/stream/direct/session-1",
            "https://proxy.example/",
            // Encoded slashes, backslashes and dot segments, which an HTTP client may resolve.
            "https://proxy.example/stream/v3/session-1/segment/..%2f..%2fadmin",
            "https://proxy.example/stream/v3/session-1/segment/a%2Fb",
            "https://proxy.example/stream/v3/session-1/segment/a%5cb",
            "https://proxy.example/stream/v3/session-1/segment/a\\b",
            "https://proxy.example/stream/v3/session-1/segment/..",
            "https://proxy.example/stream/v3/session-1/segment/.",
            "https://proxy.example/stream/v3/session-1/segment/%2e%2E",
            "https://proxy.example/stream/v3/session-1/segment/%2e",
            "https://proxy.example/stream/v3/session-2/../session-1",
            "https://proxy.example/stream/v3/session-2/%2e%2e/session-1",
            "https://proxy.example/other/../stream/v3/session-1",
            "https://proxy.example/stream/v3/%73ession-1",
            "https://proxy.example/stream/v3/session-1%2fmaster.m3u8",
            "https://proxy.example/stream/v3/session-1#/segment/a",
            "https://proxy.example/stream/v3/session-1\t",
            "https://proxy.example?/stream/v3/session-1",
            "/stream/v3/session-1",
            "",
        )) assertFalse(scope.covers(request), request)
    }

    @Test fun theBearerFollowsTheStreamOnlyWhileItsServerIsTheCurrentOne() {
        val scope = assertNotNull(scope())
        assertFalse(scope.authorizes(server, progressive))
        assertFalse(scope.authorizes(server, progressive, viewer.copy(serverUrl = "https://other-silo.example")))
        assertTrue(scope.authorizes(server, progressive, viewer))
        assertTrue(scope.authorizes("$server/", "$progressive/segment/a", viewer))
        assertFalse(scope.authorizes(server, "https://proxy.example/stream/v3/session-2", viewer))
        // A stream outlives a server switch by a moment.
        assertFalse(scope.authorizes("https://other-silo.example", progressive, viewer))
        assertFalse(scope.authorizes("http://silo.example", progressive, viewer))
        assertFalse(scope.authorizes("", progressive, viewer))
    }

    @Test fun theBearerFollowsThePlanIssuerEvenWhenAnotherAccountReadsFirst() {
        fun identity(generation: Long, account: String? = null) = AuthScopeSnapshot(
            serverId = "server-1", profileId = "profile-1", serverUrl = server, profileToken = null,
            identityGeneration = generation, isIdentityGenerationStamped = true, credentialEpoch = 7L, accountId = account,
        )
        val owner = identity(1)
        val scope = assertNotNull(AuthorizedMediaOrigin.of(progressive, "session-1", server, owner))
        assertFalse(scope.authorizes(server, progressive, identity(2)))
        assertFalse(scope.authorizes(server, "https://proxy.example/stream/v3/session-2", identity(9)))
        assertTrue(scope.authorizes(server, progressive, owner))
        assertTrue(scope.authorizes(server, "$progressive/segment/a", owner))
        assertFalse(scope.authorizes(server, progressive, owner.copy(accountId = "another")))
        assertFalse(scope.authorizes(server, progressive, owner.copy(profileId = "another")))
        assertFalse(scope.authorizes(server, progressive, owner.copy(credentialGenerationId = "overlay")))
        // Any change of server, account, profile or borrowed identity moves the generation.
        assertFalse(scope.authorizes(server, progressive, identity(2)))
        // A sign-out and sign-in on this server moves the credential epoch.
        assertFalse(scope.authorizes(server, progressive, owner.copy(credentialEpoch = 8L)))
        // Once an identity owns the stream, a request that names none gets nothing.
        assertFalse(scope.authorizes(server, progressive))
        assertTrue(scope.authorizes(server, progressive, owner))
    }

    @Test fun missingOrWrongServerIssuerCannotBeClaimedByTheFirstReader() {
        for (issuer in listOf(null, viewer.copy(serverUrl = "https://other.example"))) {
            val scope = assertNotNull(AuthorizedMediaOrigin.of(progressive, "session-1", server, issuer))
            assertTrue(scope.covers(progressive))
            assertFalse(scope.authorizes(server, progressive, viewer))
            assertFalse(scope.authorizes(server, "$progressive/segment/a", viewer))
        }
    }

    @Test fun aProxyThatRefusedAFreshTokenIsRemembered() {
        val scope = assertNotNull(scope())
        assertFalse(scope.refusesFreshTokens)
        scope.noteFreshTokenRefused()
        assertTrue(scope.refusesFreshTokens)
        // The bearer itself still goes: only another refresh is pointless.
        assertTrue(scope.authorizes(server, progressive, viewer))
        assertFalse(assertNotNull(scope()).refusesFreshTokens)
    }

    @Test fun onlyAnExactStreamRemountKeepsTheIdentityAndRefreshRefusal() {
        val first = assertNotNull(scope())
        assertTrue(first.authorizes(server, progressive, viewer))
        first.noteFreshTokenRefused()
        val remount = assertNotNull(AuthorizedMediaOrigin.of(progressive, "session-1", server, viewer, first))
        assertSame(first, remount)
        assertTrue(remount.refusesFreshTokens)
        assertFalse(remount.authorizes(server, progressive, viewer.copy(accountId = "another")))
        assertNull(AuthorizedMediaOrigin.of(progressive, "session-2", server, viewer, first))
        assertFalse(assertNotNull(AuthorizedMediaOrigin.of(playlist, "session-1", server, viewer, first)).refusesFreshTokens)
        assertFalse(assertNotNull(AuthorizedMediaOrigin.of(progressive, "session-1", "https://other.example", viewer, first)).refusesFreshTokens)
    }

    @Test fun describingTheScopeNamesNoUrl() {
        assertEquals("AuthorizedMediaOrigin(<redacted>)", assertNotNull(scope()).toString())
    }
}
