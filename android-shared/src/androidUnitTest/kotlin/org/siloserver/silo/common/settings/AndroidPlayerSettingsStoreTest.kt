package org.siloserver.silo.common.settings

import org.siloserver.silo.network.apiv2.ApiV2Gate

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import org.siloserver.silo.domain.player.IntroSkipMode
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.EffectiveSettingValuesResponse
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitleDynamicRange
import org.siloserver.silo.model.settings.SubtitleBrightness
import org.siloserver.silo.model.settings.SubtitleFontSizePreset
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.repository.SettingsRepository
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidPlayerSettingsStoreTest {
    @Test
    fun `card presentation remains usable without mutation receipt support`() = runTest {
        val client = io.ktor.client.HttpClient()
        var writes = 0
        val api = object : org.siloserver.silo.network.api.SettingsApi(org.siloserver.silo.network.apiv2.SettingsV2Api(client, org.siloserver.silo.network.TokenManagerImpl(), ApiV2Gate.Unrestricted)) {
            override suspend fun getContractCapabilities() =
                org.siloserver.silo.network.ApiResult.Success(
                    org.siloserver.silo.model.settings.SettingsContractCapabilities(
                        apiVersion = 1, manifestRevision = 12, supportsBatchedEffective = true,
                    ),
                )
            override suspend fun getEffectiveValues(keys: List<String>, libraryIds: List<Int>, seriesIds: List<String>, authority: org.siloserver.silo.network.AuthScopeSnapshot?) =
                org.siloserver.silo.network.ApiResult.Success(
                    org.siloserver.silo.model.settings.EffectiveSettingValuesResponse(
                        settings = listOf(org.siloserver.silo.model.settings.EffectiveSettingValue(
                            key = "ui.card_presentation",
                            value = org.siloserver.silo.model.settings.CardPresentation.DEFAULT.toJsonElement(),
                            source = "default",
                        )),
                    ),
                )
            override suspend fun putValue(
                key: String, scope: org.siloserver.silo.model.settings.SettingScopeIdentity,
                value: kotlinx.serialization.json.JsonElement, profileId: String?,
                authority: org.siloserver.silo.network.AuthScopeSnapshot?,
            ): org.siloserver.silo.network.ApiResult<org.siloserver.silo.model.settings.StoredSettingValue> {
                writes++
                assertEquals("profile_client", scope.scope.wire)
                return org.siloserver.silo.network.ApiResult.Success(
                    org.siloserver.silo.model.settings.StoredSettingValue(key, scope.scope.wire, value = value),
                )
            }
            override suspend fun deleteValue(
                key: String, scope: SettingScopeIdentity, profileId: String?,
                authority: org.siloserver.silo.network.AuthScopeSnapshot?,
            ) = ApiResult.Success(Unit)
        }
        try {
            val store = DefaultCardPresentationStore(
                FakeLegacyCache.stubContext(), org.siloserver.silo.repository.SettingsRepository(api), this,
                { "profile" }, { "https://example.invalid" }, { null },
                captureAuthority = { org.siloserver.silo.network.AuthScopeSnapshot("server", "profile", "https://example.invalid", null) },
            )
            store.refresh()
            assertEquals(CardPresentationSupport.Supported, store.state.value.support)
            store.set(org.siloserver.silo.model.settings.CardPresentation.DEFAULT, deviceOnly = false)
            advanceUntilIdle()
            assertEquals(1, writes)
            assertEquals(CardPresentationSource.ClientFamily, store.state.value.source)
        } finally { client.close() }
    }


    @Test
    fun `legacy import carries original authority and stops after uncertain write`() = runTest {
        var owner = org.siloserver.silo.network.AuthScopeSnapshot("server", activeProfileId, serverUrl, "proof", credentialEpoch = 1)
        val original = owner
        val client = HttpClient()
        val seen = mutableListOf<org.siloserver.silo.network.AuthScopeSnapshot?>()
        val api = object : SettingsApi(org.siloserver.silo.network.apiv2.SettingsV2Api(client, org.siloserver.silo.network.TokenManagerImpl(), ApiV2Gate.Unrestricted)) {
            override suspend fun putValue(key: String, scope: SettingScopeIdentity, value: JsonElement,
                profileId: String?, authority: org.siloserver.silo.network.AuthScopeSnapshot?): ApiResult<org.siloserver.silo.model.settings.StoredSettingValue> {
                seen += authority
                assertEquals(original.profileId, profileId)
                owner = owner.copy(credentialEpoch = 2)
                return ApiResult.NetworkError(IllegalStateException("uncertain"))
            }
        }
        try {
            val store = AndroidPlayerSettingsStore(mockContextStub(), fakeLegacyCache,
                { owner.profileId }, { owner.serverUrl }, fakeFlusher,
                settingsRepository = SettingsRepository(api), getDeviceId = { "device" }, getAuthScope = { owner },
                dataStoreFactory = { _, _ -> PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "legacy_import.preferences_pb") }) })
            assertFalse(store.importLegacyDeviceSettings(original, linkedMapOf(
                PlaybackSettingsKeys.AutoPlayNext to "false", PlaybackSettingsKeys.AutoSkipCredits to "true")))
            assertEquals(listOf<org.siloserver.silo.network.AuthScopeSnapshot?>(original), seen)
            assertTrue(fakeFlusher.calls.isEmpty(), "migration must not enqueue a separate replay")
            assertFalse(store.importLegacyDeviceSettings(original, mapOf(PlaybackSettingsKeys.AutoPlayNext to "false")))
            assertEquals(1, seen.size)
        } finally { client.close() }
    }

    @Test
    fun `acknowledged legacy import updates original local values without queued replay`() = runTest {
        val owner = org.siloserver.silo.network.AuthScopeSnapshot("server", activeProfileId, serverUrl, "proof", credentialEpoch = 1)
        val client = HttpClient()
        var writes = 0
        val api = object : SettingsApi(org.siloserver.silo.network.apiv2.SettingsV2Api(client, org.siloserver.silo.network.TokenManagerImpl(), ApiV2Gate.Unrestricted)) {
            override suspend fun putValue(key: String, scope: SettingScopeIdentity, value: JsonElement,
                profileId: String?, authority: org.siloserver.silo.network.AuthScopeSnapshot?): ApiResult<org.siloserver.silo.model.settings.StoredSettingValue> {
                assertEquals(owner,authority)
                writes++
                return ApiResult.Success(org.siloserver.silo.model.settings.StoredSettingValue(key,scope.scope.wire,value=value))
            }
        }
        try {
            val store = AndroidPlayerSettingsStore(mockContextStub(), fakeLegacyCache,
                { owner.profileId }, { owner.serverUrl }, fakeFlusher,
                settingsRepository = SettingsRepository(api), getDeviceId = { "device" }, getAuthScope = { owner },
                dataStoreFactory = { _, _ -> PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root,"legacy_ack.preferences_pb") }) })
            assertTrue(store.importLegacyDeviceSettings(owner, linkedMapOf(
                PlaybackSettingsKeys.PreferredQuality to "720p", PlaybackSettingsKeys.MaxBitrateKbps to "2000",
                PlaybackSettingsKeys.AutoPlayNext to "false")))
            assertEquals(3,writes)
            assertEquals("720p",store.preferredQualityFlow.first())
            assertEquals(2000,store.maxBitrateKbpsFlow.first())
            assertFalse(store.autoPlayNextFlow.first())
            assertEquals(
                setOf(PlaybackSettingsKeys.PreferredQuality, PlaybackSettingsKeys.MaxBitrateKbps, PlaybackSettingsKeys.AutoPlayNext),
                store.deviceOverrideKeysFlow.first(),
            )
            assertTrue(fakeFlusher.calls.isEmpty())
        } finally { client.close() }
    }

    @Test
    fun `legacy import rejects authority replaced during DataStore read before writes`() = runTest {
        var owner = org.siloserver.silo.network.AuthScopeSnapshot("server", activeProfileId, serverUrl, "proof", credentialEpoch = 1)
        val original = owner
        val base = PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "legacy_barrier.preferences_pb") })
        var localWrites = 0
        val barrier = object : DataStore<Preferences> {
            override val data = kotlinx.coroutines.flow.flow {
                val prefs = base.data.first()
                owner = owner.copy(credentialEpoch = 2)
                emit(prefs)
            }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                localWrites++
                return base.updateData(transform)
            }
        }
        val client = HttpClient()
        try {
            val store = AndroidPlayerSettingsStore(mockContextStub(), fakeLegacyCache,
                { owner.profileId }, { owner.serverUrl }, fakeFlusher,
                settingsRepository = SettingsRepository(SettingsApi(org.siloserver.silo.network.apiv2.SettingsV2Api(client, org.siloserver.silo.network.TokenManagerImpl(), ApiV2Gate.Unrestricted))), getDeviceId = { "device" },
                getAuthScope = { owner }, dataStoreFactory = { _, _ -> barrier })
            assertFalse(store.importLegacyDeviceSettings(original, mapOf(PlaybackSettingsKeys.AutoPlayNext to "false")))
            assertEquals(0,localWrites)
            assertTrue(fakeFlusher.calls.isEmpty())
        } finally { client.close() }
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var fakeFlusher: FakeServerSettingsFlusher
    private lateinit var fakeLegacyCache: FakeLegacyCache
    private val activeProfileId = "test-profile"
    private val serverUrl = "https://test.example"

    @Before
    fun setup() {
        fakeFlusher = FakeServerSettingsFlusher()
        fakeLegacyCache = FakeLegacyCache()
    }

    private fun newStore(
        profileId: String? = activeProfileId,
        legacy: AndroidServerSettingsCache = fakeLegacyCache,
        server: String? = serverUrl,
        repository: SettingsRepository? = null,
        deviceId: String? = null,
    ): AndroidPlayerSettingsStore {
        // In-process DataStore factory backed by a temp directory.
        return AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = legacy,
            getActiveProfileId = { profileId },
            getServerUrl = { server },
            serverSettingsFlusher = fakeFlusher,
            profileChangeSignal = flowOf(Unit),
            settingsRepository = repository,
            getDeviceId = { deviceId },
            dataStoreFactory = { _, id ->
                val file = File(tempFolder.root, "ds_$id.preferences_pb")
                PreferenceDataStoreFactory.create(produceFile = { file })
            },
        )
    }

    /**
     * A store whose backing DataStore already holds [seed].
     *
     * The seeding goes through the SAME DataStore instance the store will use —
     * DataStore refuses two live instances over one file, so writing the
     * fixture through a second handle throws rather than setting up the state
     * under test.
     */
    private suspend fun newStoreSeededWith(
        seed: suspend (androidx.datastore.preferences.core.MutablePreferences) -> Unit,
    ): AndroidPlayerSettingsStore {
        val shared = PreferenceDataStoreFactory.create(
            produceFile = { File(tempFolder.root, "ds_seeded.preferences_pb") },
        )
        shared.edit { prefs -> seed(prefs) }
        return AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            profileChangeSignal = flowOf(Unit),
            getDeviceId = { null },
            dataStoreFactory = { _, _ -> shared },
        )
    }

    @Test
    fun `setIntroSkipMode updates the mode flow and the boolean projected from it`() = runTest {
        val store = newStore()
        assertEquals(IntroSkipMode.ASK, store.introSkipModeFlow.first())
        assertEquals(false, store.autoSkipIntroFlow.first())

        store.setIntroSkipMode(IntroSkipMode.ALWAYS)
        assertEquals(IntroSkipMode.ALWAYS, store.introSkipModeFlow.first())
        assertEquals(true, store.autoSkipIntroFlow.first())

        // The mode the boolean could never express degrades to its `false`.
        store.setIntroSkipMode(IntroSkipMode.NEVER)
        assertEquals(IntroSkipMode.NEVER, store.introSkipModeFlow.first())
        assertEquals(false, store.autoSkipIntroFlow.first())
    }

    @Test
    fun `the deprecated boolean setter writes the enum that superseded it`() = runTest {
        val store = newStore()
        store.setAutoSkipIntro(true)
        assertEquals(IntroSkipMode.ALWAYS, store.introSkipModeFlow.first())
        assertTrue(
            fakeFlusher.calls.any {
                it.key == PlaybackSettingsKeys.IntroSkipMode && it.value == "always"
            },
        )
        assertFalse(
            fakeFlusher.calls.any { it.key == PlaybackSettingsKeys.AutoSkipIntro },
            "writing the boolean too would let the server's lossy mirror rewrite a `never`",
        )
    }

    @Test
    fun `a server that does not know the enum falls back to the boolean it does`() = runTest {
        // The revision < 7 case: the effective-values response answers
        // auto_skip_intro and says nothing about intro_skip_mode, so the local
        // enum slot stays empty and the boolean decides.
        val api = FakeSettingsApi(
            effective = mapOf(
                defaulted(PlaybackSettingsKeys.AutoSkipIntro, JsonPrimitive(true)),
            ),
        )
        val store = newStore(repository = SettingsRepository(api))
        store.refreshFromServer()
        assertEquals(IntroSkipMode.ALWAYS, store.introSkipModeFlow.first())
    }

    @Test
    fun `a revision 7 server hydrates the enum, which outranks the mirrored boolean`() = runTest {
        val api = FakeSettingsApi(
            effective = mapOf(
                // What the server's write mirror produces for `never`: the
                // boolean cannot say it, so it degrades to false.
                defaulted(PlaybackSettingsKeys.AutoSkipIntro, JsonPrimitive(false)),
                defaulted(PlaybackSettingsKeys.IntroSkipMode, JsonPrimitive("never")),
            ),
        )
        val store = newStore(repository = SettingsRepository(api))
        store.refreshFromServer()
        assertEquals(IntroSkipMode.NEVER, store.introSkipModeFlow.first())
    }

    @Test
    fun `picture in picture defaults on and stays local`() = runTest {
        val store = newStore()
        assertEquals(true, store.pictureInPictureEnabledFlow.first())
        store.setPictureInPictureEnabled(false)
        assertEquals(false, store.pictureInPictureEnabledFlow.first())
        assertFalse(
            fakeFlusher.calls.any { it.key == PlaybackSettingsKeys.PictureInPictureEnabled },
            "PiP is platform-local and must never flush an unknown setting key to the server",
        )
    }

    @Test
    fun `HDR override is local scoped and survives playback reset`() = runTest {
        var profile = "profile-a"
        var server = "https://one.example"
        val stores = mutableMapOf<String, DataStore<Preferences>>()
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(), legacyCache = fakeLegacyCache,
            getActiveProfileId = { profile }, getServerUrl = { server },
            getDeviceId = { "device" }, serverSettingsFlusher = fakeFlusher,
            dataStoreFactory = { _, id -> stores.getOrPut(id) {
                PreferenceDataStoreFactory.create(
                    produceFile = { File(tempFolder.root, "hdr_$id.preferences_pb") },
                )
            } },
        )
        assertFalse(store.forceHdrPassthroughFlow.first())
        store.setForceHdrPassthrough(true)
        assertTrue(store.forceHdrPassthroughFlow.first())
        profile = "profile-b"
        assertFalse(store.forceHdrPassthroughFlow.first())
        profile = "profile-a"
        server = "https://two.example"
        assertFalse(store.forceHdrPassthroughFlow.first())
        server = "https://one.example"
        assertTrue(store.forceHdrPassthroughFlow.first())
        // Scoped playback reset must never wipe local hardware toggles.
        store.resetAllDeviceSettings()
        assertTrue(store.forceHdrPassthroughFlow.first())
        assertFalse(fakeFlusher.calls.any { it.key == PlaybackSettingsKeys.ForceHdrPassthrough })
    }

    @Test
    fun `setSubtitleAppearance round-trips through JSON`() = runTest {
        val store = newStore()
        val custom = SubtitleAppearance.DEFAULT.copy(
            fontSize = SubtitleFontSizePreset.XLarge,
            fontColor = "#ff0000",
        )
        store.setSubtitleAppearance(custom)
        val read = store.subtitleAppearanceFlow.first()
        assertEquals(SubtitleFontSizePreset.XLarge, read.fontSize)
        assertEquals("#ff0000", read.fontColor)
    }

    @Test
    fun `updateSubtitleAppearance applies the transform against the current value`() = runTest {
        val store = newStore()
        store.setSubtitleAppearance(SubtitleAppearance.DEFAULT.copy(fontSize = SubtitleFontSizePreset.XLarge))
        store.updateSubtitleAppearance { it.copy(textOpacity = 42) }
        val read = store.subtitleAppearanceFlow.first()
        // The field the transform didn't touch survives...
        assertEquals(SubtitleFontSizePreset.XLarge, read.fontSize)
        // ...and the one it did is applied.
        assertEquals(42, read.textOpacity)
    }

    @Test
    fun `sequential updateSubtitleAppearance calls do not clobber each other`() = runTest {
        val store = newStore()
        // Each call reads the current stored value inside its own write
        // transaction rather than a value read before either call started,
        // so a per-field edit from one call survives the next.
        store.updateSubtitleAppearance { it.copy(textOpacity = 55) }
        store.updateSubtitleAppearance { it.copy(backgroundOpacity = 33) }
        val read = store.subtitleAppearanceFlow.first()
        assertEquals(55, read.textOpacity)
        assertEquals(33, read.backgroundOpacity)
    }

    @Test
    fun `concurrent appearance edits enqueue in the order they commit`() = runTest {
        val gated = ReturnGatedDataStore(
            PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_gated.preferences_pb") }),
        )
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            getDeviceId = { null },
            dataStoreFactory = { _, _ -> gated },
        )
        // Runs the one-time migrations so the gate only sees the two edits.
        store.setSubtitleAppearance(SubtitleAppearance.DEFAULT)
        fakeFlusher.calls.clear()
        gated.armed = true

        // A commits first but its edit returns only after B's has returned:
        // exactly the interleaving where an enqueue made after `edit` returned
        // would send B's composite and then overwrite it with A's older one.
        val a = launch { store.updateSubtitleAppearance { it.copy(textOpacity = 40) } }
        val b = launch { store.updateSubtitleAppearance { it.copy(backgroundOpacity = 30) } }
        a.join()
        b.join()

        val stored = store.subtitleAppearanceFlow.first()
        assertEquals(40, stored.textOpacity)
        assertEquals(30, stored.backgroundOpacity)
        val lastEnqueued = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleAppearance }
        assertEquals(stored, SubtitleAppearance.decode(lastEnqueued.value))
    }

    @Test
    fun `text opacity is offered unless the active server is known to be below revision 14`() = runTest {
        var active = serverUrl
        var revision: ApiResult<org.siloserver.silo.model.settings.SettingsContractCapabilities> =
            ApiResult.NetworkError(IllegalStateException("offline"))
        val contractRevision = SettingsContractRevision({ revision }, { active })
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { active },
            serverSettingsFlusher = fakeFlusher,
            settingsRepository = SettingsRepository(FakeSettingsApi()),
            getDeviceId = { null },
            contractRevision = contractRevision,
            dataStoreFactory = { _, id ->
                PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_rev_$id.preferences_pb") })
            },
        )

        // Unknown: offered, since the flusher holds the value until it is known.
        store.refreshFromServer()
        assertTrue(store.subtitleTextOpacitySupportedFlow.first())

        // The refresh re-reads the revision before it pushes.
        revision = capabilitiesAt(13)
        store.refreshFromServer()
        assertFalse(store.subtitleTextOpacitySupportedFlow.first())

        // A revision known for another server says nothing about this one.
        active = "https://other.example"
        assertTrue(store.subtitleTextOpacitySupportedFlow.first())

        active = serverUrl
        revision = capabilitiesAt(14)
        store.refreshFromServer()
        assertTrue(store.subtitleTextOpacitySupportedFlow.first())
    }

    private fun capabilitiesAt(revision: Int): ApiResult<org.siloserver.silo.model.settings.SettingsContractCapabilities> =
        ApiResult.Success(
            org.siloserver.silo.model.settings.SettingsContractCapabilities(
                apiVersion = 1, manifestRevision = revision, supportsBatchedEffective = true,
            ),
        )

    @Test
    fun `setPlaybackSpeed clamps to the contract range and step`() = runTest {
        val store = newStore()
        store.setPlaybackSpeed(10.0)
        assertEquals(3.0, store.playbackSpeedFlow.first(), 0.0)
        store.setPlaybackSpeed(3.5)
        assertEquals(3.0, store.playbackSpeedFlow.first(), 0.0)
        store.setPlaybackSpeed(0.01)
        assertEquals(0.25, store.playbackSpeedFlow.first(), 0.0)
        // Off the 0.05 grid: the server would refuse it and the write would
        // be dropped, so it is snapped before it is stored or sent.
        store.setPlaybackSpeed(1.33)
        assertEquals(1.35, store.playbackSpeedFlow.first(), 0.0)
        assertEquals(
            listOf("3.0", "3.0", "0.25", "1.35"),
            fakeFlusher.calls.filter { it.key == PlaybackSettingsKeys.PlaybackSpeed }.map { it.value },
        )
    }

    @Test
    fun `a playback speed stored by an older build is normalized on read`() = runTest {
        // Older builds clamped to 4.0, so a stored speed can sit outside the
        // contract range until the next server refresh, or forever offline.
        val store = newStoreSeededWith { prefs ->
            prefs[stringPreferencesKey(PlaybackSettingsKeys.PlaybackSpeed)] = "3.5"
        }
        assertEquals(3.0, store.playbackSpeedFlow.first(), 0.0)
    }

    @Test
    fun `Profile 7 HDR10 fallback defaults off before the first refresh`() = runTest {
        // The contract default is false; reading true before hydration (or
        // offline) sent Profile 7 sources down the HDR10 path.
        assertFalse(newStore().dvProfile7HDR10FallbackFlow.first())
        assertFalse(newStore(profileId = null).dvProfile7HDR10FallbackFlow.first())
    }

    @Test
    fun `flow emits default when no value stored`() = runTest {
        val store = newStore()
        assertEquals(false, store.autoSkipIntroFlow.first())
        assertEquals(true, store.autoPlayNextFlow.first())
        assertEquals(true, store.hdrEnabledFlow.first())
        assertEquals(true, store.pictureInPictureEnabledFlow.first())
        assertEquals(1.0, store.playbackSpeedFlow.first(), 0.0)
        assertEquals(0, store.audioSyncMsFlow.first())
        assertEquals(30, store.nextUpPromptSecondsFlow.first())
        assertEquals("auto", store.preferredQualityFlow.first())
        assertEquals("original", store.defaultDownloadQualityFlow.first())
        assertEquals("", store.audioLanguageFlow.first())
        assertEquals("fit", store.videoGravityFlow.first())
        assertEquals(SubtitleAppearance.DEFAULT, store.subtitleAppearanceFlow.first())
    }

    @Test
    fun `flow emits default when profile id is null`() = runTest {
        val store = newStore(profileId = null)
        assertEquals(false, store.autoSkipIntroFlow.first())
        assertEquals(SubtitleAppearance.DEFAULT, store.subtitleAppearanceFlow.first())
    }

    @Test
    fun `legacy cache values migrate on first read`() = runTest {
        // Seed legacy cache with values for several keys
        fakeLegacyCache.putString(serverUrl, PlaybackSettingsKeys.AutoSkipIntro, "true")
        fakeLegacyCache.putString(serverUrl, PlaybackSettingsKeys.PreferredQuality, "1080p")
        fakeLegacyCache.putString(serverUrl, PlaybackSettingsKeys.AudioSyncMs, "120")

        val store = newStore()
        assertEquals(true, store.autoSkipIntroFlow.first())
        assertEquals("1080p", store.preferredQualityFlow.first())
        assertEquals(120, store.audioSyncMsFlow.first())
    }

    @Test
    fun `flush enqueue is called on each setter`() = runTest {
        val store = newStore()
        store.setIntroSkipMode(IntroSkipMode.ALWAYS)
        store.setPreferredQuality("720p")
        store.setPlaybackSpeed(1.5)

        val calls = fakeFlusher.calls
        assertTrue(calls.any { it.key == PlaybackSettingsKeys.IntroSkipMode && it.value == "always" })
        assertTrue(calls.any { it.key == PlaybackSettingsKeys.PreferredQuality && it.value == "720p" })
        assertTrue(calls.any { it.key == PlaybackSettingsKeys.PlaybackSpeed && it.value == "1.5" })
        assertTrue(calls.all { it.profileId == activeProfileId })
    }

    @Test
    fun `default download quality is local-only and constrained to supported presets`() = runTest {
        val store = newStore()
        assertEquals("original", store.defaultDownloadQualityFlow.first())

        store.setDefaultDownloadQuality("10mbps")
        assertEquals("10mbps", store.defaultDownloadQualityFlow.first())
        assertFalse(
            fakeFlusher.calls.any { it.key == PlaybackSettingsKeys.DefaultDownloadQuality },
            "Download quality is a local client queue preference until the server exposes a synced setting.",
        )

        store.setDefaultDownloadQuality("1080p")
        assertEquals("original", store.defaultDownloadQualityFlow.first())
    }

    @Test
    fun `downloads wifi only is local-only`() = runTest {
        val store = newStore()
        assertEquals(true, store.downloadsWifiOnlyFlow.first())

        store.setDownloadsWifiOnly(false)

        assertEquals(false, store.downloadsWifiOnlyFlow.first())
        assertFalse(
            fakeFlusher.calls.any { it.key == PlaybackSettingsKeys.DownloadsWifiOnly },
            "Downloads Wi-Fi-only controls WorkManager constraints and must not flush an unknown server key.",
        )
    }

    @Test
    fun `keep watched downloads is local-only`() = runTest {
        val store = newStore()
        assertEquals(false, store.keepWatchedDownloadsFlow.first())

        store.setKeepWatchedDownloads(true)

        assertEquals(true, store.keepWatchedDownloadsFlow.first())
        assertFalse(
            fakeFlusher.calls.any { it.key == PlaybackSettingsKeys.KeepWatchedDownloads },
            "Keep-watched cleanup preference is local and must not flush an unknown server key.",
        )
    }

    @Test
    fun `videoGravity rejects invalid value and falls back to fit`() = runTest {
        val store = newStore()
        store.setVideoGravity("garbage")
        assertEquals("fit", store.videoGravityFlow.first())
        store.setVideoGravity("fill")
        assertEquals("fill", store.videoGravityFlow.first())
    }

    @Test
    fun `audioSyncMs clamps to plus minus 5000 (iOS-parity range)`() = runTest {
        val store = newStore()
        store.setAudioSyncMs(99999)
        assertEquals(5000, store.audioSyncMsFlow.first())
        store.setAudioSyncMs(-99999)
        assertEquals(-5000, store.audioSyncMsFlow.first())
    }

    @Test
    fun `subtitleSyncMs clamps to plus minus 10000 (iOS-parity range)`() = runTest {
        val store = newStore()
        store.setSubtitleSyncMs(99999)
        assertEquals(10000, store.subtitleSyncMsFlow.first())
        store.setSubtitleSyncMs(-99999)
        assertEquals(-10000, store.subtitleSyncMsFlow.first())
    }

    @Test
    fun `subtitleSyncMs saves to the profile from revision 19`() = runTest {
        val store = newStore()

        store.setSubtitleSyncMs(-1900)

        assertEquals(-1900, store.subtitleSyncMsFlow.first())
        val call = fakeFlusher.calls.last()
        assertEquals(activeProfileId, call.profileId)
        assertEquals(PlaybackSettingsKeys.SubtitleSyncMs, call.key)
        assertEquals("-1900", call.value)
        assertEquals(serverUrl, call.serverUrl)
        assertFalse(call.isDelete)
        // The flusher decides at send time; below 19 it lands on the device.
        assertEquals(SettingWriteScope.Profile(clearDevice = false), call.scope)
    }

    @Test
    fun `subtitleSyncMs stays on the device when the server is known to be below revision 19`() = runTest {
        val contractRevision = SettingsContractRevision({ capabilitiesAt(18) }, { serverUrl })
        contractRevision.revisionFor(serverUrl)
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            getDeviceId = { null },
            contractRevision = contractRevision,
            dataStoreFactory = { _, _ -> PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_sync18.preferences_pb") }) },
        )

        store.setSubtitleSyncMs(400)

        assertEquals(SettingWriteScope.Device, fakeFlusher.calls.last().scope)
        assertTrue(PlaybackSettingsKeys.SubtitleSyncMs in store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `the subtitle delay says where it is saved`() = runTest {
        var revision = capabilitiesAt(18)
        val contractRevision = SettingsContractRevision({ revision }, { serverUrl })
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            getDeviceId = { null },
            contractRevision = contractRevision,
            dataStoreFactory = { _, _ -> PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_syncscope.preferences_pb") }) },
        )
        contractRevision.refresh(serverUrl)
        assertFalse(store.subtitleSyncSavedToProfileFlow.first(), "below 19 timing stays on this device")

        revision = capabilitiesAt(19)
        contractRevision.refresh(serverUrl)
        assertTrue(store.subtitleSyncSavedToProfileFlow.first())

        store.setSubtitleDeviceOverrideEnabled(true)
        assertFalse(store.subtitleSyncSavedToProfileFlow.first(), "Only on This Device keeps it here")
    }

    @Test
    fun `subtitleSyncMs follows the device toggle and clears a stale device row`() = runTest {
        val store = newStore()
        store.setSubtitleDeviceOverrideEnabled(true)
        store.setSubtitleSyncMs(300)
        assertEquals(SettingWriteScope.Device, fakeFlusher.calls.last().scope)
        assertTrue(PlaybackSettingsKeys.SubtitleSyncMs in store.deviceOverrideKeysFlow.first())

        store.setSubtitleDeviceOverrideEnabled(false)
        assertTrue(
            fakeFlusher.calls.any { it.isDelete && it.key == PlaybackSettingsKeys.SubtitleSyncMs },
            "turning the toggle off returns timing to the profile's value",
        )
        assertFalse(PlaybackSettingsKeys.SubtitleSyncMs in store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `turning the device toggle off while the revision is unknown still clears the timing row`() = runTest {
        // Offline: the probe cannot answer, so the store cannot tell whether
        // the server keeps timing per profile. The clear is queued gated on
        // revision 19 for the flusher to settle once the revision is known.
        val contractRevision = SettingsContractRevision(
            { ApiResult.NetworkError(IllegalStateException("offline")) },
            { serverUrl },
        )
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            getDeviceId = { null },
            contractRevision = contractRevision,
            dataStoreFactory = { _, _ -> PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_syncoff.preferences_pb") }) },
        )
        store.setSubtitleDeviceOverrideEnabled(true)
        store.setSubtitleSyncMs(300)

        store.setSubtitleDeviceOverrideEnabled(false)

        val clear = fakeFlusher.calls.single { it.isDelete && it.key == PlaybackSettingsKeys.SubtitleSyncMs }
        assertTrue(clear.onlyWhereStoredPerProfile)
        assertFalse(PlaybackSettingsKeys.SubtitleSyncMs in store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `turning the device toggle off below revision 19 keeps the timing row`() = runTest {
        val contractRevision = SettingsContractRevision({ capabilitiesAt(18) }, { serverUrl })
        contractRevision.revisionFor(serverUrl)
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            getDeviceId = { null },
            contractRevision = contractRevision,
            dataStoreFactory = { _, _ -> PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_syncoff18.preferences_pb") }) },
        )
        store.setSubtitleDeviceOverrideEnabled(true)
        store.setSubtitleSyncMs(300)

        store.setSubtitleDeviceOverrideEnabled(false)

        assertTrue(fakeFlusher.calls.none { it.isDelete && it.key == PlaybackSettingsKeys.SubtitleSyncMs })
        assertTrue(PlaybackSettingsKeys.SubtitleSyncMs in store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `an appearance edit saves to the profile and leaves the device toggle off`() = runTest {
        val store = newStore()

        store.updateSubtitleAppearance { it.copy(fontSize = SubtitleFontSizePreset.XLarge) }

        val call = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleAppearance }
        assertEquals(SettingWriteScope.Profile(clearDevice = false), call.scope)
        assertFalse(store.subtitleUsesDeviceOverrideFlow.first(), "editing no longer pins appearance to this device")
        assertFalse(PlaybackSettingsKeys.SubtitleAppearance in store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `an appearance edit with the toggle off clears a stale device row`() = runTest {
        // The server says this device still holds its own appearance, but the
        // toggle is off locally (e.g. it was switched off while offline).
        val store = newStoreSeededWith { prefs ->
            prefs[stringSetPreferencesKey("device_override_keys")] =
                setOf(PlaybackSettingsKeys.SubtitleAppearance)
        }

        store.updateSubtitleAppearance { it.copy(fontColor = "#ffff00") }

        val call = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleAppearance }
        assertEquals(SettingWriteScope.Profile(clearDevice = true), call.scope)
        assertEquals("#ffff00", SubtitleAppearance.decode(call.value.orEmpty()).fontColor)
        assertFalse(PlaybackSettingsKeys.SubtitleAppearance in store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `an appearance edit with the toggle on stays on this device`() = runTest {
        val store = newStore()
        store.setSubtitleDeviceOverrideEnabled(true)

        store.updateSubtitleAppearance { it.copy(fontSize = SubtitleFontSizePreset.Small) }
        store.flushProjectedSubtitleAppearance()

        val call = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleAppearance }
        assertEquals(SettingWriteScope.Device, call.scope)
        assertTrue(store.subtitleUsesDeviceOverrideFlow.first())
    }

    @Test
    fun `turning the device toggle on pins the appearance on screen`() = runTest {
        val store = newStore()
        val onScreen = SubtitleAppearance.DEFAULT.copy(fontColor = "#00ffff")
        store.setSubtitleAppearance(onScreen)

        store.setSubtitleDeviceOverrideEnabled(true)

        val call = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleAppearance }
        assertEquals(SettingWriteScope.Device, call.scope)
        assertEquals(onScreen, SubtitleAppearance.decode(call.value.orEmpty()))
        assertEquals(onScreen, store.subtitleAppearanceFlow.first())
    }

    // ---- Server-sync surface ------------------------------------------

    @Test
    fun `refreshFromServer populates flows from batched effective values`() = runTest {
        val repo = SettingsRepository(
            FakeSettingsApi(
                effective = mapOf(
                    stored(PlaybackSettingsKeys.AutoSkipIntro, JsonPrimitive(true)),
                    stored(PlaybackSettingsKeys.AutoPlayNext, JsonPrimitive(false)),
                    stored(PlaybackSettingsKeys.PreferredQuality, JsonPrimitive("1080p")),
                    stored(PlaybackSettingsKeys.AudioSyncMs, JsonPrimitive(120)),
                    stored(PlaybackSettingsKeys.PlaybackSpeed, JsonPrimitive(1.5)),
                ),
            ),
        )
        val store = newStore(repository = repo)
        store.refreshFromServer()
        assertEquals(true, store.autoSkipIntroFlow.first())
        assertEquals(false, store.autoPlayNextFlow.first())
        assertEquals("1080p", store.preferredQualityFlow.first())
        assertEquals(120, store.audioSyncMsFlow.first())
        assertEquals(1.5, store.playbackSpeedFlow.first(), 0.0)
    }

    @Test
    fun `the first playback start of a scope waits for its refresh`() = runTest {
        val repo = SettingsRepository(
            FakeSettingsApi(effective = mapOf(stored(PlaybackSettingsKeys.PreferredQuality, JsonPrimitive("720p")))),
        )
        val store = newStore(repository = repo)
        // Nothing launched here ever runs, so only an awaited refresh can land:
        // a start on a never-refreshed scope must not read the file's defaults.
        val neverRuns = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job().apply { cancel() })
        store.refreshBeforePlaybackStart(neverRuns)
        assertEquals("720p", store.preferredQualityFlow.first())
    }

    @Test
    fun `refreshFromServer requests only server-stored keys`() = runTest {
        val api = FakeSettingsApi()
        val store = newStore(repository = SettingsRepository(api))
        store.refreshFromServer()
        val remote = SettingKeys.REMOTE.toSet()
        assertTrue(api.requestedKeys.isNotEmpty())
        assertTrue(
            api.requestedKeys.all { it in remote },
            "asked for non-contract keys: ${api.requestedKeys.filterNot { it in remote }}",
        )
    }

    @Test
    fun `refreshFromServer applies contract defaults over stale local overrides`() = runTest {
        // The canonical endpoint answers every known key; one nothing is
        // stored for comes back as the contract default with source
        // "default". A stale local override (say the server-side value was
        // reset from another device) must hydrate back to that default
        // rather than surviving locally.
        val api = FakeSettingsApi(
            effective = mapOf(
                defaulted(PlaybackSettingsKeys.IntroSkipMode, JsonPrimitive("ask")),
                defaulted(PlaybackSettingsKeys.NextUpPromptSeconds, JsonPrimitive(30)),
            ),
        )
        val store = newStore(repository = SettingsRepository(api))
        store.setIntroSkipMode(IntroSkipMode.ALWAYS)
        store.setNextUpPromptSeconds(90)

        store.refreshFromServer()

        assertEquals(IntroSkipMode.ASK, store.introSkipModeFlow.first())
        assertEquals(30, store.nextUpPromptSecondsFlow.first())
    }

    @Test
    fun `refreshFromServer keeps local value for keys this server does not know`() = runTest {
        // A key absent from the response entirely means the server's
        // contract revision predates it — not that it was reset.
        val api = FakeSettingsApi(effective = emptyMap())
        val store = newStore(repository = SettingsRepository(api))
        store.setIntroSkipMode(IntroSkipMode.NEVER)

        store.refreshFromServer()

        assertEquals(IntroSkipMode.NEVER, store.introSkipModeFlow.first())
    }

    @Test
    fun `a null device audio override selects Original instead of inheriting the profile`() = runTest {
        val key = PlaybackSettingsKeys.AudioLanguage
        val api = FakeSettingsApi(effective = mapOf(stored(key, JsonNull)))
        val store = newStore(repository = SettingsRepository(api))

        store.refreshFromServer()

        assertTrue(key in store.deviceOverrideKeysFlow.first())
        assertEquals("x-silo-original", store.audioLanguageFlow.first())
    }

    @Test
    fun `refreshFromServer maps JSON null to the local no-preference spelling`() = runTest {
        val api = FakeSettingsApi(
            effective = mapOf(
                defaulted(PlaybackSettingsKeys.AudioLanguage, JsonNull),
            ),
        )
        val store = newStore(repository = SettingsRepository(api))
        store.setAudioLanguage("de")

        store.refreshFromServer()

        assertEquals("", store.audioLanguageFlow.first())
    }

    @Test
    fun `refreshFromServer no-ops when repository is null`() = runTest {
        val store = newStore(repository = null)
        store.refreshFromServer() // should not throw or write
        assertEquals(false, store.autoSkipIntroFlow.first())
    }

    @Test
    fun `refreshFromServer reflects subtitle device override flag`() = runTest {
        val repo = SettingsRepository(
            FakeSettingsApi(
                effective = mapOf(
                    stored(
                        PlaybackSettingsKeys.SubtitleAppearance,
                        Json.parseToJsonElement(SubtitleAppearance.DEFAULT.toJsonString()),
                        scope = SettingScope.PROFILE_DEVICE.wire,
                    ),
                ),
            ),
        )
        val store = newStore(repository = repo)
        assertFalse(store.subtitleUsesDeviceOverrideFlow.first())
        store.refreshFromServer()
        assertTrue(store.subtitleUsesDeviceOverrideFlow.first())
    }

    @Test
    fun `refreshFromServer clears override flag when appearance no longer resolves from this device`() = runTest {
        // First refresh: the appearance resolves from profile_device; flag
        // goes true.
        val api = FakeSettingsApi(
            effective = mapOf(
                stored(
                    PlaybackSettingsKeys.SubtitleAppearance,
                    Json.parseToJsonElement(SubtitleAppearance.DEFAULT.toJsonString()),
                    scope = SettingScope.PROFILE_DEVICE.wire,
                ),
            ),
        )
        val store = newStore(repository = SettingsRepository(api))
        store.refreshFromServer()
        assertTrue(store.subtitleUsesDeviceOverrideFlow.first())

        // Another device cleared the override out-of-band; the value now
        // resolves from the contract default. Flag must go false on the
        // next refresh; iOS parity in `applyEffectiveSettings`'s `else`
        // branch.
        api.effective = mapOf(
            defaulted(
                PlaybackSettingsKeys.SubtitleAppearance,
                Json.parseToJsonElement(SubtitleAppearance.DEFAULT.toJsonString()),
            ),
        )
        store.refreshFromServer()
        assertFalse(store.subtitleUsesDeviceOverrideFlow.first())
    }

    @Test
    fun `resetAllDeviceSettings enqueues delete strictly for playback override keys and preserves subtitles and hardware`() = runTest {
        val repo = SettingsRepository(FakeSettingsApi())
        val store = newStore(repository = repo)

        // Seed playback overrides + subtitle overrides + local hardware toggles.
        store.setPreferredQuality("720p")
        store.setAutoPlayNext(false)
        store.setAutoSkipRecap(true)
        store.setSubtitleDeviceOverrideEnabled(true)
        store.setSubtitleAppearance(SubtitleAppearance.DEFAULT.copy(fontColor = "#facc15"))
        store.updateSubtitleBrightness { it.withRange(SubtitleDynamicRange.Hdr, 60) }
        store.setSubtitleSyncMs(250)
        store.setDolbyVisionEnabled(false)
        store.setMatchContentFrameRate(true)
        store.setForceHdrPassthrough(true)
        store.setTrueBlackBars(true)
        store.setAppPackedAudioPassthrough(true)
        store.setPictureInPictureEnabled(false)
        store.setThemeMusicMode(org.siloserver.silo.model.settings.ThemeMusicMode.Loop)
        fakeFlusher.calls.clear()

        store.resetAllDeviceSettings()

        val deletedKeys = fakeFlusher.calls.filter { it.isDelete }.map { it.key }.toSet()
        val remote = SettingKeys.REMOTE.toSet()
        for (key in PlaybackSettingsKeys.PlaybackResetDeviceSettings.filter { it in remote }) {
            assertTrue(deletedKeys.contains(key), "expected playback delete for $key")
        }
        // Must NEVER delete subtitles, brightness, sync, or theme music.
        assertFalse(deletedKeys.contains(PlaybackSettingsKeys.SubtitleAppearance))
        assertFalse(deletedKeys.contains(PlaybackSettingsKeys.SubtitleBrightness))
        assertFalse(deletedKeys.contains(PlaybackSettingsKeys.SubtitleSyncMs))
        assertFalse(deletedKeys.contains(PlaybackSettingsKeys.ThemeMusicEnabled))
        assertFalse(deletedKeys.contains(PlaybackSettingsKeys.ThemeMusicLoop))
        // Must preserve subtitle appearance, brightness, sync, and local hardware toggles locally.
        assertEquals("#facc15", store.subtitleAppearanceFlow.first().fontColor)
        assertEquals(60, store.subtitleBrightnessFlow.first().hdr)
        assertEquals(250, store.subtitleSyncMsFlow.first())
        assertTrue(store.subtitleUsesDeviceOverrideFlow.first())
        assertFalse(store.dolbyVisionEnabledFlow.first())
        assertTrue(store.matchContentFrameRateFlow.first())
        assertTrue(store.forceHdrPassthroughFlow.first())
        assertTrue(store.trueBlackBarsFlow.first())
        assertTrue(store.appPackedAudioPassthroughFlow.first())
        assertFalse(store.pictureInPictureEnabledFlow.first())
        assertTrue(store.themeMusicEnabledFlow.first())
        assertTrue(store.themeMusicLoopFlow.first())
    }

    @Test
    fun `using the profile setting deletes the device value through the scoped queue`() = runTest {
        val api = FakeSettingsApi()
        val store = newStore(repository = SettingsRepository(api), deviceId = "device")
        store.setAutoSkipCredits(true)
        assertEquals(setOf(PlaybackSettingsKeys.AutoSkipCredits), store.deviceOverrideKeysFlow.first())

        // The server now resolves the profile's value.
        api.effective = mapOf(
            stored(PlaybackSettingsKeys.AutoSkipCredits, JsonPrimitive(false), scope = SettingScope.PROFILE.wire),
        )
        val flushesBefore = fakeFlusher.flushNowCount
        store.resetDeviceSetting(PlaybackSettingsKeys.AutoSkipCredits)

        val delete = fakeFlusher.calls.last()
        assertTrue(delete.isDelete)
        assertEquals(PlaybackSettingsKeys.AutoSkipCredits, delete.key)
        // Stamped with the profile and server it was made under, like a set,
        // so a profile or server switch before it lands drops it rather than
        // clearing someone else's value.
        assertEquals(activeProfileId, delete.profileId)
        assertEquals(serverUrl, delete.serverUrl)
        assertTrue(fakeFlusher.flushNowCount > flushesBefore, "the clear is pushed right away")
        assertEquals(emptySet(), store.deviceOverrideKeysFlow.first())
        assertFalse(store.autoSkipCreditsFlow.first())
    }

    @Test
    fun `using the profile setting clears every key the control writes`() = runTest {
        val api = FakeSettingsApi(mapOf(
            defaulted(PlaybackSettingsKeys.CellularPreferredQuality, JsonPrimitive("auto")),
            defaulted(PlaybackSettingsKeys.CellularMaxBitrateKbps, JsonPrimitive(10000)),
            defaulted(PlaybackSettingsKeys.IntroSkipMode, JsonPrimitive("ask")),
            defaulted(PlaybackSettingsKeys.AutoSkipIntro, JsonPrimitive(false)),
        ))
        val store = newStore(repository = SettingsRepository(api))
        store.setCellularQuality("1080p", 8000)
        store.setIntroSkipMode(IntroSkipMode.NEVER)

        store.resetDeviceSetting(PlaybackSettingsKeys.CellularPreferredQuality)
        store.resetDeviceSetting(PlaybackSettingsKeys.IntroSkipMode)

        val deleted = fakeFlusher.calls.filter { it.isDelete }.map { it.key }.toSet()
        assertEquals(
            setOf(
                PlaybackSettingsKeys.CellularPreferredQuality,
                PlaybackSettingsKeys.CellularMaxBitrateKbps,
                PlaybackSettingsKeys.IntroSkipMode,
                PlaybackSettingsKeys.AutoSkipIntro,
            ),
            deleted,
        )
        assertEquals(emptySet(), store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `the resolution and bitrate pickers go back to the profile separately`() = runTest {
        val api = FakeSettingsApi(mapOf(
            defaulted(PlaybackSettingsKeys.PreferredQuality, JsonPrimitive("auto")),
        ))
        val store = newStore(repository = SettingsRepository(api))
        store.setPreferredQuality("1080p")
        store.setMaxBitrateKbps(8000)

        store.resetDeviceSetting(PlaybackSettingsKeys.PreferredQuality)

        assertEquals(
            listOf(PlaybackSettingsKeys.PreferredQuality),
            fakeFlusher.calls.filter { it.isDelete }.map { it.key },
        )
        assertEquals(setOf(PlaybackSettingsKeys.MaxBitrateKbps), store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `no audio language preference clears the device value instead of storing null`() = runTest {
        val api = FakeSettingsApi(mapOf(defaulted(PlaybackSettingsKeys.AudioLanguage, JsonNull)))
        val store = newStore(repository = SettingsRepository(api))
        store.setAudioLanguage("ja")
        assertTrue(PlaybackSettingsKeys.AudioLanguage in store.deviceOverrideKeysFlow.first())

        store.setAudioLanguage("")

        val audio = fakeFlusher.calls.filter { it.key == PlaybackSettingsKeys.AudioLanguage }
        assertEquals(listOf(false, true), audio.map { it.isDelete }, "a PUT for ja, then a DELETE")
        assertFalse(PlaybackSettingsKeys.AudioLanguage in store.deviceOverrideKeysFlow.first())
        assertEquals("", store.audioLanguageFlow.first())
    }

    @Test
    fun `a refresh records which values this device holds itself`() = runTest {
        val api = FakeSettingsApi(
            effective = mapOf(
                stored(PlaybackSettingsKeys.AutoPlayNext, JsonPrimitive(false)),
                stored(PlaybackSettingsKeys.AutoSkipCredits, JsonPrimitive(true), scope = SettingScope.PROFILE.wire),
                defaulted(PlaybackSettingsKeys.IntroSkipMode, JsonPrimitive("ask")),
            ),
        )
        val store = newStore(repository = SettingsRepository(api))
        store.setIntroSkipMode(IntroSkipMode.NEVER)
        store.refreshFromServer()
        // Answered from the device scope only for auto-play; the intro-skip
        // write has landed (nothing pending), so the server's answer wins.
        assertEquals(setOf(PlaybackSettingsKeys.AutoPlayNext), store.deviceOverrideKeysFlow.first())

        // A write still queued keeps its marker: the response predates it.
        store.setAutoSkipCredits(false)
        fakeFlusher.pending = setOf(PlaybackSettingsKeys.AutoSkipCredits)
        store.refreshFromServer()
        assertEquals(
            setOf(PlaybackSettingsKeys.AutoPlayNext, PlaybackSettingsKeys.AutoSkipCredits),
            store.deviceOverrideKeysFlow.first(),
        )
    }

    @Test
    fun `device values are tracked per profile`() = runTest {
        var profile = "profile-a"
        val stores = mutableMapOf<String, DataStore<Preferences>>()
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(), legacyCache = fakeLegacyCache,
            getActiveProfileId = { profile }, getServerUrl = { serverUrl },
            getDeviceId = { "device" }, serverSettingsFlusher = fakeFlusher,
            dataStoreFactory = { _, id -> stores.getOrPut(id) {
                PreferenceDataStoreFactory.create(
                    produceFile = { File(tempFolder.root, "overrides_$id.preferences_pb") },
                )
            } },
        )
        store.setAutoSkipCredits(true)
        assertEquals(setOf(PlaybackSettingsKeys.AutoSkipCredits), store.deviceOverrideKeysFlow.first())
        profile = "profile-b"
        assertEquals(emptySet(), store.deviceOverrideKeysFlow.first())
        store.resetDeviceSetting(PlaybackSettingsKeys.AutoSkipCredits)
        assertEquals("profile-b", fakeFlusher.calls.last().profileId)
        profile = "profile-a"
        assertEquals(setOf(PlaybackSettingsKeys.AutoSkipCredits), store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `resetAllDeviceSettings clears the markers and reports whether the clears landed`() = runTest {
        val api = FakeSettingsApi(mapOf(defaulted(PlaybackSettingsKeys.AutoSkipCredits, JsonPrimitive(false))))
        val store = newStore(repository = SettingsRepository(api))
        store.setAutoSkipCredits(true)
        assertTrue(store.resetAllDeviceSettings())
        assertEquals(emptySet(), store.deviceOverrideKeysFlow.first())

        // Offline: the deletes stay queued, and the caller must not claim the
        // profile's settings already apply.
        store.setAutoSkipCredits(true)
        fakeFlusher.pending = setOf(PlaybackSettingsKeys.AutoSkipCredits)
        assertFalse(store.resetAllDeviceSettings())
        assertTrue(PlaybackSettingsKeys.AutoSkipCredits in store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `resetAllDeviceSettings does not report success when the server still has a device value`() = runTest {
        // The flusher drops a delete it cannot retry (a 401/403, a replaced
        // owner), so the queue comes back empty while the row survives.
        val api = FakeSettingsApi(
            effective = mapOf(
                PlaybackSettingsKeys.AutoSkipCredits to EffectiveSettingValue(
                    key = PlaybackSettingsKeys.AutoSkipCredits,
                    value = JsonPrimitive(true),
                    source = SettingScope.PROFILE_DEVICE.wire,
                    scope = SettingScope.PROFILE_DEVICE.wire,
                ),
            ),
        )
        val store = newStore(repository = SettingsRepository(api))
        store.setAutoSkipCredits(true)
        assertFalse(store.resetAllDeviceSettings())
        assertEquals(setOf(PlaybackSettingsKeys.AutoSkipCredits), store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `resetAllDeviceSettings does not confirm a reset for a profile switched away from mid-reset`() = runTest {
        val ownerA = org.siloserver.silo.network.AuthScopeSnapshot("server", "profile-a", serverUrl, "token-a", credentialEpoch = 1)
        var owner = ownerA
        val stores = mutableMapOf<String, DataStore<Preferences>>()
        // Profile B's answer: every device row is gone, which would confirm
        // the reset if it were read as profile A's.
        val api = FakeSettingsApi(
            effective = mapOf(defaulted(PlaybackSettingsKeys.AutoSkipCredits, JsonPrimitive(false))),
        )
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(), legacyCache = fakeLegacyCache,
            getActiveProfileId = { owner.profileId }, getServerUrl = { serverUrl },
            getDeviceId = { "device" }, serverSettingsFlusher = fakeFlusher,
            settingsRepository = SettingsRepository(api), getAuthScope = { owner },
            dataStoreFactory = { _, id -> stores.getOrPut(id) {
                PreferenceDataStoreFactory.create(
                    produceFile = { File(tempFolder.root, "reset_switch_$id.preferences_pb") },
                )
            } },
        )
        store.setAutoSkipCredits(true)
        // The user switches to profile B while the reset's refresh is in flight.
        api.onEffective = { owner = ownerA.copy(profileId = "profile-b", profileToken = "token-b") }

        assertFalse(store.resetAllDeviceSettings())
        assertEquals(listOf<org.siloserver.silo.network.AuthScopeSnapshot?>(ownerA), api.requestedAuthorities)
        // Profile A's store did not take profile B's answer either.
        owner = ownerA
        assertTrue(store.autoSkipCreditsFlow.first())
    }

    @Test
    fun `setSubtitleDeviceOverrideEnabled false enqueues delete and clears local flag`() = runTest {
        val repo = SettingsRepository(FakeSettingsApi())
        val store = newStore(repository = repo)
        // Enabling first writes the override.
        store.setSubtitleDeviceOverrideEnabled(true)
        assertTrue(store.subtitleUsesDeviceOverrideFlow.first())
        // Now disable.
        store.setSubtitleDeviceOverrideEnabled(false)
        assertFalse(store.subtitleUsesDeviceOverrideFlow.first())
        assertTrue(
            fakeFlusher.calls.any {
                it.isDelete && it.key == PlaybackSettingsKeys.SubtitleAppearance
            },
            "expected delete enqueued for subtitle_appearance",
        )
    }

    @Test
    fun `disabling subtitle override retains last custom appearance locally`() = runTest {
        val fallback = SubtitleAppearance.DEFAULT.copy(fontColor = "#00ff00")
        val repo = SettingsRepository(
            FakeSettingsApi(
                effective = mapOf(
                    // Resolves from the profile scope once the device
                    // override is deleted.
                    stored(
                        PlaybackSettingsKeys.SubtitleAppearance,
                        Json.parseToJsonElement(fallback.toJsonString()),
                        scope = SettingScope.PROFILE.wire,
                    ),
                ),
            ),
        )
        val store = newStore(repository = repo)
        val custom = SubtitleAppearance.DEFAULT.copy(
            fontSize = SubtitleFontSizePreset.XXLarge,
            fontColor = "#ff0000",
        )

        store.setSubtitleDeviceOverrideEnabled(true)
        store.setSubtitleAppearance(custom)
        store.setSubtitleDeviceOverrideEnabled(false)

        // The profile's appearance applies again; the device one is remembered.
        assertEquals(fallback, store.subtitleAppearanceFlow.first())
        assertEquals(custom, store.savedCustomSubtitleAppearanceFlow.first())
    }

    @Test
    fun `each quality picker writes and flushes only its own axis`() = runTest {
        val store = newStore()
        store.setPreferredQuality("1080p")
        assertEquals(listOf(PlaybackSettingsKeys.PreferredQuality), fakeFlusher.calls.map { it.key })
        assertEquals(setOf(PlaybackSettingsKeys.PreferredQuality), store.deviceOverrideKeysFlow.first())

        store.setMaxBitrateKbps(40_000)
        assertEquals(
            listOf(PlaybackSettingsKeys.PreferredQuality, PlaybackSettingsKeys.MaxBitrateKbps),
            fakeFlusher.calls.map { it.key },
        )
        assertEquals("1080p", store.preferredQualityFlow.first())
        assertEquals(40_000, store.maxBitrateKbpsFlow.first())
        assertEquals("40000", fakeFlusher.calls.last().value)
        assertEquals(
            setOf(PlaybackSettingsKeys.PreferredQuality, PlaybackSettingsKeys.MaxBitrateKbps),
            store.deviceOverrideKeysFlow.first(),
        )
    }

    @Test
    fun `no bitrate limit stores no cap`() = runTest {
        val store = newStore()
        store.setMaxBitrateKbps(6000)
        store.setMaxBitrateKbps(null)

        // null is uncapped, which the store spells as 0 — outside the
        // contract's range, so it can never read back as a real cap.
        assertEquals(null, store.maxBitrateKbpsFlow.first())
        assertEquals(
            "0",
            fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.MaxBitrateKbps }.value,
        )
    }

    @Test
    fun `a bitrate no picker offers reads back as stored`() = runTest {
        // Set through the API or another client: kept, not snapped to a choice.
        val store = newStore(
            repository = SettingsRepository(
                FakeSettingsApi(effective = mapOf(stored(PlaybackSettingsKeys.MaxBitrateKbps, JsonPrimitive(8_500)))),
            ),
        )
        store.refreshFromServer()

        assertEquals(8_500, store.maxBitrateKbpsFlow.first())
        val choices = org.siloserver.silo.model.settings.QualityChoices.bitrateChoices(store.maxBitrateKbpsFlow.first())
        assertEquals(1, choices.count { it.value == 8_500 })
    }

    @Test
    fun `theme music is off by default and the switches write this device's values`() = runTest {
        val store = newStore()
        assertEquals(false, store.themeMusicEnabledFlow.first())
        assertEquals(false, store.themeMusicLoopFlow.first())

        store.setThemeMusicEnabled(true)
        store.setThemeMusicLoop(true)

        assertEquals(true, store.themeMusicEnabledFlow.first())
        assertEquals(true, store.themeMusicLoopFlow.first())
        val flushed = fakeFlusher.calls.filterNot { it.isDelete }.associate { it.key to it.value }
        assertEquals("true", flushed[SettingKeys.UI_THEME_MUSIC_ENABLED])
        assertEquals("true", flushed[SettingKeys.UI_THEME_MUSIC_LOOP])
    }

    @Test
    fun `older server does not let a retained Off suppress next episode`() = runTest {
        var revision = capabilitiesAt(33)
        val store = brightnessStore({ revision }, FakeSettingsApi(), "next_up")
        store.refreshFromServer()
        store.setNextEpisodeMode(org.siloserver.silo.model.settings.NextEpisodeMode.Off)
        assertFalse(store.nextUpEnabledFlow.first())

        revision = capabilitiesAt(32)
        store.refreshFromServer()
        assertFalse(store.nextUpEnabledSupportedFlow.first())
        assertTrue(store.nextUpEnabledFlow.first())
        store.setNextEpisodeMode(org.siloserver.silo.model.settings.NextEpisodeMode.AutoPlay)
        assertTrue(store.nextUpEnabledFlow.first())
        assertTrue(store.autoPlayNextFlow.first())
    }

    @Test
    fun `a pending brightness edit does not suppress a refreshed subtitle style`() = runTest {
        val api = FakeSettingsApi()
        val store = newStore(repository = SettingsRepository(api))
        store.setSubtitleAppearance(SubtitleAppearance.DEFAULT.copy(fontColor = "#facc15"))
        val fresh = SubtitleAppearance.DEFAULT.copy(fontColor = "#ff0000")
        api.effective = mapOf(stored(PlaybackSettingsKeys.SubtitleAppearance, Json.parseToJsonElement(fresh.toJsonString())))
        fakeFlusher.pending = setOf(PlaybackSettingsKeys.SubtitleBrightness)
        store.refreshFromServer()
        assertEquals(fresh.fontColor, store.subtitleAppearanceFlow.first().fontColor)
    }

    @Test
    fun `reset retains a retry marker while support is unknown`() = runTest {
        val store = brightnessStore({ ApiResult.NetworkError(IllegalStateException("offline")) }, FakeSettingsApi(), "reset")
        store.setNextUpEnabled(false)
        fakeFlusher.pending = setOf(PlaybackSettingsKeys.NextUpEnabled)
        assertFalse(store.resetAllDeviceSettings())
        assertTrue(PlaybackSettingsKeys.NextUpEnabled in store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `theme music reset remains available until the clear lands`() = runTest {
        val key = PlaybackSettingsKeys.ThemeMusicEnabled
        val api = FakeSettingsApi(mapOf(defaulted(key, JsonPrimitive(false))))
        val store = newStore(repository = SettingsRepository(api))
        store.setThemeMusicEnabled(true)
        fakeFlusher.pending = setOf(key)
        store.resetDeviceSetting(key)
        assertTrue(key in store.deviceOverrideKeysFlow.first())
        fakeFlusher.pending = emptySet()
        store.resetDeviceSetting(key)
        assertFalse(key in store.deviceOverrideKeysFlow.first())
        assertFalse(store.themeMusicEnabledFlow.first())
    }

    // ---- Subtitle brightness (revision 32) -----------------------------

    private fun brightnessStore(
        revision: () -> ApiResult<org.siloserver.silo.model.settings.SettingsContractCapabilities>,
        api: FakeSettingsApi,
        file: String,
    ) = AndroidPlayerSettingsStore(
        context = mockContextStub(),
        legacyCache = fakeLegacyCache,
        getActiveProfileId = { activeProfileId },
        getServerUrl = { serverUrl },
        serverSettingsFlusher = fakeFlusher,
        settingsRepository = SettingsRepository(api),
        getDeviceId = { null },
        contractRevision = SettingsContractRevision({ revision() }, { serverUrl }),
        dataStoreFactory = { _, id ->
            PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_${file}_$id.preferences_pb") })
        },
    )

    @Test
    fun `subtitle brightness is read from a revision 32 server and left out for an older one`() = runTest {
        var revision = capabilitiesAt(31)
        val api = FakeSettingsApi(
            effective = mapOf(
                stored(
                    PlaybackSettingsKeys.SubtitleBrightness,
                    Json.parseToJsonElement("""{"sdr":100,"hdr":70,"dolbyVision":50}"""),
                    scope = SettingScope.PROFILE.wire,
                ),
            ),
        )
        val store = brightnessStore({ revision }, api, "brightness_read")

        store.refreshFromServer()
        assertTrue(PlaybackSettingsKeys.SubtitleBrightness !in api.requestedKeys, "a revision 31 server would 404 the batch")
        assertEquals(SubtitleBrightness.DEFAULT, store.subtitleBrightnessFlow.first())
        assertFalse(store.subtitleBrightnessSupportedFlow.first())

        revision = capabilitiesAt(32)
        store.refreshFromServer()
        assertTrue(PlaybackSettingsKeys.SubtitleBrightness in api.requestedKeys)
        assertEquals(SubtitleBrightness(sdr = 100, hdr = 70, dolbyVision = 50), store.subtitleBrightnessFlow.first())
        assertTrue(store.subtitleBrightnessSupportedFlow.first())
        assertFalse(store.subtitleBrightnessDeviceOverrideFlow.first(), "resolved from the profile")
    }

    @Test
    fun `a brightness edit saves to the profile as a JSON object string`() = runTest {
        val store = newStore()

        store.updateSubtitleBrightness { it.withRange(SubtitleDynamicRange.Hdr, 70) }

        val call = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleBrightness }
        assertEquals(SettingWriteScope.Profile(clearDevice = false), call.scope)
        assertEquals("""{"sdr":100,"hdr":70,"dolbyVision":100}""", call.value)
        assertEquals(70, store.subtitleBrightnessFlow.first().hdr)
        assertFalse(store.subtitleBrightnessDeviceOverrideFlow.first())
    }

    @Test
    fun `unified subtitle device toggle seeds complete appearance and brightness and clears sync on off`() = runTest {
        val store = newStore()
        val customAppearance = SubtitleAppearance.DEFAULT.copy(fontSize = SubtitleFontSizePreset.Large, fontColor = "#facc15")
        store.setSubtitleAppearance(customAppearance)
        store.updateSubtitleBrightness { it.withRange(SubtitleDynamicRange.DolbyVision, 40) }
        fakeFlusher.calls.clear()

        // Turning This device only ON must seed profile_device with COMPLETE effective
        // appearance AND COMPLETE {sdr, hdr, dolbyVision} brightness object.
        store.setSubtitleDeviceOverrideEnabled(true)

        val appearancePin = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleAppearance }
        val brightnessPin = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleBrightness }
        assertEquals(SettingWriteScope.Device, appearancePin.scope)
        assertEquals(customAppearance, SubtitleAppearance.decode(appearancePin.value.orEmpty()))
        assertEquals(SettingWriteScope.Device, brightnessPin.scope)
        assertEquals("""{"sdr":100,"hdr":100,"dolbyVision":40}""", brightnessPin.value)
        assertTrue(store.subtitleUsesDeviceOverrideFlow.first())
        assertTrue(store.subtitleBrightnessDeviceOverrideFlow.first())

        // Subsequent edits to brightness and appearance stay on this device.
        store.updateSubtitleBrightness { it.withRange(SubtitleDynamicRange.Hdr, 60) }
        assertEquals(SettingWriteScope.Device, fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleBrightness }.scope)
        store.updateSubtitleAppearance { it.copy(fontSize = SubtitleFontSizePreset.Small) }
        assertEquals(SettingWriteScope.Device, fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleAppearance }.scope)
        store.setSubtitleSyncMs(350)
        assertEquals(SettingWriteScope.Device, fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleSyncMs }.scope)

        fakeFlusher.calls.clear()
        // Turning This device only OFF deletes appearance, brightness, AND subtitle_sync_ms.
        store.setSubtitleDeviceOverrideEnabled(false)
        assertFalse(store.subtitleUsesDeviceOverrideFlow.first())
        assertFalse(store.subtitleBrightnessDeviceOverrideFlow.first())
        val deletedKeys = fakeFlusher.calls.filter { it.isDelete }.map { it.key }.toSet()
        assertTrue(PlaybackSettingsKeys.SubtitleAppearance in deletedKeys)
        assertTrue(PlaybackSettingsKeys.SubtitleBrightness in deletedKeys)
        assertTrue(PlaybackSettingsKeys.SubtitleSyncMs in deletedKeys)
    }

    @Test
    fun `a legacy brightness override stays local before the first refresh`() = runTest {
        val key = PlaybackSettingsKeys.SubtitleBrightness
        val store = newStoreSeededWith { prefs ->
            prefs[stringSetPreferencesKey("device_override_keys")] = setOf(key)
            prefs[booleanPreferencesKey(PlaybackSettingsKeys.SubtitleUsesDeviceOverride)] = false
            prefs[stringPreferencesKey(key)] = SubtitleBrightness(sdr = 90, hdr = 70, dolbyVision = 60).toJsonString()
        }

        store.updateSubtitleBrightness { it.withRange(SubtitleDynamicRange.Hdr, 50) }

        val edit = fakeFlusher.calls.single { it.key == key }
        assertEquals(SettingWriteScope.Device, edit.scope)
        assertEquals(SubtitleBrightness(sdr = 90, hdr = 50, dolbyVision = 60), SubtitleBrightness.decode(edit.value))
        assertTrue(store.subtitleUsesDeviceOverrideFlow.first())

        store.setSubtitleDeviceOverrideEnabled(false)
        assertFalse(store.subtitleUsesDeviceOverrideFlow.first())
        store.updateSubtitleBrightness { it.withRange(SubtitleDynamicRange.Hdr, 80) }
        assertEquals(SettingWriteScope.Profile(clearDevice = false), fakeFlusher.calls.last { it.key == key }.scope)
    }

    @Test
    fun `a refresh records a device brightness row as this device's unified subtitle override`() = runTest {
        val api = FakeSettingsApi(
            effective = mapOf(
                stored(
                    PlaybackSettingsKeys.SubtitleBrightness,
                    Json.parseToJsonElement("""{"hdr":55}"""),
                    scope = SettingScope.PROFILE_DEVICE.wire,
                ),
            ),
        )
        val store = brightnessStore({ capabilitiesAt(32) }, api, "brightness_device")

        store.refreshFromServer()

        assertTrue(store.subtitleBrightnessDeviceOverrideFlow.first())
        assertTrue(store.subtitleUsesDeviceOverrideFlow.first())
        assertEquals(SubtitleBrightness(sdr = 100, hdr = 55, dolbyVision = 100), store.subtitleBrightnessFlow.first())

        store.resetSubtitleBrightness()
        val reset = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.SubtitleBrightness }
        assertEquals(SettingWriteScope.Device, reset.scope, "the reset stays where the value lives")
        assertEquals(SubtitleBrightness.DEFAULT, SubtitleBrightness.decode(reset.value))
    }

    @Test
    fun `theme music is read from a revision 11 server and left out for an older one`() = runTest {
        var revision = capabilitiesAt(10)
        val contractRevision = SettingsContractRevision({ revision }, { serverUrl })
        val api = FakeSettingsApi(
            effective = mapOf(
                stored(SettingKeys.UI_THEME_MUSIC_ENABLED, JsonPrimitive(true)),
                stored(SettingKeys.UI_THEME_MUSIC_LOOP, JsonPrimitive(true)),
            ),
        )
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            settingsRepository = SettingsRepository(api),
            getDeviceId = { null },
            contractRevision = contractRevision,
            dataStoreFactory = { _, id ->
                PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_theme_$id.preferences_pb") })
            },
        )

        // An older server would refuse the whole batch over keys it lacks.
        store.refreshFromServer()
        assertTrue(api.requestedKeys.isNotEmpty())
        assertTrue(SettingKeys.UI_THEME_MUSIC_ENABLED !in api.requestedKeys)
        assertTrue(SettingKeys.UI_THEME_MUSIC_LOOP !in api.requestedKeys)
        assertEquals(false, store.themeMusicEnabledFlow.first())

        revision = capabilitiesAt(11)
        store.refreshFromServer()
        assertTrue(SettingKeys.UI_THEME_MUSIC_ENABLED in api.requestedKeys)
        assertEquals(true, store.themeMusicEnabledFlow.first())
        assertEquals(true, store.themeMusicLoopFlow.first())
    }

    @Test
    fun `cellular quality defaults to the Auto 10 Mbps preset`() = runTest {
        val store = newStore()

        assertEquals("auto", store.cellularPreferredQualityFlow.first())
        assertEquals(10_000, store.cellularMaxBitrateKbpsFlow.first())
    }

    @Test
    fun `a cellular preset writes both cellular axes and leaves the main pair alone`() = runTest {
        val store = newStore()
        store.setPreferredQuality("2160p")
        store.setCellularQuality("1080p", 3000)

        assertEquals("1080p", store.cellularPreferredQualityFlow.first())
        assertEquals(3000, store.cellularMaxBitrateKbpsFlow.first())
        assertEquals("2160p", store.preferredQualityFlow.first())
        assertEquals(null, store.maxBitrateKbpsFlow.first())
        val flushed = fakeFlusher.calls.filterNot { it.isDelete }.associate { it.key to it.value }
        assertEquals("1080p", flushed[PlaybackSettingsKeys.CellularPreferredQuality])
        assertEquals("3000", flushed[PlaybackSettingsKeys.CellularMaxBitrateKbps])

        // The uncapped presets (Auto, 4K) store no cap rather than the default.
        store.setCellularQuality("auto", null)
        assertEquals("auto", store.cellularPreferredQualityFlow.first())
        assertEquals(null, store.cellularMaxBitrateKbpsFlow.first())
        assertEquals("0", fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.CellularMaxBitrateKbps }.value)
    }

    @Test
    fun `cellular quality is read from a revision 20 server and left out for an older one`() = runTest {
        var revision = capabilitiesAt(19)
        val contractRevision = SettingsContractRevision({ revision }, { serverUrl })
        val api = FakeSettingsApi(
            effective = mapOf(
                stored(PlaybackSettingsKeys.CellularPreferredQuality, JsonPrimitive("480p")),
                stored(PlaybackSettingsKeys.CellularMaxBitrateKbps, JsonPrimitive(1_500)),
            ),
        )
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            settingsRepository = SettingsRepository(api),
            getDeviceId = { null },
            contractRevision = contractRevision,
            dataStoreFactory = { _, id ->
                PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_cell_$id.preferences_pb") })
            },
        )
        store.setCellularQuality("1080p", 6000)

        // An older server would refuse the whole batch over a key it lacks,
        // so the pair is not asked for, and the local choice still applies.
        store.refreshFromServer()
        assertTrue(api.requestedKeys.isNotEmpty())
        assertTrue(api.requestedKeys.none { it in org.siloserver.silo.model.settings.CellularQuality.KEYS })
        assertEquals("1080p", store.cellularPreferredQualityFlow.first())
        assertEquals(6000, store.cellularMaxBitrateKbpsFlow.first())

        // "Use profile setting" has no profile value to reach there, so the
        // contract default applies.
        store.resetDeviceSetting(PlaybackSettingsKeys.CellularPreferredQuality)
        assertEquals("auto", store.cellularPreferredQualityFlow.first())
        assertEquals(10_000, store.cellularMaxBitrateKbpsFlow.first())

        revision = capabilitiesAt(20)
        store.refreshFromServer()
        assertTrue(api.requestedKeys.containsAll(org.siloserver.silo.model.settings.CellularQuality.KEYS))
        assertEquals("480p", store.cellularPreferredQualityFlow.first())
        assertEquals(1_500, store.cellularMaxBitrateKbpsFlow.first())
    }

    @Test
    fun `using the profile setting for cellular quality before the revision is known still resets it`() = runTest {
        fun storeAt(revision: () -> ApiResult<org.siloserver.silo.model.settings.SettingsContractCapabilities>, name: String) = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            settingsRepository = SettingsRepository(FakeSettingsApi()),
            getDeviceId = { null },
            contractRevision = SettingsContractRevision({ revision() }, { serverUrl }),
            dataStoreFactory = { _, id ->
                PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_cell_${name}_$id.preferences_pb") })
            },
        )

        // Nothing has read the revision yet; the server turns out to be 19,
        // which drops the delete and never sends the key back.
        val older = storeAt({ capabilitiesAt(19) }, "older")
        older.setCellularQuality("1080p", 6_000)
        older.resetDeviceSetting(PlaybackSettingsKeys.CellularPreferredQuality)
        older.refreshFromServer()
        assertEquals("auto", older.cellularPreferredQualityFlow.first())
        assertEquals(10_000, older.cellularMaxBitrateKbpsFlow.first())

        // Offline, the default applies until a server that stores the pair
        // answers with the profile's value.
        val offline = storeAt({ ApiResult.NetworkError(IllegalStateException("offline")) }, "offline")
        offline.setCellularQuality("1080p", 6_000)
        offline.resetDeviceSetting(PlaybackSettingsKeys.CellularPreferredQuality)
        assertEquals("auto", offline.cellularPreferredQualityFlow.first())
        assertEquals(10_000, offline.cellularMaxBitrateKbpsFlow.first())
    }

    @Test
    fun `a cellular choice made while a reset waits on the server is kept`() = runTest {
        val probing = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            settingsRepository = SettingsRepository(FakeSettingsApi()),
            getDeviceId = { null },
            contractRevision = SettingsContractRevision(
                {
                    probing.complete(Unit)
                    answer.await()
                    capabilitiesAt(19)
                },
                { serverUrl },
            ),
            dataStoreFactory = { _, id ->
                PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_cell_race_$id.preferences_pb") })
            },
        )
        store.setCellularQuality("1080p", 6_000)

        val reset = launch { store.resetDeviceSetting(PlaybackSettingsKeys.CellularPreferredQuality) }
        probing.await()
        // The user picks again while the server has not answered.
        store.setCellularQuality("480p", 1_500)
        answer.complete(Unit)
        reset.join()

        assertEquals("480p", store.cellularPreferredQualityFlow.first())
        assertEquals(1_500, store.cellularMaxBitrateKbpsFlow.first())
        assertTrue(PlaybackSettingsKeys.CellularPreferredQuality in store.deviceOverrideKeysFlow.first())
        val last = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.CellularPreferredQuality }
        assertFalse(last.isDelete, "the newer choice is the last write for the key")
        assertEquals("480p", last.value)
    }

    @Test
    fun `a cellular choice made against an older server reaches it once it upgrades`() = runTest {
        var revision = capabilitiesAt(19)
        val contractRevision = SettingsContractRevision({ revision }, { serverUrl })
        // Upgraded, the server has nothing stored for this device yet.
        val api = FakeSettingsApi(
            effective = mapOf(
                defaulted(PlaybackSettingsKeys.CellularPreferredQuality, JsonPrimitive("720p")),
                defaulted(PlaybackSettingsKeys.CellularMaxBitrateKbps, JsonPrimitive(2_000)),
            ),
        )
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            settingsRepository = SettingsRepository(api),
            getDeviceId = { null },
            contractRevision = contractRevision,
            dataStoreFactory = { _, id ->
                PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_cell_upgrade_$id.preferences_pb") })
            },
        )
        store.refreshFromServer()
        // The flusher drops these for the revision 19 server.
        store.setCellularQuality("480p", 1_500)
        fakeFlusher.calls.clear()

        revision = capabilitiesAt(20)
        store.refreshFromServer()

        assertEquals("480p", store.cellularPreferredQualityFlow.first())
        assertEquals(1_500, store.cellularMaxBitrateKbpsFlow.first())
        assertEquals(
            mapOf(
                PlaybackSettingsKeys.CellularPreferredQuality to "480p",
                PlaybackSettingsKeys.CellularMaxBitrateKbps to "1500",
            ),
            fakeFlusher.calls.filterNot { it.isDelete }.associate { it.key to it.value },
            "sent again now that the server stores them",
        )
        assertTrue(PlaybackSettingsKeys.CellularPreferredQuality in store.deviceOverrideKeysFlow.first())

        // Once the server shows them stored for this device, its answer applies
        // again, including a later clear made elsewhere.
        api.effective = mapOf(
            stored(PlaybackSettingsKeys.CellularPreferredQuality, JsonPrimitive("480p")),
            stored(PlaybackSettingsKeys.CellularMaxBitrateKbps, JsonPrimitive(1_500)),
        )
        store.refreshFromServer()
        api.effective = mapOf(
            stored(PlaybackSettingsKeys.CellularPreferredQuality, JsonPrimitive("1080p"), scope = SettingScope.PROFILE.wire),
            stored(PlaybackSettingsKeys.CellularMaxBitrateKbps, JsonPrimitive(6_000), scope = SettingScope.PROFILE.wire),
        )
        store.refreshFromServer()
        assertEquals("1080p", store.cellularPreferredQualityFlow.first())
        assertEquals(6_000, store.cellularMaxBitrateKbpsFlow.first())
        assertFalse(PlaybackSettingsKeys.CellularPreferredQuality in store.deviceOverrideKeysFlow.first())
    }

    @Test
    fun `the buffering mode follows the server only when its manifest has the setting`() = runTest {
        var keys: Set<String> = setOf(PlaybackSettingsKeys.PreferredQuality)
        var contract = capabilitiesAt(30)
        val api = FakeSettingsApi(
            effective = mapOf(stored(PlaybackSettingsKeys.BufferingQualityMode, JsonPrimitive("ask"))),
        )
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            settingsRepository = SettingsRepository(api),
            getDeviceId = { null },
            // A later revision than the setting's, so only the key's presence can tell.
            contractRevision = SettingsContractRevision({ contract }, { serverUrl }, { ApiResult.Success(keys) }),
            dataStoreFactory = { _, id ->
                PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_bq_$id.preferences_pb") })
            },
        )
        store.setBufferingQualityMode(org.siloserver.silo.domain.player.BufferingQualityMode.NEVER)
        assertEquals(org.siloserver.silo.domain.player.BufferingQualityMode.NEVER, store.bufferingQualityModeFlow.first(), "the last mode seen, until the manifest is read")

        // A server without the setting: the row hides and nothing on this device stands in for it.
        store.refreshFromServer()
        assertTrue(api.requestedKeys.isNotEmpty())
        assertFalse(PlaybackSettingsKeys.BufferingQualityMode in api.requestedKeys)
        assertFalse(store.bufferingQualityModeSupportedFlow.first())
        assertEquals(org.siloserver.silo.domain.player.BufferingQualityMode.ALWAYS, store.bufferingQualityModeFlow.first())

        // The server upgrades to a contract with the setting.
        keys = keys + PlaybackSettingsKeys.BufferingQualityMode
        contract = capabilitiesAt(31)
        store.refreshFromServer()
        assertTrue(PlaybackSettingsKeys.BufferingQualityMode in api.requestedKeys)
        assertTrue(store.bufferingQualityModeSupportedFlow.first())
    }

    @Test
    fun `cellular quality is left out of the batch while the server revision is unknown`() = runTest {
        val contractRevision = SettingsContractRevision(
            { ApiResult.NetworkError(IllegalStateException("offline")) },
            { serverUrl },
        )
        val api = FakeSettingsApi()
        val store = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl },
            serverSettingsFlusher = fakeFlusher,
            settingsRepository = SettingsRepository(api),
            getDeviceId = { null },
            contractRevision = contractRevision,
            dataStoreFactory = { _, id ->
                PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_cell_unknown_$id.preferences_pb") })
            },
        )

        store.refreshFromServer()

        assertTrue(api.requestedKeys.contains(PlaybackSettingsKeys.PreferredQuality))
        assertTrue(api.requestedKeys.none { it in org.siloserver.silo.model.settings.CellularQuality.KEYS })
    }

    @Test
    fun `a legacy compound quality normalizes on read and on write`() = runTest {
        val store = newStore()
        // The bitrate a compound value encoded lives on its own axis now;
        // handing "1080p-high" to the player or the server would be refused.
        store.setPreferredQuality("1080p-high")

        assertEquals("1080p", store.preferredQualityFlow.first())
        assertEquals(
            "1080p",
            fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.PreferredQuality }.value,
        )
    }

    @Test
    fun `a refresh resolving no bitrate clears a stale local cap`() = runTest {
        val repo = SettingsRepository(
            FakeSettingsApi(
                effective = mapOf(
                    stored(PlaybackSettingsKeys.PreferredQuality, JsonPrimitive("720p")),
                    defaulted(PlaybackSettingsKeys.MaxBitrateKbps, JsonNull),
                ),
            ),
        )
        val store = newStore(repository = repo)
        store.setPreferredQuality("1080p")
        store.setMaxBitrateKbps(10000)

        store.refreshFromServer()

        assertEquals("720p", store.preferredQualityFlow.first())
        assertEquals(
            null,
            store.maxBitrateKbpsFlow.first(),
            "a null bitrate must clear the cap, not leave the previous one throttling playback",
        )
    }

    @Test
    fun `a value stored under a pre-cutover key name survives the rename`() = runTest {
        // The upgrade case. Both keys were renamed by the settings cutover, and
        // both read local-first — subtitle appearance drives downloaded
        // playback with no server in the loop — so an orphaned slot is a
        // silently reverted preference, not just a stale cache.
        val appearance = SubtitleAppearance.DEFAULT
            .copy(fontSize = SubtitleFontSizePreset.XXLarge)
            .toJsonString()
        val store = newStoreSeededWith { prefs ->
            prefs[stringPreferencesKey("subtitle_appearance")] = appearance
            prefs[intPreferencesKey("player.next_up_prompt_seconds")] = 12
        }

        assertEquals(SubtitleFontSizePreset.XXLarge, store.subtitleAppearanceFlow.first().fontSize)
        assertEquals(12, store.nextUpPromptSecondsFlow.first())
    }

    @Test
    fun `the rename migration never overwrites a value already under the new key`() = runTest {
        // A canonical refresh or a fresh edit outranks whatever the pre-rename
        // build left on disk; copying over it would revert the newer value.
        val store = newStoreSeededWith { prefs ->
            prefs[intPreferencesKey("player.next_up_prompt_seconds")] = 12
            prefs[intPreferencesKey(PlaybackSettingsKeys.NextUpPromptSeconds)] = 45
        }

        assertEquals(45, store.nextUpPromptSecondsFlow.first())
    }

    @Test
    fun `writes are stamped with the server they were authored against`() = runTest {
        // The flusher is application-scoped and its requests are relative, so a
        // queued op that outlives a server switch can only be told apart by the
        // origin the store stamps on it here.
        val store = newStore()
        store.setIntroSkipMode(IntroSkipMode.ALWAYS)

        val call = fakeFlusher.calls.last { it.key == PlaybackSettingsKeys.IntroSkipMode }
        assertEquals(serverUrl, call.serverUrl)
    }

    @Test
    fun `a granular subtitle field projects into the composite on flush`() = runTest {
        // A granular slot written WITHOUT a composite write — the state an
        // upgrading user lands in, because ensureMigrated imports each legacy
        // `subtitle.*` value straight into its granular slot. The contract has
        // no key for those fields, so this is the only path that carries them
        // to the server.
        fakeLegacyCache.putString(serverUrl, PlaybackSettingsKeys.SubtitleFontSize, "xxlarge")
        fakeLegacyCache.putString(serverUrl, PlaybackSettingsKeys.SubtitleTextColor, "#ff0000")
        val store = newStore()
        // Touch a flow so the migration import runs, then start clean.
        store.subtitleAppearanceFlow.first()
        fakeFlusher.calls.clear()

        store.flushProjectedSubtitleAppearance()

        val enqueued = fakeFlusher.calls.lastOrNull { it.key == PlaybackSettingsKeys.SubtitleAppearance }
        assertTrue(
            enqueued != null,
            "a granular edit that never reaches the composite is device-local forever",
        )
        val sent = SubtitleAppearance.decode(enqueued.value.orEmpty())
        assertEquals(SubtitleFontSizePreset.XXLarge, sent.fontSize)
        assertEquals("#ff0000", sent.fontColor)
    }

    @Test
    fun `a granular subtitle field overlays the composite on read`() = runTest {
        // The other half of the projection: until the flush catches up, the
        // granular slot is the newer edit and reads must show it, or the
        // settings screen renders the value the user just replaced.
        fakeLegacyCache.putString(serverUrl, PlaybackSettingsKeys.SubtitleFontSize, "small")
        val store = newStore()

        assertEquals(SubtitleFontSizePreset.Small, store.subtitleAppearanceFlow.first().fontSize)
    }

    @Test
    fun `flushing an unchanged projection enqueues nothing`() = runTest {
        val store = newStore()
        store.setSubtitleAppearance(
            SubtitleAppearance.DEFAULT.copy(fontSize = SubtitleFontSizePreset.XXLarge),
        )
        fakeFlusher.calls.clear()

        store.flushProjectedSubtitleAppearance()

        assertTrue(
            fakeFlusher.calls.none { it.key == PlaybackSettingsKeys.SubtitleAppearance },
            "an unchanged projection must not enqueue a redundant write",
        )
    }

    @Test
    fun `flushPendingDeviceSettings delegates to flusher flushNow`() = runTest {
        val store = newStore()
        store.flushPendingDeviceSettings()
        assertEquals(1, fakeFlusher.flushNowCount)
    }

    @Test
    fun `the connection path writer sets the saved account's value, whatever its profile or address, and no other account's`() = runTest {
        val shared = org.siloserver.silo.common.profiles.InMemoryPrefs()
        val first = "11111111-1111-4111-8111-111111111111"
        val second = "22222222-2222-4222-8222-222222222222"
        fun store(profileId: String?, url: String?) = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { profileId },
            getServerUrl = { url },
            serverSettingsFlusher = fakeFlusher,
            getActiveAccountId = { first },
            accountDevicePrefs = { shared },
            dataStoreFactory = { _, id -> PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_write_$id.preferences_pb") }) },
        )
        store("p1", "https://a.example").setConnectionPath(first, CONNECTION_PATH_DIRECT_ONLY)
        for ((profileId, url) in listOf("p1" to "https://a.example", "p2" to "https://a.example", null to null, "p1" to "https://b.example")) {
            assertEquals(CONNECTION_PATH_DIRECT_ONLY, store(profileId, url).connectionPathFlow(first).first(), "$profileId $url")
        }
        assertEquals(CONNECTION_PATH_AUTOMATIC, store("p1", "https://a.example").connectionPathFlow(second).first())
        // Written from another profile, it changes the same account's value; an unknown value is automatic.
        store("p2", "https://b.example").setConnectionPath(first, "sideways")
        assertEquals(CONNECTION_PATH_AUTOMATIC, store("p1", "https://a.example").connectionPathFlow(first).first())
        assertEquals(setOf(first), org.siloserver.silo.common.store.AccountScopedKeys.accountIdsIn(shared.all.keys.single()))
    }

    @Test
    fun `setThemeMusicMode writes ui theme_music_enabled then ui theme_music_loop in order`() = runTest {
        val store = newStore()

        store.setThemeMusicMode(org.siloserver.silo.model.settings.ThemeMusicMode.Loop)
        assertEquals(
            listOf(
                SettingKeys.UI_THEME_MUSIC_ENABLED to "true",
                SettingKeys.UI_THEME_MUSIC_LOOP to "true",
            ),
            fakeFlusher.calls.map { it.key to it.value },
        )
        assertTrue(store.themeMusicEnabledFlow.first())
        assertTrue(store.themeMusicLoopFlow.first())

        fakeFlusher.calls.clear()
        store.setThemeMusicMode(org.siloserver.silo.model.settings.ThemeMusicMode.Once)
        assertEquals(
            listOf(
                SettingKeys.UI_THEME_MUSIC_ENABLED to "true",
                SettingKeys.UI_THEME_MUSIC_LOOP to "false",
            ),
            fakeFlusher.calls.map { it.key to it.value },
        )

        fakeFlusher.calls.clear()
        store.setThemeMusicMode(org.siloserver.silo.model.settings.ThemeMusicMode.Off)
        assertEquals(
            listOf(
                SettingKeys.UI_THEME_MUSIC_ENABLED to "false",
                SettingKeys.UI_THEME_MUSIC_LOOP to "false",
            ),
            fakeFlusher.calls.map { it.key to it.value },
        )
    }

    @Test
    fun `setNextEpisodeMode writes playback next_up_enabled and auto_play_next`() = runTest {
        val store = newStore()

        store.setNextEpisodeMode(org.siloserver.silo.model.settings.NextEpisodeMode.Off)
        assertEquals(
            listOf(
                PlaybackSettingsKeys.NextUpEnabled to "false",
                PlaybackSettingsKeys.AutoPlayNext to "false",
            ),
            fakeFlusher.calls.map { it.key to it.value },
        )
        assertFalse(store.nextUpEnabledFlow.first())
        assertFalse(store.autoPlayNextFlow.first())

        fakeFlusher.calls.clear()
        store.setNextEpisodeMode(org.siloserver.silo.model.settings.NextEpisodeMode.Ask)
        assertEquals(
            listOf(
                PlaybackSettingsKeys.NextUpEnabled to "true",
                PlaybackSettingsKeys.AutoPlayNext to "false",
            ),
            fakeFlusher.calls.map { it.key to it.value },
        )

        fakeFlusher.calls.clear()
        store.setNextEpisodeMode(org.siloserver.silo.model.settings.NextEpisodeMode.AutoPlay)
        assertEquals(
            listOf(
                PlaybackSettingsKeys.NextUpEnabled to "true",
                PlaybackSettingsKeys.AutoPlayNext to "true",
            ),
            fakeFlusher.calls.map { it.key to it.value },
        )
    }

    @Test
    fun `card presentation write at profile_client also clears any stale profile_device override`() = runTest {
        val client = io.ktor.client.HttpClient()
        var failDelete = true
        val ops = mutableListOf<String>()
        val api = object : SettingsApi(
            org.siloserver.silo.network.apiv2.SettingsV2Api(
                client,
                org.siloserver.silo.network.TokenManagerImpl(),
                ApiV2Gate.Unrestricted,
            ),
        ) {
            override suspend fun getContractCapabilities() = ApiResult.Success(
                org.siloserver.silo.model.settings.SettingsContractCapabilities(
                    apiVersion = 1,
                    manifestRevision = 37,
                    supportsBatchedEffective = true,
                ),
            )

            override suspend fun getEffectiveValues(
                keys: List<String>,
                libraryIds: List<Int>,
                seriesIds: List<String>,
                authority: org.siloserver.silo.network.AuthScopeSnapshot?,
            ) = ApiResult.Success(
                EffectiveSettingValuesResponse(
                    settings = listOf(
                        EffectiveSettingValue(
                            key = "ui.card_presentation",
                            value = org.siloserver.silo.model.settings.CardPresentation(
                                posterSize = org.siloserver.silo.model.settings.CardPosterSize.Compact,
                            ).toJsonElement(),
                            source = "profile_device",
                        ),
                    ),
                ),
            )

            override suspend fun putValue(
                key: String,
                scope: SettingScopeIdentity,
                value: JsonElement,
                profileId: String?,
                authority: org.siloserver.silo.network.AuthScopeSnapshot?,
            ): ApiResult<org.siloserver.silo.model.settings.StoredSettingValue> {
                ops += "put:${scope.scope.wire}"
                return ApiResult.Success(
                    org.siloserver.silo.model.settings.StoredSettingValue(key, scope.scope.wire, value = value),
                )
            }

            override suspend fun deleteValue(
                key: String,
                scope: SettingScopeIdentity,
                profileId: String?,
                authority: org.siloserver.silo.network.AuthScopeSnapshot?,
            ): ApiResult<Unit> {
                assertEquals("profile", authority?.profileId)
                ops += "delete:${scope.scope.wire}"
                return if (failDelete) ApiResult.Error(503, "unavailable", "Retry") else ApiResult.Success(Unit)
            }
        }
        try {
            val store = DefaultCardPresentationStore(
                FakeLegacyCache.stubContext(),
                SettingsRepository(api),
                this,
                { "profile" },
                { "https://example.invalid" },
                { null },
                captureAuthority = { org.siloserver.silo.network.AuthScopeSnapshot("server", "profile", "https://example.invalid", null) },
            )
            store.refresh()
            assertEquals(CardPresentationSource.DeviceOverride, store.state.value.source)

            store.set(
                org.siloserver.silo.model.settings.CardPresentation(
                    posterSize = org.siloserver.silo.model.settings.CardPosterSize.Large,
                ),
                deviceOnly = false,
            )
            advanceUntilIdle()
            assertEquals(CardPresentationSource.DeviceOverride, store.state.value.source)
            assertEquals(org.siloserver.silo.model.settings.CardPosterSize.Compact, store.state.value.presentation.posterSize)
            assertEquals("Retry", store.lastError.value)

            failDelete = false
            ops.clear()
            store.set(
                org.siloserver.silo.model.settings.CardPresentation(
                    posterSize = org.siloserver.silo.model.settings.CardPosterSize.Large,
                ),
                deviceOnly = false,
            )
            advanceUntilIdle()

            assertEquals(listOf("put:profile_client", "delete:profile_device"), ops)
            assertEquals(CardPresentationSource.ClientFamily, store.state.value.source)
            assertEquals(
                org.siloserver.silo.model.settings.CardPosterSize.Large,
                store.state.value.presentation.posterSize,
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun `showAudiobooks defaults on and passOutThreshold preserves values up to 20`() = runTest {
        val store = newStore()
        assertTrue(store.showAudiobooksFlow.first())

        store.setPassOutThreshold(12)
        assertEquals(12, store.passOutThresholdFlow.first())
        store.setPassOutThreshold(20)
        assertEquals(20, store.passOutThresholdFlow.first())
        store.setPassOutThreshold(25)
        assertEquals(20, store.passOutThresholdFlow.first())
    }

    /**
     * `Context` is needed by the AndroidPlayerSettingsStore constructor only as a
     * fallback for the default `dataStoreFactory`. Our tests inject a custom
     * factory, so the Context is never dereferenced — return a stub that
     * triggers a useful failure if anything ever does touch it.
     */
    @Test
    fun `the connection path is the saved account's on this device, whatever its profile or address`() = runTest {
        val shared = org.siloserver.silo.common.profiles.InMemoryPrefs()
        val first = "11111111-1111-4111-8111-111111111111"
        val second = "22222222-2222-4222-8222-222222222222"
        shared.edit().putString(AccountDeviceSettings.key(first, SettingKeys.PLAYBACK_CONNECTION_PATH), "direct_only").commit()
        fun store(profileId: String?, url: String?) = AndroidPlayerSettingsStore(
            context = mockContextStub(),
            legacyCache = fakeLegacyCache,
            getActiveProfileId = { profileId },
            getServerUrl = { url },
            serverSettingsFlusher = fakeFlusher,
            getActiveAccountId = { first },
            accountDevicePrefs = { shared },
            dataStoreFactory = { _, id -> PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "ds_path_$id.preferences_pb") }) },
        )
        for ((profileId, url) in listOf("p1" to "https://a.example", "p2" to "https://a.example", null to null, "p1" to "https://b.example")) {
            assertEquals("direct_only", store(profileId, url).connectionPathFlow(first).first(), "$profileId $url")
        }
        assertEquals(CONNECTION_PATH_AUTOMATIC, store("p1", "https://a.example").connectionPathFlow(second).first())
        // The key carries the account's token, so the account's sign-out purge removes it.
        assertEquals(setOf(first), org.siloserver.silo.common.store.AccountScopedKeys.accountIdsIn(shared.all.keys.single()))
    }

    private fun mockContextStub(): android.content.Context {
        return object : android.content.ContextWrapper(null) {}
    }
}

