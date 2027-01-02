package org.siloserver.silo.tv

import android.app.Application
import androidx.work.Configuration
import androidx.work.WorkManager
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import org.siloserver.silo.common.di.playerInfraModule
import org.siloserver.silo.common.ui.marquee.marqueeModule
import org.siloserver.silo.common.di.watchPartyModule
import org.siloserver.silo.common.di.playerModule
import org.siloserver.silo.common.direct.SiloDirectStarter
import org.siloserver.silo.common.diagnostics.DiagnosticsCoordinator
import org.siloserver.silo.common.diagnostics.DiagnosticsStartup
import org.siloserver.silo.common.diagnostics.diagnosticsModule
import org.siloserver.silo.di.sharedModules
import org.siloserver.silo.tv.di.androidTvModule
import org.siloserver.silo.tv.watchnext.TvWorkerFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.siloserver.silo.common.images.buildSiloImageLoader

/**
 * Implements `Configuration.Provider` rather than installing Koin's
 * `workManagerFactory()` inside `startKoin { … }`. The Koin path loses the
 * race against WorkManager's androidx.startup auto-init (which runs before
 * `Application.onCreate` on many devices), silently leaving WorkManager on
 * its reflection-based factory — which cannot construct
 * [org.siloserver.silo.tv.watchnext.WatchNextSyncWorker]'s injected
 * constructor. Mirrors the phone app's SiloApplication +
 * AppWorkerFactory recipe (see that file for the full history).
 */
class SiloTvApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        DiagnosticsStartup.installCrashCapture(this)
        // Before any request: every HTTP client sends this as its User-Agent.
        org.siloserver.silo.network.SiloUserAgent.install(
            product = "Silo-Android-TV",
            version = BuildConfig.VERSION_NAME,
            build = org.siloserver.silo.common.network.normalizedClientBuildNumber(BuildConfig.BUILD_NUMBER),
            channel = BuildConfig.RELEASE_CHANNEL,
        )
        // Before any request: v2 problem details show in the app's language.
        org.siloserver.silo.common.i18n.ServerText.install(this)
        org.siloserver.silo.common.i18n.LocaleFormat.refresh(this)
        org.siloserver.silo.common.i18n.EnglishText.install(this)
        val koinApp = startKoin {
            androidContext(this@SiloTvApplication)
            modules(sharedModules() + playerModule + playerInfraModule + marqueeModule + watchPartyModule + androidTvModule + diagnosticsModule)
        }
        DiagnosticsStartup.startCoordinator { koinApp.koin.get<DiagnosticsCoordinator>() }
        // Account-scoped preferences and local state: adopt pre-account values
        // into the migrated account (synchronously, before any store reads
        // them), purge signed-out accounts, and remember the last tile.
        // Guarded — never load-bearing for cold start.
        runCatching {
            org.siloserver.silo.common.store.AccountLocalData(
                context = this@SiloTvApplication,
                registry = koinApp.koin.get(),
                launchPreferences = koinApp.koin.get(),
            ).start()
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Account local data init failed: ${it::class.simpleName}")
        }
        koinApp.koin.get<org.siloserver.silo.repository.ImageCapabilitiesSession>().start(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO),
        )
        // Profile-verification recovery: clears a profile whose PIN token the
        // server stopped accepting (after an access change), including when
        // background work hits it first. Guarded — never load-bearing.
        runCatching {
            koinApp.koin.get<org.siloserver.silo.repository.ProfileVerificationRecovery>()
        }.onFailure {
            // Class name only: the exception chain can carry auth or server data.
            android.util.Log.w("SiloTvApplication", "Profile verification recovery init failed: ${it::class.simpleName}")
        }
        // Live-home socket (Apple realtime-updates spec). Guarded — a dead
        // socket just means Home refreshes on open only.
        runCatching {
            org.siloserver.silo.tv.home.HomeRealtimeForegroundStarter(
                coordinator = koinApp.koin.get(),
                profileRepository = koinApp.koin.get(),
                accessCheck = koinApp.koin.getOrNull(),
            ).register()
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Home realtime starter init failed", it)
        }
        // Live TV capability and events. Guarded: without it the tab appears
        // on the next visit instead of when TV channels are turned on.
        runCatching {
            androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(
                koinApp.koin.get<org.siloserver.silo.common.livetv.LiveTvForegroundStarter>(),
            )
            org.siloserver.silo.common.livetv.watchDeviceClockForLiveTv(this, koinApp.koin.get())
            org.siloserver.silo.common.livetv.watchNetworkForLiveTv(this, koinApp.koin.get())
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Live TV starter init failed", it)
        }
        // The androidx.startup WorkManagerInitializer is opted out in the
        // manifest; force-initialise explicitly with TvWorkerFactory now
        // that Koin is up. runCatching guards the "already initialised"
        // IllegalStateException in case anything else got there first.
        runCatching {
            WorkManager.initialize(this, workManagerConfiguration)
            android.util.Log.i("SiloTvApplication", "WorkManager.initialize called with TvWorkerFactory")
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "WorkManager.initialize failed (already initialised?)", it)
        }
        // Refresh the launcher's Watch Next row whenever playback ends. Built off
        // the main thread, since it creates the playback session managers.
        // Guarded: without it the hourly refresh still runs.
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        ).launch {
            runCatching {
                val koin = koinApp.koin
                koin.get<org.siloserver.silo.tv.watchnext.WatchNextSeeder>().seedAfterPlayback(
                    sessions = listOf(
                        koin.get<org.siloserver.silo.common.player.PlaybackSessionLifecycle>().state,
                        koin.get<org.siloserver.silo.common.player.PlaybackSessionLifecycle>(
                            org.siloserver.silo.common.di.AUDIOBOOK_PLAYBACK_SESSION_LIFECYCLE_QUALIFIER,
                        ).state,
                    ),
                    hasTemporaryScope = koin.get<org.siloserver.silo.network.TokenManager>()::hasTemporaryScope,
                )
            }.onFailure {
                android.util.Log.w("SiloTvApplication", "Watch Next playback refresh init failed: ${it::class.simpleName}")
            }
        }
        // Use the active server's local address at home (LocalRouteController).
        // Guarded — without it every request stays on the saved address.
        runCatching {
            org.siloserver.silo.common.network.LocalRouteStarter.create(
                context = this@SiloTvApplication,
                registry = koinApp.koin.get(),
                tokenManager = koinApp.koin.get(),
            ).start(androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle)
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Local route starter init failed", it)
        }
        // Read the saved login's path even if Direct cannot start. Only
        // Automatic may fall back to the saved address.
        runCatching {
            val registry = koinApp.koin.get<org.siloserver.silo.network.ServerRegistry>()
            SiloDirectStarter.watchConnectionPath(registry, koinApp.koin.get())
            SiloDirectStarter.create(
                context = this@SiloTvApplication,
                registry = registry,
                tokenManager = koinApp.koin.get(),
                deviceMetadata = koinApp.koin.getOrNull(),
                identities = koinApp.koin.get(),
                authorities = koinApp.koin.get(),
                api = koinApp.koin.get(),
                accessChanges = koinApp.koin.get(),
                identityTransitions = koinApp.koin.get(),
                network = koinApp.koin.get(),
                routeComparisons = koinApp.koin.get(),
            ).start(androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle)
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Silo Direct starter init failed: ${it::class.simpleName}")
        }
        // Measure the connection in the background after sign-in and each
        // return to the foreground, for Auto quality and Settings. Guarded —
        // without it playback sends no estimate.
        runCatching {
            koinApp.koin.get<org.siloserver.silo.common.player.probe.BandwidthProbeScheduler>()
                .start(androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle)
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Bandwidth probe scheduler init failed: ${it::class.simpleName}")
        }
        // Direct HD Audio Passthrough (#823) and Surround Passthrough (#1185):
        // the player's audio output and the capability manager read the same
        // two objects; the profile's settings drive them. Guarded: without it
        // the switch stays off and the limit stays Automatic, as before.
        runCatching {
            val appPackedPassthrough =
                koinApp.koin.get<org.siloserver.silo.common.player.audio.AppPackedPassthroughSwitch>()
            val surroundPassthrough =
                koinApp.koin.get<org.siloserver.silo.common.player.audio.SurroundPassthroughLimit>()
            val playerSettings = koinApp.koin.get<org.siloserver.silo.common.settings.PlayerSettingsStore>()
            kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
            ).launch {
                kotlinx.coroutines.flow.combine(
                    playerSettings.appPackedAudioPassthroughFlow,
                    playerSettings.surroundPassthroughFlow,
                ) { packs, surround ->
                    // With Surround Passthrough off, nothing goes out undecoded.
                    surround to (packs && surround != org.siloserver.silo.model.settings.SurroundPassthroughMode.Off)
                }
                    .retryWhen { e, attempt ->
                        // An unreadable profile store must not crash launch:
                        // keep the switch off, as before the setting existed,
                        // and read again after a capped backoff so later
                        // changes still apply.
                        android.util.Log.w(
                            org.siloserver.silo.common.player.audio.APP_PACKED_PASSTHROUGH_LOG_TAG,
                            "Direct HD Audio Passthrough setting unreadable: ${e::class.simpleName}",
                        )
                        appPackedPassthrough.set(false)
                        delay(minOf(60_000L, 1_000L shl attempt.toInt().coerceAtMost(6)))
                        true
                    }
                    .collect { (surround, enabled) ->
                    surroundPassthrough.set(surround)
                    if (enabled != appPackedPassthrough.enabled) {
                        android.util.Log.i(
                            org.siloserver.silo.common.player.audio.APP_PACKED_PASSTHROUGH_LOG_TAG,
                            "Direct HD Audio Passthrough ${if (enabled) "on" else "off"}",
                        )
                    }
                    appPackedPassthrough.set(enabled)
                }
            }
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "App-packed passthrough binding failed: ${it::class.simpleName}")
        }
        // Send the playback telemetry an earlier launch left unsent: route
        // events whose send failed on the network. Off the main thread.
        // Guarded — never load-bearing for cold start.
        runCatching {
            org.siloserver.silo.common.player.RouteEventReplayStarter(
                registry = koinApp.koin.get(),
                playback = koinApp.koin.get(),
            ).start()
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Route event replay starter init failed: ${it::class.simpleName}")
        }
        // Drain the user-state outbox (Track B) on launch + when connectivity
        // returns. Guarded — never load-bearing for cold start.
        runCatching {
            org.siloserver.silo.common.data.sync.OutboxSyncStarter(
                context = this@SiloTvApplication,
                registry = koinApp.koin.get(),
            ).start()
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Outbox sync starter init failed", it)
        }
        // Compile a sideloaded install with its Baseline Profile. Guarded:
        // without it the system compiles during idle maintenance instead.
        runCatching {
            org.siloserver.silo.tv.startup.BaselineProfileCompiler(this@SiloTvApplication).register()
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Baseline profile compiler init failed: ${it::class.simpleName}")
        }
        // Reclaim the disk and Room rows of servers the user has removed.
        // Derived from "rows with no registry entry", so it is idempotent, also
        // cleans installs that removed servers before this existed, and cannot
        // strand anything if a pass is interrupted. Guarded — never load-bearing
        // for cold start.
        runCatching {
            org.siloserver.silo.common.downloads.installOrphanedServerDataPurge(
                context = this@SiloTvApplication,
                registry = koinApp.koin.get(),
                database = koinApp.koin.get(),
                storage = koinApp.koin.get(),
                legacyImporter = koinApp.koin.getOrNull(),
            )
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Orphaned server purge init failed", it)
        }
        // One-time migration: drain the legacy .record.json download sidecar tree
        // into Room so pre-cutover downloads keep their metadata. Guarded — runs
        // off the main thread, never load-bearing for cold start.
        runCatching {
            val importer = koinApp.koin.get<org.siloserver.silo.common.downloads.LegacyDownloadImporter>()
            kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
            ).launch {
                runCatching { importer.awaitImport(System.currentTimeMillis()) }
                    .onFailure { android.util.Log.w("SiloTvApplication", "Legacy download import failed", it) }
            }
        }.onFailure {
            android.util.Log.w("SiloTvApplication", "Legacy download importer init failed", it)
        }
    }

    override val workManagerConfiguration: Configuration
        get() {
            android.util.Log.i("SiloTvApplication", "workManagerConfiguration accessed; installing TvWorkerFactory")
            return Configuration.Builder()
                .setWorkerFactory(TvWorkerFactory())
                .build()
        }

    /** Coil setup is shared with the phone app — see [buildSiloImageLoader]. */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        buildSiloImageLoader(context, cacheDir)
}
