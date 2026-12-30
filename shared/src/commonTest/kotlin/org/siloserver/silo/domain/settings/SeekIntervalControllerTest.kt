package org.siloserver.silo.domain.settings

import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.LegacyAudiobookIntervals
import org.siloserver.silo.model.settings.SeekDirection
import org.siloserver.silo.model.settings.SeekImportOutcome
import org.siloserver.silo.model.settings.SeekMedia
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

class SeekIntervalControllerTest {

    private data class Put(val key: String, val scope: SettingScope, val value: JsonElement)

    private class FakeSettingsApi(
        val putResult: (String) -> ApiResult<StoredSettingValue> = {
            ApiResult.Success(StoredSettingValue(key = it, scope = "profile"))
        },
    ) : SettingsApi(
        org.siloserver.silo.network.apiv2.SettingsV2Api(
            HttpClient(),
            org.siloserver.silo.network.TokenManagerImpl(),
            org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted,
        ),
    ) {
        val puts = mutableListOf<Put>()

        override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> = ApiResult.Success(SUPPORTED)

        override suspend fun getEffectiveValues(
            keys: List<String>,
            libraryIds: List<Int>,
            seriesIds: List<String>,
            authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        ): ApiResult<EffectiveSettingValuesResponse> = ApiResult.Success(EffectiveSettingValuesResponse())

        override suspend fun putValue(
            key: String,
            scope: SettingScopeIdentity,
            value: JsonElement,
            profileId: String?,
            authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        ): ApiResult<StoredSettingValue> {
            puts += Put(key, scope.scope, value)
            return putResult(key)
        }
    }

    @Test
    fun saveWritesAJsonNumberAtProfileScope() = runTest {
        val api = FakeSettingsApi()
        val result = SeekIntervalController(SettingsRepository(api))
            .save(SeekMedia.Video, SeekDirection.Forward, 60)

        assertEquals(SeekIntervalController.SaveResult.Saved(60), result)
        assertEquals(
            listOf(Put(SettingKeys.PLAYER_VIDEO_SKIP_FORWARD_SECONDS, SettingScope.PROFILE, JsonPrimitive(60))),
            api.puts,
        )
    }

    /** The settings screen shows a failure's message, and the exception's names the server's address. */
    @Test
    fun aSaveTheServerNeverAnsweredCarriesNoMessage() = runTest {
        val api = FakeSettingsApi(putResult = { ApiResult.NetworkError(IllegalStateException("Failed to connect to /203.0.113.7:8080")) })
        val result = SeekIntervalController(SettingsRepository(api)).save(SeekMedia.entries.first(), SeekDirection.entries.first(), 10)

        assertEquals(SeekIntervalController.SaveResult.Failed(null), result)
    }

    @Test
    fun importReportsEachDirectionAndOneFailureDoesNotBlockTheOther() = runTest {
        val api = FakeSettingsApi(
            putResult = { key ->
                if (key == SettingKeys.PLAYER_AUDIOBOOK_SKIP_FORWARD_SECONDS) {
                    ApiResult.Error(500, "boom", "Server error")
                } else {
                    ApiResult.Success(StoredSettingValue(key = key, scope = "profile"))
                }
            },
        )
        val result = SeekIntervalController(SettingsRepository(api))
            .importLegacyAudiobook(LegacyAudiobookIntervals(backSeconds = 15, forwardSeconds = 60))

        assertEquals(SeekImportOutcome.Imported(15), result.back)
        assertEquals(SeekImportOutcome.Failed(60, "Server error"), result.forward)
        assertEquals(
            setOf(
                Put(SettingKeys.PLAYER_AUDIOBOOK_SKIP_BACK_SECONDS, SettingScope.PROFILE, JsonPrimitive(15)),
                Put(SettingKeys.PLAYER_AUDIOBOOK_SKIP_FORWARD_SECONDS, SettingScope.PROFILE, JsonPrimitive(60)),
            ),
            api.puts.toSet(),
        )
    }

    private companion object {
        val SUPPORTED = SettingsContractCapabilities(
            apiVersion = 1,
            manifestRevision = 9,
            supportsBatchedEffective = true,
        )
    }
}