private class FakeServerSettingsFlusher : ServerSettingsFlusher {
    data class Call(
        val profileId: String,
        val key: String,
        val value: String?,
        val isDelete: Boolean,
        val serverUrl: String,
        val scope: SettingWriteScope = SettingWriteScope.Device,
        val onlyWhereStoredPerProfile: Boolean = false,
    )
    val calls = mutableListOf<Call>()
    var flushNowCount: Int = 0
    override fun enqueue(
        profileId: String,
        key: String,
        value: String,
        serverUrl: String,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        scope: SettingWriteScope,
    ) {
        calls.add(Call(profileId, key, value, isDelete = false, serverUrl = serverUrl, scope = scope))
    }

    override fun enqueueDelete(
        profileId: String,
        key: String,
        serverUrl: String,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        onlyWhereStoredPerProfile: Boolean,
    ) {
        calls.add(
            Call(
                profileId, key, value = null, isDelete = true, serverUrl = serverUrl,
                onlyWhereStoredPerProfile = onlyWhereStoredPerProfile,
            ),
        )
    }

    override suspend fun flushNow() {
        flushNowCount++
    }

    /** Keys whose write is still queued after a flush, as offline would leave them. */
    var pending: Set<String> = emptySet()
    override fun pendingKeys(profileId: String): Set<String> = pending
}

