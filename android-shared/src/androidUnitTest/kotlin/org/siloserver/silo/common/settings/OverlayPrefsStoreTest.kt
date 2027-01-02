package org.siloserver.silo.common.settings

import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.OverlayConfigResponse
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.overlays.CardOverlayPrefs
import org.siloserver.silo.overlays.OverlaySchema
import org.siloserver.silo.overlays.PresetId
import org.siloserver.silo.repository.SettingsRepository
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OverlayPrefsStoreTest {

    @Test
    fun `clear lets the next session queue hydration behind an old refresh`() = runTest {
        val firstUser = prefs(PresetId.Vibrant)
        val secondUser = prefs(PresetId.Pill)
        val api = RecordingOverlaySettingsApi(
            storedValue = Json.parseToJsonElement(OverlaySchema.serialize(firstUser)),
        )
        val store = DefaultOverlayPrefsStore(SettingsRepository(api), this)

        val oldRead = api.pauseNextEffectiveRead()
        val oldRefresh = launch { store.refresh() }
        oldRead.started.await()

        store.clear()
        api.storedValue = Json.parseToJsonElement(OverlaySchema.serialize(secondUser))
        val nextHydration = launch { store.hydrateIfNeeded() }
        runCurrent()
        assertEquals(1, api.effectiveRequests.size)

        oldRead.release.complete(Unit)
        oldRefresh.join()
        nextHydration.join()

        assertEquals(2, api.effectiveRequests.size)
        assertEquals(secondUser, store.prefs.value)
        assertTrue(store.hasUserOverride)
    }

    @Test
    fun `another profile's badges replace the last one's without a sign-out`() = runTest {
        val changes = MutableSharedFlow<Boolean>()
        val api = RecordingOverlaySettingsApi(
            storedValue = Json.parseToJsonElement(OverlaySchema.serialize(prefs(PresetId.Vibrant))),
        )
        val store = DefaultOverlayPrefsStore(SettingsRepository(api), backgroundScope, changes)
        store.hydrateIfNeeded()
        assertEquals(prefs(PresetId.Vibrant), store.prefs.value)

        // Add Server: signed in to the new server, but no profile chosen yet.
        runCurrent()
        changes.emit(false)
        runCurrent()
        assertEquals(OverlaySchema.buildDefaults(), store.prefs.value)
        assertEquals(1, api.effectiveRequests.size)

        api.storedValue = Json.parseToJsonElement(OverlaySchema.serialize(prefs(PresetId.Pill)))
        changes.emit(true)
        runCurrent()
        assertEquals(prefs(PresetId.Pill), store.prefs.value)
    }

    private fun prefs(preset: PresetId): CardOverlayPrefs =
        OverlaySchema.buildDefaults().copy(preset = preset)
}

private class RecordingOverlaySettingsApi(
    var storedValue: JsonElement,
) : SettingsApi(org.siloserver.silo.network.apiv2.SettingsV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted)) {

    data class CallGate(
        val started: CompletableDeferred<Unit> = CompletableDeferred(),
        val release: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    val effectiveRequests = mutableListOf<List<String>>()
    private var nextEffectiveReadGate: CallGate? = null

    fun pauseNextEffectiveRead(): CallGate = CallGate().also {
        check(nextEffectiveReadGate == null)
        nextEffectiveReadGate = it
    }

    override suspend fun overlayConfig(): ApiResult<OverlayConfigResponse> =
        ApiResult.Success(OverlayConfigResponse())

    override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> =
        ApiResult.Success(SettingsContractCapabilities(apiVersion = 1, manifestRevision = SettingKeys.REVISION))

    override suspend fun getEffectiveValues(
        keys: List<String>,
        libraryIds: List<Int>,
        seriesIds: List<String>,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
    ): ApiResult<EffectiveSettingValuesResponse> {
        effectiveRequests += keys
        val value = storedValue
        nextEffectiveReadGate?.also { gate ->
            nextEffectiveReadGate = null
            gate.started.complete(Unit)
            gate.release.await()
        }
        return ApiResult.Success(
            EffectiveSettingValuesResponse(
                settings = listOf(
                    EffectiveSettingValue(
                        key = SettingKeys.UI_CARD_OVERLAYS,
                        value = value,
                        source = SettingScope.PROFILE.wire,
                        scope = SettingScope.PROFILE.wire,
                    ),
                ),
                revision = SettingKeys.REVISION,
            ),
        )
    }
}
