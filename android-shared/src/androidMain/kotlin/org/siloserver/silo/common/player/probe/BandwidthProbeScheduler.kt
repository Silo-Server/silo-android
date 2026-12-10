package org.siloserver.silo.common.player.probe

import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.diagnostics.SiloLog
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.common.player.usesCellularQuality
import org.siloserver.silo.domain.player.SpeedTestMeter
import org.siloserver.silo.domain.player.SpeedTestMode
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import org.siloserver.silo.model.playback.CONNECTION_SPEED_V1_FEATURE
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.apiv2.BandwidthProbeResponseV2
import org.siloserver.silo.network.apiv2.PlaybackBandwidthProbeResultV2
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.localroute.LocalRoute
import org.siloserver.silo.network.localroute.LocalRouteState
import org.siloserver.silo.network.localroute.LocalRoutes
import org.siloserver.silo.network.localroute.onSavedAddress
import org.siloserver.silo.util.parseRfc3339ToEpochMillis

/** Let the first screen settle before spending bandwidth on a probe. */
const val PROBE_START_DELAY_MS = 5_000L

/**
 * How long a reading stands when the server names no
 * `bandwidth_probe_max_age_seconds`: playback starts send it, and nothing
 * measures that connection again, until it is this old.
 */
const val BANDWIDTH_READING_LIFETIME_MS = 7 * 24 * 60 * 60 * 1000L

/**
 * How long after a playback start a probe holds off. Media is still loading
 * for a while after a start, so the playing-media check alone would let a
 * check that runs then probe during startup.
 */
const val PLAYBACK_START_QUIET_MS = 60_000L

/**
 * Initial delay before retrying a failed post-probe `GET /connection` refresh
 * after a constrained automatic probe, so a transient lookup failure does not
 * lose the server's next `retest_after`.
 */
internal const val POST_PROBE_REFRESH_RETRY_MS = 60_000L

/** Maximum backoff interval when repeated post-probe refresh lookups fail. */
internal const val MAX_POST_PROBE_REFRESH_RETRY_MS = 30 * 60_000L

/**
 * Where a playback start reads the probe estimate it sends as
 * `bandwidth_estimate_kbps` with source `probe`.
 */
interface PlaybackBandwidthEstimates {
    /**
     * The highest current reading's kbps for a start on [serverId]
     * (`AuthScopeSnapshot.serverId`) whose media takes the local route only
     * when [allowsLocalRoute], on the network in use now. Null when the
     * readings belong to another server or route (a borrowed TV identity, a
     * Watch Party start beside a local route), none is current, or the
     * network is metered or cellular.
     */
    fun freshEstimateKbps(serverId: String?, allowsLocalRoute: Boolean): Int?

    /** Playback is starting: stop a running probe and hold off new ones while the media loads. */
    fun playbackStarting() = Unit

    /** Marks the active connection constrained (e.g. a plan carrying `bandwidth_limit`). */
    fun noteConstrainedPlayback() = Unit

    /**
     * Drops a stale local settled probe outgrown by clean post-stall playback
     * headroom so an immediate next-item start does not resend the old slow probe.
     */
    fun notePlaybackRecovery(headroomKbps: Int, cleanPlayedMs: Long) = Unit

    companion object {
        /** No probe: playback requests carry no estimate. */
        val None: PlaybackBandwidthEstimates = object : PlaybackBandwidthEstimates {
            override fun freshEstimateKbps(serverId: String?, allowsLocalRoute: Boolean): Int? = null
        }
    }
}

/** One speed test result, as Settings shows it and the server stores it. */
data class BandwidthEstimate(
    val kbps: Int,
    /** `wifi`, `ethernet`, `cellular` or `other`, as reported to the server. */
    val transport: String,
    /** When it was measured, in epoch milliseconds. */
    val measuredAtEpochMs: Long,
    /** The link is at least [kbps]: a quick test that reached its target, or a capped rate. */
    val lowerBound: Boolean = false,
)

/** The rate this device's playback received data at, which the server kept. Always a lower bound. */
data class PlaybackSample(val kbps: Int, val measuredAtEpochMs: Long)

/** What a probe request came to. */
sealed interface ProbeOutcome {
    /**
     * [estimate] was measured. With [saved] false the server did not store
     * it: starts send it only when the report failed in transport, and
     * Settings goes on showing the server's reading.
     */
    data class Measured(val estimate: BandwidthEstimate, val saved: Boolean) : ProbeOutcome

    /**
     * An automatic check ended without a test: a current reading proves the
     * link, the admin turned automatic tests off, a phone's link type is
     * unknown, or a 429 still holds.
     */
    data object NotTested : ProbeOutcome

    /** HTTP 429: try again after [retryAfterSeconds]. */
    data class RateLimited(val retryAfterSeconds: Int) : ProbeOutcome

    /** The server refused the download (no capable media path). */
    data object Unavailable : ProbeOutcome

    /** Too little data arrived to give a rate. */
    data object TooLittleData : ProbeOutcome

    /** The request or the capability read failed, or the first byte never came. */
    data class NetworkError(val cause: Throwable?) : ProbeOutcome

    /** A metered or cellular network: speed tests are skipped. */
    data object Metered : ProbeOutcome

    /** No network. */
    data object Offline : ProbeOutcome

    /** Media is playing or starting, and a probe would slow it and under-measure. */
    data object PlaybackActive : ProbeOutcome

    /** Signed out, or the server does not advertise `connection_speed_v1` with a probe URL. */
    data object NotSupported : ProbeOutcome

    /** The network or server changed, or Silo left the foreground, before the probe finished. */
    data object Interrupted : ProbeOutcome
}

/**
 * Emits each time the signed-in profile changes to another one on the same
 * server, given (server id, profile id) pairs. The speed test's target follows
 * the profile's libraries. A change of server, or one through no profile, is a
 * change of the active server instead.
 */
fun Flow<Pair<String?, String?>>.profileSwitches(): Flow<Unit> = flow {
    var previous: Pair<String?, String?>? = null
    collect { next ->
        val last = previous
        previous = next
        val sameServer = last?.first != null && last.first == next.first
        val otherProfile = last?.second != null && next.second != null && last.second != next.second
        if (sameServer && otherProfile) emit(Unit)
    }
}

