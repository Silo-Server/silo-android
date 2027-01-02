package org.siloserver.silo.android.auth

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.User
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeSignInProtocolTest {
    @Test
    fun startUrlAddsThePkceAndStateParameters() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals(
            "https://silo.example.test/api/v2/auth/oauth/5/native/start" +
                "?code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256&app_state=abc",
            NativeSignInProtocol.startUrl("https://silo.example.test/", "/api/v2/auth/oauth/5/native/start", "abc", verifier),
        )
        val linking = NativeSignInProtocol.startUrl("https://h/silo", "/api/v2/auth/oauth/5/native/start?x=1#frag", "s", verifier, linkTicket = "t k")
        assertEquals(
            "https://h/silo/api/v2/auth/oauth/5/native/start?x=1&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM" +
                "&code_challenge_method=S256&app_state=s&link_ticket=t+k",
            linking,
        )
        assertFalse(assertNotNull(linking).contains(verifier), "the verifier itself never leaves the app")
    }

    /** The start opens on the saved base and nowhere else: a path that names another host opens nothing. */
    @Test
    fun startUrlNeverLeavesTheSavedBase() {
        assertNull(NativeSignInProtocol.startUrl("https://silo.example.test", "//evil.example.test/x", "s", "v"))
        assertNull(NativeSignInProtocol.startUrl("https://silo.example.test", "https://evil.example.test/x", "s", "v"))
        assertNull(NativeSignInProtocol.startUrl("not a url", "/api/v2/auth/oauth/5/native/start", "s", "v"))
        assertEquals(
            "http://192.168.1.10:8096",
            NativeSignInProtocol.origin(NativeSignInProtocol.startUrl("http://192.168.1.10:8096", "/api/v2/auth/oauth/5/native/start", "s", "v")),
        )
    }

    /**
     * The server names in `iss` the `Host` the browser sent, which a browser
     * writes in punycode and with a compressed IPv6 literal. A base saved in
     * Unicode or with an uncompressed literal compares in that same form.
     */
    @Test
    fun originsWriteTheHostTheWayABrowserSendsIt() {
        assertEquals("https://xn--bcher-kva.example", NativeSignInProtocol.origin("https://bücher.example/silo"))
        assertEquals(NativeSignInProtocol.origin("https://xn--bcher-kva.example"), NativeSignInProtocol.origin("https://BÜCHER.example"))
        assertEquals("http://[fd00::1]:8096", NativeSignInProtocol.origin("http://[fd00:0:0:0:0:0:0:1]:8096"))
        assertEquals("http://[fd00::1]:8096", NativeSignInProtocol.origin("http://[FD00:0000::0001]:8096/"))
        assertEquals("https://[2001:db8::1:0:0:1]", NativeSignInProtocol.origin("https://[2001:db8:0:0:1:0:0:1]:443"))
        assertEquals("http://[2001:db8:0:1:1:1:1:1]", NativeSignInProtocol.origin("http://[2001:db8:0:1:1:1:1:1]"))
        assertEquals("http://[::]", NativeSignInProtocol.origin("http://[0:0:0:0:0:0:0:0]"))
        assertTrue(NativeSignInCoordinator.issuedBy("https://xn--bcher-kva.example", NativeSignInProtocol.origin("https://bücher.example")!!))
        assertTrue(NativeSignInCoordinator.issuedBy("http://[fd00::1]:8096", NativeSignInProtocol.origin("http://[fd00:0:0:0:0:0:0:1]:8096")!!))
    }
}

class NativeSignInCallbackTest {
    @Test
    fun parsesOnlyTheExactAppRedirect() {
        val parsed = assertNotNull(
            NativeSignInCallback.parse("org.siloserver.silo:/auth/callback?code=c%2B1&state=s&server=srv-1"),
        )
        assertEquals("c+1", parsed.code)
        assertEquals("s", parsed.state)
        assertEquals("srv-1", parsed.server)
        assertNull(parsed.error)
        assertFalse(parsed.link)
        assertNull(parsed.iss)
        assertEquals(
            "https://silo.example.test",
            assertNotNull(NativeSignInCallback.parse("org.siloserver.silo:/auth/callback?code=c&iss=https%3A%2F%2Fsilo.example.test")).iss,
        )
        // A raw iss (some servers don't encode the colon and slashes) parses the same.
        assertEquals(
            "https://silo.example.test:8443",
            assertNotNull(NativeSignInCallback.parse("org.siloserver.silo:/auth/callback?code=c&iss=https://silo.example.test:8443")).iss,
        )

        val error = assertNotNull(NativeSignInCallback.parse("org.siloserver.silo:/auth/callback?error=not_permitted&state=s&server=x"))
        assertEquals("not_permitted", error.error)
        assertNull(error.code)
        assertTrue(assertNotNull(NativeSignInCallback.parse("org.siloserver.silo:/auth/callback?code=c&link=1")).link)

        listOf(
            null,
            "",
            "org.siloserver.silo:/auth/other?code=c",
            "org.siloserver.silo:/auth/callback/extra?code=c",
            "org.siloserver.silo://auth/callback?code=c",
            "org.siloserver.silo://evil.example/auth/callback?code=c",
            "org.siloserver.silo:auth/callback?code=c",
            "org.siloserver.silo:/auth/callback",
            "silo:/auth/callback?code=c",
            "https://silo.example.test/auth/callback?code=c",
        ).forEach { assertNull(NativeSignInCallback.parse(it), "$it") }
    }

