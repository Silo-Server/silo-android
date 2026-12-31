package org.siloserver.silo.common.player.probe

import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.siloserver.direct.Reading
import org.siloserver.silo.common.diagnostics.SiloLog
import org.siloserver.silo.common.direct.DirectProbeOpening
import org.siloserver.silo.common.direct.DirectRouteComparison
import org.siloserver.silo.common.direct.DirectSpeedComparison
import org.siloserver.silo.common.direct.comparisonNetworkKey
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.common.player.PlaybackThroughputMeter
import org.siloserver.silo.common.player.usesCellularQuality
import org.siloserver.silo.domain.player.SpeedTestLimits
import org.siloserver.silo.domain.player.SpeedTestMeter
import org.siloserver.silo.domain.player.SpeedTestMode
import org.siloserver.silo.domain.player.SpeedTestResult
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import org.siloserver.silo.model.playback.CONNECTION_SPEED_V1_FEATURE
import org.siloserver.silo.model.playback.PARALLEL_BANDWIDTH_PROBE_V1_FEATURE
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
 * How soon an automatic test of both paths that ran to its end may run again
 * on the same network. It spends up to 200 MB.
 */
const val COMPARISON_RETRY_MS = 60 * 60 * 1000L

/**
 * Where a playback start reads the probe estimate it sends as
 * `bandwidth_estimate_kbps` with source `probe`.
 */
interface PlaybackBandwidthEstimates {
    /**
     * The current probe's kbps, raised by a higher current playback sample,
     * for a start on [serverId]
     * (`AuthScopeSnapshot.serverId`) whose media takes the local route only
     * when [allowsLocalRoute], on the network in use now. Null when the
     * readings belong to another server or route (a borrowed TV identity, a
     * Watch Party start beside a local route), the probe is absent or expired, or the
     * network is metered or cellular.
     */
    fun freshEstimateKbps(serverId: String?, allowsLocalRoute: Boolean): Int?

    /** Playback is starting: stop a running probe and hold off new ones while the media loads. */
    fun playbackStarting() = Unit

    /** Marks the active connection constrained (e.g. a plan carrying `bandwidth_limit`). */
    fun noteConstrainedPlayback() = Unit

    /**
     * A plan summary reports [headroomKbps] after [cleanPlayedMs] of clean
     * playback. Mirrors the server: a settled probe it outgrew becomes a lower
     * bound at the headroom, so the next start does not send the old slow probe.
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

/** What the last Direct leg of a test on this network came to, for Settings. */
sealed interface DirectLegOutcome {
    /** No direct path to measure. A leg that had a path and failed is not this. */
    data object Unavailable : DirectLegOutcome

    /** Measured: the bundle holds the reading that began at [startedUnixMs], taken on [transport]. */
    data class Measured(val startedUnixMs: Long, val transport: String) : DirectLegOutcome
}

/**
 * What a leg that found no direct path dropped for one Direct client: its
 * readings that began before [beforeUnixMs] (epoch milliseconds) no longer
 * stand; [EVERY], and from then on, when what the client held could not be
 * read. The reading that began at [keptStartedUnixMs], measured and taken by
 * its client since, does stand: a clock set back can date it before the drop.
 */
data class DirectDrop(val beforeUnixMs: Long, val keptStartedUnixMs: Long? = null) {
    fun drops(startedUnixMs: Long): Boolean = startedUnixMs < beforeUnixMs && startedUnixMs != keptStartedUnixMs

