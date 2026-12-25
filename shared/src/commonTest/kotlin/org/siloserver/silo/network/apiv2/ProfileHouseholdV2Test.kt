package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.profile.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.HouseholdManager
import org.siloserver.silo.network.api.ProfileApi
import kotlin.test.*

class ProfileHouseholdV2Test {
    private var scope = AuthScopeSnapshot("server", null, "https://example.invalid", null, identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = scope
    }
    private val profile = """{"id":"42","name":"Reader","created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}"""
    private fun client(handler: suspend MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData) =
        HttpClient(MockEngine(handler)) { install(ContentNegotiation) { json(SiloJson) } }

    @Test fun diagnosticsRequiresAnExplicitChildFlag() = runTest {
        val c = client {
            val items = listOf(
                profile, // The general profile list still defaults a missing flag to false.
                """{"id":"unknown","is_child":null}""",
                """{"id":"quoted","is_child":"false"}""",
                """{"id":"adult","is_child":false}""",
                """{"id":"kid","is_child":true}""",
            )
            respond("""{"items":[${items.joinToString()}]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            suspend fun status(id: String) = assertIs<ApiResult.Success<Boolean?>>(api.profileChildStatus(id)).data
            assertNull(status("42"))
            assertNull(status("unknown"))
            assertNull(status("quoted"))
            assertNull(status("missing"))
            assertEquals(false, status("adult"))
            assertEquals(true, status("kid"))
        } finally { c.close() }
    }

    @Test fun allowancesActAsThePrimaryProfile() = runTest {
        scope = scope.copy(profileId = "kid", profileToken = "kid-proof")
        val manager = HouseholdManager("primary", "primary-proof", scope)
        val paths = mutableListOf<String>()
        val c = client {
            assertEquals(scope.copy(profileId = "primary", profileToken = "primary-proof"), it.attributes[AuthScopeAttributeKey])
            paths += "${it.method.value} ${it.url.encodedPath}"
            when {
                it.method != HttpMethod.Get -> respond("", HttpStatusCode.NoContent)
                "capabilities" in it.url.encodedPath ->
                    respond("""{"state":"available"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond("""{"items":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            assertEquals(
                TitleAllowanceCapability(available = true, serverCollections = false),
                assertIs<ApiResult.Success<TitleAllowanceCapability>>(api.titleAllowanceCapability(manager)).data,
            )
            assertIs<ApiResult.Success<AllowedTitlesPage>>(api.allowedTitles("42", null, manager))
            assertIs<ApiResult.Success<List<AllowedCollection>>>(api.allowedCollections("42", AllowanceKind.PersonalCollection, manager))
            assertIs<ApiResult.Success<List<AllowedTitle>>>(api.searchTitlesToAllow("heat", manager))
            assertIs<ApiResult.Success<Unit>>(api.setAllowance("42", AllowanceKind.Title, "movie:a b", allow = true, manager))
            assertEquals("PUT /api/v2/profiles/42/allowed-titles/movie:a%20b", paths.last())
        } finally { c.close() }
    }

    @Test fun managementActsAsPrimaryWithoutChangingSelection() = runTest {
        scope = scope.copy(profileId = "kid", profileToken = "kid-proof")
        val manager = HouseholdManager("primary", "primary-proof", scope)
        var sends = 0
        val c = client {
            sends++
            val pinned = it.attributes[AuthScopeAttributeKey]
            assertEquals("primary", pinned.profileId)
            assertEquals("primary-proof", pinned.profileToken)
            if (it.method == HttpMethod.Delete) respond("", HttpStatusCode.NoContent)
            else respond(profile, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            assertIs<ApiResult.Success<Profile>>(api.updateProfile("42", UpdateProfileRequest(pin = "1234"), manager))
            assertIs<ApiResult.Success<Unit>>(api.deleteProfile("42", manager))
            assertEquals("kid", tokens.snapshotCurrentScope()?.profileId)
            // A proof verified under another identity is never sent.
            scope = scope.copy(identityGeneration = 2)
            assertEquals("identity_changed", assertIs<ApiResult.Error>(api.deleteProfile("42", manager)).error)
            assertEquals(2, sends)
        } finally { c.close() }
    }

    @Test fun managerProofSurvivesTheDevicesProfileSwitchButNotASignIn() = runTest {
        scope = scope.copy(profileId = "kid", profileToken = "kid-proof", credentialEpoch = 3)
        val manager = HouseholdManager("primary", "primary-proof", scope)
        var sends = 0
        val c = client { sends++; respond("", HttpStatusCode.NoContent) }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            // The picker cleared the deleted, selected profile: same account.
            scope = scope.copy(profileId = null, profileToken = null, identityGeneration = scope.identityGeneration + 1)
            assertIs<ApiResult.Success<Unit>>(api.deleteProfile("42", manager))
            scope = scope.copy(credentialEpoch = 4)
            assertEquals("identity_changed", assertIs<ApiResult.Error>(api.deleteProfile("42", manager)).error)
            scope = scope.copy(credentialEpoch = 3, serverId = "other")
            assertEquals("identity_changed", assertIs<ApiResult.Error>(api.deleteProfile("42", manager)).error)
            assertEquals(1, sends)
        } finally { c.close() }
    }

    // verify-pin and the profile forms' library list read as the account: a
    // selected child's restrictions must not narrow what a manager can assign.
    @Test fun accountReadsNeverDeclareTheSelectedProfile() = runTest {
        scope = scope.copy(profileId = "1", profileToken = "stale-proof")
        val c = client {
            val pinned = it.attributes[AuthScopeAttributeKey]
            assertNull(pinned.profileId)
            assertNull(pinned.profileToken)
            assertEquals(scope.serverId, pinned.serverId)
            assertEquals(scope.identityGeneration, pinned.identityGeneration)
            val body = when (it.url.encodedPath) {
                "/api/v2/user/libraries" -> """{"items":[{"id":"7","name":"Kids","type":"movies","sort_order":0}]}"""
                else -> """{"valid":true,"profile_token":"fresh","expires_at":null}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            assertEquals("fresh", assertIs<ApiResult.Success<VerifyPinResponse>>(api.verifyPin("1", "1234")).data.profileToken)
            assertEquals(7, assertIs<ApiResult.Success<List<org.siloserver.silo.model.personal.UserLibrary>>>(api.listAssignableLibraries()).data.single().id)
            assertEquals("1", tokens.snapshotCurrentScope()?.profileId)
        } finally { c.close() }
    }
}
