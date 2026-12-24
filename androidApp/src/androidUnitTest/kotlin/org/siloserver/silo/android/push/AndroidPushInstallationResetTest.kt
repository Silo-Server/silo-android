package org.siloserver.silo.android.push

import android.app.Application
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.notifications.PushDeviceRegisterRequest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.DefaultPushRegistrationApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.PushRegistrationRepository

/**
 * A phone that lost its installation key, through the real API client against a
 * server that keeps the one installation of `docs/notifications-push-api.md`
 * ("Android reset after a lost installation key").
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class AndroidPushInstallationResetTest {
    private val token = "t".repeat(80)
    private val lostKey = "a".repeat(43)
    private val newKey = "b".repeat(43)
    private val hour = 60 * 60 * 1000L
    private var nowMs = 1_000_000_000_000L
    private var owner = login("login", "profile")

    /** The server's row for this device, as the lost key left it. */
    private var boundKey: String? = lostKey
    private var generation = 7L
    private var boundProfile: String? = "old-profile"
    private var offersReset = true
    /** Every mutation that arrived: "register 1", "reset". */
    private val sent = mutableListOf<String>()
    /** Overrides one answer: null lets the server answer for itself. */
    private var answer: suspend MockRequestHandleScope.(String) -> HttpResponseData? = { null }

    private val client = HttpClient(MockEngine { serve(it) }) { install(ContentNegotiation) { json(SiloJson) } }
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = owner.scope
    }
    private val authorities = object : DurableLoginAuthorityProvider {
        override suspend fun snapshotDurableLoginAuthority() = owner
        override suspend fun savedLoginAuthority(serverId: String, profileId: String, profileToken: String?) =
            DurableLoginAuthority(owner.loginId, AuthScopeSnapshot.savedLogin(serverId, SERVER_URL, profileId, profileToken, 1))
    }
    private val store = object : PushInstallationStore {
        var records = emptyList<PushInstallation>()
        override suspend fun read() = records
        override suspend fun write(records: List<PushInstallation>) { this.records = records }
    }

    @AfterTest fun close() = client.close()

    private fun login(id: String, profile: String) =
        DurableLoginAuthority(id, AuthScopeSnapshot("server", profile, SERVER_URL, "pin", identityGeneration = 1))

    private suspend fun MockRequestHandleScope.serve(request: HttpRequestData): HttpResponseData {
        val path = request.url.encodedPath.removePrefix(DefaultPushRegistrationApi.DEVICES_PATH)
        if (path == "/capabilities") {
            val reset = if (offersReset) ""","installation_reset_available":true""" else ""
            return ok("""{"state":"available","allowed":true,"registration_available":true,"platforms":["android"],"binds_login_session":true$reset}""")
        }
        val key = request.headers["X-Push-Installation-Key"]
        if (path == "/device/reset" && request.method == HttpMethod.Post) {
            sent += "reset"
            answer("reset")?.let { return it }
            if (key == boundKey) return ok("""{"reset":false}""")
            boundKey = key; generation = 0; boundProfile = null
            return ok("""{"reset":true}""")
        }
        check(path == "" && request.method == HttpMethod.Post) { "${request.method} $path" }
        val requested = request.headers["X-Push-Generation"]!!.toLong()
        sent += "register $requested"
        answer("register")?.let { return it }
        if (generation > 0 && key != boundKey) {
            return refuse(403, if (offersReset) "push_installation_key_mismatch" else "permission_denied")
        }
        val profile = request.attributes[AuthScopeAttributeKey].profileId
        if (requested < generation || (requested == generation && profile != boundProfile)) return refuse(409, "conflict")
        boundKey = key; generation = requested; boundProfile = profile
        val body = SiloJson.decodeFromString<JsonObject>(request.body.toByteArray().decodeToString())
        assertEquals(token, body["token"]?.jsonPrimitive?.content)
        return ok("""{"generation":"$requested","registration_id":"r","server_device_id":"d","push_mode":"private_push"}""")
    }

    private fun MockRequestHandleScope.ok(body: String) =
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
    private fun MockRequestHandleScope.refuse(status: Int, code: String) = respond(
        """{"type":"https://siloserver.org/docs/api/v2/problems/$code","title":"$code","status":$status}""",
        HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/problem+json"),
    )

    /** One app process. */
    private fun app() = AndroidPushRegistrar(
        object : AndroidPushTokenProvider { override suspend fun token() = token },
        PushRegistrationRepository(DefaultPushRegistrationApi(client, tokens, ApiV2Gate.Unrestricted)),
        { "device" }, authorities, store, { newKey }, { nowMs },
    )

    /** What an app version without the recovery stored for the refusal it got: no reason. */
    private fun stuckSinceAnOlderVersion() {
        val intent = PushInstallationIntent("server", "login", "profile", "pin", PushDeviceRegisterRequest("android", token, "device"))
        store.records = listOf(PushInstallation(SERVER_URL, "device", newKey, 1, intent, refusal = "push_registration_refused", loginSessionBound = true))
    }

    private fun assertRegistered(profile: String = "profile") {
        assertEquals(newKey, boundKey); assertEquals(profile, boundProfile)
        val record = store.records.single()
        assertEquals(generation, record.generation); assertEquals(true, record.acknowledged); assertNull(record.refusal)
    }

    @Test fun aReinstalledPhoneRegistersAgainAfterOneReset() = runTest {
        assertIs<ApiResult.Success<*>>(app().registerIfAvailable())
        assertEquals(listOf("register 1", "reset", "register 2"), sent)
        assertRegistered()
        app().registerIfAvailable()
        assertEquals(3, sent.size)
    }

    @Test fun aPhoneAlreadyStuckRecoversOnceItsServerOffersTheReset() = runTest {
        stuckSinceAnOlderVersion(); offersReset = false
        assertIs<ApiResult.Error>(app().registerIfAvailable())
        assertEquals(emptyList(), sent)
        offersReset = true
        assertIs<ApiResult.Success<*>>(app().registerIfAvailable())
        assertEquals(listOf("register 1", "reset", "register 2"), sent)
        assertRegistered()
    }

    @Test fun anotherAccountsInstallationIsNeverReset() = runTest {
        answer = { refuse(403, "permission_denied") }
        repeat(3) { assertIs<ApiResult.Error>(app().registerIfAvailable()); nowMs += 24 * hour }
        assertEquals(listOf("register 1"), sent)
    }

    @Test fun aResetWhoseAnswerWasLostIsPickedUpByTheNextProcessForWhicheverProfile() = runTest {
        answer = { command ->
            if (command == "reset") { boundKey = newKey; generation = 0; throw IOException("lost") } else null
        }
        app().registerIfAvailable()
        assertEquals(listOf("register 1", "reset"), sent)
        answer = { null }; owner = login("login", "another-profile")
        assertIs<ApiResult.Success<*>>(app().registerIfAvailable())
        assertEquals(listOf("register 2"), sent.drop(2))
        assertRegistered("another-profile")
    }

    @Test fun aSignOutDuringTheResetLeavesNothingRegisteredBehindIt() = runTest {
        val resetting = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        answer = { command -> if (command == "reset") { resetting.complete(Unit); hold.await() }; null }
        val app = app()
        // A rotated token also catches up every saved server, this one included, after its own registration.
        val registering = launch { app.registerRotatedToken(token) }
        resetting.await()
        val removal = app.unregisterDevice("server")
        hold.complete(Unit); registering.join()
        // The login stays active until the sign-out's own requests are done.
        app.registerOtherServersIfBehind(); app.registerRotatedToken(token); app.registerIfAvailable()
        assertEquals(listOf("register 1", "reset"), sent)
        // Undoing that sign-out keeps the login, and the next foreground finishes the recovery.
        app.restoreRegistration(removal)
        assertIs<ApiResult.Success<*>>(app.registerIfAvailable())
        assertRegistered()
    }

    private companion object { const val SERVER_URL = "https://example.invalid" }
}
