@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.tv.di

import org.siloserver.silo.tv.ui.util.visibleOnTv
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.SettingsRepository
import org.siloserver.silo.tv.BuildConfig
import org.siloserver.silo.tv.data.preferences.LegacyTvPrefsMigration
import org.siloserver.silo.tv.data.preferences.TvLibrarySelectionStore
import org.siloserver.silo.common.network.AndroidDeviceMetadataProvider
import org.siloserver.silo.common.pairing.TvDeviceName
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.common.network.CleartextConsentStore
import org.siloserver.silo.common.network.DataStoreCleartextConsentStore
import org.siloserver.silo.common.settings.AndroidServerSettingsCache
import android.content.SharedPreferences
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.createSecureSharedPrefs
import org.siloserver.silo.tv.ui.screens.servers.TvAccountsViewModel
import org.siloserver.silo.common.player.AudioCapabilityManager
import org.siloserver.silo.common.player.AudioTrackManager
import org.siloserver.silo.common.player.AndroidSubtitlePresentation
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.backend.VideoPlaybackBackendFactory
import org.siloserver.silo.tv.ui.screens.settings.TvSettingsViewModel
import org.siloserver.silo.tv.ui.screens.settings.diagnostics.TvDiagnosticsViewModel
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.audio.PassthroughSuppressionScope
import org.siloserver.silo.common.di.AUDIOBOOK_PLAYBACK_SESSION_MANAGER_QUALIFIER
import org.siloserver.silo.common.di.AUDIOBOOK_PLAYBACK_SESSION_LIFECYCLE_QUALIFIER
import org.siloserver.silo.common.player.SubtitleManager
import org.siloserver.silo.common.cast.SiloCastNsdAdvertiser
import org.siloserver.silo.common.player.video.VideoPlaybackSessionCoordinator
import org.siloserver.silo.common.player.video.VideoPlaybackStarter
import org.siloserver.silo.tv.cast.TvSiloCastReceiver
import org.siloserver.silo.tv.cast.SiloCastNowPlayingMetadataResolver
import org.siloserver.silo.tv.cast.RemotePlaybackCandidatePolicy
import org.siloserver.silo.tv.cast.RemotePlaybackIdentityManager
import org.siloserver.silo.tv.ui.screens.player.TvPlayerLaunchArgs
import org.siloserver.silo.tv.ui.screens.auth.TvLoginViewModel
import org.siloserver.silo.tv.ui.screens.auth.TvServerSetupViewModel
import org.siloserver.silo.tv.ui.screens.collections.TvCollectionDetailViewModel
import org.siloserver.silo.viewmodel.CalendarViewModel
import org.siloserver.silo.viewmodel.CollectionsViewModel
import org.siloserver.silo.tv.ui.screens.detail.TvItemDetailViewModel
import org.siloserver.silo.viewmodel.HomeViewModel
import org.siloserver.silo.viewmodel.RecommendationsViewModel
import org.siloserver.silo.viewmodel.MyRequestsViewModel
import org.siloserver.silo.viewmodel.RequestSearchViewModel
import org.siloserver.silo.viewmodel.RequestsViewModel
import org.siloserver.silo.tv.ui.screens.libraries.TvLibrariesViewModel
import org.siloserver.silo.tv.ui.screens.library.TvLibraryCollectionDetailViewModel
import org.siloserver.silo.tv.ui.screens.library.TvLibraryDetailViewModel
import org.siloserver.silo.tv.ui.screens.personal.TvPersonalListControlsViewModel
import org.siloserver.silo.viewmodel.FavoritesViewModel
import org.siloserver.silo.viewmodel.HistoryViewModel
import org.siloserver.silo.viewmodel.WatchlistViewModel
import org.siloserver.silo.tv.ui.screens.player.TvPlayerViewModel
import org.siloserver.silo.tv.ui.screens.player.TvVideoPlaybackStarter
import org.siloserver.silo.tv.ui.screens.profiles.TvProfileSelectionViewModel
import org.siloserver.silo.tv.ui.screens.search.TvSearchViewModel
import org.siloserver.silo.tv.data.preferences.TvLibraryScopeStore
import org.siloserver.silo.common.profiles.ProfileLaunchBehavior
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.tv.profiles.TvActiveProfileReset
import org.siloserver.silo.common.profiles.ProfileAwayTracker
import org.siloserver.silo.tv.watchnext.WatchNextRepository
import org.siloserver.silo.tv.watchnext.WatchNextSeeder
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module

/**
 * TV-specific Koin module.
 *
 * Provides the TV flavor of player infrastructure (currently a duplicate of the
 * phone module — see the TODO on
 * [SiloPlayerFactory][org.siloserver.silo.common.player.SiloPlayerFactory]) and the TV ViewModels.
 * The shared [org.siloserver.silo.di.sharedModules] is added alongside this one in
 * [org.siloserver.silo.tv.SiloTvApplication].
 */
