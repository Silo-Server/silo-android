package org.siloserver.silo.android.ui.screens.settings

import android.app.Application
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.android.auth.InMemoryAccountChoiceStore
import org.siloserver.silo.android.auth.InMemoryPendingNativeSignInStore
import org.siloserver.silo.android.auth.NativeSignInCompleter
import org.siloserver.silo.android.auth.NativeSignInCoordinator
import org.siloserver.silo.android.auth.SignOutTeardown
import org.siloserver.silo.common.player.AudiobookSettingsStore
import org.siloserver.silo.model.feature.MetadataAiFeatureStore
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.repository.MetadataAiRepository
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.common.settings.CardPresentationUiState
import org.siloserver.silo.common.settings.SettingsPage
import org.siloserver.silo.domain.settings.ProfileSettingsController
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.SeekIntervalState
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.StoredSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.NotificationsV2Api
import org.siloserver.silo.network.apiv2.SettingsV2Api
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.NotificationsRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SettingsRepository
import java.lang.reflect.Proxy
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SettingsViewModelOfflinePreferencesTest {
    @Test
    fun anOlderResponseCannotWinWhenANewerEditReturnsToTheSameValue() = scenario { vm, api, profiles ->
        val oldReply = api.queueReply()
        vm.setSubtitleMode(SubtitleMode.OFF)
        runCurrent()
        val middleReply = api.queueReply()
        vm.setSubtitleMode(SubtitleMode.ALWAYS)
        runCurrent()
        val newestReply = api.queueReply()
        vm.setSubtitleMode(SubtitleMode.OFF)
        runCurrent()

        newestReply.complete(snapshot(mode = "off"))
        runCurrent()
        middleReply.complete(snapshot(mode = "always"))
        runCurrent()
        // This older write was narrowed by the effective settings response.
        oldReply.complete(snapshot(mode = "auto"))
        runCurrent()

        assertEquals(SubtitleMode.OFF, vm.uiState.value.subtitleMode)
        assertEquals("off", profiles.activeProfile.value?.subtitleMode)
    }

    @Test
    fun discardingAnotherSettingLeavesOfflineSubtitlesAlone() = scenario(
        // Settings never read this profile's subtitle settings, so the screen shows defaults.
        serverAnswers = false,
        playerSettings = mapOf("discardUnsavedSettings" to mapOf(SettingKeys.PLAYBACK_PREFERRED_QUALITY to EffectiveSettingValue(
            key = SettingKeys.PLAYBACK_PREFERRED_QUALITY, value = JsonPrimitive("720p"),
        ))),
    ) { vm, _, profiles ->
        profiles.update { it.copy(subtitleMode = "off", subtitleLanguage = "fr", showForcedSubtitles = false) }
        val cached = profiles.activeProfile.value
        vm.discardUnsavedSettings(SettingsPage.Playback)
        runCurrent()
        assertEquals(cached, profiles.activeProfile.value)
    }

    private fun scenario(
        serverAnswers: Boolean = true,
        playerSettings: Map<String, Any> = emptyMap(),
        block: suspend TestScope.(SettingsViewModel, PendingSettingsApi, ActiveProfileStore) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val client = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        val tokens = TokenManagerImpl()
        val api = PendingSettingsApi(client, tokens, serverAnswers)
        val profiles = ActiveProfileStore(object : ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), tokens) {
            override suspend fun getActiveProfileId() = "p1"
            override suspend fun listProfiles() = ApiResult.Success(listOf(Profile(id = "p1", name = "Test", subtitleMode = "auto")))
        })
        profiles.refresh()
        val authRepository = AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokens)
        val vm = SettingsViewModel(
            authRepository = authRepository,
            playerSettingsStore = idleStore(playerSettings),
            subtitlePosition = org.siloserver.silo.common.settings.SubtitlePositionEditor(idleStore(playerSettings), backgroundScope),
            activeProfileStore = profiles,
            notificationsRepository = NotificationsRepository(NotificationsV2Api(client, tokens, ApiV2Gate.Unrestricted)),
            profileSettings = ProfileSettingsController(SettingsRepository(api)),
            cardPresentationStore = idleStore(mapOf(
                "getState" to MutableStateFlow(CardPresentationUiState()),
                "getSaveFailed" to MutableStateFlow(false),
            )),
            seekIntervalStore = idleStore(mapOf(
                "getState" to MutableStateFlow(SeekIntervalState()),
                "getLastError" to MutableStateFlow<String?>(null),
            )),
            episodeSpoilerStore = idleStore(mapOf(
                "getState" to MutableStateFlow(org.siloserver.silo.common.settings.EpisodeSpoilerState()),
                "getSaveError" to MutableStateFlow<String?>(null),
            )),
            signOutTeardown = SignOutTeardown(
                authRepository = authRepository,
                playerSettingsStore = idleStore(),
                libraryPlaybackPrefsStore = idleStore(),
                overlayPrefsStore = idleStore(),
                activeProfileStore = profiles,
                cardPresentationStore = idleStore(),
                seekIntervalStore = idleStore(),
                titleArtStore = idleStore(),
                episodeSpoilerStore = idleStore(),
                requestsFeatureStore = RequestsFeatureStore(RequestsRepository(idleStore())),
                metadataAiFeatureStore = MetadataAiFeatureStore(MetadataAiRepository(idleStore())),
                serverRegistry = idleStore(mapOf("getActiveServerId" to MutableStateFlow<String?>(null))),
                nativeSignIn = NativeSignInCoordinator(
                    InMemoryPendingNativeSignInStore(),
                    idleStore<NativeSignInCompleter>(),
                    backgroundScope,
                    InMemoryAccountChoiceStore(),
                ),
            ),
            audiobookSettingsStore = AudiobookSettingsStore(RuntimeEnvironment.getApplication(), { null }),
        )
        try {
            runCurrent()
            block(vm, api, profiles)
        } finally {
            vm.viewModelScope.cancel()
            client.close()
            Dispatchers.resetMain()
        }
    }

    /** Unrelated settings stores do not emit or start network work in these tests. */
    private inline fun <reified T> idleStore(values: Map<String, Any> = emptyMap()): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            values[method.name] ?: if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else Unit
        } as T

    private class PendingSettingsApi(client: HttpClient, tokens: TokenManagerImpl, private val answers: Boolean) :
        SettingsApi(SettingsV2Api(client, tokens, ApiV2Gate.Unrestricted)) {
        private val replies = ArrayDeque<CompletableDeferred<ApiResult<EffectiveSettingValuesResponse>>>()
        fun queueReply() = CompletableDeferred<ApiResult<EffectiveSettingValuesResponse>>().also(replies::addLast)

        override suspend fun getContractCapabilities() = ApiResult.Success(SettingsContractCapabilities(manifestRevision = 1))
        override suspend fun getEffectiveValues(keys: List<String>, libraryIds: List<Int>, seriesIds: List<String>, authority: AuthScopeSnapshot?) =
            when {
                !answers -> ApiResult.NetworkError(IllegalStateException("offline"))
                replies.isEmpty() -> snapshot()
                else -> replies.removeFirst().await()
            }
        override suspend fun deleteValue(
            key: String,
            scope: SettingScopeIdentity,
            profileId: String?,
            authority: AuthScopeSnapshot?,
        ): ApiResult<Unit> = ApiResult.Success(Unit)

        override suspend fun putValue(key: String, scope: SettingScopeIdentity, value: JsonElement, profileId: String?, authority: AuthScopeSnapshot?): ApiResult<StoredSettingValue> =
            ApiResult.Success(StoredSettingValue(key = key, scope = "profile"))
    }

    companion object {
        private fun snapshot(mode: String = "auto") = ApiResult.Success(
            EffectiveSettingValuesResponse(settings = listOf(
                EffectiveSettingValue(key = SettingKeys.PLAYBACK_SUBTITLE_MODE, value = JsonPrimitive(mode)),
                EffectiveSettingValue(key = SettingKeys.CATALOG_METADATA_LANGUAGE, value = JsonPrimitive("")),
            )),
        )
    }
}
