package org.siloserver.silo.network.api

import org.siloserver.silo.network.apiv2.ApiV2Gate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.LibraryPlaybackPrefRequest
import org.siloserver.silo.model.settings.SettingBatchEntry
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.SettingsV2Api
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tests for the v2 settings surface: `/settings/values` and `/library-playback-prefs`. */
class SettingsApiValuesTest {

    private var scope = AuthScopeSnapshot("server", "p1", "https://example.invalid", "proof", identityGeneration = 1, credentialEpoch = 2)
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = scope
    }

    private class Captured {
        var method: HttpMethod? = null
        var path: String = ""
        var query: Map<String, List<String>> = emptyMap()
        var headers: Headers = headersOf()
        var body: String = ""
        var pinned: AuthScopeSnapshot? = null
        var sends: Int = 0
    }

    private fun client(
        status: () -> HttpStatusCode,
        responseBody: () -> String,
        captured: Captured,
        onRequest: () -> Unit = {},
    ): HttpClient = HttpClient(
        MockEngine { request ->
            captured.sends++
            captured.method = request.method
            captured.path = request.url.encodedPath
            captured.query = request.url.parameters.names().associateWith { request.url.parameters.getAll(it).orEmpty() }
            captured.headers = request.headers
            captured.body = request.body.toByteArray().decodeToString()
            captured.pinned = request.attributes.getOrNull(AuthScopeAttributeKey)
            onRequest()
            respond(
                content = responseBody(),
                status = status(),
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    ) {
        install(ContentNegotiation) { json(SiloJson) }
        install(DefaultRequest) {
            headers.append("X-Silo-Device-Id", "device")
            headers.append("X-Silo-Client-Family", "mobile")
        }
    }

    private fun api(
        status: HttpStatusCode = HttpStatusCode.OK,
        responseBody: String = "{}",
        captured: Captured = Captured(),
    ): Pair<SettingsApi, Captured> {
        val c = client({ status }, { responseBody }, captured)
        return SettingsApi(SettingsV2Api(c, tokens, ApiV2Gate.Unrestricted)) to captured
    }

    // ---- batched effective resolution ----

    @Test
    fun `getEffectiveValues sends exploded params and parses constrained values`() = runTest {
        val (api, captured) = api(
            responseBody = """
                {"items":[
                   {"key":"playback.auto_play_next","value":true,"source":"default",
                    "suggested_values":["en","pt-BR"]},
                   {"key":"playback.preferred_quality","value":"1080p","source":"profile_device",
                    "stored_value":"2160p","constrained":true,"constraint_kind":"ceiling",
                    "scope":"profile_device","profile_id":"p1","device_id":"d1","library_id":"7"}
                 ],
                 "revision":4}
            """.trimIndent(),
        )

        val result = api.getEffectiveValues(
            keys = listOf("playback.auto_play_next", "playback.preferred_quality"),
            libraryIds = listOf(3, 7),
            seriesIds = listOf("s1", "s2"),
        )

        assertEquals("/api/v2/settings/values/effective", captured.path)
        assertEquals(listOf("playback.auto_play_next", "playback.preferred_quality"), captured.query["keys"])
        assertEquals(listOf("3", "7"), captured.query["library_ids"])
        assertEquals(listOf("s1", "s2"), captured.query["series_ids"])

        val response = assertIs<ApiResult.Success<*>>(result).data as org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
        assertEquals(4, response.revision)

        val default = response.settings[0]
        assertEquals(EffectiveSettingValue.SOURCE_DEFAULT, default.source)
        assertEquals(true, default.value.jsonPrimitive.content.toBoolean())
        assertFalse(default.constrained)
        assertNull(default.scope)
        assertEquals(listOf("en", "pt-BR"), default.suggestedValues)

        val capped = response.settings[1]
        assertEquals("1080p", capped.value.jsonPrimitive.content)
        assertEquals("2160p", capped.storedValue?.jsonPrimitive?.content)
        assertTrue(capped.constrained)
        assertEquals("ceiling", capped.constraintKind)
        assertEquals("profile_device", capped.scope)
        assertEquals("d1", capped.deviceId)
        assertEquals(7, capped.libraryId)
    }

    @Test
    fun `getEffectiveValues rejects rows for another profile`() = runTest {
        val (api, _) = api(responseBody = """{"items":[{"key":"k","value":true,"source":"profile","profile_id":"other"}],"revision":1}""")

        val result = api.getEffectiveValues(listOf("k"))

        assertIs<ApiResult.Error>(result)
        assertEquals("invalid_response", result.error)
    }

    // ---- writes ----

    @Test
    fun `putValue sends the scope identity as query and the typed body without a mutation id`() = runTest {
        val (api, captured) = api(
            responseBody = """
                {"key":"playback.preferred_quality","scope":"profile_library",
                 "profile_id":"p1","library_id":"7","value":"1080p",
                 "revision":12,"updated_at":"2026-07-28T00:00:00Z"}
            """.trimIndent(),
        )

        val result = api.putValue(
            key = "playback.preferred_quality",
            scope = SettingScopeIdentity.profileLibrary(7),
            value = JsonPrimitive("1080p"),
        )

        assertEquals(HttpMethod.Put, captured.method)
        assertEquals("/api/v2/settings/values/playback.preferred_quality", captured.path)
        assertEquals(listOf("profile_library"), captured.query["scope"])
        assertEquals(listOf("7"), captured.query["library_id"])
        assertNull(captured.headers["X-Silo-Mutation-Id"])
        assertEquals("""{"value":"1080p"}""", captured.body)
        assertEquals(scope, captured.pinned)

        val receipt = assertIs<ApiResult.Success<*>>(result).data as org.siloserver.silo.model.settings.StoredSettingValue
        assertEquals("profile_library", receipt.scope)
        assertEquals(7, receipt.libraryId)
        assertEquals(12L, receipt.revision)
        assertEquals("2026-07-28T00:00:00Z", receipt.updatedAt)
    }

    @Test
    fun `putValue sends an explicit target profile as a query parameter`() = runTest {
        val (api, captured) = api(responseBody = """{"key":"playback.auto_play_next","scope":"profile","profile_id":"child-profile","value":true,"revision":1}""")

        val result = api.putValue(
            key = "playback.auto_play_next",
            scope = SettingScopeIdentity.profile(),
            value = JsonPrimitive(true),
            profileId = "child-profile",
        )

        assertEquals(listOf("child-profile"), captured.query["profile_id"])
        assertNull(captured.headers["X-Profile-Id"])
        assertIs<ApiResult.Success<*>>(result)
    }

    @Test
    fun `putValue receipt must match the declared device and client family`() = runTest {
        var settingScope = "profile_device"
        var receiptIdentity = "\"device_id\":\"device\""
        val c = client({ HttpStatusCode.OK }, {
            """{"key":"ui.theme","scope":"$settingScope","profile_id":"p1",$receiptIdentity,"value":"dark","revision":1}"""
        }, captured = Captured())
        val api = SettingsV2Api(c, tokens, ApiV2Gate.Unrestricted)

        assertIs<ApiResult.Success<*>>(api.put("ui.theme", SettingScopeIdentity.profileDevice(), JsonPrimitive("dark"), null, scope))
        receiptIdentity = "\"device_id\":\"foreign\""
        assertIs<ApiResult.Error>(api.put("ui.theme", SettingScopeIdentity.profileDevice(), JsonPrimitive("dark"), null, scope))
        settingScope = "profile_client"
        receiptIdentity = "\"client_family\":\"mobile\""
        assertEquals("mobile", assertIs<ApiResult.Success<org.siloserver.silo.model.settings.StoredSettingValue>>(api.put("ui.theme", SettingScopeIdentity.profileClient(), JsonPrimitive("dark"), null, scope)).data.clientFamily)
        receiptIdentity = "\"client_family\":\"tv\""
        assertIs<ApiResult.Error>(api.put("ui.theme", SettingScopeIdentity.profileClient(), JsonPrimitive("dark"), null, scope))
    }

    // ---- deletes ----

    @Test
    fun `deleteValue requires 204 and a replaced authority never succeeds`() = runTest {
        var status = HttpStatusCode.OK
        var change = false
        val original = scope
        val captured = Captured()
        val c = client({ status }, { "" }, captured = captured) {
            if (change) scope = scope.copy(profileToken = "replacement")
        }
        val api = SettingsV2Api(c, tokens, ApiV2Gate.Unrestricted)

        assertFalse(api.delete("ui.theme", SettingScopeIdentity.profile(), null, original) is ApiResult.Success)
        status = HttpStatusCode.NoContent
        assertIs<ApiResult.Success<Unit>>(api.delete("ui.theme", SettingScopeIdentity.profile(), null, original))
        change = true
        assertIs<ApiResult.Error>(api.delete("ui.theme", SettingScopeIdentity.profile(), null, original))
        assertIs<ApiResult.Error>(api.delete("ui.theme", SettingScopeIdentity.profile(), null, original))
        assertEquals(3, captured.sends)
    }

    // ---- several writes at once ----

    @Test
    fun `putValues sends writes and clears in order and checks the receipt`() = runTest {
        fun receipt(placeSet: Boolean, profile: String = "p1", device: String = "device") =
            """{"items":[{"key":"playback.subtitle_appearance","scope":"profile","profile_id":"$profile","is_set":true,"value":{}},""" +
                """{"key":"player.subtitle_place","scope":"profile_device","profile_id":"p1","device_id":"$device","is_set":$placeSet}]}"""
        val entries = listOf(
            SettingBatchEntry("playback.subtitle_appearance", SettingScopeIdentity.profile(), JsonPrimitive("x")),
            SettingBatchEntry("player.subtitle_place", SettingScopeIdentity.profileDevice()),
        )
        val (api, captured) = api(responseBody = receipt(placeSet = false))
        assertIs<ApiResult.Success<Unit>>(api.putValues(entries, "p1", scope))
        assertEquals(HttpMethod.Put, captured.method)
        assertEquals("/api/v2/settings/values/batch", captured.path)
        assertEquals(scope, captured.pinned)
        assertEquals(
            """{"entries":[{"key":"playback.subtitle_appearance","scope":"profile","profile_id":"p1","value":"x"},""" +
                """{"key":"player.subtitle_place","scope":"profile_device","profile_id":"p1","delete":true}]}""",
            captured.body,
        )

        for (wrong in listOf(receipt(true), receipt(false, profile = "p2"), receipt(false, device = "another"))) {
            assertFalse(api(responseBody = wrong).first.putValues(entries, "p1", scope) is ApiResult.Success, wrong)
        }
        assertEquals(501, assertIs<ApiResult.Error>(api(HttpStatusCode.NotImplemented).first.putValues(entries, "p1", scope)).code)
    }

    // ---- library playback prefs ----

    @Test
    fun `library set patches every member explicitly so nulls clear`() = runTest {
        val captured = Captured()
        val c = client({ HttpStatusCode.NoContent }, { "" }, captured = captured)
        val api = LibraryPlaybackPrefsApi(SettingsV2Api(c, tokens, ApiV2Gate.Unrestricted))

        val result = api.set(7, LibraryPlaybackPrefRequest(audioLanguage = "en", subtitleMode = "always"))

        assertEquals(HttpMethod.Patch, captured.method)
        assertEquals("/api/v2/library-playback-prefs/7", captured.path)
        assertEquals(scope, captured.pinned)
        assertEquals(
            """{"audio_language":"en","subtitle_language":null,"subtitle_mode":"always","show_forced_subtitles":null}""",
            captured.body,
        )
        assertIs<ApiResult.Success<Unit>>(result)
    }

}