val androidTvModule = module {
    single<CleartextConsentStore> { DataStoreCleartextConsentStore(androidContext()) }
    single<org.siloserver.silo.network.CleartextOriginConsent> { get<CleartextConsentStore>() }
    // Single encrypted prefs handle shared between the server registry and
    // the token manager — see the phone module for rationale.
    single<SharedPreferences> { createSecureSharedPrefs(androidContext()) }

    // Multi-server registry. Loaded synchronously in init so MainTvActivity's
    // runBlocking-resolved start destination sees consistent state.
    single<ServerRegistry> { AndroidServerRegistry(get(), get()) }

    // Persistent (EncryptedSharedPreferences-backed) replacement for the
    // commonMain in-memory TokenManager. Koin 3.1+ replaces same-key bindings
    // when the redefining module is loaded after the original — sharedModules()
    // is registered first in SiloTvApplication, so this wins.
    single { EncryptedTokenManagerImpl(get(), get(), get()) }
    single<TokenManager> { get<EncryptedTokenManagerImpl>() }
    single<org.siloserver.silo.network.DurableLoginAuthorityProvider> { get<EncryptedTokenManagerImpl>() }
    single<org.siloserver.silo.repository.port.MembershipPort> {
        org.siloserver.silo.common.data.sync.RoomMembershipPort(
            get<org.siloserver.silo.common.data.db.SiloDatabase>(),
            get(), get(), get(), get(), get(),
        )
    }

    // Offline-first Room store (Track B). Bound after sharedModules() so the
    // commonMain PersonalDataRepository's `getOrNull<UserItemStatePort>()` picks
    // up the Room-backed port and writes optimistic projection + outbox rows.
    single { org.siloserver.silo.common.data.db.SiloDatabase.build(androidContext()) }
    single<org.siloserver.silo.common.data.sync.OutboxSyncScheduler> {
        val appContext = androidContext().applicationContext
        org.siloserver.silo.common.data.sync.OutboxSyncScheduler {
            org.siloserver.silo.common.data.sync.SyncWorker.enqueue(appContext)
        }
    }
    single<org.siloserver.silo.repository.port.UserItemStatePort> {
        val tokenManager: TokenManager = get()
        org.siloserver.silo.common.data.repository.RoomUserItemStateRepository(
            db = get(), ebookAuthorities = get(), identityTransitions = get(),
            snapshotProvider = { tokenManager.snapshotCurrentScope() },
            syncScheduler = get(),
        )
    }
    single<org.siloserver.silo.repository.ArtworkLayout> {
        val resources = androidContext().resources
        val scope = this
        org.siloserver.silo.tv.ui.theme.TvArtworkLayout(
            displayDensity = { resources.displayMetrics.density },
            // The saved card size, seeded from its local cache before the
            // first reads (startup's Home warm-up runs before the UI loads it).
            posterScale = {
                val cards = scope.get<org.siloserver.silo.common.settings.CardPresentationStore>()
                cards.seedFromCache()
                cards.state.value.presentation.posterSize.posterScale
            },
        )
    }
    single<org.siloserver.silo.repository.port.HomeCachePort> {
        val tokenManager: TokenManager = get()
        org.siloserver.silo.common.data.repository.RoomHomeCacheRepository(
            db = get(),
            snapshotProvider = { tokenManager.snapshotCurrentScope() },
            identityTransitions = get(),
            artwork = get(),
        )
    }
    single<org.siloserver.silo.repository.port.CatalogCachePort> {
        val tokenManager: TokenManager = get()
        org.siloserver.silo.common.data.repository.RoomCatalogCacheRepository(
            db = get(),
            snapshotProvider = { tokenManager.snapshotCurrentScope() },
            identityTransitions = get(),
            artwork = get(),
        )
    }
    single<org.siloserver.silo.repository.port.DownloadDeletionPort> {
        org.siloserver.silo.common.data.repository.RoomDownloadDeletionStore(db = get(), authorities = get(), devices = get(), identityTransitions = get())
    }
    single {
        val tokenManager: TokenManager = get()
        org.siloserver.silo.common.data.sync.SyncEngine(
            db = get(),
            personalDataApi = get(),
            memberships = get(),
            ebookReaderApi = get(), ebookAuthorities = get(),
            snapshotProvider = { tokenManager.snapshotCurrentScope() },
        )
    }

    single<AndroidServerSettingsCache> { AndroidServerSettingsCache(androidContext()) }
    // The one place the TV app's BuildConfig crosses into android-shared; see
    // androidModule for why every identity reporter resolves this instead of
    // deriving its own answer.
    single { SiloClientBuildIdentity(BuildConfig.BUILD_NUMBER, BuildConfig.RELEASE_CHANNEL) }
    // Settings → General → Features → Watch Party: on by default across builds.
    single {
        org.siloserver.silo.common.watchparty.WatchPartyExperiment(
            prefs = androidContext().getSharedPreferences(
                org.siloserver.silo.common.watchparty.WatchPartyExperiment.PREFS_NAME,
                android.content.Context.MODE_PRIVATE,
            ),
            defaultEnabled = true,
            onDisabled = { get<org.siloserver.silo.watchtogether.RoomSession>().depart() },
        )
    }
    single<org.siloserver.silo.model.feature.WatchPartyExposure> {
        get<org.siloserver.silo.common.watchparty.WatchPartyExperiment>()
    }
    single<org.siloserver.silo.network.DeviceMetadataProvider> {
        AndroidDeviceMetadataProvider(
            androidContext(),
            platform = "android-tv",
            buildIdentity = get(),
        )
    }
    // Player infrastructure (duplicate-for-now; extract to :android-player later).
    single {
        SubtitleManager(
            libassBridge = get(),
            presentation = AndroidSubtitlePresentation.Television,
            subtitleOffsetHolder = get(),
        )
    }
    single { AudioTrackManager() }
    single {
        val registry = get<org.siloserver.silo.network.ServerRegistry>()
        org.siloserver.silo.tv.ui.screens.player.TvTitleReturns(
            owner = { registry.activeEntry.value?.let { entry -> "${entry.id}|${entry.profileId}" } },
        )
    }
    single {
        VideoPlaybackBackendFactory(
            playerFactory = get(),
            audioTrackManager = get(),
            subtitleManager = get(),
        )
    }
    single { AudioCapabilityManager(androidContext(), appPackedPassthrough = get()) }
    single { PlaybackCapabilityDetector(androidContext(), get(), get(), get()) }
    single(AUDIOBOOK_PLAYBACK_SESSION_MANAGER_QUALIFIER) {
        PlaybackSessionManager(
            playbackRepository = get(),
            tokenManager = get(),
            networkEvidenceProvider = get(),
            passthroughSuppression = PassthroughSuppressionScope.None,
        )
    }
    factory<VideoPlaybackStarter>(named("tvVideoPlaybackStarter")) {
        TvVideoPlaybackStarter(
            catalogRepository = get(),
            playbackSessionManager = get(),
            profileRepository = get(),
            capabilityDetector = get(),
            playerSettingsStore = get(),
            sessionLifecycle = get(),
            reachabilityMonitor = get(),
            userItemStatePort = get(),
            seriesTrackChoiceWriter = get(),
            activeProfileStore = get(),
            mediaTransportClient = get(org.siloserver.silo.common.di.PLAYER_TRANSPORT_OKHTTP_QUALIFIER),
        )
    }
    factory {
        VideoPlaybackSessionCoordinator(
            starter = get(named("tvVideoPlaybackStarter")),
        )
    }

    // Audiobook player deps. TV reuses the shared android-shared VM. The TV
    // graph has no downloads (streaming-only), so register the resolver inline:
    // it just always finds no local media and the VM falls back to the server
    // stream. The stores are local-only JSON under filesDir.
    // Registered rather than constructed inline because the orphaned-server
    // purge resolves it from the graph at startup. It is streaming-only here,
    // so there are no download bytes to delete — but the purge also clears the
    // Room rows of removed servers (resume positions, cached home and catalog
    // rows, pending outbox ops), and without this definition the whole purge
    // fails at startup and none of that is ever reclaimed.
    single { org.siloserver.silo.common.downloads.DownloadStorage(androidContext()) }
    single {
        org.siloserver.silo.common.downloads.OfflineMediaResolver(
            org.siloserver.silo.common.downloads.DownloadMetadataStore(get()),
            get(),
            get(),
        )
    }
    // One-time import of the legacy .record.json sidecar tree into Room.
    single {
        org.siloserver.silo.common.downloads.LegacyDownloadImporter(androidContext().filesDir, get())
    }
    single { org.siloserver.silo.common.audiobook.AudiobookBookmarksStore(androidContext().filesDir) }

    // Shared audiobook player VM (android-shared). SavedStateHandle is
    // auto-injected by Koin's viewModel scope so the contentId/fileId nav args
    // (TvRoute.AudiobookPlayer) flow through unchanged — same as the phone.
    viewModel {
        org.siloserver.silo.common.player.AudiobookPlayerViewModel(
            catalogRepository = get(),
            playbackSessionManager = get(AUDIOBOOK_PLAYBACK_SESSION_MANAGER_QUALIFIER),
            playbackSessionLifecycle = get(AUDIOBOOK_PLAYBACK_SESSION_LIFECYCLE_QUALIFIER),
            capabilityDetector = get(),
            bookmarksStore = get(),
            userItemStatePort = get(),
            personalDataRepository = get(),
            outboxSyncScheduler = get(),
            finalPlaybackPositionWriter = get(),
            serverRegistry = get(),
            profileRepository = get(),
            offlineMediaResolver = get(),
            audiobookSettings = get(),
            playerSettings = get(),
            activePlayer = get(),
            seekIntervalStore = get(),
            audiobookSeekRouter = get(),
            savedStateHandle = get(),
        )
    }

    // Preferences (per-profile DataStore for the Libraries tab's selected library).
    single { TvLibrarySelectionStore(androidContext(), get()) }

    // Skyline per-profile·server·type library scope (persisted across launches).
    single {
        org.siloserver.silo.tv.data.preferences.TvLibraryScopeStore(androidContext(), get())
    }

    // Library Browse sort + filters, per server·profile·library (the phone
    // store under its own key prefix).
    single {
        org.siloserver.silo.common.settings.BrowsePrefsStore(androidContext(), get(), keyPrefix = "androidtv")
    }

    // Home Sections editor: the active profile's Home row order and
    // visibility, read from and saved to the server.
    single<org.siloserver.silo.repository.LegacyHomeLayoutStore> {
        org.siloserver.silo.tv.ui.screens.settings.LegacyTvHomeLayout(androidContext())
    }
    viewModel {
        val data = get<org.siloserver.silo.repository.PersonalDataRepository>()
        org.siloserver.silo.viewmodel.HomeSectionsEditorViewModel(get(), get()) {
            val libraries = data.knownUserLibraries().getOrNull().orEmpty()
            org.siloserver.silo.tv.ui.screens.settings.tvHomeRowFilter(libraries)
        }
    }

    // One-shot legacy `tv_prefs` import (playback settings → server device
    // overrides; selected-library id → active profile's selection store).
    // Sentinel-gated; invoked from TvSettingsViewModel.loadSettings and
    // TvLibrariesViewModel.load. Lambda-injected lookups follow the
    // AndroidPlayerSettingsStore wiring pattern in PlayerInfraModule.
    single {
        LegacyTvPrefsMigration(
            context = androidContext(),
            settingsCache = get(),
            playerSettingsStore = get(),
            librarySelectionStore = get(),
            getAuthority = { get<TokenManager>().snapshotCurrentScope() },
            getEffectiveSettings = { keys, owner ->
                get<SettingsRepository>().getEffectiveValues(keys, authority = owner)
            },
        )
    }

    // Watch Next launcher integration (TV-only). Repository wraps the
    // TvProvider ContentResolver; the worker is constructed by
    // TvWorkerFactory, installed via WorkManager.initialize in
    // SiloTvApplication (Koin's worker DSL is not used — see
    // TvWorkerFactory for why).
    single { WatchNextRepository(androidContext()) }
    single { WatchNextSeeder(androidContext(), get()) }

    // Profile Selection (tvOS General → PROFILE AT LAUNCH): the device-wide
    // choice, the tracker MainTvActivity drives from onStop/onStart, and the
    // reset every path uses to drop the active profile.
    single { ProfileLaunchPreferences(androidContext(), ProfileLaunchPreferences.TV_PREFS_NAME) }
    single {
        val watchNextSeeder = get<WatchNextSeeder>()
        ProfileAwayTracker(
            preferences = get(),
            activePlayerHolder = get(),
            // Every Time keeps the launcher's Watch Next row empty whenever
            // Silo is not on screen (silo-apple Top Shelf parity).
            onLeave = { state ->
                if (state.behavior == ProfileLaunchBehavior.EveryTime) watchNextSeeder.clear()
            },
            // The timed choices keep the Watch Next row until the interval
            // runs out, then a check removes it.
            onAwayIntervalStarted = watchNextSeeder::scheduleProfileExpiryCheck,
        )
    }
    single { TvActiveProfileReset(get(), get(), get(), get(), get(), get(), get(), get(), advisoryAgeStore = get()) }

    // Deep-link bridge between MainTvActivity (producer) and TvAppNavigation
    // (consumer). The Activity writes incoming Silo app-scheme URIs here on
    // cold-launch (read from launching intent in onCreate) and warm-launch
    // (onNewIntent); the navigation Composable observes the flow and routes
    // to ItemDetail / Player once the user is past the auth chain. Using a
    // shared singleton avoids prop-drilling the URI through every screen
    // that might be the active destination at the moment the link arrives.
    single<MutableStateFlow<Uri?>>(named("pendingDeepLink")) { MutableStateFlow(null) }

    // LAN companion-pairing receiver engine (TV). The advertiser owns the NSD +
    // TLS-PSK socket lifecycle; the receiver is the transport-agnostic state
    // machine. A later step wires the UI to PairingReceiver.status.
    single {
        val identityApi = get<org.siloserver.silo.network.api.ServerIdentityApi>()
        org.siloserver.silo.common.pairing.PairingReceiver(
            authPort = org.siloserver.silo.common.pairing.RegistryPairingAuthPort(
                get(),
                get(),
                get(),
                get(),
                // An older server's approval names no user: read /me with the
                // new token before committing, so a refresh isn't a duplicate.
                accountOf = get<org.siloserver.silo.network.api.UnsavedSessionAccountReader>()::read,
            ),
            // Its own device-login state machine: the sign-in screen runs its
            // own device code while it advertises, and the two must not share
            // one repository's state.
            deviceLogin = org.siloserver.silo.common.pairing.DeviceLoginRepositoryPort(
                org.siloserver.silo.repository.DeviceLoginRepository(get()),
            ),
            identityProvider = {
                org.siloserver.silo.common.pairing.PairingDeviceIdentity(
                    name = TvDeviceName.current(androidContext()),
                    deviceId = org.siloserver.silo.common.pairing.PairingDeviceId
                        .stable(androidContext()),
                )
            },
            identityProbe = { url -> identityApi.probeIdentity(url) },
            cleartextConsent = get<CleartextConsentStore>(),
        )
    }
    // Silo servers on the local network, for server setup. One per screen visit.
    single { org.siloserver.silo.common.discovery.LanServerProbe() }
    factory {
        val probe = get<org.siloserver.silo.common.discovery.LanServerProbe>()
        org.siloserver.silo.common.discovery.LanServerDiscovery(
            browser = org.siloserver.silo.common.discovery.NsdLanServiceBrowser(androidContext()),
            probeIdentity = probe::identity,
            fetchName = probe::name,
        )
    }
    // The advertised state comes from the screen that starts it: server setup
    // advertises st=setup, the sign-in screen st=login with its server's
    // identity (srv) so only phones holding that server offer it.
    single {
        org.siloserver.silo.common.pairing.TvPairingAdvertiser(
            context = androidContext(),
            receiver = get(),
        )
    }
    single { SiloCastNsdAdvertiser(androidContext()) }
    single {
        val identityApi = get<org.siloserver.silo.network.api.ServerIdentityApi>()
        val registry = get<ServerRegistry>()
        val cleartextConsent = get<CleartextConsentStore>()
        RemotePlaybackIdentityManager(
            deviceLoginApi = get(),
            tokenManager = get(),
            deviceNameProvider = { TvDeviceName.current(androidContext()) },
            identityProbe = { url -> identityApi.probeIdentity(url) },
            savedUrlsFor = { identity ->
                RemotePlaybackCandidatePolicy.savedUrls(registry.entries.value, registry.activeServerId.value, identity)
            },
            cleartextApproved = { url -> cleartextConsent.isApproved(url) },
        )
    }
    single {
        val playbackLifecycle = get<org.siloserver.silo.common.player.PlaybackSessionLifecycle>()
        val activeProfiles = get<org.siloserver.silo.model.profile.ActiveProfileStore>()
        val serverIdentities = get<org.siloserver.silo.repository.ServerIdentityRepository>()
        val liveCleanup = get<org.siloserver.silo.common.livetv.LiveStreamCleanup>()
        TvSiloCastReceiver(
            advertiser = get(),
            serverRegistry = get(),
            tokenManager = get(),
            identityTransitions = get(),
            identityManager = get(),
            deviceNameProvider = { TvDeviceName.current(androidContext()) },
            deviceIdProvider = {
                org.siloserver.silo.common.pairing.PairingDeviceId.stable(androidContext())
            },
            awaitPlaybackTeardown = playbackLifecycle::awaitPendingStop,
            awaitLiveTeardown = liveCleanup::settled,
            inWatchParty = {
                get<org.siloserver.silo.repository.WatchTogetherRepository>().roomSnapshot.value != null
            },
            ownProfileNameProvider = { activeProfiles.activeProfile.value?.name },
            nowPlayingMetadataLoader = SiloCastNowPlayingMetadataResolver.catalogLoader(get()),
            recordServerIdentity = { entry -> serverIdentities.identityOf(entry) },
            findChannel = { id ->
                // Live TV's state belongs to the main thread.
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    get<org.siloserver.silo.livetv.LiveTvStore>().channel(id)
                }
            },
        )
    }

    // Auth ViewModels
    viewModel {
        val tokens = get<org.siloserver.silo.network.TokenManager>()
        TvServerSetupViewModel(
            get(),
            get(),
            hasSession = { !tokens.getAccessToken().isNullOrBlank() },
            secureOrigin = org.siloserver.silo.common.network.SecureOriginResolver()::secureOrigin,
        )
    }
    viewModel { org.siloserver.silo.tv.ui.screens.auth.TvSetupViewModel(get()) }
    single { org.siloserver.silo.repository.SavedServerValidator(get(), get(), get()) }
    viewModel { params ->
        val registry = get<org.siloserver.silo.network.ServerRegistry>()
        org.siloserver.silo.common.recovery.ServerRecoveryViewModel(
            params.get(), registry.entries, registry.activeServerId,
            get<org.siloserver.silo.repository.SavedServerValidator>()::check,
        )
    }
    viewModel { org.siloserver.silo.tv.ui.screens.auth.TvSignupViewModel(get()) }
    viewModel { params ->
        TvLoginViewModel(
            authRepository = get(),
            tokenManager = get(),
            // Per-screen device-login state; see the PairingReceiver above.
            deviceLogin = org.siloserver.silo.repository.DeviceLoginRepository(get()),
            serverRegistry = get(),
            serverIdentities = get(),
            sessionExpired = params.getOrNull<Boolean>() ?: false,
            externalSignIn = get(),
            deviceName = { TvDeviceName.current(androidContext()) },
            // st=login rollout gate (silo-apple PairingProtocol.advertisesSignInTVs):
            // on in every build, since both phone apps that accept login TVs shipped.
            advertisesSignIn = true,
        )
    }
    viewModel {
        TvProfileSelectionViewModel(
            get(),
            get(),
            profileVerificationRecovery = getOrNull(),
            launchPreferences = get(),
            serverRegistry = get(),
            profilesRefresher = get(),
        )
    }
    viewModel { org.siloserver.silo.tv.ui.screens.profiles.TvCreateProfileViewModel(get()) }
    viewModel { params ->
        org.siloserver.silo.tv.ui.screens.profiles.TvEditProfileViewModel(
            profileRepository = get(),
            profileId = params.get(),
        )
    }
    viewModel {
        TvAccountsViewModel(
            serverRegistry = get(),
            authRepository = get(),
            resolver = get(),
            tvSignOut = get(),
            profileReset = get(),
            tokenManager = get(),
        )
    }
    viewModel {
        org.siloserver.silo.tv.ui.screens.servers.TvChangeAccountViewModel(
            serverRegistry = get(),
            authRepository = get(),
            profileReset = get(),
            profilesRefresher = get(),
        )
    }
    single {
        val profileReset = get<TvActiveProfileReset>()
        org.siloserver.silo.tv.ui.screens.servers.TvServerResolver(
            get(), get(), get(), get(), get(),
            clearActiveProfile = profileReset::clearActiveProfile,
        )
    }
    single {
        val profileReset = get<TvActiveProfileReset>()
        val activeProfiles = get<org.siloserver.silo.model.profile.ActiveProfileStore>()
        val requests = get<org.siloserver.silo.model.feature.RequestsFeatureStore>()
        val metadataAi = get<org.siloserver.silo.model.feature.MetadataAiFeatureStore>()
        val playerSettings = get<org.siloserver.silo.common.settings.PlayerSettingsStore>()
        val playbackLifecycle = get<org.siloserver.silo.common.player.PlaybackSessionLifecycle>()
        val identityManager = get<RemotePlaybackIdentityManager>()
        org.siloserver.silo.tv.auth.TvSignOut(
            authRepository = get(),
            tokenManager = get(),
            serverRegistry = get(),
            resolver = get(),
            // Outlives the screen that asked, so the sign-out always finishes.
            // Main, where the screens ran it before: the caches it clears are UI state.
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
            ),
            flushPendingSettings = playerSettings::flushPendingDeviceSettings,
            // Bounded by itself.
            awaitPlaybackStop = get<TvSiloCastReceiver>()::awaitStopsBeforeLogout,
            playbackStopTimeoutMs = org.siloserver.silo.common.livetv.LiveStreamCleanup.LIMIT_MS,
            borrowedIdentity = { identityManager.activeIdentity?.generationId },
            endBorrowedIdentity = { identityManager.end(it) },
            clearProfileCaches = {
                profileReset.clearProfileCaches()
                // As the phone's sign-out (SignOutTeardown) drops them too.
                activeProfiles.reset()
                requests.reset()
                metadataAi.reset()
            },
        )
    }

    viewModel { params ->
        org.siloserver.silo.viewmodel.RequestDetailViewModel(get(), params.get(), params.get(), featureStore = get())
    }
    viewModel { params ->
        val args = params.get<Pair<String?, String?>>()
        org.siloserver.silo.viewmodel.DevicePairingViewModel(
            repository = get(),
            initialToken = args.first,
            initialCode = args.second,
        )
    }

    // Content ViewModels
    // Starts hidden: the screens that show its rows report when they are on screen.
    viewModel {
        HomeViewModel(
            get(), get(), get(), get(), getOrNull(), get(), get(),
            catalogLanguage = get(), startShown = false, homeLayoutChanges = get(), homeLayouts = get(),
            hasVisibleCards = { rows -> rows.visibleOnTv().isNotEmpty() },
        )
    }
    viewModel { org.siloserver.silo.tv.ui.screens.home.TvUpcomingViewModel(get()) }
    viewModel { RecommendationsViewModel(get(), catalogLanguage = get(), mediaActions = get()) }
    // The Requests page loads its view models when it composes.
    viewModel { params ->
        RequestsViewModel(get(), loadOnInit = params.getOrNull<Boolean>() ?: true)
    }
    viewModel { RequestSearchViewModel(get()) }
    viewModel { params -> MyRequestsViewModel(get(), loadOnInit = params.getOrNull<Boolean>() ?: true, featureStore = get()) }
    // Platform supplies "today" and the IANA timezone; the shared ViewModel's
    // week math stays deterministic in commonTest (no Clock.System default).
    viewModel {
        CalendarViewModel(
            repository = get(),
            timezoneProvider = { java.util.TimeZone.getDefault().id },
            todayProvider = { java.time.LocalDate.now().toString() },
            filterStore = org.siloserver.silo.tv.ui.screens.calendar.TvCalendarFilterStore(
                org.siloserver.silo.common.calendar.CalendarPrefsStore(androidContext()),
            ),
        )
    }
    viewModel { org.siloserver.silo.tv.ui.screens.browse.TvBrowseViewModel(get()) }
    viewModel { params ->
        org.siloserver.silo.tv.ui.screens.people.TvPersonDetailViewModel(
            catalogRepository = get(),
            personId = params.get(),
            personalDataRepository = getOrNull(),
            showAudiobooksProvider = {
                get<TvLibraryScopeStore>().getShowAudiobooksTab()
            },
        )
    }
    viewModel {
        TvLibrariesViewModel(
            get(), get(), get(),
            reachability = get<org.siloserver.silo.common.network.ServerReachabilityMonitor>().state,
        )
    }
    // Box set id, then its library id.
    viewModel { params -> org.siloserver.silo.viewmodel.BoxSetViewModel(get(), params[0], params[1]) }
    viewModel { params -> org.siloserver.silo.viewmodel.ProfileAllowancesViewModel(get(), params.get()) }
    viewModel { params ->
        TvLibraryDetailViewModel(
            sectionRepository = get(),
            catalogRepository = get(),
            libraryId = params.get(),
            libraryTitle = params.get(),
            libraryType = params.get(),
            mediaScope = params.values.getOrNull(3) as? String,
            browsePrefs = get(),
            catalogLanguage = get(),
            mediaActions = get(),
            userItemState = get(),
        )
    }
    viewModel { params ->
        TvLibraryCollectionDetailViewModel(
            sectionRepository = get(),
            catalogRepository = get(),
            libraryId = params.get(),
            collectionId = params.get(),
            title = params.get(),
            mediaScope = params.values.getOrNull(3) as? String,
            collectionSource = params.values.getOrNull(4) as? String ?: "library_collection",
        )
    }
    // TV never shows reading items, so a row's page drops them as the row does.
    viewModel { params ->
        org.siloserver.silo.viewmodel.SectionBrowseViewModel(get(), get(), params.get()) { item ->
            !org.siloserver.silo.tv.ui.util.isTvHiddenMediaType(item.type)
        }
    }
    viewModel { TvSearchViewModel(get(), get(), get()) }
    viewModel { params ->
        val playbackLifecycle = get<org.siloserver.silo.common.player.PlaybackSessionLifecycle>()
        TvItemDetailViewModel(
            libraryId = params.getOrNull<Int>(),
            catalogRepository = get(),
            personalDataRepository = get(),
            playerSettingsStore = get(),
            profileRepository = get(),
            profileSettings = get(),
            metadataAiRepository = get(),
            contentId = params.get(),
            userItemState = getOrNull<org.siloserver.silo.repository.port.UserItemStatePort>()
                ?: org.siloserver.silo.repository.port.NoOpUserItemStatePort,
            recommendationRepository = getOrNull(),
            tokenManager = get(),
            identityTransitions = get(),
            capabilityDetector = get(),
            seriesTrackChoiceWriter = get(),
            awaitPlaybackSettled = playbackLifecycle::awaitPendingStop,
            ratings = get(),
        )
    }
    // Watch Party: the shared hub, lobby (keyed per room; roomId is the
    // positional parameter), and picker ViewModels.
    viewModel {
        val serverRegistry = get<ServerRegistry>()
        org.siloserver.silo.viewmodel.WatchPartyHubViewModel(
            repository = get(),
            roomSession = get(),
            availability = get(),
            recents = get(),
            isCurrentServer = { url ->
                org.siloserver.silo.common.watchparty.watchPartyServerMatches(
                    linkServerUrl = url,
                    activeServerUrl = serverRegistry.activeEntry.value?.url,
                )
            },
        )
    }
    viewModel { params ->
        org.siloserver.silo.viewmodel.WatchPartyLobbyViewModel(
            roomId = params.get(),
            repository = get(),
            roomSession = get(),
            availability = get(),
        )
    }
    viewModel {
        val catalog = get<org.siloserver.silo.repository.CatalogRepository>()
        org.siloserver.silo.viewmodel.WatchPartyPickerViewModel(
            catalog = catalog,
            repository = get(),
            availability = get(),
            search = { query ->
                when (val result = catalog.browse(query = query, limit = 30)) {
                    is ApiResult.Success -> ApiResult.Success(result.data.items)
                    is ApiResult.Error -> result
                    is ApiResult.NetworkError -> result
                }
            },
        )
    }
    viewModel {
        org.siloserver.silo.viewmodel.LiveTvGuideViewModel(
            store = get(),
            catalog = get(),
            viewPreference = org.siloserver.silo.common.livetv.DeviceGuideViewPreference(androidContext()),
        )
    }
    viewModel {
        org.siloserver.silo.viewmodel.LiveTvChannelViewModel(
            store = get(),
            // One line per tune, play start, file end and stop, for counting rollovers.
            log = { android.util.Log.i("SiloLiveTv", it) },
        )
    }
    viewModel {
        val registry = get<org.siloserver.silo.network.ServerRegistry>()
        val borrowed = get<RemotePlaybackIdentityManager>()
        // What a phone's profile watches here stays out of the TV's own recent channels.
        val owner = {
            registry.activeEntry.value?.takeIf { borrowed.activeIdentity == null }
                ?.let { entry -> entry.profileId?.let { "${entry.id}|$it" } }
        }
        org.siloserver.silo.tv.ui.screens.livetv.TvPlayerRows(
            store = get(),
            recentIds = org.siloserver.silo.common.livetv.DeviceRecentChannels(androidContext(), owner),
            tip = org.siloserver.silo.tv.ui.screens.livetv.TvListTip(androidContext(), owner),
        )
    }
    single {
        org.siloserver.silo.common.livetv.LiveTvForegroundStarter(
            store = get(),
            profileSwitches = get<org.siloserver.silo.repository.ProfileRepository>().profileSwitches,
            identityTransitions = get(),
        )
    }
    single {
        val borrowed = get<RemotePlaybackIdentityManager>()
        org.siloserver.silo.tv.ui.screens.livetv.TvChannelSettings(
            saved = get(),
            borrowedLogin = { borrowed.activeIdentity?.generationId },
            unsaved = { get(org.siloserver.silo.common.di.UnsavedPlayerSettings) },
        )
    }
    viewModel { params ->
        val launch = params.get<TvPlayerLaunchArgs>()
        TvPlayerViewModel(
            videoPlaybackCoordinator = get(),
            playbackSessionManager = get(),
            playbackAnalytics = get(),
            capabilityDetector = get(),
            // Phase 3 TV uplift dependencies (per-profile settings, intro
            // auto-skip controller, lifecycle, sleep timer).
            playerSettingsStore = if (launch.channel == null) get() else get<org.siloserver.silo.tv.ui.screens.livetv.TvChannelSettings>().current(),
            introAutoSkipController = get(),
            // A factory binding: this is a second, independent instance.
            segmentSkipController = get(),
            sessionLifecycle = get(),
            sleepTimer = get(),
            remoteDevices = get(),
            subtitlesRepository = get(),
            userItemStatePort = get(),
            finalPlaybackPositionWriter = get(),
            catalogRepository = get(),
            serverReachabilityMonitor = get(),
            launchArgs = launch,
            shuffleFeatureStore = get(),
            sectionRepository = get(),
            // The process-wide monitor (PlayerModule): the buffering-quality
            // adapter treats a wait while offline as an outage.
            networkEvidence = get(),
            throughputMeter = get(),
            seriesTrackChoiceWriter = get(),
            trickplayManifests = get(),
            identityTransitions = get(),
            serverRegistry = get(),
            secondarySubtitleLoader = get<org.siloserver.silo.common.player.SiloPlayerFactory>().secondarySubtitleLoader,
        )
    }

    // Personal data grids.
    viewModel { FavoritesViewModel(get(), get()) }
    viewModel { WatchlistViewModel(get(), get()) }
    viewModel { HistoryViewModel(get(), get()) }
    // Sort/filter state for the favorites and watchlist grids, keyed by source.
    viewModel { params ->
        TvPersonalListControlsViewModel(
            catalogRepository = get(),
            source = params.get(),
        )
    }

    // Collections.
    viewModel { CollectionsViewModel(get()) }
    viewModel { params ->
        TvCollectionDetailViewModel(
            collectionRepository = get(),
            collectionId = params.get(),
            initialTitle = params.get(),
        )
    }
    viewModel { params ->
        org.siloserver.silo.viewmodel.CollectionPlacementViewModel(params.get(), get(), get(), get(), get())
    }

    // Settings.
    viewModel {
        TvSettingsViewModel(
            authRepository = get(),
            profileRepository = get(),
            tokenManager = get(),
            serverRegistry = get(),
            playerSettingsStore = get(),
            cardPresentationStore = get(),
            legacyTvPrefsMigration = get(),
            profileSettings = get(),
            tvLibraryScopeStore = getOrNull(),
            seekIntervalStore = get(),
            episodeSpoilerStore = get(),
            audiobookSettingsStore = get(),
            profileLaunchPreferences = get(),
            watchNextSeeder = get(),
            playbackConnection = get(),
            bandwidthProbe = get(),
            advisoryAgeStore = get(),
            liveTvStore = get(),
        )
    }
    viewModel { TvDiagnosticsViewModel(get()) }
}

