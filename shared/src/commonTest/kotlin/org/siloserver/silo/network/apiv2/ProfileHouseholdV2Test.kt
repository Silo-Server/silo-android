package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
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

    @Test fun listBeforeSelectionAndStalePinProof() = runTest {
        val c = client {
            assertEquals(scope, it.attributes[AuthScopeAttributeKey])
            assertTrue(it.attributes[RequireSiloAuthAttributeKey])
            assertFalse(it.attributes.contains(SingleAttemptAttributeKey))
            if (it.method == HttpMethod.Get) {
                assertEquals("/api/v2/profiles", it.url.encodedPath)
                respond("""{"items":[$profile],"avatar_upload_enabled":true}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType,"application/json"))
            } else {
                assertEquals("/api/v2/profiles/42/verify-pin", it.url.encodedPath)
                scope = scope.copy(identityGeneration = 2)
                respond("""{"valid":true,"profile_token":"proof","expires_at":null}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType,"application/json"))
            }
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            assertEquals("42", assertIs<ApiResult.Success<ProfilesResponse>>(api.listProfiles()).data.profiles.single().id)
            assertEquals("identity_changed", assertIs<ApiResult.Error>(api.verifyPin("42", "1234")).error)
            assertNull(tokens.getProfileToken())
        } finally { c.close() }
    }

    @Test fun pairedLoginListsSharedIdAndVerifiesOnlyOnceWithoutAnActiveProfileProof() = runTest {
        val paired = AuthScopeSnapshot.profileless("another-server", "https://other.example", 1, "another-login")
        val shared = "34560bd6-0d13-4cb0-a12f-344def0dc107"
        var sends = 0
        val c = client {
            sends++
            assertEquals(paired, it.attributes[AuthScopeAttributeKey])
            val body = if (it.method == HttpMethod.Get) {
                assertEquals("/api/v2/profiles", it.url.encodedPath)
                """{"items":[{"id":"7","sync_id":"$shared","name":"Sam","has_pin":true,"created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}]}"""
            } else {
                assertTrue(it.attributes[SingleAttemptAttributeKey])
                assertTrue(it.attributes[RequireSiloAuthAttributeKey])
                assertEquals("/api/v2/profiles/7/verify-pin", it.url.encodedPath)
                """{"valid":true,"profile_token":"paired-proof"}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            val listed = assertIs<ApiResult.Success<ProfilesResponse>>(api.listProfiles(paired)).data.profiles.single()
            assertEquals(shared, listed.syncId)
            assertTrue(listed.hasPin)
            val response = api.verifyPin(paired.copy(profileId = "other", profileToken = "wrong-proof"), listed.id, "1234")
            assertEquals("paired-proof", assertIs<ApiResult.Success<VerifyPinResponse>>(response).data.authorizedProfileToken())
            assertEquals(2, sends)
            assertNull(tokens.getProfileToken())
        } finally { c.close() }
    }

    @Test fun catalogUsesTheAccountAndOnlyShowsCanonicalDistinctPresets() = runTest {
        scope = scope.copy(profileId = "1", profileToken = "proof")
        val c = client {
            assertEquals(scope.copy(profileId = null, profileToken = null), it.attributes[AuthScopeAttributeKey])
            assertTrue(it.attributes[RequireSiloAuthAttributeKey])
            assertEquals("/api/v2/profiles/avatar-catalog", it.url.encodedPath)
            assertEquals("fr-CA", it.url.parameters["locale"])
            respond(
                """{"categories":[
                    {"id":"empty","label":"Empty","presets":[]},
                    {"id":"new","label":"Ferme","presets":[
                        {"id":"farm-red-tractor","label":"Tracteur","url":"/profile-avatars/farm-red-tractor.png"},
                        {"id":"farm-red-tractor","label":"Duplicate","url":"/profile-avatars/farm-red-tractor.png"},
                        {"id":"farm-cow","label":"Remote","url":"https://example.invalid/cow.png"},
                        {"id":"farm-../other","label":"Invalid","url":"/profile-avatars/farm-../other.png"},
                        {"id":"farm-hen","label":"Poule","url":"/profile-avatars/farm-hen.png"}
                    ]}
                ]}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        try {
            val result = ProfileApi(c, ApiV2Gate.Unrestricted, tokens).avatarCatalog("fr-CA")
            val category = assertIs<ApiResult.Success<List<AvatarCategory>>>(result).data.single()
            assertEquals("Ferme", category.label)
            assertEquals(listOf("Tracteur", "Poule"), category.presets.map { it.label })
        } finally { c.close() }
    }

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

    @Test fun listCarriesTheProfileLimitWhenTheServerSendsOne() = runTest {
        for ((body, expected) in listOf(
            """{"items":[$profile],"max_profiles":1}""" to 1,
            // An older server, or one that could not read the limit.
            """{"items":[$profile]}""" to null,
        )) {
            val c = client { respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
            try {
                val listed = assertIs<ApiResult.Success<ProfilesResponse>>(ProfileApi(c, ApiV2Gate.Unrestricted, tokens).listProfiles())
                assertEquals(expected, listed.data.maxProfiles)
            } finally { c.close() }
        }
    }

    @Test fun createOmitsNullsAndDeleteIsSingleAttempt() = runTest {
        scope = scope.copy(profileId = "1", profileToken = "manager-proof")
        var sends = 0
        val c = client {
            sends++
            assertEquals(scope, it.attributes[AuthScopeAttributeKey])
            assertTrue(it.attributes[SingleAttemptAttributeKey])
            if (it.method == HttpMethod.Post) {
                val body = SiloJson.parseToJsonElement(it.body.toByteArray().decodeToString()).jsonObject
                assertFalse(body.containsKey("pin"))
                assertEquals(JsonArray(listOf(JsonPrimitive("7"))), body["allowed_library_ids"])
                respond(profile, HttpStatusCode.Created, headersOf(HttpHeaders.ContentType,"application/json"))
            } else {
                assertEquals("/api/v2/profiles/42", it.url.encodedPath)
                respond("", HttpStatusCode.NoContent)
            }
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            assertIs<ApiResult.Success<Profile>>(api.createProfile(CreateProfileRequest("Reader", allowedLibraryIds = listOf(7))))
            assertIs<ApiResult.Success<Unit>>(api.deleteProfile("42"))
            assertEquals(2, sends)
        } finally { c.close() }
    }

    @Test fun wrongPinRemainsSuccessfulDataAndDeleteRequires204() = runTest {
        val c = client {
            respond(if (it.method == HttpMethod.Post) """{"valid":false,"expires_at":null}""" else "{}",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType,"application/json"))
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            assertFalse(assertIs<ApiResult.Success<VerifyPinResponse>>(api.verifyPin("42", "wrong")).data.valid)
            assertFalse(api.deleteProfile("42") is ApiResult.Success)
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

    @Test fun managementWithoutScopeSetsExplicitHeaders() = runTest {
        val c = client {
            assertFalse(it.attributes.contains(AuthScopeAttributeKey))
            assertEquals("primary", it.headers["X-Profile-Id"])
            assertNull(it.headers["X-Profile-Token"])
            respond(profile, HttpStatusCode.Created, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted)
            assertIs<ApiResult.Success<Profile>>(api.createProfile(CreateProfileRequest("Reader"), HouseholdManager("primary", null, null)))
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

    @Test fun requestsSwitchDecodesWithDefaultsAndSupportFlag() = runTest {
        var listBody = """{"items":[$profile]}"""
        val blocked = profile.replace("\"name\":\"Reader\"", "\"name\":\"Kid\",\"requests_allowed\":false")
        val c = client { respond(listBody, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            // An older server: no flag, and every profile may request.
            val old = assertIs<ApiResult.Success<ProfilesResponse>>(api.listProfiles()).data
            assertFalse(old.requestsAllowedSupported)
            assertTrue(old.profiles.single().requestsAllowed)
            listBody = """{"items":[$profile,$blocked],"requests_allowed_supported":true}"""
            val current = assertIs<ApiResult.Success<ProfilesResponse>>(api.listProfiles()).data
            assertTrue(current.requestsAllowedSupported)
            assertFalse(current.farmAvatarsSupported)
            listBody = """{"items":[$profile],"farm_avatars_supported":true}"""
            val avatarsOnly = assertIs<ApiResult.Success<ProfilesResponse>>(api.listProfiles()).data
            assertTrue(avatarsOnly.farmAvatarsSupported)
            assertFalse(avatarsOnly.requestsAllowedSupported)
            assertEquals(listOf(true, false), current.profiles.map { it.requestsAllowed })
        } finally { c.close() }
    }

    @Test fun requestsAllowedIsSentOnlyWhenSet() = runTest {
        val bodies = mutableListOf<JsonObject>()
        val c = client {
            bodies += SiloJson.parseToJsonElement(it.body.toByteArray().decodeToString()).jsonObject
            val status = if (it.method == HttpMethod.Post) HttpStatusCode.Created else HttpStatusCode.OK
            respond(profile, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        try {
            val api = ProfileApi(c, ApiV2Gate.Unrestricted, tokens)
            api.createProfile(CreateProfileRequest("Reader"))
            api.createProfile(CreateProfileRequest("Kid", isChild = true, requestsAllowed = false))
            api.updateProfile("42", UpdateProfileRequest(name = "Reader"))
            api.updateProfile("42", UpdateProfileRequest(requestsAllowed = true))
            assertEquals(listOf(false, true, false, true), bodies.map { it.containsKey("requests_allowed") })
            assertEquals(JsonPrimitive(false), bodies[1]["requests_allowed"])
            assertEquals(JsonPrimitive(true), bodies[3]["requests_allowed"])
        } finally { c.close() }
    }
}
