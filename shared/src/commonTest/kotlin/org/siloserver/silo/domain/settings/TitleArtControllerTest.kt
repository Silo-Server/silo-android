package org.siloserver.silo.domain.settings

import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.StoredSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.repository.SettingsRepository
import io.ktor.client.HttpClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class TitleArtControllerTest {

    private sealed interface Call {
        data class Put(val scope: SettingScope, val value: Boolean) : Call
        data class Delete(val scope: SettingScope) : Call
    }

    /**
     * A settings server that stores `ui.title_art` at profile and
     * profile_device scope and resolves it in the contract's order
     * (profile → profile_device → default).
     */
    private class FakeTitleArtServer(
        var profileValue: Boolean? = null,
        var deviceValue: Boolean? = null,
    ) : SettingsApi(
        org.siloserver.silo.network.apiv2.SettingsV2Api(
            HttpClient(),
            org.siloserver.silo.network.TokenManagerImpl(),
            org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted,
        ),
    ) {
        val calls = mutableListOf<Call>()
        var failPutAt: SettingScope? = null
        var putFailure: ApiResult<Nothing> = ApiResult.Error(500, "boom", "Server error")

        override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> = ApiResult.Success(SUPPORTED)

        override suspend fun getEffectiveValues(
            keys: List<String>,
            libraryIds: List<Int>,
            seriesIds: List<String>,
            authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        ): ApiResult<EffectiveSettingValuesResponse> {
            val (value, source) = when {
                profileValue != null -> profileValue!! to "profile"
                deviceValue != null -> deviceValue!! to "profile_device"
                else -> true to EffectiveSettingValue.SOURCE_DEFAULT
            }
            return ApiResult.Success(
                EffectiveSettingValuesResponse(
                    settings = listOf(
                        EffectiveSettingValue(
                            key = SettingKeys.UI_TITLE_ART,
                            value = JsonPrimitive(value),
                            source = source,
                        ),
                    ),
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
            val bool = (value as JsonPrimitive).content.toBooleanStrict()
            calls += Call.Put(scope.scope, bool)
            if (failPutAt == scope.scope) return putFailure
            when (scope.scope) {
                SettingScope.PROFILE -> profileValue = bool
                SettingScope.PROFILE_DEVICE -> deviceValue = bool
                else -> return ApiResult.Error(400, "invalid_scope", "Scope not allowed")
            }
            return ApiResult.Success(StoredSettingValue(key = key, scope = scope.scope.wire))
        }

        override suspend fun deleteValue(
            key: String,
            scope: SettingScopeIdentity,
            profileId: String?,
            authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        ): ApiResult<Unit> {
            calls += Call.Delete(scope.scope)
            val existed = when (scope.scope) {
                SettingScope.PROFILE -> (profileValue != null).also { profileValue = null }
                SettingScope.PROFILE_DEVICE -> (deviceValue != null).also { deviceValue = null }
                else -> false
            }
            return if (existed) ApiResult.Success(Unit) else ApiResult.Error(404, "not_found", "Not Found")
        }
    }

    private fun controller(server: FakeTitleArtServer) = TitleArtController(SettingsRepository(server))

    @Test
    fun mainSwitchWritesThisDeviceUnlessTheValueAppliesToAllDevices() = runTest {
        val server = FakeTitleArtServer()
        val result = controller(server).setShowTitleArt(show = false, appliesToAllDevices = false)

        assertEquals(listOf<Call>(Call.Put(SettingScope.PROFILE_DEVICE, false)), server.calls)
        assertEquals(
            TitleArtController.WriteResult.Saved(TitleArtPreference(showTitleArt = false, appliesToAllDevices = false)),
            result,
        )
    }

    @Test
    fun applyToAllDevicesOffPinsThisDeviceBeforeClearingTheProfile() = runTest {
        val server = FakeTitleArtServer(profileValue = false, deviceValue = true)
        val result = controller(server).setAppliesToAllDevices(enabled = false, showTitleArt = false)

        assertEquals(
            listOf(Call.Put(SettingScope.PROFILE_DEVICE, false), Call.Delete(SettingScope.PROFILE)),
            server.calls,
        )
        // This device keeps the look it had; the profile value is gone.
        assertNull(server.profileValue)
        assertEquals(false, server.deviceValue)
        assertEquals(
            TitleArtController.WriteResult.Saved(TitleArtPreference(showTitleArt = false, appliesToAllDevices = false)),
            result,
        )
    }

    @Test
    fun aFailedDevicePinNeverClearsTheProfileValue() = runTest {
        val server = FakeTitleArtServer(profileValue = false)
        server.failPutAt = SettingScope.PROFILE_DEVICE
        val result = controller(server).setAppliesToAllDevices(enabled = false, showTitleArt = false)

        assertEquals(listOf<Call>(Call.Put(SettingScope.PROFILE_DEVICE, false)), server.calls)
        assertEquals(false, server.profileValue)
        assertIs<TitleArtController.WriteResult.Failed>(result)
    }

    /** The settings screen shows a failure's message, and the exception's names the server's address. */
    @Test
    fun aSaveTheServerNeverAnsweredCarriesNoMessage() = runTest {
        val server = FakeTitleArtServer()
        server.failPutAt = SettingScope.PROFILE_DEVICE
        server.putFailure = ApiResult.NetworkError(IllegalStateException("Failed to connect to /203.0.113.7:8080"))
        val result = controller(server).setAppliesToAllDevices(enabled = false, showTitleArt = false)

        assertEquals<Any>(TitleArtController.WriteResult.Failed(null), result)
    }

    private companion object {
        val SUPPORTED = SettingsContractCapabilities(
            apiVersion = 1,
            manifestRevision = 16,
            supportsBatchedEffective = true,
        )
    }
}
