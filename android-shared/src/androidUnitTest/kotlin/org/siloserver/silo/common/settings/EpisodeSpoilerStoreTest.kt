package org.siloserver.silo.common.settings

import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.StoredSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.repository.SettingsRepository
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class EpisodeSpoilerStoreTest {

    @Test
    fun `a completed write never caches its values for a later profile`() = runTest {
        var profileId = "profile-1"
        var delayIdentityRead = false
        val finishIdentityRead = CompletableDeferred<Unit>()
        val api = FakeSpoilerSettingsApi()
        val cache = InMemoryEpisodeSpoilerCache()
        val store = storeFor(api, cache, profileId = {
            if (delayIdentityRead) finishIdentityRead.await()
            profileId
        })
        store.refresh()
        delayIdentityRead = true
        store.set(EpisodeSpoilerSetting.Images, true)
        runCurrent()

        profileId = "profile-2"
        delayIdentityRead = false
        store.clear()
        store.hydrateIfNeeded()
        finishIdentityRead.complete(Unit)
        runCurrent()

        assertEquals(false, cache.read("https://server.test|profile-2")?.hideImages)
        assertEquals(true, cache.read("https://server.test|profile-1")?.hideImages)
    }

    @Test
    fun `a queued write stays pinned to the profile that made it`() = runTest {
        val original = authorityFor("profile-1")
        var active = original
        val api = FakeSpoilerSettingsApi()
        val store = storeFor(api, captureAuthority = { active })
        store.refresh()
        val finishFirstWrite = CompletableDeferred<Unit>()
        api.beforePut = { finishFirstWrite.await() }
        store.set(EpisodeSpoilerSetting.Images, true)
        runCurrent()
        // Queued behind the first write while the active profile changes.
        store.set(EpisodeSpoilerSetting.Overviews, true)
        runCurrent()

        active = authorityFor("profile-2")
        api.beforePut = { }
        finishFirstWrite.complete(Unit)
        runCurrent()

        assertEquals(listOf<AuthScopeSnapshot?>(original, original), api.putAuthorities.toList())
        assertEquals(listOf<AuthScopeSnapshot?>(original), api.effectiveAuthorities.toList())
    }

    @Test
    fun `a save the server never answered is reported without its address`() = runTest {
        val api = FakeSpoilerSettingsApi()
        val store = storeFor(api)
        store.refresh()
        api.putFailure = ApiResult.NetworkError(IllegalStateException("Failed to connect to /203.0.113.7:8080"))
        store.set(EpisodeSpoilerSetting.Images, true)
        runCurrent()

        assertEquals<Any?>(SettingsSaveError.EpisodeSpoilers(null), store.saveError.value)
    }

    private fun authorityFor(profileId: String) = AuthScopeSnapshot(
        serverId = "server", profileId = profileId, serverUrl = "https://server.test", profileToken = "token-$profileId",
    )

    private fun TestScope.storeFor(
        api: FakeSpoilerSettingsApi,
        cache: EpisodeSpoilerCache = InMemoryEpisodeSpoilerCache(),
        profileId: suspend () -> String? = { "profile-1" },
        captureAuthority: suspend () -> AuthScopeSnapshot? = { null },
    ) = DefaultEpisodeSpoilerStore.forTest(
        repository = SettingsRepository(api),
        scope = backgroundScope,
        getActiveProfileId = profileId,
        getServerUrl = { "https://server.test" },
        captureAuthority = captureAuthority,
        cache = cache,
    )
}

private class FakeSpoilerSettingsApi : SettingsApi(
    org.siloserver.silo.network.apiv2.SettingsV2Api(
        HttpClient(),
        org.siloserver.silo.network.TokenManagerImpl(),
        org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted,
    ),
) {
    val putAuthorities = mutableListOf<AuthScopeSnapshot?>()
    val effectiveAuthorities = mutableListOf<AuthScopeSnapshot?>()
    var beforePut: suspend () -> Unit = { }
    var putFailure: ApiResult.NetworkError? = null

    override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> = ApiResult.Success(
        SettingsContractCapabilities(apiVersion = 1, manifestRevision = 17, supportsBatchedEffective = true),
    )

    override suspend fun getEffectiveValues(
        keys: List<String>,
        libraryIds: List<Int>,
        seriesIds: List<String>,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
    ): ApiResult<EffectiveSettingValuesResponse> {
        effectiveAuthorities += authority
        return ApiResult.Success(
            EffectiveSettingValuesResponse(
                settings = keys.map { key ->
                    EffectiveSettingValue(key = key, value = JsonPrimitive(false), source = "default")
                },
            ),
        )
    }

    override suspend fun putValue(
        key: String,
        scope: SettingScopeIdentity,
        value: JsonElement,
        profileId: String?,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
    ): ApiResult<StoredSettingValue> {
        putAuthorities += authority
        beforePut()
        putFailure?.let { return it }
        return ApiResult.Success(StoredSettingValue(key = key, scope = scope.scope.wire))
    }
}
