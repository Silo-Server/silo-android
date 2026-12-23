package org.siloserver.silo.common.settings

import org.siloserver.silo.domain.settings.TitleArtController
import org.siloserver.silo.domain.settings.TitleArtPreference
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TitleArtStoreTest {

    @Test
    fun `a refresh during a pending write cannot reroute the next toggle`() = runTest {
        // Title art on, this device only.
        val server = FakeTitleArtServer(deviceValue = true)
        val store = storeFor(server)
        store.refresh()

        // Apply to all devices; hold its PUT profile=true in flight.
        server.putGate = CompletableDeferred()
        store.setAppliesToAllDevices(true)
        runCurrent()
        assertEquals(listOf("put profile true"), server.calls)

        // Settings reopens / the app foregrounds: the server still answers
        // with the pre-write value (device scope, not all devices).
        store.refresh()
        assertTrue(store.state.value.appliesToAllDevices)

        // Turning title art off must address the profile value, not this device.
        store.setShowTitleArt(false)
        server.putGate!!.complete(Unit)
        runCurrent()

        assertEquals(listOf("put profile true", "put profile false"), server.calls)
        assertEquals(false, server.profileValue)
        assertEquals(TitleArtPreference(showTitleArt = false, appliesToAllDevices = true), store.state.value.preference)
    }

    @Test
    fun `one title art change stays on the profile it started on`() = runTest {
        var activeProfile = "profile-1"
        val server = FakeTitleArtServer(profileValue = true)
        val store = DefaultTitleArtStore.forTest(
            controller = TitleArtController(SettingsRepository(server)),
            scope = backgroundScope,
            getActiveProfileId = { activeProfile },
        )
        store.refresh()
        server.authorities.clear()
        // The profile switches while the device PUT is on the wire.
        server.afterPut = { activeProfile = "profile-2" }

        store.setAppliesToAllDevices(false)
        runCurrent()

        assertEquals(listOf("put profile_device true", "delete profile"), server.calls)
        assertEquals(
            listOf<Pair<String, String?>>(
                "put" to "profile-1",
                "delete" to "profile-1",
                "effective" to "profile-1",
            ),
            server.authorities,
        )
    }

    @Test
    fun `a change queued behind a failed write is dropped, not sent at the wrong scope`() = runTest {
        // Title art on, this device only.
        val server = FakeTitleArtServer(deviceValue = true)
        val store = storeFor(server)
        store.refresh()

        // Apply to all devices (held in flight), then turn title art off
        // while the first write is still pending.
        server.putGate = CompletableDeferred()
        store.setAppliesToAllDevices(true)
        store.setShowTitleArt(false)
        runCurrent()

        // The first PUT fails.
        server.failPuts = true
        server.putGate!!.complete(Unit)
        runCurrent()

        // The queued change was built on the failed one's unsaved state; it
        // must not create a profile-wide value.
        assertEquals(listOf("put profile true"), server.calls)
        assertNull(server.profileValue)
        assertEquals(TitleArtPreference(showTitleArt = true, appliesToAllDevices = false), store.state.value.preference)
        assertEquals(SettingsSaveError.TitleArt("Server error"), store.saveError.value)

        // A new change after the failure goes through normally.
        server.failPuts = false
        store.setShowTitleArt(false)
        runCurrent()
        assertEquals(listOf("put profile true", "put profile_device false"), server.calls)
        assertFalse(store.state.value.showTitleArt)
    }

    @Test
    fun `a new sign-in on the same profile blocks a change read before it`() = runTest {
        val before = AuthScopeSnapshot(
            serverId = "https://server.test",
            profileId = "profile-1",
            serverUrl = "https://server.test",
            profileToken = "token-profile-1",
            identityGeneration = 1L,
            isIdentityGenerationStamped = true,
            credentialEpoch = 3L,
        )
        var current = before
        val server = FakeTitleArtServer()
        val store = DefaultTitleArtStore.forTest(
            controller = TitleArtController(SettingsRepository(server)),
            scope = backgroundScope,
            getAuthScope = { current },
        )
        store.refresh()

        current = before.copy(identityGeneration = 3L, credentialEpoch = 5L)
        store.setShowTitleArt(false)
        runCurrent()

        assertTrue(server.calls.isEmpty())
        assertEquals(
            SettingsSaveError.TitleArt(detail = null, identityChanged = true),
            store.saveError.value,
        )
    }

    @Test
    fun `the answer is cached for the profile the load was pinned to`() = runTest {
        val cache = InMemoryTitleArtCache()
        val server = FakeTitleArtServer(deviceValue = false)
        val store = DefaultTitleArtStore.forTest(
            controller = TitleArtController(SettingsRepository(server)),
            scope = backgroundScope,
            // The active scope is a cast overlay for another profile than the
            // saved account's profile-1.
            getAuthScope = {
                AuthScopeSnapshot(
                    serverId = "https://server.test",
                    profileId = "phone-profile",
                    serverUrl = "https://server.test",
                    profileToken = null,
                    credentialGenerationId = "overlay-1",
                )
            },
            cache = cache,
        )
        store.refresh()

        assertEquals(listOf<Pair<String, String?>>("effective" to "phone-profile"), server.authorities)
        assertNull(cache.read("https://server.test|profile-1"))
        assertFalse(cache.read("https://server.test|phone-profile")!!.preference.showTitleArt)
    }

    private fun TestScope.storeFor(server: FakeTitleArtServer) = DefaultTitleArtStore.forTest(
        controller = TitleArtController(SettingsRepository(server)),
        scope = backgroundScope,
    )

    /** Stores `ui.title_art` per scope and resolves profile → profile_device → default. */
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
        val calls = mutableListOf<String>()
        var failPuts = false
        var putGate: CompletableDeferred<Unit>? = null

        /** The profile each request was pinned to, in order. */
        val authorities = mutableListOf<Pair<String, String?>>()
        var afterPut: () -> Unit = {}

        override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> = ApiResult.Success(
            SettingsContractCapabilities(apiVersion = 1, manifestRevision = 16, supportsBatchedEffective = true),
        )

        override suspend fun getEffectiveValues(
            keys: List<String>,
            libraryIds: List<Int>,
            seriesIds: List<String>,
            authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        ): ApiResult<EffectiveSettingValuesResponse> {
            authorities += "effective" to authority?.profileId
            val (value, source) = profileValue?.let { it to "profile" }
                ?: deviceValue?.let { it to "profile_device" }
                ?: (true to EffectiveSettingValue.SOURCE_DEFAULT)
            return ApiResult.Success(
                EffectiveSettingValuesResponse(
                    settings = listOf(
                        EffectiveSettingValue(SettingKeys.UI_TITLE_ART, JsonPrimitive(value), source),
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
            calls += "put ${scope.scope.wire} $bool"
            authorities += "put" to authority?.profileId
            putGate?.await()
            afterPut()
            if (failPuts) return ApiResult.Error(500, "boom", "Server error")
            when (scope.scope) {
                SettingScope.PROFILE -> profileValue = bool
                SettingScope.PROFILE_DEVICE -> deviceValue = bool
                else -> Unit
            }
            return ApiResult.Success(StoredSettingValue(key = key, scope = scope.scope.wire))
        }

        override suspend fun deleteValue(
            key: String,
            scope: SettingScopeIdentity,
            profileId: String?,
            authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        ): ApiResult<Unit> {
            calls += "delete ${scope.scope.wire}"
            authorities += "delete" to authority?.profileId
            if (scope.scope == SettingScope.PROFILE) {
                val existed = profileValue != null
                profileValue = null
                if (!existed) return ApiResult.Error(404, "not_found", "Not Found")
            }
            return ApiResult.Success(Unit)
        }
    }
}
