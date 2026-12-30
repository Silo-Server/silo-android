package org.siloserver.silo.common.settings

import org.siloserver.silo.network.apiv2.ApiV2Gate

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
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
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.SubtitleFontSizePreset
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.repository.SettingsRepository
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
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
        revision: SettingsContractRevision? = null,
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
            contractRevision = revision,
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

    private fun capabilitiesAt(revision: Int): ApiResult<org.siloserver.silo.model.settings.SettingsContractCapabilities> =
        ApiResult.Success(
            org.siloserver.silo.model.settings.SettingsContractCapabilities(
                apiVersion = 1, manifestRevision = revision, supportsBatchedEffective = true,
            ),
        )

    @Test
    fun `Profile 7 HDR10 fallback defaults off before the first refresh`() = runTest {
        // The contract default is false; reading true before hydration (or
        // offline) sent Profile 7 sources down the HDR10 path.
        assertFalse(newStore().dvProfile7HDR10FallbackFlow.first())
        assertFalse(newStore(profileId = null).dvProfile7HDR10FallbackFlow.first())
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

    // ---- Server-sync surface ------------------------------------------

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

    /**
     * `Context` is needed by the AndroidPlayerSettingsStore constructor only as a
     * fallback for the default `dataStoreFactory`. Our tests inject a custom
     * factory, so the Context is never dereferenced — return a stub that
     * triggers a useful failure if anything ever does touch it.
     */
    private fun mockContextStub(): android.content.Context {
        return object : android.content.ContextWrapper(null) {}
    }

    // ---- The preset, and where this device moved the subtitles ---------------

    private val placeKey = PlaybackSettingsKeys.SubtitlePlace

    /** The server's revision, already asked for; [manifest] null: it can't be reached. */
    private suspend fun revision(manifest: Int? = 40) = SettingsContractRevision(
        {
            manifest?.let { ApiResult.Success(SettingsContractCapabilities(apiVersion = 1, manifestRevision = it, supportsBatchedEffective = true)) }
                ?: ApiResult.NetworkError(IllegalStateException("offline"))
        },
        { serverUrl },
    ).also { runCatching { it.storesKey(serverUrl, placeKey) } }

    private suspend fun AndroidPlayerSettingsStore.place() = subtitlePlacementFlow.first()

    @Test
    fun `a move is this device's alone and a reset returns to the preset`() = runTest {
        val store = newStore(deviceId = "device", revision = revision())
        store.updateSubtitleAppearance { it.copy(position = SubtitlePositionPreset.LowerThird) }
        val owner = store.place().owner
        fakeFlusher.calls.clear()

        val moved = SubtitlePlacement(SubtitlePositionPreset.LowerThird, x = -4, y = 80)
        assertTrue(store.moveSubtitles(owner, moved))
        assertEquals(OwnedSubtitlePlacement(owner, moved, hasRow = true), store.place())
        val sent = fakeFlusher.calls.single()
        assertEquals(placeKey to SettingWriteScope.Device, sent.key to sent.scope)
        assertEquals(Json.parseToJsonElement("{\"positionX\":-4,\"positionY\":80}"), Json.parseToJsonElement(sent.value.orEmpty()))
        store.updateSubtitleAppearance { it.copy(fontColor = "#ffff00") }
        assertEquals(moved, store.place().placement)

        fakeFlusher.calls.clear()
        assertTrue(store.moveSubtitles(owner, moved.unmoved()))
        assertEquals(OwnedSubtitlePlacement(owner, moved.unmoved(), hasRow = false), store.place())
        assertEquals(listOf(placeKey to true), fakeFlusher.calls.map { it.key to it.isDelete }, "the preset is not written")
        assertEquals("#ffff00", store.subtitleAppearanceFlow.first().fontColor)
    }

    @Test
    fun `a preset takes the move away with it, except one for subtitles that can't move`() = runTest {
        val store = newStore(deviceId = "device", revision = revision())
        val owner = store.place().owner
        store.moveSubtitles(owner, SubtitlePlacement(y = 80))
        fakeFlusher.calls.clear()

        assertTrue(store.pickSubtitlePreset(owner, SubtitlePositionPreset.Top, keepMove = true))
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top, y = 80), store.place().placement)
        assertEquals(null, fakeFlusher.calls.single().clearing)

        fakeFlusher.calls.clear()
        // The preset it already has.
        assertTrue(store.pickSubtitlePreset(owner, SubtitlePositionPreset.Top))
        assertEquals(OwnedSubtitlePlacement(owner, SubtitlePlacement(SubtitlePositionPreset.Top), hasRow = false), store.place())
        val sent = fakeFlusher.calls.single()
        assertEquals(PlaybackSettingsKeys.SubtitleAppearance to placeKey, sent.key to sent.clearing)
        assertFalse("position[XY]".toRegex() in sent.value.orEmpty(), sent.value)
    }

    @Test
    fun `an older or unknown server leaves the text at its preset`() = runTest {
        val store = storeAt(revision())
        val owner = store.place().owner
        store.moveSubtitles(owner, SubtitlePlacement(y = 80))
        for (manifest in listOf(39, null)) {
            val older = storeAt(revision(manifest))
            assertFalse(older.subtitlePlaceSupportedFlow.first())
            assertEquals(SubtitlePlacement(), older.place().placement)
            fakeFlusher.calls.clear()
            older.pickSubtitlePreset(older.place().owner, SubtitlePositionPreset.Bottom, keepMove = true)
            older.pickSubtitlePreset(older.place().owner, SubtitlePositionPreset.Bottom)
            // Unknown: the clear waits for the answer. Known to be older: there is nothing to clear.
            assertEquals(listOf(null, placeKey.takeIf { manifest == null }), fakeFlusher.calls.map { it.clearing })
        }
    }

    private val storesByRoot = mutableMapOf<String, DataStore<Preferences>>()

    /** The same files under a server of another [revision]. */
    private fun storeAt(revision: SettingsContractRevision) =
        AndroidPlayerSettingsStore(
            context = mockContextStub(), legacyCache = fakeLegacyCache, getActiveProfileId = { activeProfileId },
            getServerUrl = { serverUrl }, serverSettingsFlusher = fakeFlusher, getDeviceId = { "device" }, contractRevision = revision,
            dataStoreFactory = { _, id -> storesByRoot.getOrPut(id) {
                PreferenceDataStoreFactory.create(produceFile = { File(tempFolder.root, "second_$id.preferences_pb") })
            } },
        )

    @Test
    fun `what the server holds shows, and a row without a place can be reset`() = runTest {
        val answers = listOf<Pair<JsonElement, SubtitlePlacement>>(
            Json.parseToJsonElement("{\"positionY\":30}") to SubtitlePlacement(y = 30),
            JsonNull to SubtitlePlacement(),
            Json.parseToJsonElement("{}") to SubtitlePlacement(),
            JsonPrimitive("top") to SubtitlePlacement(),
            Json.parseToJsonElement("{\"positionX\":\"3\",\"positionY\":400}") to SubtitlePlacement(),
        )
        val api = FakeSettingsApi()
        val store = newStore(repository = SettingsRepository(api), deviceId = "device", revision = revision())
        for ((value, shown) in answers) {
            api.effective = mapOf(stored(placeKey, value))
            store.refreshFromServer()
            assertEquals(shown to true, store.place().let { it.placement to it.hasRow }, "$value")
        }
        api.effective = mapOf(defaulted(placeKey, JsonNull))
        store.refreshFromServer()
        assertFalse(store.place().hasRow)
    }

    @Test
    fun `a refused move stays until the server's place is read, and an edit made meanwhile is kept`() = runTest {
        val api = FakeSettingsApi(mapOf(stored(placeKey, Json.parseToJsonElement("{\"positionY\":10}")))).apply { offline = true }
        val store = newStore(repository = SettingsRepository(api), deviceId = "device", revision = revision())
        val owner = store.place().owner
        store.moveSubtitles(owner, SubtitlePlacement(y = 50))
        fun refuse() {
            fakeFlusher.unsaved.value = mapOf(
                settingsOwnerKey(activeProfileId, serverUrl, null) to UnsavedSettings(refused = setOf(placeKey)),
            )
        }
        refuse()
        store.undoRefusedSubtitlePlace(owner)
        assertEquals(50, store.place().placement.y)
        assertEquals(1, fakeFlusher.unsaved.value.size)

        api.offline = false
        store.undoRefusedSubtitlePlace(owner)
        assertEquals(10, store.place().placement.y)
        assertTrue(fakeFlusher.unsaved.value.isEmpty())

        refuse()
        api.onEffective = { runBlocking { store.moveSubtitles(owner, SubtitlePlacement(y = 60)) } }
        store.undoRefusedSubtitlePlace(owner)
        assertEquals(60, store.place().placement.y)
    }

    @Test
    fun `a change for another profile changes nothing`() = runTest {
        val store = newStore(deviceId = "device", revision = revision())
        store.place()
        assertFalse(store.moveSubtitles("someone else", SubtitlePlacement(y = 50)))
        assertFalse(store.pickSubtitlePreset("someone else", SubtitlePositionPreset.Top))
        assertTrue(fakeFlusher.calls.isEmpty())
        assertEquals(SubtitlePlacement(), store.place().placement)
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
        val clearing: String? = null,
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
        clearing: String?,
    ) {
        calls.add(Call(profileId, key, value, isDelete = false, serverUrl = serverUrl, scope = scope, clearing = clearing))
        unsaved.value -= settingsOwnerKey(profileId, serverUrl, authority)
    }

    override val unsaved = MutableStateFlow(emptyMap<String, UnsavedSettings>())
    override fun dismissRefused(ownerKey: String, keys: Set<String>) {
        unsaved.value -= ownerKey
    }

    override fun enqueueDelete(
        profileId: String,
        key: String,
        serverUrl: String,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
        onlyWhereStoredPerProfile: Boolean,
    ) {
        calls.add(Call(profileId, key, value = null, isDelete = true, serverUrl = serverUrl))
    }

    override suspend fun flushNow() {
        flushNowCount++
    }

    /** Keys whose write is still queued after a flush, as offline would leave them. */
    var pending: Set<String> = emptySet()
    override fun pendingKeys(ownerKey: String): Set<String> = pending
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
    var offline = false

    override suspend fun getEffectiveValues(
        keys: List<String>,
        libraryIds: List<Int>,
        seriesIds: List<String>,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
    ): ApiResult<EffectiveSettingValuesResponse> {
        requestedKeys = keys
        requestedAuthorities += authority
        onEffective()
        if (offline) return ApiResult.NetworkError(IllegalStateException("offline"))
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