    companion object {
        /** A [beforeUnixMs] that drops every reading, whenever it began. */
        const val EVERY = Long.MAX_VALUE
    }
}

/** What a probe request came to. */
sealed interface ProbeOutcome {
    /**
     * [estimate] was measured. With [saved] false the server did not store
     * it: starts send it only when the report failed in transport, and
     * Settings can still show a separate local parallel measurement.
     */
    data class Measured(
        val estimate: BandwidthEstimate,
        val saved: Boolean,
        /** Remaining wait when only the optional comparison was rate limited. */
        val retryAfterSeconds: Int? = null,
    ) : ProbeOutcome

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

/**
 * Which network and route a measurement describes: another connection,
 * transport, metering, VPN state or local route is another network.
 * A VPN that stays up keeps its network id when the network under it
 * changes, which shows only through transport and metering. Accepted:
 * behind a full tunnel the server sees one connection either way.
 */
internal fun probeNetworkKey(snapshot: PlaybackNetworkSnapshot, route: LocalRoute?): String {
    if (!snapshot.connected) return "none"
    val via = route?.let { "${it.serverId}@${LocalRoute.format(it.localOrigin)}" } ?: "saved"
    return with(snapshot) { "$networkId|$transport|$cellular|$metered|$vpn|$via" }
}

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
    val parallel: Boolean = false,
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
 *
 * @param awaitPlanSummaries waits, bounded, for the `plan_summary` writes in
 *   flight ([org.siloserver.silo.common.player.PlanSummaryWrites.awaitWrites]),
 *   so a connection read after playback answers with what the server made
 *   of the ending plan's headroom.
 */
class PlaybackV2BandwidthProbeServer(
    private val api: PlaybackV2Api,
    private val tokens: TokenManager,
    private val localRoutes: LocalRouteState = LocalRoutes.state,
    private val awaitPlanSummaries: suspend () -> Unit = {},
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
                        parallel = PARALLEL_BANDWIDTH_PROBE_V1_FEATURE in capabilities.features,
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

    override suspend fun storedReading(target: BandwidthProbeTarget): StoredReadingLookup {
        awaitPlanSummaries()
        return when (val result = api.connection(target.scope)) {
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
 *   A start on that route needs a current probe to send an estimate. A
 *   higher current playback sample can raise it. Test speed replaces the
 *   sample, as it does on the server. For scheduling, a settled probe proves the
 *   link; a lower bound proves it only while it is at least the current
 *   [BandwidthProbeTarget.targetKbps], and without a target any current reading
 *   proves it. While the server names a `retest_after`, the readings prove
 *   the link only until then.
 * - **Checks**: when Silo returns to the foreground, a server is signed in,
 *   the profile changes, the network changes (another network or interface,
 *   metering, VPN state, or this server's local route coming or going) or
 *   the network is validated again, when playback ends on a constrained
 *   connection, and at the server's `retest_after` while in the foreground
 *   (or when the quiet period after a start that held it off ends), and at
 *   no other time. Under a borrowed
 *   identity (a remote or Cast hand-off on the TV) a check stops after the
 *   capability read, before the server's readings or a test. A check
 *   reads the server's readings ([BandwidthProbeServer.storedReading]) at once,
 *   so a playback start in the first seconds can use a current probe. Only the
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
 * - **Silo Direct** ([direct]): a Test speed whose identity has a Direct
 *   client, off the Local route, measures the direct connection after the
 *   regular one ([DIRECT_LEG_BYTES]), each leg for at most
 *   [DIRECT_LEG_MAX_MS], and POSTs it with its receipt, only when it has one.
 *   An automatic test does so too, even with a current reading that proves
 *   the link, where a direct path is up and no comparison of the two paths
 *   stands for the account on this network: two quick tests with no target,
 *   so neither stops early. A path still coming up is waited for only once
 *   the ordinary test had its turn. The server's `retest_after` holds it
 *   too, one that ran to its end is not repeated within
 *   [COMPARISON_RETRY_MS], and one that playback held off or cut short runs
 *   after the playback and its quiet period. Both kinds record the
 *   [DirectRouteComparison] starts go by. Every finished test goes to the bundle as a reading when a client serves
 *   its identity and the stack named its HTTP version, a regular one only off
 *   the server's Local route, and the Direct one only to the client that
 *   opened its probe. An automatic test never wakes the Direct engine.
 * - **Reporting**: only the single connection result is POSTed with its transport,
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
    private val direct: DirectSpeedTests = DirectSpeedTests.None,
    private val directDownload: DirectProbeDownload = DirectProbeDownload { _, read ->
        read(BandwidthProbeResponseV2.Unavailable(0))
    },
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val log: (String) -> Unit = { SiloLog.i(DiagnosticsLogCategory.PLAYBACK, TAG, it) },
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
    )

    /** One check or test, and the outcome it ends with when something cancels it. */
    private class ProbeRun(val manual: Boolean) {
        lateinit var result: Deferred<ProbeOutcome>
        var cancelledFor: ProbeOutcome? = null

        /** Past reading the server's readings and the wait, and into the download. */
        var testing = false

        /** The single connection result is complete. Only the optional downloads can still be stopped. */
        var reporting = false
        var comparison: Job? = null
        var comparisonsStopped = false
            private set

        // A baseline report can still be in flight before the Direct leg has a job.
        fun stopComparisons() {
            comparisonsStopped = true
            comparison?.cancel()
        }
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
    private var inFlight: ProbeRun? = null

    /**
     * After a `429`, by the server that sent it: the time before which no
     * automatic check tests it. Kept across profile, account and server
     * changes for as long as the process runs.
     */
    private val rateLimits = mutableMapOf<String, Long>()

    /**
     * When the last automatic test of both paths ran to its end, whatever it
     * measured, by account and [comparisonNetworkKey]. One cut short leaves it.
     */
    private val lastComparisons = mutableMapOf<Pair<String?, String>, Long>()

    /** What the last check on this connection was made for ([checkAfterPlaybackForComparison]). */
    private var lastChecked: BandwidthProbeTarget? = null

    private val _lastMeasurement = MutableStateFlow<BandwidthEstimate?>(null)

    /**
     * The probe reading the server holds on the active server and network,
     * read from it or measured here and stored, kept past its lifetime so
     * Settings can show it. Null once the network or server changes.
     */
    val lastMeasurement: StateFlow<BandwidthEstimate?> = _lastMeasurement.asStateFlow()

    // The combined speed belongs only to Settings and diagnostics. It must
    // never enter Cached, the server report or the learned-limit logic.
    private val _parallelMeasurement = MutableStateFlow<BandwidthEstimate?>(null)
    val parallelMeasurement = _parallelMeasurement.asStateFlow()

    private val _directLeg = MutableStateFlow<DirectLegOutcome?>(null)

    /** The last Direct leg's outcome on the active server and network; null once either changes. */
    val directLeg: StateFlow<DirectLegOutcome?> = _directLeg.asStateFlow()

    private val _directDropped = MutableStateFlow<Map<String, DirectDrop>>(emptyMap())

    // A second no-path result can leave exactly the same cutoff after a clock change.
    // Track the order of drops and exemptions separately from the timestamps Settings sees.
    private val directDropVersions = mutableMapOf<String, Long>()

    /**
     * By Direct client ([directClientKey]): what the last leg of it that found
     * no direct path dropped. The bundle keeps that client's readings from
     * before then, which no longer stand. The client is its account's, so this
     * holds across networks and profiles, and another account has its own.
     */
    val directDropped: StateFlow<Map<String, DirectDrop>> = _directDropped.asStateFlow()

    /** The bundle's direct and regular readings, or null without a Direct client. Reads the bundle now. */
    fun directComparison(): DirectSpeedComparison? = direct.comparison()

    /** What names the client [directComparison] reads, or null without one. */
    fun directClientKey(): String? = direct.clientKey()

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
            combine(network.updates, localRoute) { snapshot, route -> probeNetworkKey(snapshot, route) to snapshot.validated }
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
                } else if (wasActive && activeServer.value != null) {
                    if (constrained) check() else launch { checkAfterPlaybackForComparison() }
                }
                wasActive = active
            }
        }
    }

