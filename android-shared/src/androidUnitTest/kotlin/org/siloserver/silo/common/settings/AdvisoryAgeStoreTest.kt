package org.siloserver.silo.common.settings

import io.ktor.client.HttpClient
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.siloserver.silo.model.settings.AdvisoryAge
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.StoredSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.SettingsV2Api
import org.siloserver.silo.repository.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdvisoryAgeStoreTest {

    @Test
    fun `formatBadge formats Common Sense, MDBList, and plain numeric ages`() {
        assertEquals("Common Sense 13+", AdvisoryAge.formatBadge(13, "common_sense"))
        assertEquals("Common Sense 10+", AdvisoryAge.formatBadge(10, "Common Sense Media"))
        assertEquals("MDBList 16+", AdvisoryAge.formatBadge(16, "mdblist"))
        assertEquals("14+", AdvisoryAge.formatBadge(14, null))
        assertEquals("14+", AdvisoryAge.formatBadge(14, ""))
        assertNull(AdvisoryAge.formatBadge(null, "common_sense"))
        assertNull(AdvisoryAge.formatBadge(0, "common_sense"))
    }

    @Test
    fun `older server below revision 10 reports unsupported and ignores writes`() = runTest {
        val server = FakeAdvisoryAgeServer(manifestRevision = 9)
        val store = DefaultAdvisoryAgeStore.forTest(
            repository = SettingsRepository(server),
            scope = backgroundScope,
        )

        store.refresh()
        store.setShowAdvisoryAge(false)
        runCurrent()

        assertEquals(AdvisoryAgeSupport.Unsupported, store.state.value.support)
        assertFalse(store.state.value.isSupported)
        assertTrue(server.puts.isEmpty())
    }

    @Test
    fun `revision 10 server hydrates effective value and writes at profile scope`() = runTest {
        val server = FakeAdvisoryAgeServer(manifestRevision = 10, storedValue = true)
        val store = DefaultAdvisoryAgeStore.forTest(
            repository = SettingsRepository(server),
            scope = backgroundScope,
        )

        store.refresh()
        assertEquals(AdvisoryAgeSupport.Supported, store.state.value.support)
        assertTrue(store.state.value.showAdvisoryAge)
        assertTrue(store.state.value.effectiveShowAdvisoryAge)

        store.setShowAdvisoryAge(false)
        assertFalse(store.state.value.showAdvisoryAge)
        runCurrent()

        assertEquals(listOf("profile=false"), server.puts)
        assertFalse(store.state.value.showAdvisoryAge)
        assertNull(store.saveError.value)
    }

    @Test
    fun `failed write rolls back to confirmed state and exposes save error`() = runTest {
        val server = FakeAdvisoryAgeServer(manifestRevision = 10, storedValue = true)
        val store = DefaultAdvisoryAgeStore.forTest(
            repository = SettingsRepository(server),
            scope = backgroundScope,
        )
        store.refresh()
        server.failPuts = true

        store.setShowAdvisoryAge(false)
        runCurrent()

        assertTrue(store.state.value.showAdvisoryAge)
        assertEquals(SettingsSaveError.AdvisoryAge("Server error"), store.saveError.value)
    }

    private class FakeAdvisoryAgeServer(
        private val manifestRevision: Int,
        private var storedValue: Boolean = true,
    ) : SettingsApi(
        SettingsV2Api(HttpClient(), TokenManagerImpl(), ApiV2Gate.Unrestricted),
    ) {
        val puts = mutableListOf<String>()
        var failPuts = false

        override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> =
            ApiResult.Success(
                SettingsContractCapabilities(
                    apiVersion = 1,
                    manifestRevision = manifestRevision,
                    supportsBatchedEffective = true,
                ),
            )

        override suspend fun getEffectiveValues(
            keys: List<String>,
            libraryIds: List<Int>,
            seriesIds: List<String>,
            authority: AuthScopeSnapshot?,
        ): ApiResult<EffectiveSettingValuesResponse> =
            ApiResult.Success(
                EffectiveSettingValuesResponse(
                    settings = listOf(
                        EffectiveSettingValue(
                            key = SettingKeys.CATALOG_SHOW_ADVISORY_AGE,
                            value = JsonPrimitive(storedValue),
                            source = SettingScope.PROFILE.wire,
                            scope = SettingScope.PROFILE.wire,
                        ),
                    ),
                ),
            )

        override suspend fun putValue(
            key: String,
            scope: SettingScopeIdentity,
            value: JsonElement,
            profileId: String?,
            authority: AuthScopeSnapshot?,
        ): ApiResult<StoredSettingValue> {
            val bool = (value as JsonPrimitive).content.toBooleanStrict()
            puts += "${scope.scope.wire}=$bool"
            if (failPuts) return ApiResult.Error(500, "err", "Server error")
            storedValue = bool
            return ApiResult.Success(StoredSettingValue(key = key, scope = scope.scope.wire, value = value))
        }
    }
}
