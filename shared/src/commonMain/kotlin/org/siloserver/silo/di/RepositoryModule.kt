package org.siloserver.silo.di

import org.siloserver.silo.watchtogether.WatchPartyAvailabilityRepository
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.OnboardingRepository
import org.siloserver.silo.repository.CalendarRepository
import org.siloserver.silo.repository.DeviceLoginRepository
import org.siloserver.silo.repository.RecentSecondFactor
import org.siloserver.silo.repository.secondFactorOwner
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.EbookReaderRepository
import org.siloserver.silo.repository.SubtitlesRepository
import org.siloserver.silo.repository.LibraryPlaybackPrefsRepository
import org.siloserver.silo.repository.NotificationsRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.AccountProfilesRefresher
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.PushRegistrationRepository
import org.siloserver.silo.repository.RecommendationRepository
import org.siloserver.silo.repository.RequestDetailCache
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.repository.SettingsRepository
import org.siloserver.silo.repository.WatchTogetherRepository
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.watchtogether.RoomSession
import org.koin.dsl.module
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Koin module providing all repository and domain use case instances.
 *
 * Dependencies:
 * - API classes (AuthApi, CatalogApi, etc.) from networkModule (Agent 2)
 * - TokenManager from networkModule (Agent 2)
 *
 * All repositories are singletons; they are stateless wrappers around API classes
 * and TokenManager, so sharing instances is safe and efficient.
 */
