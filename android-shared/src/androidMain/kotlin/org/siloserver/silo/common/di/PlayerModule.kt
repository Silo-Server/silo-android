@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.di

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import org.siloserver.silo.common.player.MediaAuthInterceptor
import org.siloserver.silo.common.player.MediaAuthSession
import org.siloserver.silo.common.player.PlaybackAnalyticsListener
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.PlaybackNetworkMonitor
import org.siloserver.silo.common.player.audio.DelayAudioProcessor
import org.siloserver.silo.common.player.buildPlayerOkHttpClient
import org.siloserver.silo.common.player.buildPlayerRefreshOkHttpClient
import org.siloserver.silo.common.player.resolvePlaybackBufferDeviceProfile
import org.siloserver.silo.common.player.withSidecarSubtitleTimeouts
import org.siloserver.silo.common.player.subtitle.SubtitleOffsetHolder
import org.siloserver.silo.libass.AssOverlayRenderConfig
import org.siloserver.silo.libass.LibassBridge
import okhttp3.OkHttpClient
import org.koin.android.ext.koin.androidContext
import org.koin.core.qualifier.named
import org.koin.dsl.module

/**
 * Shared player DI module. Both `androidApp` and `androidTvApp` must include
 * this via `playerModule` in their Koin startup. Named singletons keep the
 * pooled media OkHttpClient distinct from anything Ktor may expose later.
 */
val PLAYER_OKHTTP_QUALIFIER = named("player-okhttp")
val PLAYER_TRANSPORT_OKHTTP_QUALIFIER = named("player-transport-okhttp")
val PLAYER_HTTP_DATA_SOURCE_FACTORY_QUALIFIER = named("player-http-data-source-factory")
/** HTTP/1.1-only twins of the two media transports, for `require_http11` sessions. */
val PLAYER_HTTP11_DATA_SOURCE_FACTORY_QUALIFIER = named("player-http11-data-source-factory")
val PLAYER_SIDECAR_SUBTITLE_HTTP11_DATA_SOURCE_FACTORY_QUALIFIER = named("player-sidecar-subtitle-http11-data-source-factory")
val PLAYER_SIDECAR_SUBTITLE_HTTP_DATA_SOURCE_FACTORY_QUALIFIER = named("player-sidecar-subtitle-http-data-source-factory")
val AUDIOBOOK_PLAYBACK_SESSION_MANAGER_QUALIFIER = named("audiobook-playback-session-manager")
val AUDIOBOOK_PLAYBACK_SESSION_LIFECYCLE_QUALIFIER = named("audiobook-playback-session-lifecycle")

val playerModule = module {
    // Lightweight bootstrap client for the refresh RPC — no interceptors so a
    // 401 on the refresh call can't loop back through MediaAuthInterceptor.
    single(named("player-refresh-okhttp")) { buildPlayerRefreshOkHttpClient() }

    single {
        MediaAuthSession(
            tokenManager = get(),
            refreshClient = get(named("player-refresh-okhttp")),
            cleartextOriginConsent = getOrNull(),
        )
    }
    single { MediaAuthInterceptor(authSession = get()) }

    single<OkHttpClient>(PLAYER_TRANSPORT_OKHTTP_QUALIFIER) {
        buildPlayerOkHttpClient(cleartextOriginConsent = getOrNull())
    }

    // Reader/download callers still consume the authenticated OkHttp client.
    // Media3 itself uses the raw pooled transport below and applies auth in a
    // transport-neutral data-source wrapper.
    single<OkHttpClient>(PLAYER_OKHTTP_QUALIFIER) {
        get<OkHttpClient>(PLAYER_TRANSPORT_OKHTTP_QUALIFIER)
            .newBuilder()
            .addInterceptor(get<MediaAuthInterceptor>())
            .build()
    }
    single<OkHttpClient> { get(PLAYER_OKHTTP_QUALIFIER) }

    single<HttpDataSource.Factory>(PLAYER_HTTP_DATA_SOURCE_FACTORY_QUALIFIER) {
        OkHttpDataSource.Factory(org.siloserver.silo.common.player.auxiliaryAwareCallFactory(get<OkHttpClient>(PLAYER_TRANSPORT_OKHTTP_QUALIFIER)))
    }

    // Same pool and interceptors; only the per-read wait differs (#458).
    single<HttpDataSource.Factory>(PLAYER_SIDECAR_SUBTITLE_HTTP_DATA_SOURCE_FACTORY_QUALIFIER) {
        OkHttpDataSource.Factory(
            org.siloserver.silo.common.player.auxiliaryAwareCallFactory(
                get<OkHttpClient>(PLAYER_TRANSPORT_OKHTTP_QUALIFIER).withSidecarSubtitleTimeouts(),
            ),
        )
    }

    single<HttpDataSource.Factory>(PLAYER_HTTP11_DATA_SOURCE_FACTORY_QUALIFIER) {
        org.siloserver.silo.common.player.http11DataSourceFactory(get<OkHttpClient>(PLAYER_TRANSPORT_OKHTTP_QUALIFIER))
    }
    single<HttpDataSource.Factory>(PLAYER_SIDECAR_SUBTITLE_HTTP11_DATA_SOURCE_FACTORY_QUALIFIER) {
        org.siloserver.silo.common.player.http11DataSourceFactory(
            get<OkHttpClient>(PLAYER_TRANSPORT_OKHTTP_QUALIFIER).withSidecarSubtitleTimeouts(),
        )
    }

    single { DefaultBandwidthMeter.Builder(androidContext()).build() }

    // Each plan's throughput_kbps: the player's video requests feed it, plan summaries read it.
    single {
        val network = get<PlaybackNetworkEvidenceProvider>()
        org.siloserver.silo.common.player.PlaybackThroughputMeter(networkId = { network.snapshot().networkId })
    }

    single<PlaybackNetworkEvidenceProvider> {
        PlaybackNetworkMonitor(androidContext(), get())
    }

    single { PlaybackAnalyticsListener() }

    single { DelayAudioProcessor() }

    single { SubtitleOffsetHolder() }

    single {
        val context = androidContext()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val totalRamBytes = activityManager?.let { manager ->
            runCatching {
                ActivityManager.MemoryInfo().also(manager::getMemoryInfo).totalMem
            }.getOrDefault(0L)
        } ?: 0L
        val profile = resolvePlaybackBufferDeviceProfile(
            runtimeMaxMemoryBytes = Runtime.getRuntime().maxMemory(),
            memoryClassMb = activityManager?.memoryClass ?: 0,
            isLowRamDevice = activityManager?.isLowRamDevice == true,
            totalRamBytes = totalRamBytes,
        )
        val renderConfig = AssOverlayRenderConfig.forDevice(
            profile.isLowRamDevice,
            profile.totalRamBytes,
            profile.heapLimitMb,
        )
        LibassBridge(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q, renderConfig)
    }
}
