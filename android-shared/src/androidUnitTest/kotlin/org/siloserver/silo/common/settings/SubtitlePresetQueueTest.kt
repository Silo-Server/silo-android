package org.siloserver.silo.common.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.SettingBatchEntry
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.StoredSettingValue
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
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
import kotlin.test.assertTrue

private val style = SettingKeys.PLAYBACK_SUBTITLE_APPEARANCE
private val place = SettingKeys.PLAYER_SUBTITLE_PLACE
private val device = SettingScopeIdentity.profileDevice()
private val profile = SettingScopeIdentity.profile()

/** Presets, moves and "This device only" as the settings screen makes them: the real store, queue and journal, and what the server ends up with. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubtitlePresetQueueTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val journal = SharedPreferencesSettingsWriteJournal(context)
    private val authority = AuthScopeSnapshot(
        "server", "p1", "https://one.example", "proof",
        identityGeneration = 1, credentialEpoch = 1, accountId = "6f1c2f0a-0000-4000-8000-000000000001",
    )
    private val ownerKey = settingsOwnerKey("p1", authority.serverUrl, authority)
    private val bottom = SubtitleAppearance.DEFAULT.copy(position = SubtitlePositionPreset.Bottom)

    @Before
    @After
    fun emptyJournal() {
        SharedPreferencesSettingsWriteJournal.retainAccounts(emptySet())
        context.getSharedPreferences(SharedPreferencesSettingsWriteJournal.PREFS_NAME, 0).edit().clear().commit()
    }

    private inner class App(private val test: TestScope, private val server: FakeServer, private val file: DataStore<Preferences>) {
        private val running = CoroutineScope(test.coroutineContext + Job())
        private val revision = SettingsContractRevision({ server.getContractCapabilities() }, { authority.serverUrl })
        val flusher = DefaultServerSettingsFlusher(
            server, running, debounceMs = 200, getServerUrl = { authority.serverUrl }, getAuthScope = { authority },
            contractRevision = revision, journal = journal,
        )
        val store = AndroidPlayerSettingsStore(
            context, AndroidServerSettingsCache(context), { "p1" }, { authority.serverUrl }, flusher,
            settingsRepository = SettingsRepository(server), getDeviceId = { "device" }, getAuthScope = { authority },
            contractRevision = revision, getActiveAccountId = { authority.accountId }, dataStoreFactory = { _, _ -> file },
        )

        suspend fun pick(preset: SubtitlePositionPreset) =
            assertTrue(store.pickSubtitlePreset(store.subtitlePlacementFlow.first().owner, preset))

        suspend fun move() = store.subtitlePlacementFlow.first().let {
            assertTrue(store.moveSubtitles(it.owner, it.placement.copy(y = 70)))
        }

        suspend fun reconnect() {
            server.offline = false
            store.refreshFromServer()
            test.advanceUntilIdle()
        }

        /** The process ends: values for the whole profile are gone, this device's own are on disk. */
        fun killed(): App {
            running.cancel()
            SharedPreferencesSettingsWriteJournal.retainAccounts(emptySet())
            return App(test, server, file)
        }
    }

    /** Online once with a moved place under the Bottom preset, then offline. */
    private suspend fun TestScope.offlineApp(server: FakeServer): App {
        server.rows[style to profile] = Json.parseToJsonElement(bottom.toJsonString())
        server.rows[place to device] = Json.parseToJsonElement("{\"positionY\":40}")
        return App(this, server, MemoryDataStore()).also {
            it.store.refreshFromServer()
            assertEquals(SubtitlePlacement(SubtitlePositionPreset.Bottom, y = 40), it.store.subtitlePlacementFlow.first().placement)
            server.offline = true
        }
    }

    /** Runs [scenario] with nothing after the preset, and with a later move; [scenario] gets the move and the place expected then. */
    private fun forClearAndMove(scenario: suspend TestScope.(FakeServer, App, moveOrNot: suspend App.() -> Unit, placed: Int?) -> Unit) {
        for (moves in listOf(false, true)) runTest {
            emptyJournal()
            val server = FakeServer()
            scenario(server, offlineApp(server), { if (moves) move() }, if (moves) 70 else null)
        }
    }

    private fun FakeServer.assertHolds(profilePreset: SubtitlePositionPreset, devicePreset: SubtitlePositionPreset?, height: Int?) {
        assertEquals(profilePreset, preset(profile), "the profile's preset")
        assertEquals(devicePreset, preset(device), "this device's preset")
        assertEquals(height?.let { Json.parseToJsonElement("{\"positionY\":$it}") }, rows[place to device], "the place")
    }

    /** The place was only ever sent in one request with this device's style. */
    private fun FakeServer.assertPlaceWentWithDeviceStyle() {
        val withPlace = requests.filter { request -> request.any { it.key == place } }
        assertTrue(withPlace.isNotEmpty())
        assertTrue(withPlace.all { request -> request.any { it.key == style && it.scope == device && it.value != null } }, "$withPlace")
    }

    @Test
    fun `a preset, then this device only, then online again`() = forClearAndMove { server, app, moveOrNot, placed ->
        app.pick(SubtitlePositionPreset.Top)
        app.store.setSubtitleDeviceOverrideEnabled(true)
        app.moveOrNot()
        app.reconnect()
        server.assertHolds(SubtitlePositionPreset.Top, SubtitlePositionPreset.Top, placed)
        server.assertPlaceWentWithDeviceStyle()
    }

    @Test
    fun `a preset that waits for the viewer doesn't hold up what this device only took over`() = forClearAndMove { server, app, moveOrNot, placed ->
        app.pick(SubtitlePositionPreset.Top)
        advanceUntilIdle()
        assertEquals(setOf(style, place), app.flusher.unsaved.value[ownerKey]?.held)
        app.store.setSubtitleDeviceOverrideEnabled(true)
        app.moveOrNot()
        app.reconnect()
        server.assertHolds(SubtitlePositionPreset.Bottom, SubtitlePositionPreset.Top, placed)

        app.store.retryUnsavedSettings(setOf(style))
        advanceUntilIdle()
        server.assertHolds(SubtitlePositionPreset.Top, SubtitlePositionPreset.Top, placed)
    }

    @Test
    fun `a preset refused for the whole profile leaves this device its own, with the place`() = forClearAndMove { server, app, moveOrNot, placed ->
        server.refuses = { it.key == style && it.scope == profile }
        app.pick(SubtitlePositionPreset.Top)
        app.store.setSubtitleDeviceOverrideEnabled(true)
        app.moveOrNot()
        app.reconnect()
        server.assertHolds(SubtitlePositionPreset.Bottom, SubtitlePositionPreset.Top, placed)
    }

    @Test
    fun `this device's style refused keeps the old place and says so`() = forClearAndMove { server, app, moveOrNot, _ ->
        server.refuses = { it.key == style && it.scope == device && it.value != null }
        app.pick(SubtitlePositionPreset.Top)
        app.store.setSubtitleDeviceOverrideEnabled(true)
        app.moveOrNot()
        app.reconnect()
        server.assertHolds(SubtitlePositionPreset.Top, null, 40)
        assertEquals(setOf(style, place), app.flusher.unsaved.value[ownerKey]?.refused)
    }

    @Test
    fun `a preset, then this device only, then the app killed before it is online again`() = forClearAndMove { server, app, moveOrNot, placed ->
        app.pick(SubtitlePositionPreset.Top)
        app.store.setSubtitleDeviceOverrideEnabled(true)
        app.moveOrNot()
        val restarted = app.killed()
        restarted.reconnect()
        server.assertHolds(SubtitlePositionPreset.Bottom, SubtitlePositionPreset.Top, placed)
        server.assertPlaceWentWithDeviceStyle()
    }

    @Test
    fun `a style edit after a preset and a move keeps the move with it`() {
        for (deviceOnly in listOf(false, true)) runTest {
            emptyJournal()
            val server = FakeServer()
            val app = offlineApp(server)
            app.pick(SubtitlePositionPreset.Top)
            if (deviceOnly) app.store.setSubtitleDeviceOverrideEnabled(true)
            app.move()
            app.store.updateSubtitleAppearance { it.copy(fontColor = "#ffff00") }
            app.reconnect()
            server.assertHolds(SubtitlePositionPreset.Top, SubtitlePositionPreset.Top.takeIf { deviceOnly }, 70)
            assertEquals("#ffff00", server.style(if (deviceOnly) device else profile)?.fontColor)
            assertEquals(1, server.requests.count { request -> request.any { it.key == place } && request.any { it.key == style } })
        }
    }

    @Test
    fun `this device only switched off again leaves the clear with the profile's preset`() {
        for (outcome in listOf("lands", "refused", "held", "killed")) runTest {
            emptyJournal()
            val server = FakeServer()
            var app = offlineApp(server)
            if (outcome == "refused") server.refuses = { it.key == style && it.scope == profile }
            app.pick(SubtitlePositionPreset.Top)
            if (outcome == "held") advanceUntilIdle()
            app.store.setSubtitleDeviceOverrideEnabled(true)
            app.store.setSubtitleDeviceOverrideEnabled(false)
            if (outcome == "killed") app = app.killed()
            app.reconnect()
            if (outcome == "lands") {
                server.assertHolds(SubtitlePositionPreset.Top, null, null)
            } else {
                server.assertHolds(SubtitlePositionPreset.Bottom, null, 40)
            }
        }
    }

    @Test
    fun `this device only switched on while the preset is on its way, which fails, then the app killed`() = runTest {
        val server = FakeServer()
        val app = offlineApp(server)
        server.onRequest = {
            server.onRequest = null
            app.flusher.enqueue("p1", style, bottom.copy(position = SubtitlePositionPreset.Top).toJsonString(), authority.serverUrl, authority)
        }
        app.pick(SubtitlePositionPreset.Top)
        app.flusher.flushNow()
        val restarted = app.killed()
        restarted.reconnect()
        server.assertHolds(SubtitlePositionPreset.Bottom, SubtitlePositionPreset.Top, null)
    }

    /** What [DefaultServerSettingsFlusher.writeJoinedBy] relies on. */
    @Test
    fun `an unsent style of this device's own never waits beside a newer one for the whole profile`() {
        for (switchedOff in listOf(true, false)) for (refreshes in listOf(true, false)) runTest {
            emptyJournal()
            val server = FakeServer()
            val file = MemoryDataStore()
            val app = App(this, server, file)
            app.store.refreshFromServer()
            server.failsWrites = true
            app.store.setSubtitleDeviceOverrideEnabled(true)
            app.store.updateSubtitleAppearance { it.copy(fontColor = "#ffff00") }
            fun queuedStyles() = journal.read(ownerKey).filter { it.key == style }
            assertEquals(listOf(false), queuedStyles().map { it.profileLevel })
            // Answers without this device's row, which it doesn't have yet.
            if (refreshes) app.store.refreshFromServer()

            if (switchedOff) {
                app.store.setSubtitleDeviceOverrideEnabled(false)
            } else {
                // The switch off, this device's own row still marked, as an earlier version could leave it.
                val prefix = file.data.value.asMap().keys.map { it.name }.first { it.endsWith(PlaybackSettingsKeys.SubtitleUsesDeviceOverride) }
                    .removeSuffix(PlaybackSettingsKeys.SubtitleUsesDeviceOverride)
                file.edit {
                    it[booleanPreferencesKey(prefix + PlaybackSettingsKeys.SubtitleUsesDeviceOverride)] = false
                    it[stringSetPreferencesKey(prefix + "device_override_keys")] = setOf(style)
                }
            }
            if (refreshes) app.store.refreshFromServer()
            app.pick(SubtitlePositionPreset.Top)

            assertEquals(1, queuedStyles().count { it.profileLevel && it.value != null })
            assertFalse(queuedStyles().any { !it.profileLevel && it.value != null }, "${queuedStyles()}")
            server.failsWrites = false
            app.reconnect()
            server.assertHolds(SubtitlePositionPreset.Top, null, null)
        }
    }
}

