@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.android.di

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.siloserver.silo.android.ui.metadata.ManagementViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.downloads.DownloadHttp
import org.siloserver.silo.common.downloads.DownloadSubscriptionWorker
import org.siloserver.silo.common.downloads.OfflineMediaResolver
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.downloads.DownloadWorker
import org.siloserver.silo.common.downloads.mayNameDownloads
import org.siloserver.silo.common.downloads.withNewConnections
import org.siloserver.silo.common.cast.SiloCastNsdBrowser
import org.siloserver.silo.common.pairing.PairingDeviceId
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingCoordinator
import org.siloserver.silo.common.discovery.LanServerDiscovery
import org.siloserver.silo.common.discovery.LanServerProbe
import org.siloserver.silo.common.network.SecureOriginResolver
import org.siloserver.silo.common.discovery.NsdLanServiceBrowser
import org.siloserver.silo.common.pairing.CompanionPairingNsdBrowser
import org.siloserver.silo.common.pairing.CompanionPairingServerStore
import org.siloserver.silo.common.pairing.CompanionPairingTransportFactory
import org.siloserver.silo.common.pairing.RegistryCompanionPairingServerStore
import org.siloserver.silo.common.pairing.RepositoryCompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingTransports
import org.siloserver.silo.common.player.AudioCapabilityManager
import org.siloserver.silo.common.player.AudioTrackManager
import org.siloserver.silo.common.player.AndroidSubtitlePresentation
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.audio.PassthroughSuppressionScope
import org.siloserver.silo.common.di.AUDIOBOOK_PLAYBACK_SESSION_MANAGER_QUALIFIER
import org.siloserver.silo.common.di.AUDIOBOOK_PLAYBACK_SESSION_LIFECYCLE_QUALIFIER
import org.siloserver.silo.common.player.SubtitleManager
import org.siloserver.silo.common.player.cast.CastPlaybackPreparer
import org.siloserver.silo.common.player.backend.VideoPlaybackBackendFactory
import org.siloserver.silo.common.player.video.VideoPlaybackSessionCoordinator
import org.siloserver.silo.common.player.video.VideoPlaybackStarter
import org.siloserver.silo.android.BuildConfig
import org.siloserver.silo.common.network.AndroidDeviceMetadataProvider
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.common.network.CleartextConsentStore
import org.siloserver.silo.common.network.DataStoreCleartextConsentStore
import org.siloserver.silo.common.settings.AndroidServerSettingsCache
import android.content.SharedPreferences
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.createSecureSharedPrefs
import org.siloserver.silo.network.createSiloClient
import org.siloserver.silo.android.push.AndroidPushRegistrar
import org.siloserver.silo.android.push.AndroidPushTokenProvider
import org.siloserver.silo.android.push.FirebaseAndroidPushTokenProvider
import org.siloserver.silo.android.push.PushMessageHandler
import org.siloserver.silo.android.push.PushNotificationPresenter
import org.siloserver.silo.android.ui.screens.browse.BrowseViewModel
import org.siloserver.silo.android.ui.screens.collections.CollectionDetailViewModel
import org.siloserver.silo.viewmodel.CalendarViewModel
import org.siloserver.silo.viewmodel.CollectionsViewModel
import org.siloserver.silo.android.ui.screens.detail.ItemDetailViewModel
import org.siloserver.silo.android.ui.screens.people.PersonDetailViewModel
import org.siloserver.silo.android.ui.screens.auth.LoginViewModel
import org.siloserver.silo.android.ui.screens.auth.ServerSetupViewModel
import org.siloserver.silo.android.ui.screens.auth.SetupViewModel
import org.siloserver.silo.android.ui.screens.auth.ForgotPasswordViewModel
import org.siloserver.silo.android.ui.screens.auth.InviteClaimViewModel
import org.siloserver.silo.android.ui.screens.auth.SignupViewModel
import org.siloserver.silo.android.ui.screens.onboarding.OnboardingTourViewModel
import org.siloserver.silo.android.ui.screens.MainHeaderViewModel
import org.siloserver.silo.viewmodel.DevicePairingViewModel
import org.siloserver.silo.android.ui.screens.profiles.CreateProfileViewModel
import org.siloserver.silo.android.ui.screens.profiles.EditProfileViewModel
import org.siloserver.silo.android.ui.screens.profiles.ProfileSelectionViewModel
import org.siloserver.silo.android.ui.screens.servers.ServerListViewModel
import org.siloserver.silo.android.ui.screens.downloads.DownloadsViewModel
import org.siloserver.silo.viewmodel.HomeViewModel
import org.siloserver.silo.viewmodel.PasswordChangeViewModel
import org.siloserver.silo.android.ui.screens.libraries.LibrariesViewModel
import org.siloserver.silo.viewmodel.FavoritesViewModel
import org.siloserver.silo.viewmodel.HistoryViewModel
import org.siloserver.silo.viewmodel.MyRequestsViewModel
import org.siloserver.silo.viewmodel.RequestDiscoverRowViewModel
import org.siloserver.silo.viewmodel.RecommendationsViewModel
import org.siloserver.silo.viewmodel.RequestDetailViewModel
import org.siloserver.silo.viewmodel.RequestSearchViewModel
import org.siloserver.silo.viewmodel.RequestsViewModel
import org.siloserver.silo.viewmodel.WatchlistViewModel
import org.siloserver.silo.android.ui.screens.player.MobileVideoPlaybackStarter
import org.siloserver.silo.android.ui.screens.player.PlayerViewModel
import org.siloserver.silo.android.ui.screens.search.SearchViewModel
import org.siloserver.silo.android.ui.screens.settings.SettingsViewModel
import org.siloserver.silo.android.ui.screens.settings.diagnostics.DiagnosticsViewModel
import org.siloserver.silo.android.cast.EncryptedPrefsSiloCastRokuStore
import org.siloserver.silo.android.cast.SharedPrefsSiloCastLastTargetStore
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.SiloCastLastTargetStore
import org.siloserver.silo.android.cast.SiloCastSessionManager
import org.siloserver.silo.android.cast.SiloCastState
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.workmanager.dsl.worker
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module