/**
 * Speed tests are skipped on this network, and starts send no estimate: it is
 * metered or cellular by the rule that picks the phone's cellular quality, so
 * a VPN's own metered flag does not count.
 */
val PlaybackNetworkSnapshot.skipsBandwidthProbe: Boolean
    get() = usesCellularQuality

/**
 * Android reports no link type that tells metered from unmetered: a VPN that
 * runs over no Wi-Fi, Ethernet or cellular network it names, whose own
 * metered flag does not count. Such a link counts as unmetered, but a phone or
 * tablet runs no automatic test on it.
 */
val PlaybackNetworkSnapshot.linkTypeUnknown: Boolean
    get() = connected && transport == "vpn"

/** The probe endpoint of the active server and its schedule, for one check or test and its report. */
class BandwidthProbeTarget(
    /** `bandwidth_probe_url`, resolved; [bandwidthProbeDownloadUrl] adds the size. */
    val url: String,
    val scope: AuthScopeSnapshot,
    /** `bandwidth_probe_target_kbps`, the rate a quick test has to prove; null when the server has none. */
    val targetKbps: Int? = null,
    /** `bandwidth_probe_automatic`: false when the admin turned automatic tests off. */
    val automatic: Boolean = true,
    /** `bandwidth_probe_max_age_seconds`, or [BANDWIDTH_READING_LIFETIME_MS] when the server sends none. */
    val readingLifetimeMs: Long = BANDWIDTH_READING_LIFETIME_MS,
) {
    /** `ServerEntry.id` of the server the probe measures. */
    val serverId: String get() = scope.serverId
}

/** The readings the server holds for this device on its current connection ([BandwidthProbeServer.storedReading]). */
sealed interface StoredReadingLookup {
    /** The [probe] and [sample] held for this device on this connection, current or not; null when none has a time. */
    data class Found(
        val probe: BandwidthEstimate?,
        val sample: PlaybackSample?,
        val learnedLimitPresent: Boolean = false,
        val retestAfterEpochMs: Long? = null,
    ) : StoredReadingLookup

    data class Failed(val cause: Throwable?) : StoredReadingLookup
}

/** The finding of a [BandwidthProbeServer.target] lookup. */
sealed interface BandwidthProbeTargetLookup {
    data class Found(val target: BandwidthProbeTarget) : BandwidthProbeTargetLookup
    data object NotSupported : BandwidthProbeTargetLookup
    data class Failed(val cause: Throwable?) : BandwidthProbeTargetLookup
}

/** What became of a result's `POST /api/v2/playback/bandwidth-probe/results`. */
enum class ProbeReport {
    STORED,

    /** The server answered and did not store it. */
    REFUSED,

    /** The request got no answer: the connection failed. */
    UNSENT,
}

/** The server side of a probe: discovery, the readings, the download and the report. */
interface BandwidthProbeServer {
    /** The active profile's probe endpoint and schedule, read from the capability response. */
    suspend fun target(): BandwidthProbeTargetLookup

    /** Downloads the probe for [mode] and hands the answer to [read]. */
    suspend fun download(
        target: BandwidthProbeTarget,
        mode: SpeedTestMode,
        read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult,
    ): BandwidthProbeResult

    /** POSTs [result]. */
    suspend fun report(target: BandwidthProbeTarget, result: PlaybackBandwidthProbeResultV2): ProbeReport

    /**
     * The readings the server already holds for this device on the connection
     * it is using now: `probe` and `playback_sample` of
     * `GET /api/v2/playback/connection`.
     */
    suspend fun storedReading(target: BandwidthProbeTarget): StoredReadingLookup
}

/**
 * [BandwidthProbeServer] over `/api/v2`. The probe runs only for a server
 * whose capability `features` carry [CONNECTION_SPEED_V1_FEATURE] and that
 * names a `bandwidth_probe_url`.
 */
class PlaybackV2BandwidthProbeServer(
    private val api: PlaybackV2Api,
    private val tokens: TokenManager,
    private val localRoutes: LocalRouteState = LocalRoutes.state,
) : BandwidthProbeServer {
    override suspend fun target(): BandwidthProbeTargetLookup {
        // The report is profile-scoped, so a probe needs a chosen profile.
        val scope = tokens.snapshotCurrentScope()?.takeIf { !it.profileId.isNullOrBlank() }
            ?: return BandwidthProbeTargetLookup.NotSupported
        return when (val result = api.capabilities(scope)) {
            is ApiResult.Success -> {
                val capabilities = result.data
                val advertised = capabilities.bandwidthProbeUrl?.takeIf {
                    it.isNotBlank() && CONNECTION_SPEED_V1_FEATURE in capabilities.features
                } ?: return BandwidthProbeTargetLookup.NotSupported
                // A lookup over the local route names the server's LAN
                // address, which would go out without credentials. On the
                // saved address it carries them, and still takes the route.
                val url = runCatching { resolveBandwidthProbeUrl(scope.serverUrl, advertised) }.getOrNull()
                    ?.let { localRoutes.onSavedAddress(it, scope.serverUrl) }
                    ?: return BandwidthProbeTargetLookup.NotSupported
                BandwidthProbeTargetLookup.Found(
                    BandwidthProbeTarget(
                        url = url,
                        scope = scope,
                        targetKbps = capabilities.bandwidthProbeTargetKbps?.takeIf { it > 0 },
                        automatic = capabilities.bandwidthProbeAutomatic,
                        readingLifetimeMs = capabilities.bandwidthProbeMaxAgeSeconds?.takeIf { it > 0 }
                            ?.let { it * 1_000 } ?: BANDWIDTH_READING_LIFETIME_MS,
                    ),
                )
            }
            // An older server has no v2 capabilities at all.
            is ApiResult.Error -> if (result.code == 404) BandwidthProbeTargetLookup.NotSupported
            else BandwidthProbeTargetLookup.Failed(null)
            is ApiResult.NetworkError -> BandwidthProbeTargetLookup.Failed(result.exception)
        }
    }

    override suspend fun download(
        target: BandwidthProbeTarget,
        mode: SpeedTestMode,
        read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult,
    ): BandwidthProbeResult = api.bandwidthProbe(target.scope, bandwidthProbeDownloadUrl(target.url, mode), read)

    override suspend fun report(target: BandwidthProbeTarget, result: PlaybackBandwidthProbeResultV2): ProbeReport =
        when (api.reportBandwidthProbe(target.scope, result)) {
            is ApiResult.Success -> ProbeReport.STORED
            is ApiResult.Error -> ProbeReport.REFUSED
            is ApiResult.NetworkError -> ProbeReport.UNSENT
        }

    override suspend fun storedReading(target: BandwidthProbeTarget): StoredReadingLookup =
        when (val result = api.connection(target.scope)) {
            is ApiResult.Success -> {
                val probe = result.data.probe?.let { stored ->
                    stored.measuredAt?.let(::parseRfc3339ToEpochMillis)?.let { measuredAt ->
                        BandwidthEstimate(
                            kbps = stored.kbps,
                            transport = stored.transport ?: "other",
                            measuredAtEpochMs = measuredAt,
                            lowerBound = stored.lowerBound,
                        )
                    }
                }
                val sample = result.data.playbackSample?.let { stored ->
                    stored.measuredAt?.let(::parseRfc3339ToEpochMillis)?.let { PlaybackSample(stored.kbps, it) }
                }
                val retestAfterEpochMs = result.data.retestAfter?.let(::parseRfc3339ToEpochMillis)
                StoredReadingLookup.Found(
                    probe = probe,
                    sample = sample,
                    learnedLimitPresent = result.data.learnedLimit != null,
                    retestAfterEpochMs = retestAfterEpochMs,
                )
            }
            is ApiResult.Error -> if (result.code == 404) StoredReadingLookup.Found(null, null) else StoredReadingLookup.Failed(null)
            is ApiResult.NetworkError -> StoredReadingLookup.Failed(result.exception)
        }
}