/**
 * Delegates to a real DataStore, but once [armed] holds the first edit's
 * return until the second edit has returned. The commits themselves stay in
 * submission order; only the callers resume in reverse.
 */
private class ReturnGatedDataStore(
    private val delegate: DataStore<Preferences>,
) : DataStore<Preferences> {
    @Volatile var armed = false
    private val edits = java.util.concurrent.atomic.AtomicInteger()
    private val secondReturned = kotlinx.coroutines.CompletableDeferred<Unit>()

    override val data: kotlinx.coroutines.flow.Flow<Preferences> = delegate.data

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        if (!armed) return delegate.updateData(transform)
        val index = edits.incrementAndGet()
        val result = delegate.updateData(transform)
        when (index) {
            1 -> secondReturned.await()
            2 -> secondReturned.complete(Unit)
        }
        return result
    }
}

/** One canned entry: a value stored at [scope] (default: profile_device). */
private fun stored(
    key: String,
    value: JsonElement,
    scope: String = SettingScope.PROFILE_DEVICE.wire,
): Pair<String, EffectiveSettingValue> =
    key to EffectiveSettingValue(key = key, value = value, source = scope, scope = scope)

/** One canned entry resolving to the contract default (nothing stored). */
private fun defaulted(key: String, value: JsonElement): Pair<String, EffectiveSettingValue> =
    key to EffectiveSettingValue(
        key = key,
        value = value,
        source = EffectiveSettingValue.SOURCE_DEFAULT,
    )