/**
 * Android-specific Koin module.
 *
 * Provides player infrastructure (ExoPlayer factory, session manager, managers)
 * and all Android ViewModels. Player components are singletons; ViewModels use
 * the viewModel DSL for proper lifecycle integration.
 */
val androidModule = module {
    single<CleartextConsentStore> { DataStoreCleartextConsentStore(androidContext()) }
    single<CleartextOriginConsent> { get<CleartextConsentStore>() }
    // Single encrypted prefs handle shared between the server registry and the
    // token manager — opening it twice means two MasterKey lookups + decryption
    // passes on cold start.
    single<SharedPreferences> { createSecureSharedPrefs(androidContext()) }

    // External sign-in (OIDC): the one native flow the phone may have in
    // flight. Its own scope, so redeeming a code outlives the activity that
    // received the redirect.
    single<org.siloserver.silo.android.auth.PendingNativeSignInStore> {
        org.siloserver.silo.android.auth.SharedPrefsPendingNativeSignInStore(get())
    }
    single {
        org.siloserver.silo.android.auth.NativeSignInCoordinator(
            store = get(),
            completer = org.siloserver.silo.android.auth.RepositoryNativeSignInCompleter(get(), get(), get()),
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO),
            accountChoices = org.siloserver.silo.android.auth.SharedPrefsAccountChoiceStore(get()),
        )
    }

    // Multi-server registry. Loaded synchronously in init so MainActivity's
    // `runBlocking { resolveStartDestination() }` reads consistent state.
    single<ServerRegistry> { AndroidServerRegistry(get(), get()) }

    // Persistent (EncryptedSharedPreferences-backed) replacement for the
    // commonMain in-memory TokenManager. Koin 3.1+ replaces same-key bindings
    // when the redefining module is loaded after the original — sharedModules()
    // is registered first in SiloApplication, so this wins.
    single { EncryptedTokenManagerImpl(get(), get(), get()) }
    single<TokenManager> { get<EncryptedTokenManagerImpl>() }
    single<org.siloserver.silo.network.DurableLoginAuthorityProvider> { get<EncryptedTokenManagerImpl>() }
    single<org.siloserver.silo.repository.port.MembershipPort> {
        org.siloserver.silo.common.data.sync.RoomMembershipPort(
            get<org.siloserver.silo.common.data.db.SiloDatabase>(),
            get(), get(), get(), get(), get(),
        )
    }
    single { org.siloserver.silo.android.ui.screens.onboarding.OnboardingTourLocalCache(androidContext()) }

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
            // Drain is requested only when a write is left pending (resolve RETRIABLE).
            syncScheduler = get(),
        )
    }
    single<org.siloserver.silo.repository.ArtworkLayout> {
        val resources = androidContext().resources
        val scope = this
        org.siloserver.silo.android.ui.util.PhoneArtworkLayout(
            screen = {
                org.siloserver.silo.android.ui.util.PhoneArtworkLayout.Screen(
                    resources.configuration.screenWidthDp,
                    resources.configuration.screenHeightDp,
                    resources.displayMetrics.density,
                )
            },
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
    single<org.siloserver.silo.repository.port.RevokedDownloadCleanupPort> {
        org.siloserver.silo.common.downloads.RevokedDownloadCleanup(androidContext(), get(), get())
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

    // App-wide services
    single<AndroidServerSettingsCache> { AndroidServerSettingsCache(androidContext()) }
    // The one place the phone app's BuildConfig crosses into android-shared:
    // every collaborator that reports client identity (headers, playback
    // context, diagnostics) resolves this rather than deriving its own answer.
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
            platform = "android",
            buildIdentity = get(),
        )
    }
    single { SiloCastNsdBrowser(androidContext()) }
    single { CompanionPairingNsdBrowser(androidContext()) }
    // Silo servers on the local network, for server setup. One per screen visit.
    single { LanServerProbe() }
    factory {
        val probe = get<LanServerProbe>()
        LanServerDiscovery(
            browser = NsdLanServiceBrowser(androidContext()),
            probeIdentity = probe::identity,
            fetchName = probe::name,
        )
    }
    // Saved servers with their accounts; each account approves with its own credentials.
    single<CompanionPairingServerStore> { RegistryCompanionPairingServerStore(get(), get(), identityTransitions = get()) }
    single<CompanionDeviceLoginApprover> {
        val authRepository = get<org.siloserver.silo.repository.AuthRepository>()
        // The nearby approval card names the account approving signs the TV in as.
        RepositoryCompanionDeviceLoginApprover(get(), get(), accountNameOf = { scope -> accountNameOn(authRepository, scope) })
    }
    // TLS-PSK to Apple TV and Android TV, plain TCP to a Roku.
    single<CompanionPairingTransportFactory> { CompanionPairingTransports }
    single {
        CompanionPairingCoordinator(
            serverStore = get(),
            deviceLoginApprover = get(),
            transportFactory = get(),
            // serverIdentity + endpoints in pushServer, and st=login matching.
            identitySource = org.siloserver.silo.common.pairing.RegistryCompanionServerIdentitySource(
                registry = get(),
                identities = get(),
                identityApi = get(),
                identityTransitions = get(),
            ),
        )
    }
    single<SiloCastLastTargetStore> { SharedPrefsSiloCastLastTargetStore(androidContext()) }
    single {
        val activeProfiles = get<ActiveProfileStore>()
        SiloCastController(
            browser = get(),
            serverRegistry = get(),
            tokenManager = get(),
            deviceLoginApi = get(),
            catalogRepository = get(),
            lastTargetStore = get(),
            deviceNameProvider = {
                android.os.Build.MODEL?.trim()?.ifBlank { null } ?: "Android Phone"
            },
            deviceIdProvider = { PairingDeviceId.stable(androidContext()) },
            profileNameProvider = { profileId ->
                activeProfiles.activeProfile.value?.takeIf { it.id == profileId }?.name
            },
            serverIdentities = get(),
            // Roku pairing keys live in the encrypted preferences.
            rokuStore = EncryptedPrefsSiloCastRokuStore(get()),
        )
    }
    single<AndroidPushTokenProvider> { FirebaseAndroidPushTokenProvider(androidContext()) }
    single {
        AndroidPushRegistrar(
            tokenProvider = get(),
            repository = get(),
            deviceIdProvider = { PairingDeviceId.stable(androidContext()) },
            authorities = get(),
            store = org.siloserver.silo.android.push.FilePushInstallationStore(androidContext()),
            deploymentIdentityOf = { serverId ->
                get<org.siloserver.silo.network.ServerRegistry>().entries.value.firstOrNull { it.id == serverId }
                    ?.let { get<org.siloserver.silo.repository.ServerIdentityRepository>().identityOf(it) }
            },
        )
    }
    single {
        PushNotificationPresenter(
            context = androidContext(),
            notificationsRepository = get(),
            tokenManager = get(),
            targets = org.siloserver.silo.android.push.PushTargetResolver(
                installations = { get<AndroidPushRegistrar>().installations() },
                authorities = get(),
                registry = get(),
                entriesWithIdentity = { serverId, candidates ->
                    get<org.siloserver.silo.repository.ServerIdentityRepository>().entriesFor(serverId, candidates)
                },
            ),
            registry = get(),
        )
    }
    single { PushMessageHandler(presenter = get()) }

    // Player infrastructure
    single {
        SubtitleManager(
            libassBridge = get(),
            presentation = AndroidSubtitlePresentation.Phone,
            subtitleOffsetHolder = get(),
        )
    }
    single { AudioTrackManager() }
    single {
        VideoPlaybackBackendFactory(
            playerFactory = get(),
            audioTrackManager = get(),
            subtitleManager = get(),
        )
    }
    single { AudioCapabilityManager(androidContext()) }
    single { PlaybackCapabilityDetector(androidContext(), get(), get(), get()) }
    single(AUDIOBOOK_PLAYBACK_SESSION_MANAGER_QUALIFIER) {
        PlaybackSessionManager(
            playbackRepository = get(),
            tokenManager = get(),
            networkEvidenceProvider = get(),
            passthroughSuppression = PassthroughSuppressionScope.None,
        )
    }
    // Google Cast (Chromecast) — phone only. The session manager owns the Cast
    // SDK lifecycle; the preparer opens the separate Tier-2 cast-capability
    // playback session so the raw phone stream is never cast.
    single { SiloCastSessionManager(androidContext()) }
    single {
        // No network evidence: the phone's measured throughput describes its
        // own link, not the receiver's, so cast starts carry no estimate.
        CastPlaybackPreparer(
            context = androidContext(),
            playbackRepository = get(),
            tokenManager = get(),
        )
    }
    factory<VideoPlaybackStarter>(named("mobileVideoPlaybackStarter")) {
        MobileVideoPlaybackStarter(
            catalogRepository = get(),
            playbackSessionManager = get(),
            profileRepository = get(),
            capabilityDetector = get(),
            playerSettingsStore = get(),
            sessionLifecycle = get(),
            reachabilityMonitor = get(),
            userItemStatePort = get(),
            networkEvidenceProvider = get(),
            seriesTrackChoiceWriter = get(),
            activeProfileStore = get(),
            mediaTransportClient = get(org.siloserver.silo.common.di.PLAYER_TRANSPORT_OKHTTP_QUALIFIER),
        )
    }
    factory {
        VideoPlaybackSessionCoordinator(
            starter = get(named("mobileVideoPlaybackStarter")),
        )
    }

    // Offline downloads — public MediaStore bytes plus private sidecars.
    // Media files keep original names so other Android readers/players can
    // discover them under Downloads/Silo.
    single { DownloadStorage(androidContext()) }
    // Download metadata now lives in Room (replaces the .record.json sidecars).
    single { org.siloserver.silo.common.downloads.DownloadMetadataStore(get()) }
    // One-time import of the legacy .record.json sidecar tree into Room.
    single { org.siloserver.silo.common.downloads.LegacyDownloadImporter(androidContext().filesDir, get()) }
    single { OfflineMediaResolver(get(), get(), get()) }
    single { DownloadEnqueuer(androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    single { org.siloserver.silo.android.downloads.DownloadNotifier(androidContext(), get()) }
    single {
        org.siloserver.silo.common.downloads.SeriesMonitors(
            api = get(),
            db = get(),
            downloads = get(),
            metadata = get(),
            enqueuer = get(),
            catalog = get(),
            watched = org.siloserver.silo.common.downloads.WatchedEpisodeFiles(get(), get(), get()),
            localCopies = org.siloserver.silo.common.downloads.RevokedDownloadCleanup(androidContext(), get(), get()),
            settings = get(),
            registry = get(),
            authorities = get(),
            transitions = get(),
            isMetered = androidContext().getSystemService(android.net.ConnectivityManager::class.java)::isActiveNetworkMetered,
            onEpisodesQueued = get<org.siloserver.silo.android.downloads.DownloadNotifier>()::episodesQueued,
            onFailed = get<org.siloserver.silo.android.downloads.DownloadNotifier>()::ended,
            requestSync = { onWifi -> DownloadSubscriptionWorker.syncSoon(androidContext(), onWifi) },
        )
    }
    single {
        org.siloserver.silo.common.downloads.SeriesMonitorOverview(
            monitors = get(),
            db = get(),
            downloads = get(),
            waits = get(),
            calendar = get(),
            catalog = get(),
            registry = get(),
        )
    }
    single { org.siloserver.silo.common.downloads.DownloadWaitReasons.create(androidContext()) }
    single(DownloadHttp) {
        createSiloClient(
            tokenManager = get(),
            deviceMetadataProvider = getOrNull(),
            diagnosticsObserver = getOrNull(),
            cleartextOriginConsent = getOrNull(),
            accessChangeSignals = get(),
            http1Only = true,
        ).withNewConnections()
    }
    // CoroutineWorker constructed by Koin's WorkerFactory — see
    // SiloApplication.onCreate `workManagerFactory()` call.
    worker {
        DownloadWorker(
            appContext = androidContext(),
            params = get(),
            repository = get(),
            storage = get(),
            metadataStore = get(),
            httpClient = get(DownloadHttp),
            authorities = get(),
            devices = get(),
            transitions = get(),
            gate = get(),
            settings = get(),
            mayName = get<org.siloserver.silo.network.ServerRegistry>()::mayNameDownloads,
            onEnded = get<org.siloserver.silo.android.downloads.DownloadNotifier>()::ended,
        )
    }
    worker {
        org.siloserver.silo.common.downloads.DownloadStatusWorker(
            appContext = androidContext(),
            params = get(),
            repository = get(),
            authorities = get(),
            devices = get(),
        )
    }
    worker {
        DownloadSubscriptionWorker(
            appContext = androidContext(),
            params = get(),
            monitors = get(),
        )
    }
    worker {
        org.siloserver.silo.common.downloads.OfflineSubtitleRefreshWorker(
            appContext = androidContext(),
            params = get(),
            metadataStore = get(),
            storage = get(),
            httpClient = get(),
            authorities = get(),
            transitions = get(),
            gate = get(),
        )
    }
    // Kept for consistency, but DEAD AT RUNTIME: Koin's WorkManager factory
    // returns null on WM 2.10 + Koin 4.1.0, so AppWorkerFactory does the real
    // injection (see AppWorkerFactory). Update both if SyncWorker's deps change.
    worker {
        org.siloserver.silo.common.data.sync.SyncWorker(
            appContext = androidContext(),
            params = get(),
            syncEngine = get(),
        )
    }

    // ViewModels
    viewModel {
        PlayerViewModel(
            videoPlaybackCoordinator = get(),
            catalogRepository = get(),
            playbackSessionManager = get(),
            playbackAnalytics = get(),
            profileRepository = get(),
            personalDataRepository = get(),
            capabilityDetector = get(),
            offlineMediaResolver = get(),
            serverRegistry = get(),
            serverReachabilityMonitor = get(),
            playerSettingsStore = get(),
            introAutoSkipController = get(),
            // A factory binding: this is a second, independent instance.
            segmentSkipController = get(),
            sessionLifecycle = get(),
            sleepTimer = get(),
            remoteDevices = get(),
            subtitlesRepository = get(),
            userItemStatePort = get(),
            finalPlaybackPositionWriter = get(),
            sectionRepository = get(),
            castPlaybackPreparer = get(),
            seekIntervalStore = get(),
            activeProfileStore = get(),
            shuffleFeatureStore = get(),
            networkEvidenceProvider = get(),
            throughputMeter = get(),
            seriesTrackChoiceWriter = get(),
            seriesPlaybackReturns = get(),
            trickplayManifests = get(),
            secondarySubtitleLoader = get<org.siloserver.silo.common.player.SiloPlayerFactory>().secondarySubtitleLoader,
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
    single {
        org.siloserver.silo.common.livetv.LiveTvForegroundStarter(
            store = get(),
            profileSwitches = get<org.siloserver.silo.repository.ProfileRepository>().profileSwitches,
            identityTransitions = get(),
        )
    }
    single { org.siloserver.silo.android.ui.screens.detail.SeriesPlaybackReturns(get()) }
    viewModel { HomeViewModel(get(), get(), get(), get(), getOrNull(), get(), get(), catalogLanguage = get(), startShown = false, homeLayoutChanges = get(), homeLayouts = get()) }
    viewModel { MainHeaderViewModel(get()) }
    viewModel { ManagementViewModel(get(), get(), get(), get(), get(), get()) }
    viewModel {
        LibrariesViewModel(
            get(), get(), get(),
            getOrNull<org.siloserver.silo.repository.port.UserItemStatePort>() ?: org.siloserver.silo.repository.port.NoOpUserItemStatePort,
            get(),
            get<org.siloserver.silo.common.settings.BrowsePrefsStore>(),
            catalogLanguage = get(),
        )
    }
    viewModel { RecommendationsViewModel(get(), catalogLanguage = get(), mediaActions = get()) }
    viewModel { SearchViewModel(get(), get<org.siloserver.silo.common.settings.PlayerSettingsStore>().showAudiobooksFlow) }
    single {
        org.siloserver.silo.common.settings.BrowsePrefsStore(
            context = get(),
            serverRegistry = get(),
        )
    }
    single<org.siloserver.silo.repository.LegacyHomeLayoutStore> {
        org.siloserver.silo.android.ui.screens.home.LegacyPhoneHomeLayout(androidContext())
    }
    viewModel { org.siloserver.silo.viewmodel.HomeSectionsEditorViewModel(get(), get(), homeCache = get()) }
    viewModel { params ->
        BrowseViewModel(
            get(),
            params.get(),
            getOrNull<org.siloserver.silo.repository.port.UserItemStatePort>() ?: org.siloserver.silo.repository.port.NoOpUserItemStatePort,
            get(),
        )
    }
    viewModel { params ->
        ItemDetailViewModel(
            get(), get(), get(), get(), get(), get(), get(), params.get(),
            getOrNull<org.siloserver.silo.repository.port.UserItemStatePort>() ?: org.siloserver.silo.repository.port.NoOpUserItemStatePort,
            ratings = get(),
            seriesTrackChoiceWriter = get(),
            profileSettings = get(),
            seriesPlaybackReturns = get(),
            awaitPlayerExit = get<org.siloserver.silo.common.player.PlaybackSessionLifecycle>()::awaitPlayerExit,
            savedDownloads = get(),
        )
    }
    viewModel { params -> PersonDetailViewModel(get(), params.get(), get()) }
    // Box set id, then its library id.
    viewModel { params -> org.siloserver.silo.viewmodel.BoxSetViewModel(get(), params[0], params[1]) }
    viewModel { FavoritesViewModel(get(), get()) }
    viewModel { WatchlistViewModel(get(), get()) }
    // Sort/filter for one saved list; callers scope it to the Activity keyed
    // by source so the For You grid and the standalone screens share it.
    viewModel { params ->
        org.siloserver.silo.android.ui.screens.personal.PersonalListControlsViewModel(
            source = params.get(),
            catalogRepository = get(),
        )
    }
    viewModel { HistoryViewModel(get(), get()) }
    viewModel { CollectionsViewModel(get()) }
    viewModel { params -> CollectionDetailViewModel(get(), get(), params.get()) }
    viewModel { params ->
        org.siloserver.silo.viewmodel.CollectionPlacementViewModel(params.get(), get(), get(), get(), get())
    }
    viewModel { params -> org.siloserver.silo.viewmodel.SectionBrowseViewModel(get(), get(), params.get()) }
    viewModel { RequestsViewModel(get()) }
    viewModel { RequestSearchViewModel(get()) }
    viewModel { MyRequestsViewModel(get(), featureStore = get()) }
    viewModel { params -> RequestDiscoverRowViewModel(get(), params[0], params[1]) }
    // Platform supplies "today" and the IANA timezone; the shared ViewModel's
    // week math stays deterministic in commonTest (no Clock.System default).
    viewModel {
        CalendarViewModel(
            repository = get(),
            timezoneProvider = { java.util.TimeZone.getDefault().id },
            todayProvider = { java.time.LocalDate.now().toString() },
            filterStore = org.siloserver.silo.common.calendar.CalendarPrefsStore(androidContext()),
        )
    }
    viewModel { params ->
        val args = params.get<Pair<String, Int>>()
        RequestDetailViewModel(
            repository = get(),
            mediaType = args.first,
            tmdbId = args.second,
            featureStore = get(),
        )
    }
    single {
        org.siloserver.silo.android.auth.SignOutTeardown(
            get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
            unregisterPush = { serverId, accountId -> get<AndroidPushRegistrar>().unregisterDevice(serverId, accountId) },
            restorePush = { get<AndroidPushRegistrar>().restoreRegistration(it) },
            advisoryAgeStore = get(),
            endPlayback = {
                get<org.siloserver.silo.android.ui.navigation.SoloPlayer>().end()
                withContext(Dispatchers.Main) { get<org.siloserver.silo.common.remote.RemoteDevices>().endChannel() }
            },
        )
    }
    single {
        org.siloserver.silo.android.auth.ProfileSwitchTeardown(get(), get(), get(), get(), get(), get(), get(), get(), advisoryAgeStore = get())
    }
    // Profile Selection (Apple Settings → General → Profile Selection): the
    // choice kept on this device, the tracker MainActivity drives from
    // onStop/onStart, and the reset that drops the active profile when it asks.
    single {
        org.siloserver.silo.common.profiles.ProfileLaunchPreferences(
            androidContext(),
            org.siloserver.silo.common.profiles.ProfileLaunchPreferences.PHONE_PREFS_NAME,
        )
    }
    single {
        val cast = get<SiloCastSessionManager>()
        // Casting counts as use only while the receiver plays (a rebuffer
        // included): a session left connected after a pause or the end of a
        // title does not hold the profile.
        fun SiloCastState.castPlaying() = isConnected && isPlaybackActive
        org.siloserver.silo.common.profiles.ProfileAwayTracker(
            get(),
            get(),
            isCasting = { cast.castState.value.castPlaying() },
        ).also { tracker ->
            // Cast playback that stops or disconnects while Silo is hidden
            // starts the away clock then, as a local player's stop does.
            cast.castState.map { it.castPlaying() }.distinctUntilChanged().drop(1)
                .onEach { tracker.onRemotePlaybackChanged() }
                .launchIn(
                    kotlinx.coroutines.CoroutineScope(
                        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
                    ),
                )
        }
    }
    single { org.siloserver.silo.android.SiloPresence(get(), get()) }
    single { org.siloserver.silo.android.ui.navigation.SoloPlayer(get(), get(), get<org.siloserver.silo.common.player.PlaybackSessionLifecycle>()::awaitPlayerExit) }
    single {
        org.siloserver.silo.android.profiles.ProfileReturnDecision(
            get(), get(), get(), get(), get(), get(),
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
            ),
        )
    }
    single { org.siloserver.silo.android.auth.ActiveProfileReset(get(), get(), get(), get(), get(), get(), get(), get(), get(), advisoryAgeStore = get()) }
    viewModel { SettingsViewModel(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), advisoryAgeStore = get(), liveTvStore = get()) }
    viewModel { DiagnosticsViewModel(get()) }
    viewModel { DownloadsViewModel(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    viewModel { org.siloserver.silo.android.ui.screens.downloads.MonitoredSeriesViewModel(get(), get()) }
    viewModel { (seriesId: String) ->
        org.siloserver.silo.android.ui.screens.downloads.SeriesMonitorViewModel(seriesId, get(), get(), get(), get(), get())
    }
    viewModel { org.siloserver.silo.android.ui.screens.pairing.CompanionPairingViewModel(get(), get(), get()) }
    viewModel {
        val tokens = get<org.siloserver.silo.network.TokenManager>()
        ServerSetupViewModel(
            get(),
            get(),
            hasSession = { !tokens.getAccessToken().isNullOrBlank() },
            secureOrigin = SecureOriginResolver()::secureOrigin,
        )
    }
    viewModel { (addsAccount: Boolean) ->
        val signOut = get<org.siloserver.silo.android.auth.SignOutTeardown>()
        val downloads = get<org.siloserver.silo.common.downloads.DownloadMetadataStore>()
        LoginViewModel(
            get(), get(), get(), get(), get(), get(),
            signOutAccount = { serverId, accountId -> signOut.signOutAccount(serverId, accountId) },
            downloadSummary = { serverId, accountId -> downloads.downloadSummary(serverId, accountId) },
            addsAccount = addsAccount,
        )
    }
    viewModel {
        org.siloserver.silo.android.ui.screens.settings.SignInSettingsViewModel(get(), get(), get(), get(), get())
    }
    viewModel { SetupViewModel(get(), get()) }
    single { org.siloserver.silo.repository.SavedServerValidator(get(), get(), get()) }
    viewModel { params ->
        val registry = get<org.siloserver.silo.network.ServerRegistry>()
        org.siloserver.silo.common.recovery.ServerRecoveryViewModel(
            params.get(), registry.entries, registry.activeServerId,
            get<org.siloserver.silo.repository.SavedServerValidator>()::check,
        )
    }
    viewModel { SignupViewModel(get()) }
    viewModel { (login: String, serverId: String, serverUrl: String) ->
        ForgotPasswordViewModel(login, serverId, serverUrl, get(), get())
    }
    viewModel { InviteClaimViewModel(get(), get()) }
    viewModel { OnboardingTourViewModel(get(), get(), get(), get(), get()) }
    viewModel {
        ProfileSelectionViewModel(
            get(), get(),
            profileVerificationRecovery = getOrNull(),
            registry = get(),
            tokenManager = get(),
            profilesRefresher = get(),
            launchPreferences = get(),
        )
    }
    viewModel {
        org.siloserver.silo.android.ui.screens.profiles.ProfileSwitcherViewModel(get(), registry = get(), profilesRefresher = get())
    }
    viewModel {
        org.siloserver.silo.android.ui.screens.servers.ChangeAccountViewModel(
            registry = get(),
            authRepository = get(),
            tokenManager = get(),
            profilesRefresher = get(),
            flushPendingSettings = beforeAccountSwitch(),
            clearProfileCaches = profileCacheReset(),
        )
    }
    viewModel { PasswordChangeViewModel(get<org.siloserver.silo.repository.AuthRepository>()) }
    viewModel { CreateProfileViewModel(get()) }
    viewModel { EditProfileViewModel(get()) }
    viewModel { params -> org.siloserver.silo.viewmodel.ProfileAllowancesViewModel(get(), params.get()) }
    viewModel {
        val signOut = get<org.siloserver.silo.android.auth.SignOutTeardown>()
        val downloads = get<org.siloserver.silo.common.downloads.DownloadMetadataStore>()
        ServerListViewModel(
            get(), get(), get(), get(),
            unregisterPush = { get<AndroidPushRegistrar>().unregisterDevice(it) },
            restorePush = { get<AndroidPushRegistrar>().restoreRegistration(it) },
            signOutAccount = { serverId, accountId -> signOut.signOutAccount(serverId, accountId) },
            downloadSummary = { serverId, accountId -> downloads.downloadSummary(serverId, accountId) },
            flushPendingSettings = beforeAccountSwitch(),
            clearProfileCaches = profileCacheReset(),
        )
    }
    viewModel { params ->
        val args = params.get<Pair<String?, String?>>()
        val authRepository = get<org.siloserver.silo.repository.AuthRepository>()
        DevicePairingViewModel(
            repository = get(),
            initialToken = args.first,
            initialCode = args.second,
            // "Sign in a TV" approves on a chosen saved server (active one
            // preselected) through that server's own account scope.
            servers = org.siloserver.silo.viewmodel.RegistryDeviceApprovalServers(
                registry = get(),
                tokenManager = get(),
                identityTransitions = get(),
                // Each server's account, read through that server's own scope
                // (renewing its access token first when it is expiring).
                accountNameOf = { scope -> accountNameOn(authRepository, scope) },
            ),
            initialServerId = params.getOrNull<String>(),
            // A link named the server: approve there without switching.
            lockServer = params.getOrNull<Boolean>() ?: false,
        )
    }

    // Audiobook bookmarks store — per-(server, profile, contentId) JSON
    // files under filesDir/audiobook_bookmarks. Local-only for v1.
    single {
        org.siloserver.silo.common.audiobook.AudiobookBookmarksStore(androidContext().filesDir)
    }
    // Audiobook position now flows through the Track B outbox (UserItemStatePort)
    // — the old AudiobookPositionStore + AudiobookProgressSyncer were removed.
    // Still owns ebook bookmarks + display settings; reading POSITION now flows
    // through the Track B outbox (EbookProgressSyncer was removed).
    single {
        org.siloserver.silo.common.ebook.EbookLocalStateStore(androidContext().filesDir)
    }

    // The phone's audiobook session, scoped to the activity. It creates the
    // player view model itself, passing the route's arguments as the
    // SavedStateHandle, so the book outlives its player route. The session
    // ends when the signed-in server, account or profile changes.
    viewModel {
        org.siloserver.silo.android.ui.screens.audiobook.AudiobookSessionViewModel(
            identity = get<ServerRegistry>().activeEntry
                .map { Triple(it?.url, it?.accountId, it?.profileId) }
                .distinctUntilChanged(),
            createPlayer = { savedStateHandle ->
                get<org.siloserver.silo.common.player.AudiobookPlayerViewModel> {
                    org.koin.core.parameter.parametersOf(savedStateHandle)
                }
            },
        )
    }
    // Audiobook + book readers. Only AudiobookSessionViewModel creates the
    // audiobook player, passing its SavedStateHandle as a parameter.
    viewModel { params ->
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
            savedStateHandle = params.get(),
        )
    }
    viewModel {
        org.siloserver.silo.android.ui.screens.reader.ReaderViewModel(
            catalogRepository = get(),
            ebookReaderRepository = get(), ebookAuthorities = get(), ebookV2 = get(), identityTransitions = get(),
            offlineMediaResolver = get(),
            localStateStore = get(),
            userItemStatePort = get(),
            outboxSyncScheduler = get(),
            serverRegistry = get(),
            profileRepository = get(),
            savedStateHandle = get(),
        )
    }
    // Watch Party (phone). The shared ViewModels own the state; the handoff
    // carries invitations and detail-page items to the hub in memory.
    single { org.siloserver.silo.android.ui.screens.watchparty.WatchPartyHandoff(previews = get()) }
    viewModel {
        val registry = get<org.siloserver.silo.network.ServerRegistry>()
        org.siloserver.silo.viewmodel.WatchPartyHubViewModel(
            repository = get(),
            roomSession = get(),
            availability = get(),
            recents = get(),
            isCurrentServer = { url ->
                org.siloserver.silo.common.watchparty.watchPartyServerMatches(
                    linkServerUrl = url,
                    activeServerUrl = registry.activeEntry.value?.url,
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
                    is org.siloserver.silo.network.ApiResult.Success ->
                        org.siloserver.silo.network.ApiResult.Success(result.data.items)
                    is org.siloserver.silo.network.ApiResult.Error -> result
                    is org.siloserver.silo.network.ApiResult.NetworkError -> result
                }
            },
        )
    }
    viewModel {
        org.siloserver.silo.android.ui.screens.watchparty.WatchPartyDetailViewModel(
            repository = get(),
            handoff = get(),
        )
    }
}

/**
 * The account signed in on [scope]'s server, read with that server's own
 * credentials (renewing its access token first when it is expiring). Null
 * when it can't be read; throws when the provider couldn't re-check the
 * session or the server refused it, so a card that can say so does.
 */
private suspend fun accountNameOn(
    authRepository: org.siloserver.silo.repository.AuthRepository,
    scope: org.siloserver.silo.network.AuthScopeSnapshot,
): String? = when (val me = authRepository.getCurrentUser(scope)) {
    is org.siloserver.silo.network.ApiResult.Success -> me.data.username
    is org.siloserver.silo.network.ApiResult.NetworkError ->
        if (me.exception is org.siloserver.silo.network.SiloAuthUnavailableException) throw me.exception else null
    is org.siloserver.silo.network.ApiResult.Error ->
        if (me.code == 401) {
            throw org.siloserver.silo.network.SiloAuthUnavailableException(
                org.siloserver.silo.network.SiloAuthUnavailableException.CREDENTIALS_REPUDIATED,
            )
        } else {
            null
        }
}

/**
 * What another account waits for before it becomes active: solo video and a Live
 * TV channel end and pending settings are pushed, all while the account they
 * belong to is open.
 */
private fun org.koin.core.scope.Scope.beforeAccountSwitch(): suspend () -> Unit {
    val signOut = get<org.siloserver.silo.android.auth.SignOutTeardown>()
    val soloPlayer = get<org.siloserver.silo.android.ui.navigation.SoloPlayer>()
    val devices = get<org.siloserver.silo.common.remote.RemoteDevices>()
    return {
        kotlinx.coroutines.coroutineScope {
            launch { soloPlayer.end() }
            launch(Dispatchers.Main) { kotlinx.coroutines.withTimeoutOrNull(END_CHANNEL_MS) { devices.endChannel() } }
            signOut.flushPendingSettings()
        }
    }
}

/**
 * Drops the per-profile caches after another account becomes active, as the
 * server switch does, so its shell can't render (or write back) the previous
 * profile's values. The picker re-hydrates them once a profile is chosen.
 */
private fun org.koin.core.scope.Scope.profileCacheReset(): () -> Unit {
    val overlays = get<org.siloserver.silo.common.settings.OverlayPrefsStore>()
    val activeProfile = get<org.siloserver.silo.model.profile.ActiveProfileStore>()
    val cards = get<org.siloserver.silo.common.settings.CardPresentationStore>()
    return {
        overlays.clear()
        activeProfile.reset()
        cards.clear()
    }
}

/** A server that is out of reach must not hold up the switch. */
private const val END_CHANNEL_MS = 5_000L