/**
 * Keeps this device's connection readings while Silo is in the foreground and
 * signed in, for playback starts ([freshEstimateKbps]) and Settings
 * ([lastMeasurement], [runNow]). One per process. The spec is *Connection
 * speed test → When to test* in the server repo's
 * `docs/design/2026-10-17-buffering-quality.md`.
 *
 * - **Readings**: a probe and a playback sample, kept for the active server,
 *   network and local route, current while younger than
 *   [BandwidthProbeTarget.readingLifetimeMs]. The server's and this device's
 *   own are kept only within the estimate's bounds, and a time the server
 *   dated ahead of this device's clock counts as now.
 *   Playback starts on that server whose media takes that route send the
 *   highest current one, except that a Test speed result replaces the
 *   sample, as it does on the server. A settled probe proves the
 *   link; a lower bound proves it only while it is at least the current
 *   [BandwidthProbeTarget.targetKbps], and without a target any current reading
 *   proves it.
 * - **Checks**: when Silo returns to the foreground, a server is signed in,
 *   the profile changes, the network changes (another network or interface,
 *   metering, VPN state, or this server's local route coming or going) or
 *   the network is validated again, and at no other time. Under a borrowed
 *   identity (a remote or Cast hand-off on the TV) a check stops after the
 *   capability read, before the server's readings or a test. A check
 *   reads the server's readings ([BandwidthProbeServer.storedReading]) at once,
 *   so a playback start in the first seconds already sends them. Only the
 *   quick test waits,
 *   [PROBE_START_DELAY_MS], and it runs only when automatic tests are on, no
 *   current reading proves the link, and it still may: nothing plays or
 *   starts, and no `429` from that server is waiting out its `Retry-After`. A
 *   check that fails or is refused waits for the next one. Leaving the
 *   foreground stops the checks and any running test.
 * - **Test speed** ([runNow]) runs the accurate test, whatever the readings or
 *   the automatic setting. It replaces a running automatic check rather than
 *   joining it.
 * - **Not**: no test while media plays or starts ([mediaActive],
 *   [playbackStarting], then [PLAYBACK_START_QUIET_MS] for checks), on a
 *   metered or cellular network, or for a server without
 *   `connection_speed_v1`. On a phone or tablet, no automatic test on a link
 *   of unknown type ([linkTypeUnknown]), where Test speed still runs. A check
 *   still reads the server's readings while media plays, since the next start
 *   needs them; media starting cancels a running test, not that read.
 * - **Reporting**: every result is POSTed with the transport it was taken on,
 *   and `lower_bound` when it is one. It is kept for starts once the server
 *   stored it, or when the POST got no answer; a result the server refused
 *   is never kept. Media starting or Silo leaving the foreground does not
 *   cancel the POST.
 *
 * Everything runs on [scope], which must be single-threaded.
 *
 * @param activeServer the active server's id while it is signed in with a
 *   profile, else null.
 * @param profileSwitches emits when the profile changes on the same server
 *   ([profileSwitches]).
 * @param localRoute the local route requests take now ([LocalRouteState.active]).
 */
