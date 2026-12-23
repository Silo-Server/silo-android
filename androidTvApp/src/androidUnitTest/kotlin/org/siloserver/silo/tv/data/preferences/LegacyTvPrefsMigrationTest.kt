package org.siloserver.silo.tv.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import org.siloserver.silo.common.settings.AndroidServerSettingsCache
import org.siloserver.silo.domain.player.IntroSkipMode
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.SubtitleFontSizePreset
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.tv.testing.FakePlayerSettingsStore
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegacyTvPrefsMigrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val serverUrl = "https://tv.example"
    private val profileId = "profile-1"

    // Sentinel scopes — must match LegacyTvPrefsMigration's companion
    // ("android-tv-settings" is main's historical scope).
    private val playbackScope = "android-tv-settings"
    private val libraryScope = "android-tv-library-selection"

    // Exact legacy key strings from main's TvPreferences.
    private val legacyQualityKey = stringPreferencesKey("playback_quality")
    private val legacySubtitleSizeKey = stringPreferencesKey("subtitle_size")
    private val legacyAutoPlayNextKey = booleanPreferencesKey("auto_play_next")
    private val legacyAutoSkipIntroKey = booleanPreferencesKey("auto_skip_intro")
    private val legacyAutoSkipCreditsKey = booleanPreferencesKey("auto_skip_credits")
    private val legacySelectedLibraryIdKey = intPreferencesKey("libraries_selected_library_id")

    private lateinit var fakePlayerStore: FakePlayerSettingsStore
    private lateinit var fakeCache: FakeSettingsCache
    private lateinit var tokenManager: FakeTokenManager
    private lateinit var selectionStore: TvLibrarySelectionStore

    @Before
    fun setup() {
        fakePlayerStore = FakePlayerSettingsStore()
        fakeCache = FakeSettingsCache()
        tokenManager = FakeTokenManager(serverUrl = serverUrl, profileId = profileId)
        selectionStore = TvLibrarySelectionStore(
            context = mockContextStub(),
            tokenManager = tokenManager,
            dataStoreFactory = { _, id ->
                PreferenceDataStoreFactory.create(
                    produceFile = { File(tempFolder.root, "lib_$id.preferences_pb") },
                )
            },
        )
    }

    private fun legacyStore(): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            produceFile = { File(tempFolder.root, "tv_prefs.preferences_pb") },
        )

    private fun newMigration(
        legacy: DataStore<Preferences>,
        effective: Map<String, EffectiveSettingValue> = emptyMap(),
    ): LegacyTvPrefsMigration = LegacyTvPrefsMigration(
        context = mockContextStub(),
        settingsCache = fakeCache,
        playerSettingsStore = fakePlayerStore,
        librarySelectionStore = selectionStore,
        getAuthority = { tokenManager.snapshotCurrentScope() },
        getEffectiveSettings = { keys, _ -> ApiResult.Success(keys.associateWith { effective[it] ?: EffectiveSettingValue(it, source = "default") }) },
        legacyStoreProvider = { legacy },
    )

    @Test
    fun `imports legacy playback settings once and marks sentinel`() = runTest {
        val legacy = legacyStore()
        legacy.edit { prefs ->
            prefs[legacyQualityKey] = "1080p"
            prefs[legacyAutoPlayNextKey] = false
            prefs[legacyAutoSkipIntroKey] = true
            prefs[legacyAutoSkipCreditsKey] = true
            prefs[legacySubtitleSizeKey] = "Large"
        }
        val migration = newMigration(legacy)
        migration.migrateIfNeeded()

        assertEquals("1080p", fakePlayerStore.preferredQualityFlow.value)
        // Both axes, or the pair matches no preset and the picker renders
        // nothing as selected.
        assertEquals(6000, fakePlayerStore.maxBitrateKbpsFlow.value)
        assertEquals(false, fakePlayerStore.autoPlayNextFlow.value)
        assertEquals(IntroSkipMode.ALWAYS, fakePlayerStore.introSkipModeFlow.value)
        assertEquals(true, fakePlayerStore.autoSkipCreditsFlow.value)
        assertEquals(
            SubtitleFontSizePreset.Large,
            fakePlayerStore.subtitleAppearanceFlow.value.fontSize,
        )
        assertTrue(fakePlayerStore.flushCount >= 1)
        assertTrue(fakeCache.isMigrationComplete(serverUrl, playbackScope))

        // Second run is a no-op.
        val callsAfterFirstRun = fakePlayerStore.setterCalls.size
        migration.migrateIfNeeded()
        assertEquals(callsAfterFirstRun, fakePlayerStore.setterCalls.size)
    }

    @Test
    fun `an existing bitrate override alone still blocks the quality import`() = runTest {
        // Quality is two rows and setQuality writes both, so guarding on the
        // resolution alone lets a device that has only a server-side bitrate
        // cap pass — and the legacy preset's bitrate (or JSON null, for a
        // legacy Auto) overwrites the cap the migration promised to preserve.
        val legacy = legacyStore()
        legacy.edit { prefs ->
            prefs[legacyQualityKey] = "720p"
            prefs[legacyAutoSkipIntroKey] = true
        }
        val effective = mapOf(
            PlaybackSettingsKeys.MaxBitrateKbps to EffectiveSettingValue(
                key = PlaybackSettingsKeys.MaxBitrateKbps,
                value = kotlinx.serialization.json.JsonPrimitive("3000"),
                source = "profile_device",
                scope = "profile_device",
            ),
        )
        newMigration(legacy, effective).migrateIfNeeded()

        assertFalse(
            fakePlayerStore.setterCalls.contains("setQuality"),
            "a server-side bitrate override must not be overwritten by the legacy preset",
        )
        // Keys without an override still import.
        assertEquals(IntroSkipMode.ALWAYS, fakePlayerStore.introSkipModeFlow.value)
    }

    @Test
    fun `library migration waits for an active profile`() = runTest {
        tokenManager.profileId = null
        val legacy = legacyStore()
        legacy.edit { prefs -> prefs[legacySelectedLibraryIdKey] = 42 }
        val migration = newMigration(legacy)
        migration.migrateIfNeeded()

        assertFalse(fakeCache.isMigrationComplete(serverUrl, playbackScope))
        assertFalse(fakeCache.isMigrationComplete(serverUrl, libraryScope))

        // A profile becomes active — the next call seeds and completes.
        tokenManager.profileId = profileId
        migration.migrateIfNeeded()
        assertEquals(42, selectionStore.getSelectedLibraryId())
        assertTrue(fakeCache.isMigrationComplete(serverUrl, libraryScope))
    }

    @Test
    fun `false device override is present and never replaced by legacy true`() = runTest {
        val legacy = legacyStore()
        legacy.edit { it[legacyAutoPlayNextKey] = true }
        fakePlayerStore.autoPlayNextFlow.value = false
        newMigration(legacy,mapOf(PlaybackSettingsKeys.AutoPlayNext to EffectiveSettingValue(
            PlaybackSettingsKeys.AutoPlayNext, value = kotlinx.serialization.json.JsonPrimitive(false),
            source = "profile_device", scope = "profile_device",
        ))).migrateIfNeeded()
        assertFalse(fakePlayerStore.autoPlayNextFlow.value)
        assertFalse("setAutoPlayNext" in fakePlayerStore.setterCalls)
        assertTrue(fakeCache.isMigrationComplete(serverUrl,playbackScope))
    }

    @Test
    fun `failed or incomplete reads never import playback or mark its sentinel`() = runTest {
        val legacy = legacyStore()
        legacy.edit { it[legacyQualityKey] = "720p" }
        for (result in listOf<ApiResult<Map<String, EffectiveSettingValue>>>(
            ApiResult.NetworkError(IllegalStateException("offline")),
            ApiResult.Error(503, "unavailable", "offline"),
            ApiResult.Success(emptyMap()),
        )) {
            LegacyTvPrefsMigration(mockContextStub(), fakeCache, fakePlayerStore, selectionStore,
                { tokenManager.snapshotCurrentScope() }, { _, _ -> result }, { legacy }).migrateIfNeeded()
            assertTrue(fakePlayerStore.setterCalls.isEmpty())
            assertFalse(fakeCache.isMigrationComplete(serverUrl, playbackScope))
        }
        newMigration(legacy).migrateIfNeeded()
        assertEquals("720p", fakePlayerStore.preferredQualityFlow.value)
        assertTrue(fakeCache.isMigrationComplete(serverUrl, playbackScope))
    }

    @Test
    fun `replacement login during network read stops all migration and sentinels`() = runTest {
        val legacy = legacyStore()
        legacy.edit { it[legacySelectedLibraryIdKey] = 42 }
        LegacyTvPrefsMigration(mockContextStub(), fakeCache, fakePlayerStore, selectionStore,
            { tokenManager.snapshotCurrentScope() }, { keys, _ ->
                tokenManager.epoch++
                ApiResult.Success(keys.associateWith { EffectiveSettingValue(it, source = "default") })
            }, { legacy }).migrateIfNeeded()
        assertTrue(fakePlayerStore.setterCalls.isEmpty())
        assertNull(selectionStore.getSelectedLibraryId())
        assertFalse(fakeCache.isMigrationComplete(serverUrl, playbackScope))
        assertFalse(fakeCache.isMigrationComplete(serverUrl, libraryScope))
    }

    @Test
    fun `library seed refuses replacement authority inside DataStore transform`() = runTest {
        val original = tokenManager.snapshotCurrentScope()
        val base = PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "library_barrier.preferences_pb") })
        val blocked = object : DataStore<Preferences> {
            override val data = base.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                tokenManager.epoch++
                return base.updateData(transform)
            }
        }
        val selection = TvLibrarySelectionStore(mockContextStub(), tokenManager, dataStoreFactory = { _, _ -> blocked })
        assertFalse(selection.seedLegacySelection(original,42))
        assertTrue(base.data.first().asMap().isEmpty())
    }

    /**
     * Context is only dereferenced by the default legacyStoreProvider /
     * dataStoreFactory; tests inject their own, so a null-wrapped stub
     * fails loudly if anything ever touches it. Mirrors
     * android-shared's AndroidPlayerSettingsStoreTest.
     */
    private fun mockContextStub(): android.content.Context =
        object : android.content.ContextWrapper(null) {}
}

