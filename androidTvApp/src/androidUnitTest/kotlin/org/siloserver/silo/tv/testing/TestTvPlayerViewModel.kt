package org.siloserver.silo.tv.testing

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.common.player.AudioCapabilityManager
import org.siloserver.silo.common.player.FinalPlaybackPositionWriter
import org.siloserver.silo.common.player.PlaybackAnalyticsListener
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.common.player.video.VideoPlaybackSessionCoordinator
import org.siloserver.silo.domain.player.IntroAutoSkipController
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.feature.ShuffleFeatureStore
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultSubtitlesApi
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.ApiV2Probe
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.ShufflesV2Api
import org.siloserver.silo.network.apiv2.SubtitleAiCreateV2Api
import org.siloserver.silo.network.apiv2.SubtitleAiReadsV2Api
import org.siloserver.silo.network.apiv2.SubtitleDownloadV2Api
import org.siloserver.silo.network.apiv2.SubtitleReadsV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PlaybackJournalEntry
import org.siloserver.silo.repository.PlaybackJournalStore
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.SequencedPlayback
import org.siloserver.silo.repository.SubtitlesRepository
import org.siloserver.silo.repository.port.CatalogCachePort
import org.siloserver.silo.repository.port.NoOpCatalogCachePort
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.tv.ui.screens.player.TvPlayerLaunchArgs
import org.siloserver.silo.tv.ui.screens.player.TvPlayerViewModel

/** The real TV player view model over [client], for a signed-in profile. It starts no playback. */
internal fun testTvPlayerViewModel(
    scope: CoroutineScope,
    client: HttpClient,
    launchArgs: TvPlayerLaunchArgs,
    catalogCache: CatalogCachePort = NoOpCatalogCachePort,
): TvPlayerViewModel {
    val owner = AuthScopeSnapshot("server", "profile", "https://silo.test", profileToken = null)
    val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = owner
    }
    val gate = ApiV2Gate.Unrestricted
    val manager = PlaybackSessionManager(PlaybackRepository(sequencedPlayback(client, tokens)), tokens)
    val context = ApplicationProvider.getApplicationContext<Application>()
    return TvPlayerViewModel(
        videoPlaybackCoordinator = VideoPlaybackSessionCoordinator { error("no playback starts in this test") },
        playbackSessionManager = manager,
        playbackAnalytics = PlaybackAnalyticsListener(),
        capabilityDetector = PlaybackCapabilityDetector(
            context,
            AudioCapabilityManager(context),
            LibassBridge(false),
            SiloClientBuildIdentity(buildNumber = "5", channel = "release"),
        ),
        playerSettingsStore = FakePlayerSettingsStore(),
        subtitlePosition = org.siloserver.silo.common.settings.SubtitlePositionEditor(FakePlayerSettingsStore(), scope),
        introAutoSkipController = IntroAutoSkipController(scope),
        segmentSkipController = IntroAutoSkipController(scope),
        sessionLifecycle = PlaybackSessionLifecycle(
            manager, HealthApi(client), PersonalDataRepository(PersonalDataApi(client)), scope,
        ),
        sleepTimer = SleepTimerController(scope),
        subtitlesRepository = SubtitlesRepository(
            DefaultSubtitlesApi(
                SubtitleReadsV2Api(client, tokens, gate),
                SubtitleDownloadV2Api(client, tokens, gate),
                SubtitleAiReadsV2Api(client, tokens, gate),
                SubtitleAiCreateV2Api(client, tokens, gate),
            ),
        ),
        userItemStatePort = NoOpUserItemStatePort,
        finalPlaybackPositionWriter = FinalPlaybackPositionWriter(scope = scope, scopeProvider = { null }, write = {}),
        catalogRepository = CatalogRepository(CatalogApi(client), catalogCache),
        serverReachabilityMonitor = ServerReachabilityMonitor(ApiV2Probe(client)::probeFresh, scope, { null }),
        launchArgs = launchArgs,
        shuffleFeatureStore = ShuffleFeatureStore(ShufflesV2Api(client, tokens, gate)),
    )
}

/** The state a started item would have, which a test sets instead of starting one. */
@Suppress("UNCHECKED_CAST")
internal val TvPlayerViewModel.stateForTest: MutableStateFlow<TvPlayerViewModel.UiState>
    get() = TvPlayerViewModel::class.java.getDeclaredField("_uiState")
        .also { it.isAccessible = true }
        .get(this) as MutableStateFlow<TvPlayerViewModel.UiState>

private fun sequencedPlayback(client: HttpClient, tokens: TokenManager) = SequencedPlayback(
    PlaybackV2Api(client, ApiV2Gate.Unrestricted),
    tokens,
    object : DurableLoginAuthorityProvider {
        override suspend fun snapshotDurableLoginAuthority(): DurableLoginAuthority? = null
    },
    object : PlaybackJournalStore {
        var entries = emptyList<PlaybackJournalEntry>()
        override suspend fun read() = entries
        override suspend fun write(entries: List<PlaybackJournalEntry>) {
            this.entries = entries
        }
    },
) { "stop" }