    override fun freshEstimateKbps(serverId: String?, allowsLocalRoute: Boolean): Int? {
        val entry = cached?.takeIf { it.serverId == serverId && onThisNetwork(it, network.snapshot()) } ?: return null
        // Read over the local route, which media on the saved address does not take.
        if (!allowsLocalRoute && localRoute.value?.serverId == entry.serverId) return null
        // A full buffer can hold playback reads to the file's bitrate even on a fast link.
        val probe = entry.probe?.takeIf { isCurrent(it.measuredAtEpochMs, entry) } ?: return null
        val sample = entry.sample?.takeIf { isCurrent(it.measuredAtEpochMs, entry) } ?: return probe.kbps
        return maxOf(probe.kbps, sample.kbps)
    }

    override fun playbackStarting() {
        lastPlaybackAtElapsedMs = elapsedClock()
        scope.launch {
            cancelTest(ProbeOutcome.PlaybackActive)
            // For a start that never comes to play. One that does is looked at again as it ends.
            checkAfterPlaybackForComparison()
        }
    }

    override fun noteConstrainedPlayback() {
        scope.launch { constrained = true }
    }

    /**
     * The server's recovery rule, applied to the kept reading so the next
     * start does not wait for a read: a current settled probe measured before the
     * clean window began, under the target, that [headroomKbps] beats by a
     * quarter becomes a lower bound at [headroomKbps], measured now. It counts
     * as the server's, so the next read replaces it with what the server holds.
     */
    override fun notePlaybackRecovery(headroomKbps: Int, cleanPlayedMs: Long) {
        if (headroomKbps !in READING_KBPS || cleanPlayedMs < PlaybackThroughputMeter.MIN_HEADROOM_CLEAN_PLAYED_MS) return
        scope.launch {
            val current = cached ?: return@launch
            val probe = current.probe?.takeUnless { it.lowerBound } ?: return@launch
            val now = wallClock()
            if (now - probe.measuredAtEpochMs >= current.lifetimeMs) return@launch
            if (probe.measuredAtEpochMs > now - cleanPlayedMs) return@launch
            if (current.targetKbps?.let { probe.kbps >= it } == true) return@launch
            if (headroomKbps < (probe.kbps * 5 + 3) / 4) return@launch
            val replacement = probe.copy(kbps = headroomKbps, measuredAtEpochMs = now, lowerBound = true)
            cached = current.copy(probe = replacement, probeStored = true)
            _lastMeasurement.value = replacement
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
        if (inFlight?.reporting == true) inFlight?.stopComparisons()
        else cancelInFlight(ProbeOutcome.Interrupted)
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
        if (serverId == null || cached?.serverId != serverId) forget()
        cancelInFlight(ProbeOutcome.Interrupted)
        if (serverId != null) check() else checkJob?.cancel()
    }

    /** Another profile on the same server: its target and credentials apply now. */
    private fun onProfileSwitched() {
        _parallelMeasurement.value = null
        _directLeg.value = null
        lastChecked = null
        cancelInFlight(ProbeOutcome.Interrupted)
        if (activeServer.value != null) check()
    }

    private fun onPlaybackActive() {
        lastPlaybackAtElapsedMs = elapsedClock()
        cancelTest(ProbeOutcome.PlaybackActive)
    }

    private fun forget() {
        cached = null
        lastChecked = null
        constrained = false
        cancelRetestWakeup()
        _lastMeasurement.value = null
        _parallelMeasurement.value = null
        _directLeg.value = null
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
        val run = inFlight ?: return
        if (run.reporting) run.stopComparisons()
        else if (run.testing || run.manual) cancelInFlight(reason)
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
            probeNetworkKey(snapshot, localRoute.value) == entry.networkKey && activeServer.value == entry.serverId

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

    private fun noteRateLimit(serverId: String, seconds: Int): Long {
        val now = elapsedClock()
        rateLimits.values.removeAll { it <= now }
        return (now + seconds * 1_000L).also { rateLimits[serverId] = it }
    }

    private suspend fun measureAndReport(run: ProbeRun): ProbeOutcome {
        val target = when (val lookup = server.target()) {
            is BandwidthProbeTargetLookup.Found -> lookup.target
            BandwidthProbeTargetLookup.NotSupported -> return ProbeOutcome.NotSupported
            is BandwidthProbeTargetLookup.Failed -> return ProbeOutcome.NetworkError(lookup.cause)
        }
        // A borrowed identity (a remote or Cast hand-off) holds its own
        // account's readings, which are not this device's to keep.
        if (target.serverId != activeServer.value || target.scope.credentialGenerationId != null) {
            return ProbeOutcome.Interrupted
        }
        val snapshot = network.snapshot()
        // The re-checks of the network's key below prove this route held through the measurement.
        val route = localRoute.value
        val networkKey = probeNetworkKey(snapshot, route)
        if (run.manual) {
            gate(manual = true)?.let { return it }
            return test(run, target, snapshot, route)
        }
        gate(manual = false)?.takeIf { it != ProbeOutcome.PlaybackActive }?.let { return it }
        val stored = when (val lookup = server.storedReading(target)) {
            is StoredReadingLookup.Found -> lookup
            is StoredReadingLookup.Failed -> return ProbeOutcome.NetworkError(lookup.cause)
        }
        val now = wallClock()
        constrained = stored.learnedLimitPresent || stored.retestAfterEpochMs != null
        val entry = remember(
            target = target,
            networkKey = networkKey,
            probe = stored.probe?.fromServer(now),
            sample = stored.sample?.fromServer(now),
            fromServer = true,
            retestAfterEpochMs = stored.retestAfterEpochMs,
        )
        lastChecked = target
        val linkIsProven = provesTheLink(entry)
        val comparisonIsWanted = comparisonIsWanted(target)
        if (linkIsProven) {
            scheduleRetestWakeup(entry.retestAfterEpochMs, target.automatic)
            log(
                "bandwidth probe: current reading proves the link (probe ${entry.probe?.describe()}, " +
                    "sample ${entry.sample?.kbps} kbps, target ${target.targetKbps} kbps)",
            )
            if (!comparisonIsWanted) return ProbeOutcome.NotTested
        } else {
            cancelRetestWakeup()
        }
        if (!target.automatic) return ProbeOutcome.NotTested
        // Under a link Android does not name, a phone could be on mobile
        // data, so it tests only when the viewer asks.
        if (phoneOrTablet && snapshot.linkTypeUnknown) return ProbeOutcome.NotTested
        // Only the test waits, so the first screen can settle. Then it
        // checks again that it may run.
        delay(PROBE_START_DELAY_MS)
        val comparesNow = comparisonIsWanted && direct.hasDirectPath(target.scope, waits = false)
        automaticTestHeldOff(target, networkKey)?.let { return it }
        val outcome = if (comparesNow || !linkIsProven) {
            test(run, target, snapshot, route, comparesRoutes = comparesNow)
        } else {
            ProbeOutcome.NotTested
        }
        run.testing = false
        if (comparesNow || !comparisonIsWanted || run.comparisonsStopped) return outcome
        // A direct path still coming up is waited for only now, so it never holds the ordinary test back.
        if (!direct.hasDirectPath(target.scope, waits = true) || automaticTestHeldOff(target, networkKey) != null) return outcome
        return test(run, target, snapshot, route, comparesRoutes = true)
    }

    /**
     * Measures and reports the connection [snapshot] and [route] name: the
     * accurate test for a manual [run], else the quick one. With
     * [comparesRoutes], or for a Test speed with a Direct client, the direct
     * path is measured after it.
     */
    private suspend fun test(
        run: ProbeRun,
        target: BandwidthProbeTarget,
        snapshot: PlaybackNetworkSnapshot,
        route: LocalRoute?,
        comparesRoutes: Boolean = false,
    ): ProbeOutcome {
        val manual = run.manual
        val networkKey = probeNetworkKey(snapshot, route)
        run.testing = true
        val mode = when {
            !manual -> SpeedTestMode.QUICK
            target.parallel -> SpeedTestMode.BASELINE
            else -> SpeedTestMode.ACCURATE
        }
        val directLeg = if (manual) direct.runsDirectLeg(target.scope) else comparesRoutes
        // With a Direct leg after it, the regular leg reads no longer than that one will.
        val limits = SpeedTestLimits(mode.requestBytes, minOf(mode.maxMs, DIRECT_LEG_MAX_MS)).takeIf { directLeg }
        // Two paths that both reach the target would read the same.
        val quickTargetKbps = target.targetKbps.takeUnless { directLeg }
        val startedUnixMs = wallClock()
        val readings = when (
            val result = probe.measure(mode, quickTargetKbps, limits) { read -> server.download(target, mode, read) }
        ) {
            // SpeedTestMeter keeps it within the bounds a start may carry.
            is BandwidthProbeResult.Measured -> result
            is BandwidthProbeResult.RateLimited -> {
                noteRateLimit(target.serverId, result.retryAfterSeconds)
                return ProbeOutcome.RateLimited(result.retryAfterSeconds)
            }
            is BandwidthProbeResult.Unavailable -> return ProbeOutcome.Unavailable
            BandwidthProbeResult.TooLittleData -> return ProbeOutcome.TooLittleData
            is BandwidthProbeResult.NetworkError -> return ProbeOutcome.NetworkError(result.cause)
        }
        // A change mid-probe cancels it; this catches one that raced its end.
        if (!stillOn(target, networkKey)) return ProbeOutcome.Interrupted
        val measured = readings.measurement
        val estimate = BandwidthEstimate(
            kbps = measured.kbps,
            transport = reportedTransport(snapshot),
            measuredAtEpochMs = wallClock(),
            lowerBound = measured.lowerBound,
        )
        // Report immediately. A failed or cancelled comparison must not undo a
        // completed baseline. Changing identity or network still cancels the parent.
        _parallelMeasurement.value = null
        run.testing = false
        run.reporting = true
        var retryAt: Long? = null
        var comparison = ""
        val report = coroutineScope {
            val download = readings.comparison
            if (mode == SpeedTestMode.BASELINE && download != null) {
                run.comparison = launch {
                    val result = probe.measureParallel(download)
                    ensureActive()
                    if (!stillOn(target, networkKey)) return@launch
                    if (result is BandwidthProbeResult.RateLimited) {
                        retryAt = noteRateLimit(target.serverId, result.retryAfterSeconds)
                    }
                    if (result is BandwidthProbeResult.Measured) {
                        val rate = result.measurement
                        val aggregate = estimate.copy(
                            kbps = rate.kbps,
                            lowerBound = rate.lowerBound,
                            measuredAtEpochMs = wallClock(),
                        )
                        _parallelMeasurement.value = aggregate
                        comparison = ", four connections ${aggregate.describe()}"
                    } else {
                        comparison = ", four connections unavailable (${result::class.simpleName})"
                    }
                }
            }
            reportBaseline(target, networkKey, manual, estimate, measured, readings.connectionReceipt)
        }
        run.reporting = false
        // Over the Local route the test measured the LAN, not the regular path the bundle compares with Direct.
        if (route?.serverId != target.serverId) {
            reading(Reading.Transport.REGULAR, if (manual) Reading.Source.MANUAL else Reading.Source.QUICK, readings, startedUnixMs)
                ?.let { direct.record(target.scope, it) }
        }
        log(
            "bandwidth probe: ${mode.name.lowercase()} test ${estimate.describe()} over ${measured.durationMs} ms " +
                "on ${estimate.transport}$comparison" + when (report) {
                    ProbeReport.STORED -> ""
                    ProbeReport.REFUSED -> " (refused, not kept)"
                    ProbeReport.UNSENT -> " (report failed)"
                },
        )
        if (directLeg && !run.comparisonsStopped) {
            // Like the comparison: media starting or Silo leaving the
            // foreground stops this leg, not the result already measured.
            run.reporting = true
            var directRetryAt: Long? = null
            coroutineScope { run.comparison = launch { directRetryAt = measureDirect(target, networkKey, estimate, manual) } }
            run.reporting = false
            if (comparesRoutes && !run.comparisonsStopped && stillOn(target, networkKey)) {
                lastComparisons[target.scope.accountId to comparisonNetworkKey(network.snapshot())] = elapsedClock()
            }
            retryAt = listOfNotNull(retryAt, directRetryAt).maxOrNull()
        }
        val remainingMs = retryAt?.let { it - elapsedClock() }?.takeIf { it > 0 }
        return ProbeOutcome.Measured(
            estimate,
            saved = report == ProbeReport.STORED,
            retryAfterSeconds = remainingMs?.let { ((it + 999) / 1_000).toInt() },
        )
    }

    /** [target]'s server and the network and route of [networkKey] are still the ones in use. */
    private fun stillOn(target: BandwidthProbeTarget, networkKey: String): Boolean =
        activeServer.value == target.serverId && probeNetworkKey(network.snapshot(), localRoute.value) == networkKey

    /** Why the automatic test of a check that waited may not run after all, or null when it may. */
    private fun automaticTestHeldOff(target: BandwidthProbeTarget, networkKey: String): ProbeOutcome? {
        if (!stillOn(target, networkKey)) return ProbeOutcome.Interrupted
        if (rateLimits[target.serverId]?.let { it > elapsedClock() } == true) return ProbeOutcome.NotTested
        val outcome = gate(manual = false) ?: return null
        val lastPlayback = lastPlaybackAtElapsedMs
        val runsLater = constrained || comparisonIsWanted(target)
        if (outcome == ProbeOutcome.PlaybackActive && runsLater && !mediaActive.value && lastPlayback != null) {
            val remainingMs = (lastPlayback + PLAYBACK_START_QUIET_MS - elapsedClock()).coerceAtLeast(1L)
            scheduleRetestWakeupAfter(remainingMs, target.automatic)
        }
        return outcome
    }

    /**
     * Whether an automatic test should measure both paths when there is a
     * direct one: no comparison stands, none ran lately, and the server is
     * not holding tests. A comparison's result, like any other test's, could
     * make the server lift a limit it has just learned.
     */
    private fun comparisonIsWanted(target: BandwidthProbeTarget): Boolean {
        if (!target.automatic || localRoute.value?.serverId == target.serverId) return false
        if (cached?.retestAfterEpochMs?.let { wallClock() < it } == true) return false
        val comparedOn = comparisonNetworkKey(network.snapshot())
        val last = lastComparisons[target.scope.accountId to comparedOn]
        if (last != null && elapsedClock() - last < COMPARISON_RETRY_MS) return false
        return direct.lacksRouteComparison(target.scope, comparedOn)
    }

    /**
     * Media held a test of both paths off, or cut it short: checks again
     * once the quiet period is over, whatever the readings prove.
     */
    private suspend fun checkAfterPlaybackForComparison() {
        val target = lastChecked ?: return
        val networkKey = probeNetworkKey(network.snapshot(), localRoute.value)
        if (!comparisonIsWanted(target) || !direct.hasDirectPath(target.scope, waits = false)) return
        if (!stillOn(target, networkKey)) return
        val quietLeftMs = lastPlaybackAtElapsedMs?.let { it + PLAYBACK_START_QUIET_MS - elapsedClock() } ?: 0L
        if (quietLeftMs > 0) scheduleRetestWakeupAfter(quietLeftMs, target.automatic) else if (!mediaActive.value) check()
    }

    /**
     * The Direct leg of a Test speed, or of an automatic test that compares
     * the paths, after the [regular] one: opens the bundle's probe, downloads
     * it at once, records the comparison of the two, POSTs the result with
     * its receipt (nothing without one) and records the reading. Its outcome
     * is [directLeg]'s; it does not touch the regular readings.
     *
     * A leg the server refused (`429`) leaves [directLeg] as it was, sends and
     * records nothing, and returns when its wait ends ([elapsedClock]); else null.
     * Only a leg that finds no path says "unavailable": one that had a path and
     * failed, measured nothing, or was not stored keeps the reading from before.
     */
    private suspend fun measureDirect(
        target: BandwidthProbeTarget,
        networkKey: String,
        regular: BandwidthEstimate,
        manual: Boolean,
    ): Long? {
        val mode = if (manual) SpeedTestMode.ACCURATE else SpeedTestMode.QUICK
        // With limits of its own, a leg whose bytes run out before its time is a lower bound.
        val limits = if (manual) SpeedTestLimits(DIRECT_LEG_BYTES, DIRECT_LEG_MAX_MS) else SpeedTestLimits(mode.requestBytes, mode.maxMs)
        val opened = when (val opening = direct.openProbe(target.scope, limits.requestBytes)) {
            DirectProbeOpening.NoLeg -> return null
            // Not opened, and not for want of a path: the row stays as it was.
            DirectProbeOpening.Failed -> {
                log("bandwidth probe: direct leg not opened")
                return null
            }
            is DirectProbeOpening.Unavailable -> {
                // A leg answers for the connection it began on: after a change of network, route or server it keeps nothing.
                if (!stillOn(target, networkKey)) return null
                dropDirectReadings(opening)
                directLegEnded(DirectLegOutcome.Unavailable, "unavailable")
                return null
            }
            is DirectProbeOpening.Opened -> opening
        }
        val startedUnixMs = wallClock()
        val result = probe.measure(mode, null, limits, DIRECT_PROBE_READ_WITHIN_MS) { read ->
            directDownload.download(opened.probe, read)
        }
        if (!stillOn(target, networkKey)) return null
        val readings = when (result) {
            is BandwidthProbeResult.Measured -> result
            // A refused test says nothing of the direct path: the row keeps what it showed.
            is BandwidthProbeResult.RateLimited -> {
                log("bandwidth probe: direct leg rate limited")
                return noteRateLimit(target.serverId, result.retryAfterSeconds)
            }
            // The class alone: a failure's message can name the probe URL.
            is BandwidthProbeResult.NetworkError ->
                return directLegKeptNothing("failed (${result.cause?.let { it::class.simpleName }})")
            else -> return directLegKeptNothing("measured nothing (${result::class.simpleName})")
        }
        val measured = readings.measurement
        val compared = DirectRouteComparison(
            regularKbps = regular.kbps,
            directKbps = measured.kbps,
            directIsLowerBound = measured.lowerBound,
            measuredAtEpochMs = wallClock(),
        )
        direct.recordRouteComparison(target.scope, comparisonNetworkKey(network.snapshot()), compared)
        log("bandwidth probe: routes compared, " + if (compared.prefersRegular) "regular is much faster" else "direct")
        val receipt = readings.connectionReceipt
        // Without the receipt the server would file it under the regular connection.
        val report = receipt?.let {
            try {
                server.report(
                    target,
                    PlaybackBandwidthProbeResultV2(
                        kbps = measured.kbps,
                        bytes = measured.bytes,
                        durationMs = measured.durationMs,
                        transport = regular.transport,
                        lowerBound = true.takeIf { measured.lowerBound },
                        manual = true.takeIf { manual },
                        connectionReceipt = it,
                    ),
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                ProbeReport.UNSENT
            }
        }
        // What the server would not store is not kept as the direct reading either.
        if (report == ProbeReport.REFUSED) {
            return directLegKeptNothing("${measured.kbps} kbps over ${measured.durationMs} ms, report refused, not kept")
        }
        // Only the client that opened the probe: a replaced or closed one gets nothing. Taken and kept in one
        // step: a leg cut short between the two would leave a reading its client took outside the kept one.
        val taken = withContext(NonCancellable) {
            val source = if (manual) Reading.Source.MANUAL else Reading.Source.QUICK
            val reading = reading(Reading.Transport.DIRECT, source, readings, startedUnixMs)
                ?: return@withContext false
            val version = directDropVersions[opened.clientKey]
            if (!direct.recordDirect(opened.binding, reading)) return@withContext false
            keepDirectReading(opened.clientKey, startedUnixMs, version)
            true
        }
        // Cut short meanwhile: as anywhere else in the leg, it sets no outcome.
        currentCoroutineContext().ensureActive()
        if (!taken) return directLegKeptNothing("reading not recorded")
        directLegEnded(
            DirectLegOutcome.Measured(startedUnixMs, regular.transport),
            "${measured.kbps} kbps" + (if (measured.lowerBound) " (lower bound)" else "") +
                " over ${measured.durationMs} ms, report ${report?.name?.lowercase() ?: "not sent: no receipt"}",
        )
        return null
    }

    /**
     * A leg found no path for the client that opened its probe, which
     * [noPath] names: that client's direct readings no longer stand. The
     * bundle cannot drop them, so they are dropped by their start: every one
     * from before now. The drop never moves earlier, and it passes the reading
     * kept from the earlier drop and the one the client holds, so a clock set
     * back since brings none of them back. When what the client holds could
     * not be read, every reading is dropped but the one a later leg keeps, for
     * as long as the app runs: only a leg gives the client a direct reading.
     */
    private fun dropDirectReadings(noPath: DirectProbeOpening.Unavailable) {
        directDropVersions[noPath.clientKey] = (directDropVersions[noPath.clientKey] ?: 0L) + 1
        _directDropped.update { dropped ->
            val earlier = dropped[noPath.clientKey]
            val before = if (noPath.heldUnread) {
                DirectDrop.EVERY
            } else {
                listOfNotNull(
                    wallClock(), earlier?.beforeUnixMs, earlier?.keptStartedUnixMs?.plus(1), noPath.heldStartedUnixMs?.plus(1),
                ).max()
            }
            dropped + (noPath.clientKey to DirectDrop(before))
        }
    }

    /**
     * The client [clientKey] names took the reading of a leg that began at
     * [startedUnixMs]: it is the one reading kept from that client's drop, if
     * it has one. A clock set back since the drop must not leave it behind it.
     * A cancelled leg can finish recording after a new leg changed the drop.
     * Only exempt the reading from the version in effect before recording.
     */
    private fun keepDirectReading(clientKey: String, startedUnixMs: Long, version: Long?) {
        if (version == null || version != directDropVersions[clientKey]) return
        directDropVersions[clientKey] = version + 1
        _directDropped.update { dropped ->
            dropped[clientKey]?.let { dropped + (clientKey to it.copy(keptStartedUnixMs = startedUnixMs)) } ?: dropped
        }
    }

    /** Ends a leg with [outcome], which [directLeg] then gives. */
    private fun directLegEnded(outcome: DirectLegOutcome, said: String) {
        _directLeg.value = outcome
        log("bandwidth probe: direct leg $said")
    }

    /**
     * Ends a leg that had a path and brought no reading to keep: the download
     * failed, measured nothing, or the server or bundle declined the result.
     * That is no evidence the path is missing, so the row keeps the reading it had.
     * Only an "unavailable" left by an earlier leg goes, since this leg had a
     * path; what that leg dropped stays dropped.
     */
    private fun directLegKeptNothing(said: String): Long? {
        if (_directLeg.value == DirectLegOutcome.Unavailable) _directLeg.value = null
        log("bandwidth probe: direct leg $said")
        return null
    }

    /**
     * A finished test as the bundle's reading; null when the stack did not
     * name its HTTP version, which is then not recorded.
     */
    private fun reading(
        transport: Reading.Transport,
        source: Reading.Source,
        readings: BandwidthProbeResult.Measured,
        startedUnixMs: Long,
    ): Reading? {
        val protocol = readings.protocol ?: return null
        val measured = readings.measurement
        return Reading(
            transport = transport,
            kbps = measured.kbps.toLong(),
            bytes = measured.bytes,
            ms = measured.durationMs.toLong(),
            startedUnixMs = startedUnixMs,
            lanes = 1,
            source = source,
            protocol = protocol.toReadingProtocol(),
            lowerBound = measured.lowerBound,
        )
    }

    private suspend fun reportBaseline(
        target: BandwidthProbeTarget,
        networkKey: String,
        manual: Boolean,
        estimate: BandwidthEstimate,
        measured: SpeedTestResult,
        connectionReceipt: String?,
    ): ProbeReport {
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
                    connectionReceipt = connectionReceipt,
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
        return report
    }

    /**
     * Keeps the readings for [target]'s server on [networkKey].
     *
     * A server read ([fromServer]) is taken as the server decided it: its
     * probe, sample and `retest_after` replace the kept ones, and
     * [lastMeasurement] shows its probe, or nothing when it holds none. Only a
     * measurement of this device's whose report got no answer stands against
     * it, while it is the newer. A measurement of this device's replaces the
     * kept probe unless that one is newer, and [lastMeasurement] shows it only
     * once the server holds it ([stored]). With [keepSample] it keeps the
     * kept sample.
     */
    private fun remember(
        target: BandwidthProbeTarget,
        networkKey: String,
        probe: BandwidthEstimate?,
        sample: PlaybackSample?,
        stored: Boolean = true,
        fromServer: Boolean = false,
        keepSample: Boolean = true,
        retestAfterEpochMs: Long? = null,
    ): Cached {
        val kept = cached?.takeIf { it.serverId == target.serverId && it.networkKey == networkKey }
        // A server read leaves standing only a measurement the server never got.
        val rival = kept?.probe?.takeIf { !fromServer || !kept.probeStored }
        val nextProbe = if (fromServer) newer(rival, probe) else newer(probe, rival)
        val keptLast = _lastMeasurement.value.takeIf { kept != null }
        val entry = Cached(
            serverId = target.serverId,
            networkKey = networkKey,
            probe = nextProbe,
            sample = if (fromServer) sample else sample ?: kept?.sample?.takeIf { keepSample },
            lifetimeMs = target.readingLifetimeMs,
            targetKbps = target.targetKbps,
            retestAfterEpochMs = retestAfterEpochMs,
            probeStored = nextProbe != null && (if (nextProbe === probe) stored else kept?.probeStored == true),
        )
        cached = entry
        _lastMeasurement.value = when {
            fromServer -> probe
            stored -> newer(probe, keptLast)
            else -> keptLast
        }
        return entry
    }

    private companion object {
        const val TAG = "BandwidthProbe"

        /** The contract's transport names; a VPN reports what it runs over. */
        fun reportedTransport(snapshot: PlaybackNetworkSnapshot): String = when (snapshot.transport) {
            "wifi", "ethernet", "cellular" -> snapshot.transport
            else -> "other"
        }

        fun BandwidthEstimate.describe(): String = "$kbps kbps" + if (lowerBound) " (lower bound)" else ""

        /** The later of [a] and [b]; [a] when they were measured at the same time. */
        fun newer(a: BandwidthEstimate?, b: BandwidthEstimate?): BandwidthEstimate? =
            listOfNotNull(a, b).maxByOrNull { it.measuredAtEpochMs }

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