/**
 * In-memory sentinel store — bypasses the SharedPreferences-backed base
 * implementation that requires a real Context. Pattern copied from
 * android-shared's AndroidPlayerSettingsStoreTest FakeLegacyCache.
 */
private class FakeSettingsCache : AndroidServerSettingsCache(stubContext()) {
    private val sentinels = mutableSetOf<String>()

    override fun isMigrationComplete(serverUrl: String, scope: String): Boolean =
        migrationKey(serverUrl, scope) in sentinels

    override fun markMigrationComplete(serverUrl: String, scope: String) {
        sentinels += migrationKey(serverUrl, scope)
    }

    companion object {
        fun stubContext(): android.content.Context =
            object : android.content.ContextWrapper(null) {
                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): android.content.SharedPreferences = StubPrefs()
            }
    }
}

/** Minimal SharedPreferences stub for the cache's super constructor. */
private class StubPrefs : android.content.SharedPreferences {
    override fun getAll(): MutableMap<String, *> = mutableMapOf<String, Any>()
    override fun getString(p0: String?, p1: String?): String? = p1
    override fun getStringSet(p0: String?, p1: MutableSet<String>?): MutableSet<String>? = p1
    override fun getInt(p0: String?, p1: Int): Int = p1
    override fun getLong(p0: String?, p1: Long): Long = p1
    override fun getFloat(p0: String?, p1: Float): Float = p1
    override fun getBoolean(p0: String?, p1: Boolean): Boolean = p1
    override fun contains(p0: String?): Boolean = false
    override fun edit(): android.content.SharedPreferences.Editor = StubEditor()
    override fun registerOnSharedPreferenceChangeListener(p0: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(p0: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
}

private class StubEditor : android.content.SharedPreferences.Editor {
    override fun putString(p0: String?, p1: String?): android.content.SharedPreferences.Editor = this
    override fun putStringSet(p0: String?, p1: MutableSet<String>?): android.content.SharedPreferences.Editor = this
    override fun putInt(p0: String?, p1: Int): android.content.SharedPreferences.Editor = this
    override fun putLong(p0: String?, p1: Long): android.content.SharedPreferences.Editor = this
    override fun putFloat(p0: String?, p1: Float): android.content.SharedPreferences.Editor = this
    override fun putBoolean(p0: String?, p1: Boolean): android.content.SharedPreferences.Editor = this
    override fun remove(p0: String?): android.content.SharedPreferences.Editor = this
    override fun clear(): android.content.SharedPreferences.Editor = this
    override fun commit(): Boolean = true
    override fun apply() {}
}

/** Mutable-field fake covering the full TokenManager surface. */
private class FakeTokenManager(
    var serverUrl: String,
    var profileId: String?,
) : TokenManager {
    override val sessionExpired: SharedFlow<Unit> = MutableSharedFlow()
    var epoch: Long = 1
    override suspend fun snapshotCurrentScope() = org.siloserver.silo.network.AuthScopeSnapshot(
        "default", profileId, serverUrl, null, credentialEpoch = epoch,
    )
    override suspend fun getAccessToken(): String? = null
    override suspend fun getRefreshToken(): String? = null
    override suspend fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long) {}
    override suspend fun clearTokens() {}
    override suspend fun invalidateSession() {}
    override suspend fun getProfileId(): String? = profileId
    override suspend fun setProfileId(profileId: String?) {
        this.profileId = profileId
    }
    override suspend fun getProfileToken(): String? = null
    override suspend fun setProfileToken(token: String?) {}
    override suspend fun getServerUrl(): String = serverUrl
    override suspend fun setServerUrl(url: String) {
        serverUrl = url
    }
    override suspend fun getCurrentServerId(): String? = null
    override suspend fun switchActiveServer(serverId: String?) {}
    override suspend fun signOutCurrentServer() {}
}