/** Stub SettingsApi returning canned canonical effective values; HttpClient never used. */
private class FakeSettingsApi(
    effective: Map<String, EffectiveSettingValue> = emptyMap(),
) : SettingsApi(org.siloserver.silo.network.apiv2.SettingsV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted)) {
    // Mutable so a single test can simulate the server's response
    // changing between two `refreshFromServer` calls without standing
    // up a second DataStore over the same file.
    var effective: Map<String, EffectiveSettingValue> = effective
    var requestedKeys: List<String> = emptyList()
    val requestedAuthorities = mutableListOf<org.siloserver.silo.network.AuthScopeSnapshot?>()

    /** Runs while a request is in flight, before it is answered. */
    var onEffective: () -> Unit = {}

    override suspend fun getEffectiveValues(
        keys: List<String>,
        libraryIds: List<Int>,
        seriesIds: List<String>,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
    ): ApiResult<EffectiveSettingValuesResponse> {
        requestedKeys = keys
        requestedAuthorities += authority
        onEffective()
        // Like the server: answer only the keys this contract knows.
        val entries = keys.mapNotNull { effective[it] }
        return ApiResult.Success(EffectiveSettingValuesResponse(settings = entries, revision = 1))
    }

}

/**
 * In-memory stand-in for [AndroidServerSettingsCache] — bypasses the
 * SharedPreferences-backed implementation that requires a real Context.
 */
private class FakeLegacyCache : AndroidServerSettingsCache(stubContext()) {
    private val map = mutableMapOf<String, String>()
    private fun composite(serverUrl: String, key: String) = "${serverUrl.trimEnd('/')}|$key"

    override fun getString(serverUrl: String, key: String, defaultValue: String): String =
        map[composite(serverUrl, key)] ?: defaultValue

    override fun putString(serverUrl: String, key: String, value: String) {
        map[composite(serverUrl, key)] = value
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

/** Minimal SharedPreferences stub for the legacy-cache super constructor. */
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