/** Keeps edits on the test's own clock, so nothing here waits for a disk. */
private class MemoryDataStore : DataStore<Preferences> {
    private val lock = Mutex()
    override val data = MutableStateFlow(emptyPreferences())
    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences) =
        lock.withLock { transform(data.value).also { data.value = it } }
}

/** A revision 40 server that keeps rows and applies a batch whole or not at all. */
private class FakeServer : SettingsApi(SettingsV2Api(HttpClient(), TokenManagerImpl(), ApiV2Gate.Unrestricted)) {
    val rows = mutableMapOf<Pair<String, SettingScopeIdentity>, JsonElement>()
    /** What arrived, one list per request. */
    val requests = mutableListOf<List<SettingBatchEntry>>()
    var offline = false
    var failsWrites = false
    var refuses: (SettingBatchEntry) -> Boolean = { false }
    var onRequest: (() -> Unit)? = null

    fun style(scope: SettingScopeIdentity) = rows[style to scope]?.let { SubtitleAppearance.decode(it.toString()) }
    fun preset(scope: SettingScopeIdentity) = style(scope)?.position

    private fun write(entries: List<SettingBatchEntry>): ApiResult<Unit> {
        onRequest?.invoke()
        if (offline) return ApiResult.NetworkError(IllegalStateException("offline"))
        requests += entries
        if (failsWrites) return ApiResult.Error(503, "unavailable", "busy")
        if (entries.any(refuses)) return ApiResult.Error(400, "invalid_value", "no")
        for (entry in entries) entry.value.let { if (it == null) rows -= entry.key to entry.scope else rows[entry.key to entry.scope] = it }
        return ApiResult.Success(Unit)
    }

