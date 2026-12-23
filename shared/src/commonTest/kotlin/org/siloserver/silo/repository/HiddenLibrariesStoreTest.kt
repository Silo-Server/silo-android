package org.siloserver.silo.repository

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.api.SettingsApi
import kotlin.test.Test
import kotlin.test.assertEquals

class HiddenLibrariesStoreTest {

    private class FakeSettings(var hidden: JsonElement) : SettingsApi(
        org.siloserver.silo.network.apiv2.SettingsV2Api(
            HttpClient(),
            org.siloserver.silo.network.TokenManagerImpl(),
            org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted,
        ),
    ) {
        var beforeAnswer: suspend () -> Unit = {}

        override suspend fun getEffectiveValues(
            keys: List<String>,
            libraryIds: List<Int>,
            seriesIds: List<String>,
            authority: AuthScopeSnapshot?,
        ): ApiResult<EffectiveSettingValuesResponse> {
            beforeAnswer()
            return ApiResult.Success(
                EffectiveSettingValuesResponse(
                    settings = listOf(EffectiveSettingValue(key = HiddenLibrariesStore.KEY, value = hidden)),
                ),
            )
        }
    }

    private fun ids(vararg values: Int) = buildJsonArray { values.forEach { add(it) } }

    @Test
    fun aReadThatStraddlesAProfileSwitchIsDropped() = runTest {
        val barrier = DefaultIdentityTransitionBarrier()
        val settings = FakeSettings(ids(2))
        val store = HiddenLibrariesStore(SettingsRepository(settings), barrier)
        store.refresh()
        assertEquals(setOf(2), store.current())

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        settings.beforeAnswer = { entered.complete(Unit); release.await() }
        settings.hidden = ids(1)
        val read = async { store.refresh() }
        entered.await()
        barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) { }
        release.complete(Unit)
        read.await()

        assertEquals(emptySet(), store.current())
    }
}