val repositoryModule = module {
    // Repositories — optional multi-server identity dependencies keep these
    // working when the multi-server platform binding isn't installed
    // (commonMain tests, hypothetical iOS reuse). Both repos no-op the
    // multi-server side effects when the registry is null.
    single {
        AuthRepository(
            authApi = get(),
            tokenManager = get(),
            serverRegistry = getOrNull(),
            healthApi = getOrNull(),
            brandingApi = getOrNull(),
            apiV2Probe = getOrNull(),
            // Owns the post-switch display-name refresh so a server-list
            // spinner never waits on branding/health.
            backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }
    single { OnboardingRepository(get()) }
    single {
        RecentSecondFactor(
            verify = get<AuthRepository>()::verifySecondFactor,
            currentScope = get<org.siloserver.silo.network.TokenManager>()::snapshotCurrentScope,
            ownerOf = { getOrNull<org.siloserver.silo.network.ServerRegistry>()?.secondFactorOwner(it) },
        )
    }
    single { DeviceLoginRepository(get(), secondFactor = get()) }
    single { org.siloserver.silo.repository.ServerIdentityRepository(get(), get()) }
    single { org.siloserver.silo.repository.ExternalSignInRepository(get(), secondFactor = get()) }
    single {
        CatalogRepository(
            catalogApi = get(),
            catalogLanguage = get(),
            identityTransitions = get(),
            catalogCache = getOrNull<org.siloserver.silo.repository.port.CatalogCachePort>()
                ?: org.siloserver.silo.repository.port.NoOpCatalogCachePort,
            artwork = get(),
        )
    }
    single { CalendarRepository(get()) }
    single { PlaybackRepository(get()) }
    // `getOrNull()` picks up the Room-backed ports when the Android platform
    // module binds them (Track B local-first writes + offline read cache); falls
    // back to the network-only no-op ports in commonMain tests / when unbound.
    single {
        PersonalDataRepository(
            personalDataApi = get(),
            membershipPort = get(),
            identityTransitions = get(),
            userItemStatePort = getOrNull<org.siloserver.silo.repository.port.UserItemStatePort>()
                ?: org.siloserver.silo.repository.port.NoOpUserItemStatePort,
            catalogCache = getOrNull<org.siloserver.silo.repository.port.CatalogCachePort>()
                ?: org.siloserver.silo.repository.port.NoOpCatalogCachePort,
            hiddenLibraries = get(),
        )
    }
    single { org.siloserver.silo.repository.HiddenLibrariesStore(get(), get()) }
    single { ProfileRepository(get(), get(), getOrNull(), get(), get(), get()) }
    single { AccountProfilesRefresher(get(), get(), get()) }
    // Resolved by each Application right after startKoin (guarded there, like
    // the other starters) so a stale-profile refusal from background work
    // (downloads, outbox replay) is handled before any screen exists. Clears
    // only the stale profile selection; navigation acts on its pending prompt.
    single {
        org.siloserver.silo.repository.ProfileVerificationRecovery(
            signals = get(),
            tokenManager = get(),
            profileRepository = get(),
            identityTransitions = get(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }
    single { org.siloserver.silo.repository.ForegroundAccessCheck(get(), get(), get(), get()) }
    single { CollectionRepository(get()) }
    single {
        SectionRepository(
            sectionApi = get(),
            catalogCache = getOrNull<org.siloserver.silo.repository.port.CatalogCachePort>()
                ?: org.siloserver.silo.repository.port.NoOpCatalogCachePort,
            artwork = get(),
        )
    }
    single { RecommendationRepository(get(), get()) }
    single { org.siloserver.silo.repository.HomeLayoutChanges(get()) }
    single { org.siloserver.silo.repository.ProfileHomeLayoutRepository(get(), get(), legacy = getOrNull(), sections = get()) }
    single { org.siloserver.silo.repository.RowSources(get(), get(), get()) }
    single {
        RequestsRepository(
            api = get(),
            cache = RequestDetailCache(
                prefetchScope = kotlinx.coroutines.CoroutineScope(
                    kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
                ),
            ),
        )
    }
    single {
        RequestsFeatureStore(
            repository = get(),
            // Main, like the repository it listens to and the shells that probe it.
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        )
    }
    single {
        ActiveProfileStore(get(), readSubtitleFallback = {
            get<org.siloserver.silo.domain.settings.ProfileSettingsController>().subtitleFallbackLanguage()
        })
    }
    single { org.siloserver.silo.repository.NotInterestedActions(get(), get(), get(), get<PersonalDataRepository>().memberships) }
    single { org.siloserver.silo.repository.TitleRatings(get(), get()) }
    single { org.siloserver.silo.repository.MetadataAiRepository(get()) }
    single { org.siloserver.silo.model.feature.MetadataAiFeatureStore(get()) }
    single { org.siloserver.silo.model.feature.RatingSourcesStore(get()) }
    single { org.siloserver.silo.model.feature.ShuffleFeatureStore(get()) }
    // Live TV: the acting profile's channels, guide state and events. Main,
    // like the shells and channel screens that drive it.
    single {
        val settings = get<SettingsRepository>()
        val socket = get<org.siloserver.silo.network.apiv2.EventsSocketV2Api>()
        org.siloserver.silo.livetv.LiveTvStore(
            api = get(),
            settings = object : org.siloserver.silo.livetv.LiveTvSettings {
                override suspend fun effective(keys: List<String>) = settings.getEffectiveValues(keys)
                override suspend fun writeLastChannel(channelId: String) =
                    when (val result = settings.setProfileDeviceValue(
                        org.siloserver.silo.model.settings.SettingKeys.TV_LAST_CHANNEL,
                        kotlinx.serialization.json.JsonPrimitive(channelId),
                    )) {
                        is org.siloserver.silo.network.ApiResult.Success -> org.siloserver.silo.network.ApiResult.Success(Unit)
                        is org.siloserver.silo.network.ApiResult.Error -> result
                        is org.siloserver.silo.network.ApiResult.NetworkError -> result
                    }
            },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            now = { org.siloserver.silo.util.wallClockMillis() },
            frames = { socket.frames(listOf(org.siloserver.silo.livetv.TV_EVENTS_CHANNEL)) },
            parsing = Dispatchers.Default,
        )
    }
    single { org.siloserver.silo.repository.HomeRealtimeCoordinator(get(), get(), getOrNull()) }
    single { SettingsRepository(get()) }
    // Profile-scoped canonical settings, shared by the phone and TV screens so
    // one platform cannot grow a behavior the other lacks.
    single { org.siloserver.silo.domain.settings.CatalogLanguageRevision() }
    single {
        org.siloserver.silo.domain.settings.ProfileSettingsController(
            get(), get(),
            captureAuthority = { get<TokenManager>().snapshotCurrentScope() },
            invalidateCatalogMetadata = { get<CatalogRepository>().invalidateLocalizedMetadata() },
            queue = getOrNull(),
        )
    }
    single { LibraryPlaybackPrefsRepository(get()) }
    single { DownloadsRepository(get(), getOrNull<org.siloserver.silo.repository.port.DownloadDeletionPort>() ?: org.siloserver.silo.repository.port.NoOpDownloadDeletionPort, get(), get(), get(),
        getOrNull<org.siloserver.silo.repository.port.RevokedDownloadCleanupPort>() ?: org.siloserver.silo.repository.port.NoLocalDownloadCopies) }
    single { EbookReaderRepository(get(), get()) }
    single { SubtitlesRepository(get(), get(), get()) }
    single { PushRegistrationRepository(get()) }

    // REST-backed inbox state plus a realtime factory that builds the default
    // websocket client from the shared HttpClient + NotificationsApi. The
    // factory is lazy so a connection is only minted when connectRealtime() runs.
    single {
        NotificationsRepository(
            api = get(),
            tokens = get(), authorities = getOrNull(), checkpoints = getOrNull(), identityTransitions = get(),
            realtimeFactory = {
                org.siloserver.silo.network.DefaultNotificationsRealtimeClient(
                    socket = get(),
                )
            },
        )
    }

    // One room's snapshot/suggestions state + WS lifecycle. The realtime factory
    // builds the per-room socket client from the shared HttpClient + TokenManager.
    // Each connect mints a single-use v2 room ticket and upgrades with it in the
    // subprotocol; no credential travels in the URL. Lazy so a socket is only
    // minted when connect() runs.
    single {
        val tokenManager: TokenManager = get()
        WatchTogetherRepository(
            api = get(),
            supportsPartyUpgrades = { get<WatchPartyAvailabilityRepository>().features?.partyUpgrades == true },
            authScopeProvider = { tokenManager.snapshotCurrentScope() },
            realtimeFactory = {
                org.siloserver.silo.network.DefaultWatchTogetherRealtimeClient(
                    client = get(),
                    tokenManager = tokenManager,
                )
            },
        )
    }
    // Eager so the identity-transition privacy gate is installed before any
    // profile/server/token mutation can occur. This process-lifetime scope,
    // rather than a screen scope, owns connection replacement and teardown.
    single(createdAtStart = true) {
        RoomSession(
            repository = get<WatchTogetherRepository>(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            identityTransitions = get(),
        )
    }

    // Per-session playback control socket (admin remote control). Parallel to
    // the watch-together realtime client; v2 uses a single-use owner-bound ticket.
    // FACTORY, not single: the client holds one mutable socket session, so each
    // player-screen controller must get its own instance (mirrors how the WT
    // repository mints a fresh client per connect) — a shared singleton would
    // let a second player clobber the first's socket.
    factory<org.siloserver.silo.network.PlaybackRealtimeClient> {
        org.siloserver.silo.network.DefaultPlaybackRealtimeClient(
            client = get(),
            tokenManager = get(),
            gate = get(),
            ownerProvider = get<PlaybackRepository>()::controlOwner,
        )
    }

    // Domain use cases
    single { MediaActionsCoordinator(get()) }
}