    override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> =
        if (offline) ApiResult.NetworkError(IllegalStateException("offline"))
        else ApiResult.Success(SettingsContractCapabilities(apiVersion = 1, manifestRevision = 40, supportsBatchedEffective = true, supportsBatchedWrites = true))

    override suspend fun putValues(entries: List<SettingBatchEntry>, profileId: String?, authority: AuthScopeSnapshot?) = write(entries)

    override suspend fun putValue(
        key: String, scope: SettingScopeIdentity, value: JsonElement, profileId: String?, authority: AuthScopeSnapshot?,
    ): ApiResult<StoredSettingValue> = when (val answer = write(listOf(SettingBatchEntry(key, scope, value)))) {
        is ApiResult.Success -> ApiResult.Success(StoredSettingValue(key = key, scope = scope.scope.wire, value = value))
        is ApiResult.Error -> answer
        is ApiResult.NetworkError -> answer
    }

    override suspend fun deleteValue(key: String, scope: SettingScopeIdentity, profileId: String?, authority: AuthScopeSnapshot?) =
        write(listOf(SettingBatchEntry(key, scope)))

    override suspend fun getEffectiveValues(
        keys: List<String>, libraryIds: List<Int>, seriesIds: List<String>, authority: AuthScopeSnapshot?,
    ): ApiResult<EffectiveSettingValuesResponse> {
        if (offline) return ApiResult.NetworkError(IllegalStateException("offline"))
        val defaults = mapOf(style to Json.parseToJsonElement(SubtitleAppearance.DEFAULT.toJsonString()), place to JsonNull)
        val entries = keys.mapNotNull { key ->
            listOf(device, profile).firstNotNullOfOrNull { scope ->
                rows[key to scope]?.let { EffectiveSettingValue(key, it, source = scope.scope.wire, scope = scope.scope.wire) }
            } ?: defaults[key]?.let { EffectiveSettingValue(key, it, source = EffectiveSettingValue.SOURCE_DEFAULT) }
        }
        return ApiResult.Success(EffectiveSettingValuesResponse(settings = entries, revision = 1))
    }
}
