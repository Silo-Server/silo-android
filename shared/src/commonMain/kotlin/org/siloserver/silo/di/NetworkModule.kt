package org.siloserver.silo.di

import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.createSiloClient
import org.siloserver.silo.network.HomeRealtimeClient
import org.siloserver.silo.network.DefaultHomeRealtimeClient
import org.siloserver.silo.network.api.*
import org.siloserver.silo.network.apiv2.*
import org.koin.dsl.module

val networkModule = module {
    single<IdentityTransitionBarrier> { DefaultIdentityTransitionBarrier() }
    single<TokenManager> { TokenManagerImpl(get()) }
    single { org.siloserver.silo.network.AccessChangeSignals() }
    single {
        createSiloClient(
            tokenManager = get(),
            deviceMetadataProvider = getOrNull(),
            diagnosticsObserver = getOrNull(),
            cleartextOriginConsent = getOrNull(),
            accessChangeSignals = get(),
        )
    }
    single { ApiV2Gate(getOrNull()) }
    single { DirectConnectionsV2Api(get(), get()) }
    single {
        MetadataCurationApi(
            createSiloClient(
                tokenManager = get(), deviceMetadataProvider = getOrNull(),
                diagnosticsObserver = getOrNull(), cleartextOriginConsent = getOrNull(),
                accessChangeSignals = get(), retryOnConnectionFailure = false,
            ),
            get(), get(), get(),
        )
    }
    single { MembershipV2Api(get(), get(), get()) }
    single { ApiV2Probe(get()) }
    single { ImageCapabilitiesApi(get(), get(), get()) }
    single { org.siloserver.silo.repository.ImageCapabilitiesSession(get(), get(), get()) }
    // The apps bind an ArtworkLayout; without one, reads carry no artwork widths.
    single { org.siloserver.silo.repository.ArtworkSizing(getOrNull(), get()) }
    single {
        AuthApi(
            client = get(),
            apiV2Gate = get(),
            // The password change must never be resent by the engine.
            nonReplayingClient = createSiloClient(
                tokenManager = get(),
                deviceMetadataProvider = getOrNull(),
                diagnosticsObserver = getOrNull(),
                cleartextOriginConsent = getOrNull(),
                retryOnConnectionFailure = false,
                accessChangeSignals = get(),
            ),
        )
    }
    single { OnboardingApi(get(), get(), get()) }
    single<DeviceLoginApi> { DefaultDeviceLoginApi(get(), get()) }
    single<ServerIdentityApi> { DefaultServerIdentityApi(get()) }
    // /me with a token not saved yet, on a client without the Silo auth plugin.
    single { UnsavedSessionAccountReader() }
    single<org.siloserver.silo.network.api.ExternalSignInApi> {
        org.siloserver.silo.network.api.DefaultExternalSignInApi(get(), get())
    }
    single {
        CatalogV2Api(
            get(), get(), get(),
            // A trailer refresh schedules work. Never replay the POST after a lost response.
            nonReplayingClient = createSiloClient(
                tokenManager = get(),
                deviceMetadataProvider = getOrNull(),
                diagnosticsObserver = getOrNull(),
                cleartextOriginConsent = getOrNull(),
                accessChangeSignals = get(),
                retryOnConnectionFailure = false,
            ),
        )
    }
    single { org.siloserver.silo.network.apiv2.ThemeMusicV2Api(get(), get(), get()) }
    single { PersonRefreshV2Api(get(), get(), get()) }
    single { WatchDetailV2Api(get(), get(), get()) }
    single { WatchProgressV2Api(get(), get(), get()) }
    single<org.siloserver.silo.playback.trickplay.TrickplayManifestSource> {
        org.siloserver.silo.network.apiv2.TrickplayV2Api(get(), get(), get())
    }
    single { CatalogApi(get(), get(), get(), get()) }
    single { PersonalDataApi(get(), get(), get()) }
    single {
        CollectionApi(
            get(), get(), get(),
            // A lost create response must be reconciled against the list before another POST.
            nonReplayingClient = createSiloClient(
                tokenManager = get(),
                deviceMetadataProvider = getOrNull(),
                diagnosticsObserver = getOrNull(),
                cleartextOriginConsent = getOrNull(),
                accessChangeSignals = get(),
                retryOnConnectionFailure = false,
            ),
        )
    }
    single { ProfileApi(get(), get(), get()) }
    single { LibrarySectionItemsV2Api(get(), get(), get()) }
    single { HomeSectionsV2Api(get(), get(), get()) }
    single {
        // The layout PUT must go through readback after an uncertain result.
        ProfileSectionsV2Api(
            client = get(),
            nonReplayingClient = createSiloClient(
                tokenManager = get(),
                deviceMetadataProvider = getOrNull(),
                diagnosticsObserver = getOrNull(),
                cleartextOriginConsent = getOrNull(),
                retryOnConnectionFailure = false,
                accessChangeSignals = get(),
            ),
            tokens = get(),
            gate = get(),
        )
    }
    single { org.siloserver.silo.network.api.SectionRowItemLimit(get<HomeSectionsV2Api>()) }
    single { SectionApi(get(), get(), get(), get(), get()) }
    single { SimilarCardsV2Api(get(), get(), get()) }
    single { TasteProfileV2Api(get(), get(), get()) }
    single { DiscoverV2Api(get(), get(), get()) }
    single { ShufflesV2Api(get(), get(), get()) }
    single { RecommendationApi(get(), get(), get(), get()) }
    single<RequestsApi> { DefaultRequestsApi(get(), get(), get()) }
    single<MetadataAiApi> { DefaultMetadataAiApi(get(), get(), get()) }
    single<org.siloserver.silo.network.api.RatingsCapabilityApi> {
        org.siloserver.silo.network.api.DefaultRatingsCapabilityApi(get(), get(), get())
    }
    single { EventsSocketV2Api(get(), get(), get(), getOrNull()) }
    single<HomeRealtimeClient> { DefaultHomeRealtimeClient(get()) }
    single<CalendarApi> { DefaultCalendarApi(get(), get(), get()) }
    single { HealthApi(get()) }
    single { BrandingApi(get()) }
    single { SettingsV2Api(get(), get(), get()) }
    single { SettingsApi(get()) }
    single { LibraryPlaybackPrefsApi(get()) }
    single { DownloadRegistryV2Api(get(), get(), get(), get()) }
    single { DownloadCreationV2Api(get(), get(), get(), get(), get()) }
    single { org.siloserver.silo.network.apiv2.DownloadMonitorV2Api(get(), get(), get(), get()) }
    single { DownloadsApi(get(), get(), get()) }
    single { EbookReaderV2Api(get(), get(), get()) }
    single { EbookReaderApi(get()) }
    single { SubtitleAiReadsV2Api(get(), get(), get()) }
    single { SubtitleDownloadV2Api(get(), get(), get()) }
    single { SubtitleReadsV2Api(get(), get(), get()) }
    single { SubtitleAiCreateV2Api(get(), get(), get()) }
    single { SubtitleSyncV2Api(get(), get(), get()) }
    single<WatchCompanionApi> {
        WatchCompanionV2Api(
            client = get(),
            tokens = get(),
            gate = get(),
            // A recap can cost money, so its request must never be resent by the engine.
            nonReplayingClient = createSiloClient(
                tokenManager = get(),
                deviceMetadataProvider = getOrNull(),
                diagnosticsObserver = getOrNull(),
                cleartextOriginConsent = getOrNull(),
                retryOnConnectionFailure = false,
                accessChangeSignals = get(),
            ),
        )
    }
    single<SubtitlesApi> { DefaultSubtitlesApi(get(), get(), get(), get()) }
    single<NotificationsApi> { NotificationsV2Api(get(), get(), get()) }
    single<PushRegistrationApi> { DefaultPushRegistrationApi(get(), get(), get()) }
    single<WatchTogetherApi> {
        DefaultWatchTogetherApi(
            client = get(),
            gate = get(),
            tokens = get(),
            // Start, select, and promote must never be resent by the engine.
            nonReplayingClient = createSiloClient(
                tokenManager = get(),
                deviceMetadataProvider = getOrNull(),
                diagnosticsObserver = getOrNull(),
                cleartextOriginConsent = getOrNull(),
                retryOnConnectionFailure = false,
                accessChangeSignals = get(),
            ),
        )
    }
    single<DiagnosticsApi> { DefaultDiagnosticsApi(get(), gate = get()) }
}
