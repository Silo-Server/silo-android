package org.siloserver.silo.domain.settings

import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.StoredSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.port.CatalogCacheScope
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.repository.SettingsRepository
import io.ktor.client.HttpClient
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProfileSettingsControllerTest {

    private sealed class Call {
        data class Put(val key: String, val scope: SettingScope, val value: JsonElement) : Call()
        data class Delete(val key: String, val scope: SettingScope) : Call()
    }

    private class FakeSettingsApi(
        val putResult: (String) -> ApiResult<StoredSettingValue> = {
            ApiResult.Success(StoredSettingValue(key = it, scope = "profile"))
        },
        val deleteResult: ApiResult<Unit> = ApiResult.Success(Unit),
        val deleteHook: suspend () -> Unit = {},
    ) : SettingsApi(org.siloserver.silo.network.apiv2.SettingsV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted)) {

        val calls = mutableListOf<Call>()
        val writeAuthorities = mutableListOf<AuthScopeSnapshot?>()
        val readAuthorities = mutableListOf<AuthScopeSnapshot?>()
        val readKeys = mutableListOf<List<String>>()

        override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> =
            ApiResult.Success(SettingsContractCapabilities(manifestRevision = 1))

        override suspend fun getEffectiveValues(
            keys: List<String>,
            libraryIds: List<Int>,
            seriesIds: List<String>,
            authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        ): ApiResult<EffectiveSettingValuesResponse> {
            readAuthorities += authority
            readKeys += keys
            return ApiResult.Success(EffectiveSettingValuesResponse())
        }

        override suspend fun putValue(
            key: String,
            scope: SettingScopeIdentity,
            value: JsonElement,
            profileId: String?,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        ): ApiResult<StoredSettingValue> {
            writeAuthorities += authority
            calls += Call.Put(key, scope.scope, value)
            return putResult(key)
        }

        override suspend fun deleteValue(
            key: String,
            scope: SettingScopeIdentity,
            profileId: String?,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        ): ApiResult<Unit> {
            writeAuthorities += authority
            calls += Call.Delete(key, scope.scope)
            deleteHook()
            return deleteResult
        }
    }

    @Test
    fun `subtitle save pins both writes and readback to the initiating profile`() = runTest {
        val owner = AuthScopeSnapshot("server", "a", "https://example.test", null)
        var active = owner
        val api = FakeSettingsApi(putResult = {
            active = owner.copy(profileId = "b")
            ApiResult.Success(StoredSettingValue(key = it, scope = "profile"))
        })
        val controller = ProfileSettingsController(SettingsRepository(api), captureAuthority = { active })
        assertTrue(controller.setSubtitleMode("always").succeeded)
        assertEquals<List<AuthScopeSnapshot?>>(listOf(owner, owner), api.writeAuthorities)
        assertEquals<List<AuthScopeSnapshot?>>(listOf(owner), api.readAuthorities)
    }

    @Test
    fun `subtitle save fails when the old device override cannot be removed`() = runTest {
        val api = FakeSettingsApi(deleteResult = ApiResult.Error(503, "unavailable", "Retry"))
        assertFalse(controllerFor(api).setShowForcedSubtitles(false).succeeded)
    }

    private fun controllerFor(api: SettingsApi) =
        ProfileSettingsController(SettingsRepository(api))

    @Test
    fun `writes address scope profile`() = runTest {
        val api = FakeSettingsApi()
        controllerFor(api).setSubtitleMode("always")

        assertEquals<List<Call>>(
            listOf(
                Call.Put(
                    SettingKeys.PLAYBACK_SUBTITLE_MODE,
                    SettingScope.PROFILE,
                    JsonPrimitive("always"),
                ),
                Call.Delete(
                    SettingKeys.PLAYBACK_SUBTITLE_MODE,
                    SettingScope.PROFILE_DEVICE,
                ),
            ),
            api.calls,
        )
    }

    @Test
    fun `the fallback language is read only from a server that has it`() = runTest {
        val key = SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE
        val newer = AuthScopeSnapshot("newer", "a", "https://newer.test", null)
        val older = AuthScopeSnapshot("older", "a", "https://older.test", null)
        val unknown = AuthScopeSnapshot("unknown", "a", "https://unknown.test", null)
        var active = newer
        val queue = object : ProfileSettingsQueue {
            override suspend fun save(key: String, value: String, clearDevice: Boolean, owner: AuthScopeSnapshot) =
                ProfileSettingsQueue.Save.SAVED
            override suspend fun saveTogether(values: Map<String, String>, clearDevice: Boolean, owner: AuthScopeSnapshot) =
                error("not used here")
            override fun unsavedValues(owner: AuthScopeSnapshot, keys: Collection<String>) = emptyMap<String, String>()
            override suspend fun stores(owner: AuthScopeSnapshot, key: String) = when (owner) {
                newer -> true
                older -> false
                else -> null
            }
        }
        val api = FakeSettingsApi()
        // One controller serves every server the app switches to.
        val controller = ProfileSettingsController(SettingsRepository(api), captureAuthority = { active }, queue = queue)
        for ((server, supported) in listOf(newer to true, older to false, unknown to null)) {
            active = server
            api.readKeys.clear()
            controller.setSubtitleMode("always")
            assertEquals(supported, controller.load().subtitleFallbackSupported)
            assertEquals(2, api.readKeys.size)
            // A server without the key answers 404 for every key in the read.
            assertTrue(api.readKeys.all { (key in it) == (supported == true) })
            assertEquals(if (supported == true) "" else null, controller.subtitleFallbackLanguage())
        }
    }

    @Test
    fun `an empty language clears the row rather than writing an empty string`() = runTest {
        // The server's language_tag validator rejects "", and the contract
        // spells "no preference" as the absence of a row.
        val api = FakeSettingsApi()
        val controller = controllerFor(api)
        controller.setSubtitleLanguage("")
        controller.setMetadataLanguage("  ")

        assertEquals<List<Call>>(
            listOf(
                Call.Delete(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, SettingScope.PROFILE),
                Call.Delete(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, SettingScope.PROFILE_DEVICE),
                Call.Delete(SettingKeys.CATALOG_METADATA_LANGUAGE, SettingScope.PROFILE),
            ),
            api.calls,
        )
    }

    @Test
    fun `clearing the preferred language offline leaves the stored fallback alone`() = runTest {
        val saved = mutableListOf<Pair<String, String>>()
        val queue = object : ProfileSettingsQueue {
            override suspend fun save(key: String, value: String, clearDevice: Boolean, owner: AuthScopeSnapshot): ProfileSettingsQueue.Save {
                saved += key to value
                return ProfileSettingsQueue.Save.WAITING
            }
            override suspend fun saveTogether(values: Map<String, String>, clearDevice: Boolean, owner: AuthScopeSnapshot) =
                error("not used here")
            override fun unsavedValues(owner: AuthScopeSnapshot, keys: Collection<String>) = emptyMap<String, String>()
            override suspend fun stores(owner: AuthScopeSnapshot, key: String) = true
        }
        val owner = AuthScopeSnapshot("server", "a", "https://example.test", null)
        val controller = ProfileSettingsController(SettingsRepository(FakeSettingsApi()), captureAuthority = { owner }, queue = queue)
        controller.setSubtitleLanguage("")
        assertEquals(listOf(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE to ""), saved)
    }

    @Test
    fun `cancellation after committed language write still finishes durable invalidation`() = runTest {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var invalidated = false
        val controller = ProfileSettingsController(SettingsRepository(FakeSettingsApi())) {
            entered.complete(Unit)
            release.await()
            invalidated = true
        }
        val job = launch {
            controller.setMetadataLanguage("de")
        }
        entered.await()
        job.cancel()
        release.complete(Unit)
        job.join()
        assertTrue(invalidated)
    }

    @Test
    fun `metadata write clear signal and reread retain the initiating owner after a switch`() = runTest {
        val a = AuthScopeSnapshot("server", "a", "https://example.test", null)
        val b = a.copy(profileId = "b")
        for (tag in listOf("de", "")) {
            var active = a
            val language = CatalogLanguageRevision()
            val api = FakeSettingsApi(
                putResult = {
                    active = b
                    ApiResult.Success(StoredSettingValue(key = it, scope = "profile"))
                },
                deleteHook = { active = b },
            )
            val controller = ProfileSettingsController(
                SettingsRepository(api), language, captureAuthority = { active },
            )
            assertTrue(controller.setMetadataLanguage(tag).succeeded)
            assertEquals(b, active)
            assertEquals<List<AuthScopeSnapshot?>>(listOf(a), api.writeAuthorities)
            assertEquals<List<AuthScopeSnapshot?>>(listOf(a), api.readAuthorities)
            assertEquals<Map<CatalogCacheScope?, Long>>(mapOf(CatalogCacheScope("server", "a") to 1L), language.changes.scopes)
        }
    }
}