class BandwidthProbeScheduler(
    private val server: BandwidthProbeServer,
    private val network: PlaybackNetworkEvidenceProvider,
    private val mediaActive: StateFlow<Boolean>,
    private val activeServer: StateFlow<String?>,
    private val scope: CoroutineScope,
    private val profileSwitches: Flow<Unit> = emptyFlow(),
    private val localRoute: StateFlow<LocalRoute?> = MutableStateFlow(null),
    private val probe: BandwidthProbe = BandwidthProbe(),
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
) : PlaybackBandwidthEstimates {

    /** The readings for one server, network and route, with the schedule they are judged by. */
    private data class Cached(
        val serverId: String,
        val networkKey: String,
        val probe: BandwidthEstimate?,
        val sample: PlaybackSample?,
        val lifetimeMs: Long,
        val targetKbps: Int?,
        val retestAfterEpochMs: Long? = null,
        /** False only when [probe] is a local measurement whose report never reached the server (`UNSENT`). */
        val probeStored: Boolean = probe != null,
        /** Unclamped server `measured_at` epoch ms when [probe] came from `GET /connection`. */
        val probeServerMeasuredAtEpochMs: Long? = null,
    )

    /** Local invalidation of a stale settled probe until the server clears or replaces it. */
    private data class RecoveredProbeCutoff(
        val serverId: String,
        val networkKey: String,
        val cutoffEpochMs: Long,
        val invalidatedServerMeasuredAtEpochMs: Long? = null,
    )

    /** Result of checking an incoming probe against [recoveredProbeCutoff]. */
    private data class RecoveryCutoffResult(
        val probe: BandwidthEstimate?,
        val stripped: Boolean,
    )

    /** One check or test, and the outcome it ends with when something cancels it. */
    private class ProbeRun(val manual: Boolean) {
        lateinit var result: Deferred<ProbeOutcome>
        var cancelledFor: ProbeOutcome? = null

        /** Past reading the server's readings and the wait, and into the download. */
        var testing = false

        /** The test is over and its result is being POSTed. */
        var reporting = false
    }

    private val context = requireNotNull(scope.coroutineContext[ContinuationInterceptor]) {
        "The scheduler scope needs a dispatcher."
    }

    // Read from any thread by freshEstimateKbps; written on the scope.
    @Volatile private var cached: Cached? = null

    // Written from any thread by playbackStarting; read on the scope.
    @Volatile private var lastPlaybackAtElapsedMs: Long? = null

    // Set by observe before anything runs on the scope.
    private var phoneOrTablet = false

    // Confined to the scope.
    private var foreground = false
    private var checkJob: Job? = null
    private var retestWakeupJob: Job? = null
    private var constrained = false
    private var refreshRetryAttempt = 0
    private var recoveredProbeCutoff: RecoveredProbeCutoff? = null
    private var inFlight: ProbeRun? = null

    /**
     * After a `429`, by the server that sent it: the time before which no
     * automatic check tests it. Kept across profile, account and server
     * changes for as long as the process runs.
     */
    private val rateLimits = mutableMapOf<String, Long>()

    private val _lastMeasurement = MutableStateFlow<BandwidthEstimate?>(null)

    /**
     * The probe reading the server holds on the active server and network,
     * read from it or measured here and stored, kept past its lifetime so
     * Settings can show it. Null once the network or server changes.
     */
    val lastMeasurement: StateFlow<BandwidthEstimate?> = _lastMeasurement.asStateFlow()

    /** The network as the probe sees it, for Settings. */
    val networkUpdates: Flow<PlaybackNetworkSnapshot> get() = network.updates

    private val _networkChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Each network change, and each return to validated connectivity, as the checks see them: for Settings. */
    val networkChanges: Flow<Unit> = _networkChanges.asSharedFlow()

    /**
     * Follows [lifecycle] (the process lifecycle) and the network, server and
     * media signals. [phoneOrTablet] is true in the phone app, which runs no
     * automatic test on a link of unknown type.
     */
    fun start(lifecycle: Lifecycle, phoneOrTablet: Boolean = false) {
        observe(phoneOrTablet)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                scope.launch { onForeground() }
            }

            override fun onStop(owner: LifecycleOwner) {
                scope.launch { onBackground() }
            }
        })
    }

    internal fun observe(phoneOrTablet: Boolean = false) {
        this.phoneOrTablet = phoneOrTablet
        scope.launch {
            var last: Pair<String, Boolean>? = null
            combine(network.updates, localRoute) { snapshot, route -> networkKey(snapshot, route) to snapshot.validated }
                .distinctUntilChanged()
                .collect { next ->
                    val previous = last
                    last = next
                    when {
                        previous == null -> Unit
                        previous.first != next.first -> onNetworkChanged()
                        // Validated again: a read that failed meanwhile can reach the server now.
                        next.second && !previous.second -> onConnectivityReturned()
                    }
                }
        }
        scope.launch {
            activeServer.drop(1).collect(::onServerChanged)
        }
        scope.launch {
            profileSwitches.collect { onProfileSwitched() }
        }
        scope.launch {
            var wasActive = mediaActive.value
            mediaActive.collect { active ->
                if (active) {
                    onPlaybackActive()
                } else if (wasActive && constrained && activeServer.value != null) {
                    check()
                }
                wasActive = active
            }
        }
    }

    override fun freshEstimateKbps(serverId: String?, allowsLocalRoute: Boolean): Int? {
        val entry = cached?.takeIf { it.serverId == serverId && onThisNetwork(it, network.snapshot()) } ?: return null
        // Read over the local route, which media on the saved address does not take.
        if (!allowsLocalRoute && localRoute.value?.serverId == entry.serverId) return null
        return listOfNotNull(
            entry.probe?.takeIf { isCurrent(it.measuredAtEpochMs, entry) }?.kbps,
            entry.sample?.takeIf { isCurrent(it.measuredAtEpochMs, entry) }?.kbps,
        ).maxOrNull()
    }

    override fun playbackStarting() {
        lastPlaybackAtElapsedMs = elapsedClock()
        scope.launch { cancelTest(ProbeOutcome.PlaybackActive) }
    }

    override fun noteConstrainedPlayback() {
        scope.launch { constrained = true }
    }

    override fun notePlaybackRecovery(headroomKbps: Int, cleanPlayedMs: Long) {
        if (headroomKbps !in READING_KBPS || cleanPlayedMs < 120_000L) return
        scope.launch {
            val current = cached ?: return@launch
            val probe = current.probe ?: return@launch
            if (probe.lowerBound) return@launch
            val cutoff = wallClock() - cleanPlayedMs
            if (probe.measuredAtEpochMs > cutoff) return@launch
            val target = current.targetKbps
            if (target != null && probe.kbps >= target) return@launch
            val threshold = (probe.kbps * 5 + 3) / 4
            if (headroomKbps < threshold) return@launch
            val previousCutoff = recoveredProbeCutoff
                ?.takeIf { it.serverId == current.serverId && it.networkKey == current.networkKey }
            val invalidatedServerMeasuredAt = listOfNotNull(
                current.probeServerMeasuredAtEpochMs,
                previousCutoff?.invalidatedServerMeasuredAtEpochMs,
            ).maxOrNull()
            recoveredProbeCutoff = RecoveredProbeCutoff(
                serverId = current.serverId,
                networkKey = current.networkKey,
                cutoffEpochMs = maxOf(cutoff, previousCutoff?.cutoffEpochMs ?: Long.MIN_VALUE),
                invalidatedServerMeasuredAtEpochMs = invalidatedServerMeasuredAt,
            )
            cached = current.copy(
                probe = null,
                probeStored = false,
                probeServerMeasuredAtEpochMs = null,
            )
            _lastMeasurement.value = null
        }
    }

    /**
     * **Test speed**: runs the accurate test now, in the foreground, and
     * reports the result. Refuses as the checks do, except that a current
     * reading, the automatic setting and the quiet period after a start do
     * not matter: it runs whenever no media plays. Replaces a running
     * automatic check; joins another Test speed.
     */
    suspend fun runNow(): ProbeOutcome = withContext(context) {
        gate(manual = true)?.let { return@withContext it }
        probeOnce(manual = true)
    }

    internal fun onForeground() {
        foreground = true
        if (activeServer.value != null) check()
    }

    internal fun onBackground() {
        foreground = false
        checkJob?.cancel()
        checkJob = null
        cancelRetestWakeup()
        // A result already measured still goes to the server.
        if (inFlight?.reporting != true) cancelInFlight(ProbeOutcome.Interrupted)
    }

    private fun onNetworkChanged() {
        forget()
        cancelInFlight(ProbeOutcome.Interrupted)
        if (activeServer.value != null) check()
        _networkChanges.tryEmit(Unit)
    }

    /** The same network again, now validated: what it holds still applies. */
    private fun onConnectivityReturned() {
        // A check still reading or waiting began before the network reached
        // the server: read again rather than join it. Test speed, a running
        // download and a result's POST carry on.
        if (inFlight?.let { it.manual || it.testing || it.reporting } == false) cancelInFlight(ProbeOutcome.Interrupted)
        if (activeServer.value != null) check()
        _networkChanges.tryEmit(Unit)
    }

    private fun onServerChanged(serverId: String?) {
        if (serverId == null || cached?.serverId != serverId || recoveredProbeCutoff?.let { it.serverId != serverId } == true) forget()
        cancelInFlight(ProbeOutcome.Interrupted)
        if (serverId != null) check() else checkJob?.cancel()
    }

    /** Another profile on the same server: its target and credentials apply now. */
    private fun onProfileSwitched() {
        cancelInFlight(ProbeOutcome.Interrupted)
        if (activeServer.value != null) check()
    }

    private fun onPlaybackActive() {
        lastPlaybackAtElapsedMs = elapsedClock()
        cancelTest(ProbeOutcome.PlaybackActive)
    }

    private fun forget() {
        cached = null
        recoveredProbeCutoff = null
        constrained = false
        refreshRetryAttempt = 0
        cancelRetestWakeup()
        _lastMeasurement.value = null
    }

    private fun cancelInFlight(reason: ProbeOutcome) {
        val run = inFlight?.takeIf { it.result.isActive } ?: return
        run.cancelledFor = reason
        run.result.cancel()
    }

    /**
     * Media is starting: cancels a run that is testing, or a Test speed that
     * has not reached its report. A check still reading the server's readings
     * finishes them and then does not test.
     */
    private fun cancelTest(reason: ProbeOutcome) {
        if (inFlight?.let { it.testing || (it.manual && !it.reporting) } == true) cancelInFlight(reason)
    }

    /** Starts a check now, in the foreground; its test waits inside it. */
    private fun check() {
        checkJob?.cancel()
        if (!foreground) return
        checkJob = scope.launch {
            if (activeServer.value == null) return@launch
            // Media playing still lets the check read the server's readings.
            gate(manual = false)?.takeIf { it != ProbeOutcome.PlaybackActive }?.let { return@launch }
            probeOnce(manual = false)
        }
    }

    /** Why a test may not run now, or null when it may. The quiet period after a start holds only checks, not [manual] Test speed. */
    private fun gate(manual: Boolean): ProbeOutcome? {
        val snapshot = network.snapshot()
        val lastPlayback = lastPlaybackAtElapsedMs
        return when {
            activeServer.value == null -> ProbeOutcome.NotSupported
            !snapshot.connected -> ProbeOutcome.Offline
            snapshot.skipsBandwidthProbe -> ProbeOutcome.Metered
            mediaActive.value -> ProbeOutcome.PlaybackActive
            !manual && lastPlayback != null && elapsedClock() - lastPlayback < PLAYBACK_START_QUIET_MS ->
                ProbeOutcome.PlaybackActive
            else -> null
        }
    }

    /** [entry] is for the active server and the network and route in use, and that network may be tested. */
    private fun onThisNetwork(entry: Cached, snapshot: PlaybackNetworkSnapshot): Boolean =
        snapshot.connected && !snapshot.skipsBandwidthProbe &&
            networkKey(snapshot, localRoute.value) == entry.networkKey && activeServer.value == entry.serverId

    /** Younger than [Cached.lifetimeMs]; a reading from the future counts. */
    private fun isCurrent(measuredAtEpochMs: Long, entry: Cached): Boolean =
        wallClock() - measuredAtEpochMs < entry.lifetimeMs

    /**
     * A current reading proves the link: a settled probe, or a lower bound (a
     * quick test that reached its target, or a playback sample) at least the
     * target. Without a target any current reading does: there is nothing to
     * measure against, and a failed target lookup must not send every device
     * holding a lower bound into a test.
     */
    private fun provesTheLink(entry: Cached): Boolean {
        val retestAfter = entry.retestAfterEpochMs
        if (retestAfter != null) {
            return wallClock() < retestAfter
        }
        val target = entry.targetKbps
        val probe = entry.probe?.takeIf { isCurrent(it.measuredAtEpochMs, entry) }
        val sample = entry.sample?.takeIf { isCurrent(it.measuredAtEpochMs, entry) }
        if (probe != null && (!probe.lowerBound || target == null || probe.kbps >= target)) return true
        return sample != null && (target == null || sample.kbps >= target)
    }

    private fun scheduleRetestWakeup(retestAfterEpochMs: Long?, automatic: Boolean) {
        val delayMs = retestAfterEpochMs?.let { it - wallClock() }
        if (delayMs == null || delayMs <= 0L) {
            cancelRetestWakeup()
            return
        }
        scheduleRetestWakeupAfter(delayMs, automatic)
    }

    private fun scheduleRetestWakeupAfter(delayMs: Long, automatic: Boolean) {
        cancelRetestWakeup()
        if (!automatic || !foreground || delayMs <= 0L) return
        retestWakeupJob = scope.launch {
            delay(delayMs)
            retestWakeupJob = null
            if (foreground && activeServer.value != null && !mediaActive.value) check()
        }
    }

    private fun scheduleRefreshRetry(automatic: Boolean) {
        if (!automatic || !foreground) {
            refreshRetryAttempt = 0
            return
        }
        val shift = refreshRetryAttempt.coerceAtMost(5)
        refreshRetryAttempt = (refreshRetryAttempt + 1).coerceAtMost(6)
        val delayMs = (POST_PROBE_REFRESH_RETRY_MS shl shift).coerceAtMost(MAX_POST_PROBE_REFRESH_RETRY_MS)
        scheduleRetestWakeupAfter(delayMs, automatic = true)
    }

    private fun cancelRetestWakeup() {
        retestWakeupJob?.cancel()
        retestWakeupJob = null
    }

    private suspend fun probeOnce(manual: Boolean): ProbeOutcome {
        val running = inFlight?.takeIf { it.result.isActive }
        // Test speed asks for an accurate test of its own, so it does not
        // settle for a check's quick one or the server's reading.
        if (running != null && manual && !running.manual) {
            running.cancelledFor = ProbeOutcome.Interrupted
            running.result.cancel()
        }
        val run = running?.takeIf { it.result.isActive } ?: ProbeRun(manual).also { run ->
            run.result = scope.async { measureAndReport(run) }
            inFlight = run
        }
        return try {
            run.result.await()
        } catch (cancellation: CancellationException) {
            currentCoroutineContext().ensureActive()
            run.cancelledFor ?: ProbeOutcome.Interrupted
        }
    }

    private suspend fun measureAndReport(run: ProbeRun): ProbeOutcome {
        val manual = run.manual
        val target = when (val lookup = server.target()) {
            is BandwidthProbeTargetLookup.Found -> lookup.target
            BandwidthProbeTargetLookup.NotSupported -> {
                if (!manual) refreshRetryAttempt = 0
                return ProbeOutcome.NotSupported
            }
            is BandwidthProbeTargetLookup.Failed -> {
                if (!manual && refreshRetryAttempt > 0 && foreground && activeServer.value != null) {
                    scheduleRefreshRetry(automatic = true)
                }
                return ProbeOutcome.NetworkError(lookup.cause)
            }
        }
        // A borrowed identity (a remote or Cast hand-off) holds its own
        // account's readings, which are not this device's to keep.
        if (target.serverId != activeServer.value || target.scope.credentialGenerationId != null) {
            return ProbeOutcome.Interrupted
        }
        val snapshot = network.snapshot()
        val networkKey = networkKey(snapshot, localRoute.value)
        if (!manual) {
            gate(manual = false)?.takeIf { it != ProbeOutcome.PlaybackActive }?.let { return it }
            val stored = when (val lookup = server.storedReading(target)) {
                is StoredReadingLookup.Found -> {
                    refreshRetryAttempt = 0
                    lookup
                }
                is StoredReadingLookup.Failed -> {
                    if (refreshRetryAttempt > 0 &&
                        foreground &&
                        activeServer.value == target.serverId &&
                        networkKey(network.snapshot(), localRoute.value) == networkKey
                    ) {
                        scheduleRefreshRetry(target.automatic)
                    }
                    return ProbeOutcome.NetworkError(lookup.cause)
                }
            }
            val now = wallClock()
            constrained = stored.learnedLimitPresent || stored.retestAfterEpochMs != null
            val rawServerProbe = stored.probe?.takeIf { it.kbps in READING_KBPS }
            val entry = remember(
                target = target,
                networkKey = networkKey,
                probe = rawServerProbe?.fromServer(now),
                sample = stored.sample?.fromServer(now),
                fromServer = true,
                serverMeasuredAtEpochMs = rawServerProbe?.measuredAtEpochMs,
                retestAfterEpochMs = stored.retestAfterEpochMs,
                learnedLimitPresent = stored.learnedLimitPresent,
            )
            if (provesTheLink(entry)) {
                scheduleRetestWakeup(entry.retestAfterEpochMs, target.automatic)
                SiloLog.i(
                    DiagnosticsLogCategory.PLAYBACK,
                    TAG,
                    "bandwidth probe: current reading proves the link (probe ${entry.probe?.describe()}, " +
                        "sample ${entry.sample?.kbps} kbps, target ${target.targetKbps} kbps)",
                )
                return ProbeOutcome.NotTested
            }
            cancelRetestWakeup()
            if (!target.automatic) return ProbeOutcome.NotTested
            // Under a link Android does not name, a phone could be on mobile
            // data, so it tests only when the viewer asks.
            if (phoneOrTablet && snapshot.linkTypeUnknown) return ProbeOutcome.NotTested
            // Only the test waits, so the first screen can settle. Then it
            // checks again that it may run.
            delay(PROBE_START_DELAY_MS)
            if (target.serverId != activeServer.value || networkKey(network.snapshot(), localRoute.value) != networkKey) {
                return ProbeOutcome.Interrupted
            }
            rateLimits[target.serverId]?.let { notBefore ->
                val waitMs = notBefore - elapsedClock()
                if (waitMs > 0) return ProbeOutcome.NotTested
            }
        }
        gate(manual)?.let { outcome ->
            if (!manual && outcome == ProbeOutcome.PlaybackActive && constrained && !mediaActive.value) {
                val lastPlayback = lastPlaybackAtElapsedMs
                if (lastPlayback != null) {
                    val remainingMs = (lastPlayback + PLAYBACK_START_QUIET_MS - elapsedClock()).coerceAtLeast(1L)
                    scheduleRetestWakeupAfter(remainingMs, target.automatic)
                }
            }
            return outcome
        }
        run.testing = true
        val mode = if (manual) SpeedTestMode.ACCURATE else SpeedTestMode.QUICK
        val measured = when (
            val result = probe.measure(mode, target.targetKbps) { read -> server.download(target, mode, read) }
        ) {
            // SpeedTestMeter keeps it within the bounds a start may carry.
            is BandwidthProbeResult.Measured -> result.measurement
            is BandwidthProbeResult.RateLimited -> {
                val now = elapsedClock()
                rateLimits.values.removeAll { it <= now }
                rateLimits[target.serverId] = now + result.retryAfterSeconds * 1_000L
                return ProbeOutcome.RateLimited(result.retryAfterSeconds)
            }
            is BandwidthProbeResult.Unavailable -> return ProbeOutcome.Unavailable
            BandwidthProbeResult.TooLittleData -> return ProbeOutcome.TooLittleData
            is BandwidthProbeResult.NetworkError -> return ProbeOutcome.NetworkError(result.cause)
        }
        // A change mid-probe cancels it; this catches one that raced its end.
        if (networkKey(network.snapshot(), localRoute.value) != networkKey || activeServer.value != target.serverId) {
            return ProbeOutcome.Interrupted
        }
        val estimate = BandwidthEstimate(
            kbps = measured.kbps,
            transport = reportedTransport(snapshot),
            measuredAtEpochMs = wallClock(),
            lowerBound = measured.lowerBound,
        )
        run.testing = false
        run.reporting = true
        val report = try {
            server.report(
                target,
                PlaybackBandwidthProbeResultV2(
                    kbps = estimate.kbps,
                    bytes = measured.bytes,
                    durationMs = measured.durationMs,
                    transport = estimate.transport,
                    lowerBound = true.takeIf { estimate.lowerBound },
                    manual = true.takeIf { manual },
                ),
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            ProbeReport.UNSENT
        }
        // A Test speed result replaces the playback sample, as the server's
        // copy does, so an older, higher sample does not outvote it.
        when (report) {
            ProbeReport.STORED -> remember(target, networkKey, estimate, sample = null, keepSample = !manual)
            // Starts may still send it; Settings shows only what the server holds.
            ProbeReport.UNSENT -> remember(target, networkKey, estimate, sample = null, stored = false, keepSample = !manual)
            ProbeReport.REFUSED -> Unit
        }
        run.reporting = false
        SiloLog.i(
            DiagnosticsLogCategory.PLAYBACK,
            TAG,
            "bandwidth probe: ${mode.name.lowercase()} test ${estimate.describe()} over ${measured.durationMs} ms " +
                "on ${estimate.transport}" + when (report) {
                    ProbeReport.STORED -> ""
                    ProbeReport.REFUSED -> " (refused, not kept)"
                    ProbeReport.UNSENT -> " (report failed)"
                },
        )
        val mayStayConstrained = !manual &&
            report == ProbeReport.STORED &&
            target.automatic &&
            (constrained || (target.targetKbps != null && !estimate.lowerBound && estimate.kbps < target.targetKbps))
        if (mayStayConstrained &&
            foreground &&
            activeServer.value == target.serverId &&
            networkKey(network.snapshot(), localRoute.value) == networkKey
        ) {
            val refreshed = try {
                server.storedReading(target)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                StoredReadingLookup.Failed(e)
            }
            if (foreground &&
                activeServer.value == target.serverId &&
                networkKey(network.snapshot(), localRoute.value) == networkKey
            ) {
                when (refreshed) {
                    is StoredReadingLookup.Found -> {
                        refreshRetryAttempt = 0
                        val refreshedNow = wallClock()
                        constrained = refreshed.learnedLimitPresent || refreshed.retestAfterEpochMs != null
                        val rawRefreshedProbe = refreshed.probe?.takeIf { it.kbps in READING_KBPS }
                        val refreshedEntry = remember(
                            target = target,
                            networkKey = networkKey,
                            probe = rawRefreshedProbe?.fromServer(refreshedNow),
                            sample = refreshed.sample?.fromServer(refreshedNow),
                            fromServer = true,
                            serverMeasuredAtEpochMs = rawRefreshedProbe?.measuredAtEpochMs,
                            retestAfterEpochMs = refreshed.retestAfterEpochMs,
                            learnedLimitPresent = refreshed.learnedLimitPresent,
                        )
                        scheduleRetestWakeup(refreshedEntry.retestAfterEpochMs, target.automatic)
                    }
                    is StoredReadingLookup.Failed -> {
                        constrained = true
                        refreshRetryAttempt = 0
                        scheduleRefreshRetry(target.automatic)
                    }
                }
            }
        }
        return ProbeOutcome.Measured(estimate, saved = report == ProbeReport.STORED)
    }

    /**
     * Drops a stale settled probe that [notePlaybackRecovery] already cleared on
     * this connection, preventing a racing `GET /connection` from restoring it
     * before the queued `plan_summary` reaches the server. When both the
     * invalidated probe and the incoming probe carry unclamped server
     * timestamps, compares them directly on the server's clock so a lagging
     * server clock does not reject a newer probe and forward clock-skew
     * clamping in [fromServer] cannot masquerade a stale probe as newer.
     * Otherwise falls back to checking the client cutoff and forward-clamped
     * server timestamps. Clears the cutoff once the server confirms clearance
     * (`probe == null`), a strictly newer server-stored probe arrives, or the
     * connection changes.
     */
    private fun applyRecoveryCutoff(
        serverId: String,
        networkKey: String,
        probe: BandwidthEstimate?,
        stored: Boolean,
        fromServer: Boolean,
        serverMeasuredAtEpochMs: Long?,
    ): RecoveryCutoffResult {
        val activeCutoff = recoveredProbeCutoff ?: return RecoveryCutoffResult(probe, stripped = false)
        if (activeCutoff.serverId != serverId || activeCutoff.networkKey != networkKey) {
            recoveredProbeCutoff = null
            return RecoveryCutoffResult(probe, stripped = false)
        }
        if (probe == null) {
            if (fromServer) recoveredProbeCutoff = null
            return RecoveryCutoffResult(null, stripped = false)
        }
        val stale = if (activeCutoff.invalidatedServerMeasuredAtEpochMs != null && serverMeasuredAtEpochMs != null) {
            serverMeasuredAtEpochMs <= activeCutoff.invalidatedServerMeasuredAtEpochMs
        } else {
            val staleByFutureClamp = serverMeasuredAtEpochMs != null && serverMeasuredAtEpochMs > probe.measuredAtEpochMs
            val staleByClientClock = probe.measuredAtEpochMs <= activeCutoff.cutoffEpochMs
            staleByFutureClamp || staleByClientClock
        }
        if (!stale) {
            if (stored) recoveredProbeCutoff = null
            return RecoveryCutoffResult(probe, stripped = false)
        }
        return if (!probe.lowerBound) {
            RecoveryCutoffResult(null, stripped = true)
        } else {
            RecoveryCutoffResult(probe, stripped = false)
        }
    }

    /**
     * Keeps the readings for [target]'s server on [networkKey].
     *
     * An authoritative server read ([fromServer] true) replaces any previously
     * cached server-stored probe — clearing both the cache and [lastMeasurement]
     * when the server reports none — while preserving an unsaved local
     * measurement (`UNSENT`) that is at least as new. A local measurement
     * ([fromServer] false) updates the cache when it is at least as new as the
     * kept probe, and updates [lastMeasurement] only when [stored] is true.
     */
    private fun remember(
        target: BandwidthProbeTarget,
        networkKey: String,
        probe: BandwidthEstimate?,
        sample: PlaybackSample?,
        stored: Boolean = true,
        fromServer: Boolean = false,
        serverMeasuredAtEpochMs: Long? = null,
        keepSample: Boolean = true,
        retestAfterEpochMs: Long? = null,
        learnedLimitPresent: Boolean = false,
    ): Cached {
        val kept = cached?.takeIf { it.serverId == target.serverId && it.networkKey == networkKey }
        val cutoffResult = applyRecoveryCutoff(
            serverId = target.serverId,
            networkKey = networkKey,
            probe = probe,
            stored = stored,
            fromServer = fromServer,
            serverMeasuredAtEpochMs = serverMeasuredAtEpochMs,
        )
        val acceptedProbe = cutoffResult.probe
        val effectiveRetestAfterEpochMs = retestAfterEpochMs.takeUnless {
            cutoffResult.stripped && !learnedLimitPresent
        }

        val nextProbe: BandwidthEstimate?
        val nextProbeStored: Boolean
        val nextProbeServerMeasuredAtEpochMs: Long?
        val nextLastMeasurement: BandwidthEstimate?

        if (fromServer) {
            val serverProbe = acceptedProbe?.let { incoming ->
                if (kept?.probe != null &&
                    kept.probeStored &&
                    serverMeasuredAtEpochMs != null &&
                    kept.probeServerMeasuredAtEpochMs == serverMeasuredAtEpochMs &&
                    kept.probe.kbps == incoming.kbps &&
                    kept.probe.lowerBound == incoming.lowerBound &&
                    kept.probe.transport == incoming.transport
                ) {
                    incoming.copy(measuredAtEpochMs = minOf(kept.probe.measuredAtEpochMs, incoming.measuredAtEpochMs))
                } else {
                    incoming
                }
            }
            val unsavedLocal = kept?.probe?.takeIf { !kept.probeStored }
            if (unsavedLocal != null && (serverProbe == null || serverProbe.measuredAtEpochMs <= unsavedLocal.measuredAtEpochMs)) {
                nextProbe = unsavedLocal
                nextProbeStored = false
                nextProbeServerMeasuredAtEpochMs = null
            } else {
                nextProbe = serverProbe
                nextProbeStored = serverProbe != null
                nextProbeServerMeasuredAtEpochMs = if (serverProbe != null) serverMeasuredAtEpochMs else null
            }
            nextLastMeasurement = serverProbe
        } else {
            val keptProbe = kept?.probe
            if (acceptedProbe != null && (keptProbe == null || acceptedProbe.measuredAtEpochMs >= keptProbe.measuredAtEpochMs)) {
                nextProbe = acceptedProbe
                nextProbeStored = stored
                nextProbeServerMeasuredAtEpochMs = null
            } else {
                nextProbe = keptProbe
                nextProbeStored = kept?.probeStored ?: false
                nextProbeServerMeasuredAtEpochMs = kept?.probeServerMeasuredAtEpochMs
            }
            val keptLast = _lastMeasurement.value.takeIf { kept != null }
            nextLastMeasurement = if (stored) {
                if (acceptedProbe != null && (keptLast == null || acceptedProbe.measuredAtEpochMs >= keptLast.measuredAtEpochMs)) {
                    acceptedProbe
                } else {
                    keptLast
                }
            } else {
                keptLast
            }
        }

        val entry = Cached(
            serverId = target.serverId,
            networkKey = networkKey,
            probe = nextProbe,
            sample = if (fromServer) sample else sample ?: kept?.sample?.takeIf { keepSample },
            lifetimeMs = target.readingLifetimeMs,
            targetKbps = target.targetKbps,
            retestAfterEpochMs = effectiveRetestAfterEpochMs,
            probeStored = nextProbeStored,
            probeServerMeasuredAtEpochMs = nextProbeServerMeasuredAtEpochMs,
        )
        cached = entry
        _lastMeasurement.value = nextLastMeasurement
        return entry
    }

    private companion object {
        const val TAG = "BandwidthProbe"

        /**
         * Which network and route a measurement describes: another connection,
         * transport, metering, VPN state or local route is another network.
         * A VPN that stays up keeps its network id when the network under it
         * changes, which shows only through transport and metering. Accepted:
         * behind a full tunnel the server sees one connection either way.
         */
        fun networkKey(snapshot: PlaybackNetworkSnapshot, route: LocalRoute?): String {
            if (!snapshot.connected) return "none"
            val via = route?.let { "${it.serverId}@${LocalRoute.format(it.localOrigin)}" } ?: "saved"
            return with(snapshot) { "$networkId|$transport|$cellular|$metered|$vpn|$via" }
        }

        /** The contract's transport names; a VPN reports what it runs over. */
        fun reportedTransport(snapshot: PlaybackNetworkSnapshot): String = when (snapshot.transport) {
            "wifi", "ethernet", "cellular" -> snapshot.transport
            else -> "other"
        }

        fun BandwidthEstimate.describe(): String = "$kbps kbps" + if (lowerBound) " (lower bound)" else ""

        /**
         * The bounds of a reading playback can send as `bandwidth_estimate_kbps`.
         * A stored reading outside them would be refused on every start.
         */
        val READING_KBPS = SpeedTestMeter.MIN_KBPS..SpeedTestMeter.MAX_KBPS

        /** A server's reading as this device keeps it: none when out of bounds, and dated no later than [nowMs]. */
        fun BandwidthEstimate.fromServer(nowMs: Long): BandwidthEstimate? =
            takeIf { kbps in READING_KBPS }?.copy(measuredAtEpochMs = minOf(measuredAtEpochMs, nowMs))

        fun PlaybackSample.fromServer(nowMs: Long): PlaybackSample? =
            takeIf { kbps in READING_KBPS }?.copy(measuredAtEpochMs = minOf(measuredAtEpochMs, nowMs))
    }
}