    @Test
    fun secretsStayOutOfLogs() {
        val parsed = assertNotNull(NativeSignInCallback.parse("org.siloserver.silo:/auth/callback?code=SECRET&state=STATE&server=x"))
        assertFalse(parsed.toString().contains("SECRET"))
        assertFalse(parsed.toString().contains("STATE"))
        val pending = PendingNativeSignIn(
            purpose = NativeSignInPurpose.SignIn,
            serverEntryId = "entry-1",
            verifiedServerId = "srv-1",
            startOrigin = "https://silo.example.test",
            appState = NativeSignInProtocol.newAppState(),
            codeVerifier = NativeSignInProtocol.newCodeVerifier(),
            providerName = "Keycloak",
            startedAtEpochMs = 0L,
        )
        assertFalse(pending.toString().contains(pending.codeVerifier))
        assertFalse(pending.toString().contains(pending.appState))
    }
}

class NativeSignInManifestTest {
    @Test
    fun phoneReceivesTheAppRedirectWithoutAutoVerify() {
        val manifest = File("src/androidMain/AndroidManifest.xml").readText()
        val activity = manifest.substringAfter("""android:name=".auth.NativeSignInCallbackActivity"""").substringBefore("</activity>")
        assertTrue(activity.contains("""android:exported="true""""))
        assertTrue(activity.contains("""<data android:scheme="org.siloserver.silo" />"""))
        assertTrue(activity.contains("android.intent.category.BROWSABLE"))
        assertFalse(activity.contains("autoVerify"))
    }
}

class NativeSignInCoordinatorTest {
    private var now = 1_000_000L

    private class FakeCompleter : NativeSignInCompleter {
        val signIns = mutableListOf<Pair<String, String>>()
        val links = mutableListOf<Pair<String, String>>()
        override suspend fun signIn(pending: PendingNativeSignIn, code: String): ApiResult<User> {
            signIns += code to pending.codeVerifier
            return ApiResult.Success(User("1", "alice", "a@example.test", "user"))
        }
        override suspend fun link(pending: PendingNativeSignIn, code: String): ApiResult<Unit> {
            links += code to pending.codeVerifier
            return ApiResult.Success(Unit)
        }
    }

    private fun coordinator(
        store: PendingNativeSignInStore,
        completer: NativeSignInCompleter,
        scope: CoroutineScope,
    ) = NativeSignInCoordinator(store, completer, scope, InMemoryAccountChoiceStore(), clock = { now })

    private fun callback(
        state: String?,
        code: String? = "code-1",
        server: String? = "srv-1",
        error: String? = null,
        link: Boolean = false,
        iss: String? = "https://silo.example.test",
    ) = NativeSignInCallback(code = code, state = state, server = server, error = error, link = link, iss = iss)

    private suspend fun NativeSignInCoordinator.start(): String {
        val url = assertIs<NativeSignInStart.Open>(
            begin(
                purpose = NativeSignInPurpose.SignIn,
                serverEntryId = "entry-1",
                serverUrl = "https://silo.example.test/",
                verifiedServerId = "srv-1",
                providerName = "Keycloak",
                nativeStartPath = START_PATH,
            ),
        ).url
        assertTrue(url.contains("code_challenge_method=S256"))
        return url.substringAfter("app_state=").substringBefore('&')
    }

    /**
     * The relay: a hostile saved server's native start (on its own origin)
     * redirects the browser to the real server's native start with this app's
     * challenge and `app_state`. The real server's redirect carries a valid
     * code and `state`, and `server` matches because the hostile server
     * echoed the real id, but `iss` names where the real server's native
     * start arrived, its own origin, not the saved one. Nothing is redeemed
     * anywhere.
     */
    @Test
    fun aRelayedSignInComesBackWithAnotherIssuerAndIsDiscarded() = runTest {
        val store = InMemoryPendingNativeSignInStore()
        val completer = FakeCompleter()
        val coordinator = coordinator(store, completer, this)
        val start = assertIs<NativeSignInStart.Open>(
            coordinator.begin(
                purpose = NativeSignInPurpose.SignIn,
                serverEntryId = "hostile-entry",
                serverUrl = "https://hostile.example.test",
                verifiedServerId = "srv-real",
                providerName = "Keycloak",
                nativeStartPath = START_PATH,
            ),
        )
        val state = start.url.substringAfter("app_state=").substringBefore('&')
        assertTrue(coordinator.finish(callback(state = state, server = "srv-real", iss = "https://real.example.test")))
        val failed = assertIs<NativeSignInResult.Failed>(coordinator.result.value)
        assertEquals(NativeSignInMessages.ISSUER_MISMATCH, failed.reason)
        assertTrue(completer.signIns.isEmpty() && completer.links.isEmpty())
        assertNull(store.load(), "the flow is spent")
    }

    /** Leaving sign-in ends the flow it has open in the browser, but not one whose session may be saving already. */
    @Test
    fun leavingSignInEndsItsOpenFlowOnlyBeforeTheRedirect() = runTest {
        val store = InMemoryPendingNativeSignInStore()
        val completer = object : NativeSignInCompleter {
            val asked = mutableListOf<Boolean>()
            lateinit var coordinator: NativeSignInCoordinator
            override suspend fun signIn(pending: PendingNativeSignIn, code: String): ApiResult<User> {
                asked += coordinator.endSignIn(pending.serverEntryId)
                return ApiResult.Error(0, "identity_changed", "")
            }
            override suspend fun link(pending: PendingNativeSignIn, code: String): ApiResult<Unit> = ApiResult.Success(Unit)
        }
        val coordinator = coordinator(store, completer, this).also { completer.coordinator = it }

        val opened = coordinator.start()
        val entry = assertNotNull(store.load()).serverEntryId
        assertTrue(coordinator.endSignIn("another server"))
        assertNotNull(store.load(), "another server's sign-in screen has no say in it")
        assertTrue(coordinator.endSignIn(entry))
        assertFalse(coordinator.finish(callback(state = opened)), "the redirect answers nothing now")
        assertTrue(completer.asked.isEmpty())

        assertTrue(coordinator.finish(callback(state = coordinator.start())))
        assertEquals(listOf(false), completer.asked, "being redeemed: the screen waits")
        assertTrue(coordinator.endSignIn(entry), "settled again")
    }

    @Test
    fun aRedirectWithoutAnIssuerIsDiscarded() = runTest {
        val completer = FakeCompleter()
        val coordinator = coordinator(InMemoryPendingNativeSignInStore(), completer, this)
        assertTrue(coordinator.finish(callback(state = coordinator.start(), iss = null)))
        assertEquals(NativeSignInMessages.ISSUER_MISMATCH, assertIs<NativeSignInResult.Failed>(coordinator.result.value).reason)
        // An error redirect needs it too.
        assertTrue(coordinator.finish(callback(state = coordinator.start(), code = null, error = "not_permitted", iss = null)))
        assertEquals(NativeSignInMessages.ISSUER_MISMATCH, assertIs<NativeSignInResult.Failed>(coordinator.result.value).reason)
        assertTrue(completer.signIns.isEmpty())
    }

    @Test
    fun aForeignStateIsIgnoredAndTheRealRedirectStillFinishes() = runTest {
        val store = InMemoryPendingNativeSignInStore()
        val completer = FakeCompleter()
        val coordinator = coordinator(store, completer, this)
        val state = coordinator.start()
        assertFalse(coordinator.finish(callback(state = "hijacker")))
        assertFalse(coordinator.finish(callback(state = null)))
        assertNotNull(store.load(), "the pending flow waits for the real redirect")
        assertNull(coordinator.result.value)

        assertTrue(coordinator.finish(callback(state = state)))
        assertIs<NativeSignInResult.SignedIn>(coordinator.result.value)
        assertEquals("code-1", completer.signIns.single().first)
        assertEquals(43, completer.signIns.single().second.length)
        assertNull(store.load(), "the flow is spent")
        assertFalse(coordinator.finish(callback(state = state)), "a replayed redirect finds no flow")
        assertEquals(1, completer.signIns.size)
    }

    @Test
    fun anExpiredFlowIsDropped() = runTest {
        val store = InMemoryPendingNativeSignInStore()
        val coordinator = coordinator(store, FakeCompleter(), this)
        val state = coordinator.start()
        now += NativeSignInProtocol.FLOW_LIFETIME_MS + 1
        assertFalse(coordinator.finish(callback(state = state)))
        assertNull(store.load())
    }

    @Test
    fun anotherServerIsRefusedWithoutRedeemingTheCode() = runTest {
        val completer = FakeCompleter()
        val coordinator = coordinator(InMemoryPendingNativeSignInStore(), completer, this)
        val state = coordinator.start()
        assertTrue(coordinator.finish(callback(state = state, server = "srv-other")))
        val failed = assertIs<NativeSignInResult.Failed>(coordinator.result.value)
        assertEquals(NativeSignInMessages.WRONG_SERVER, failed.reason)
        assertTrue(completer.signIns.isEmpty())

        val again = coordinator.start()
        assertTrue(coordinator.finish(callback(state = again, server = null)))
        assertEquals(NativeSignInMessages.WRONG_SERVER, assertIs<NativeSignInResult.Failed>(coordinator.result.value).reason)
    }

    @Test
    fun aRedirectForTheOtherPurposeIsRefused() = runTest {
        val completer = FakeCompleter()
        val coordinator = coordinator(InMemoryPendingNativeSignInStore(), completer, this)
        val state = coordinator.start()
        assertTrue(coordinator.finish(callback(state = state, link = true)))
        assertEquals("login_failed", assertIs<NativeSignInResult.Failed>(coordinator.result.value).reason)
        assertTrue(completer.signIns.isEmpty() && completer.links.isEmpty())
    }
}

private const val START_PATH = "/api/v2/auth/oauth/5/native/start"
