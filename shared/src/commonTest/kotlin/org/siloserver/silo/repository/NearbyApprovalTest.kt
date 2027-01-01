package org.siloserver.silo.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.siloserver.silo.model.auth.RECENT_SECOND_FACTOR_REQUIRED
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.DefaultDeviceLoginApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** What the `nearby` member of an approval is on the wire, and what a server that doesn't know it gets. */
class NearbyApprovalTest {
    private val home = AuthScopeSnapshot.profileless("home", "https://home.example", identityGeneration = 1L)
    private val approved = HttpStatusCode.OK to """{"status":"approved"}"""
    private val codeWanted = HttpStatusCode.Forbidden to problem(RECENT_SECOND_FACTOR_REQUIRED, 403, ""","second_factor":{"methods":["totp"]}""")

    private val sent = mutableListOf<Pair<String, JsonObject>>()
    private val prompts = RecentSecondFactor(verify = { _, _ -> ApiResult.Success(Unit) }, currentScope = { home }, nowMillis = { 0 })

    private fun problem(code: String, status: Int, more: String = "") =
        """{"type":"https://siloserver.org/docs/api/v2/problems/$code","title":"Refused","status":$status,"instance":"urn:test"$more}"""

    private fun refusedMember(location: String, code: String) =
        HttpStatusCode.UnprocessableEntity to problem("validation_failed", 422, ""","errors":[{"location":"$location","code":"$code"}]""")

    private fun api(answer: (JsonObject) -> Pair<HttpStatusCode, String>) = DefaultDeviceLoginApi(
        HttpClient(
            MockEngine { request ->
                val body = request.body.toByteArray().decodeToString().ifEmpty { "{}" }.let { SiloJson.parseToJsonElement(it).jsonObject }
                sent += request.url.encodedPath.substringAfterLast('/') to body
                val (status, text) = answer(body)
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        ) { install(ContentNegotiation) { json(SiloJson) } },
        ApiV2Gate.Unrestricted,
    )

    private fun body(json: String) = SiloJson.parseToJsonElement(json).jsonObject

    @Test
    fun onlyANearbyApprovalSaysSo() = runTest {
        val api = api { approved }
        val repository = DeviceLoginRepository(api)
        assertIs<ApiResult.Success<*>>(repository.approve(home, "48217730", nearby = true))
        repository.approve(home, "48217730")
        repository.approve(token = "t1", code = null)
        repository.deny(home, "48217730")
        repository.deny(token = null, code = "48217730")
        api.approveRemotePlaybackForScope(home, "48217730")
        val code = body("""{"code":"48217730"}""")
        assertEquals(
            listOf(
                "approve" to body("""{"code":"48217730","nearby":true}"""),
                "approve" to code,
                "approve" to body("""{"token":"t1"}"""),
                "deny" to code,
                "deny" to code,
                "approve-handoff" to code,
            ),
            sent,
        )
    }

    /** One of several servers behind the address is still on the previous version. */
    @Test
    fun aServerThatDoesNotKnowTheMemberIsAskedOnceWithoutIt() = runTest {
        var refusals = 1
        val repository = DeviceLoginRepository(
            api { if ("nearby" in it) refusedMember("body.nearby", "unknown_field") else if (refusals-- > 0) codeWanted else approved },
            secondFactor = prompts,
        )
        val result = async { repository.approve(home, "48217730", nearby = true) }
        prompts.prompt.filterNotNull().first()
        assertEquals(listOf(true, false), sent.map { "nearby" in it.second }, "then the code step, as before")
        prompts.onCodeChanged("123456")
        prompts.submit()
        assertIs<ApiResult.Success<*>>(result.await())
    }

    @Test
    fun aStaleStepStillAsksForACodeAndRepeatsOnce() = runTest {
        var refusals = 1
        val repository = DeviceLoginRepository(api { if (refusals-- > 0) codeWanted else approved }, secondFactor = prompts)
        val result = async { repository.approve(home, "48217730", nearby = true) }
        prompts.prompt.filterNotNull().first()
        prompts.onCodeChanged("123456")
        prompts.submit()
        assertIs<ApiResult.Success<*>>(result.await())
        assertEquals(listOf(true, true), sent.map { "nearby" in it.second })
    }

    @Test
    fun otherRefusalsAreNotRepeated() = runTest {
        for (refusal in listOf(
            refusedMember("body.code", "unknown_field"),
            refusedMember("body.nearby", "invalid_type"),
            HttpStatusCode.Conflict to problem("conflict", 409),
        )) {
            sent.clear()
            assertIs<ApiResult.Error>(DeviceLoginRepository(api { refusal }).approve(home, "48217730", nearby = true))
            assertEquals(1, sent.size, refusal.second)
        }
    }

    @Test
    fun onlyAnAvailableServerThatSaysSoKnowsNearbyApproval() = runTest {
        suspend fun knows(state: String, more: String) = DeviceLoginRepository(
            api { HttpStatusCode.OK to """{"revision":"1","state":"$state","remote_playback_handoff":true,"protocol_versions":[2]$more}""" },
        ).capability("https://home.example")!!.nearbyApproval
        assertEquals(true, knows("available", ""","nearby_approval":true"""))
        assertFalse(knows("available", ""))
        assertFalse(knows("not_configured", ""","nearby_approval":true"""))
    }
}
