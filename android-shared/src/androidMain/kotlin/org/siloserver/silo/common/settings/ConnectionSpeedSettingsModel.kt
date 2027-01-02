package org.siloserver.silo.common.settings

import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.common.player.probe.BandwidthEstimate
import org.siloserver.silo.common.direct.DirectSpeedComparison
import org.siloserver.silo.common.player.probe.BandwidthProbeScheduler
import org.siloserver.silo.common.player.probe.DirectDrop
import org.siloserver.silo.common.player.probe.DirectLegOutcome
import org.siloserver.silo.common.player.probe.ProbeOutcome
import org.siloserver.silo.common.player.probe.skipsBandwidthProbe
import org.siloserver.silo.domain.player.BufferingQualityMode
import org.siloserver.silo.network.apiv2.PlaybackLearnedLimitV2
import org.siloserver.silo.network.apiv2.PlaybackConnectionProbeV2
import org.siloserver.silo.network.apiv2.PlaybackConnectionSampleV2
import org.siloserver.silo.repository.PlaybackConnectionRepository
import org.siloserver.silo.repository.PlaybackConnectionSettings
import org.siloserver.silo.util.parseRfc3339ToEpochMillis

/** One connection speed reading as Settings shows it. */
data class ConnectionSpeedReading(
    val kbps: Int,
    /** Epoch milliseconds; null when the server sent no usable time. */
    val measuredAtEpochMs: Long?,
    /** `wifi`, `ethernet`, `cellular` or `other`; null for a playback sample. */
    val transport: String?,
    /** The link is at least [kbps]: "Faster than 115 Mbps". */
    val lowerBound: Boolean = false,
    /** A rate this device's playback received data at, not a speed test. Always a lower bound. */
    val duringPlayback: Boolean = false,
)

/**
 * Why the speed test is not offered on the network in use: it is metered or
 * cellular by the rule that also picks the phone's Cellular quality. The note
 * replaces the speed, and Test speed and the budget line hide.
 */
enum class ConnectionSpeedSkip {
    /** Mobile data on a device with Cellular quality settings (the phone), which apply. */
    CELLULAR,

    /** Any other metered network, or cellular on a device without Cellular quality settings. */
    METERED,
}

/** The answer to the last **Test speed**, until the next one. */
sealed interface ConnectionSpeedMessage {
    /** HTTP 429: "Try again in N seconds", counting down each second until the wait ends. */
    data class TryAgainIn(val seconds: Int) : ConnectionSpeedMessage

    /** Media was playing or starting. */
    data object StopPlayback : ConnectionSpeedMessage

    /** The probe ran and measured nothing. */
    data object Failed : ConnectionSpeedMessage

    /** The probe measured, but the server did not store the result: the row keeps the server's reading. */
    data object NotSaved : ConnectionSpeedMessage
}

/**
 * The Direct connection speed row: the direct reading the bundle holds, in
 * the speed row's form, or [unavailable] when the last **Test speed** found no
 * direct connection to measure. [reading] null with neither: not measured yet.
 */
data class DirectSpeedRow(val reading: ConnectionSpeedReading? = null, val unavailable: Boolean = false)

/**
 * The Direct connection speed row, or null without a Direct client
 * ([hasClient]): "Direct unavailable" after a leg that found no direct
 * connection ([leg]), else the bundle's direct reading, dated by its own age
 * as of [readAtEpochMs], the time [comparison] was read. It names the network
 * the leg ran on when it is the reading that leg took, else none ("this
 * connection"). A reading [drop] drops, one from before a leg last found no
 * direct connection, no longer stands and is not shown.
 */
internal fun directSpeedRow(
    hasClient: Boolean,
    leg: DirectLegOutcome?,
    comparison: DirectSpeedComparison?,
    readAtEpochMs: Long,
    drop: DirectDrop? = null,
): DirectSpeedRow? {
    if (!hasClient) return null
    if (leg == DirectLegOutcome.Unavailable) return DirectSpeedRow(unavailable = true)
    val held = comparison?.direct
        ?.takeUnless { drop?.drops(it.startedUnixMs) == true }
        ?: return DirectSpeedRow()
    val transport = (leg as? DirectLegOutcome.Measured)?.takeIf { it.startedUnixMs == held.startedUnixMs }?.transport
    return DirectSpeedRow(
        ConnectionSpeedReading(
            kbps = held.kbps.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
            measuredAtEpochMs = readAtEpochMs - held.ageSeconds.coerceAtLeast(0) * 1_000,
            transport = transport,
            lowerBound = held.lowerBound,
        ),
    )
}

/** What the phone and TV Connection groups render. */
data class ConnectionSpeedUiState(
    /** The server advertises `connection_speed_v1` with a probe URL. */
    val visible: Boolean = false,
    /**
     * Show the latest local parallel test when available. Otherwise use the
     * latest single connection test or the server's playback sample.
     */
    val reading: ConnectionSpeedReading? = null,
    /** `auto_budget_kbps`, computed by the server; null hides the line. */
    val autoBudgetKbps: Int? = null,
    val testing: Boolean = false,
    val message: ConnectionSpeedMessage? = null,
    /** Non-null while the network is metered or cellular: no speed test, and no budget line. */
    val skipped: ConnectionSpeedSkip? = null,
    /** The Direct connection speed row under the speed row; null hides it: no Direct client, or [skipped]. */
    val direct: DirectSpeedRow? = null,
)

/**
 * The learned limit Settings shows in [mode]: none in Never, which ignores
 * the limit.
 */
fun PlaybackLearnedLimitV2?.shownIn(mode: BufferingQualityMode): PlaybackLearnedLimitV2? =
    takeUnless { mode == BufferingQualityMode.NEVER }

/**
 * The Connection group as Settings shows it in [mode]: in Never, Auto's
 * budget line hides while a [learnedLimit] exists, because the server's
 * budget counts the limit that Never ignores.
 */
fun ConnectionSpeedUiState.shownIn(mode: BufferingQualityMode, learnedLimit: PlaybackLearnedLimitV2?): ConnectionSpeedUiState =
    if (mode == BufferingQualityMode.NEVER && learnedLimit != null) copy(autoBudgetKbps = null) else this

/**
 * Settings → Playback → Connection, for the phone and TV view models: the
 * server's `probe`, `playback_sample` and `auto_budget_kbps` from
 * `GET /api/v2/playback/connection`,
 * this device's own last measurement, the network's skip reason, and
 * **Test speed** ([testSpeed]).
 *
 * It reads the connection, for the learned-limit row ([settings]) as well:
 * when Playback settings opens and after a network change while it is open
 * ([follow]), after **Reset** ([read]) and after **Test speed**.
 *
 * @param hasCellularQuality whether this device has Cellular quality settings
 *   (the phone). The TV has none.
 * @param timeSource times a `429`'s wait.
 * @param directClient whether the active account has a Silo Direct client,
 *   which shows the Direct connection speed row.
 * @param bundleDispatcher where the bundle's readings are read: a native
 *   call, kept off the main thread.
 */
class ConnectionSpeedSettingsModel(
    private val probe: BandwidthProbeScheduler,
    private val connection: PlaybackConnectionRepository,
    private val scope: CoroutineScope,
    private val hasCellularQuality: Boolean = false,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val directClient: Flow<Boolean> = flowOf(false),
    private val bundleDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * The bundle's readings as last read, when (epoch milliseconds: its ages
     * count from then), and the client they are of.
     */
    private class DirectRead(val comparison: DirectSpeedComparison?, val atEpochMs: Long, val clientKey: String? = null)

    private data class Local(val testing: Boolean = false, val message: ConnectionSpeedMessage? = null)

    private val server = MutableStateFlow<PlaybackConnectionSettings?>(null)
    private val local = MutableStateFlow(Local())
    private val directRead = MutableStateFlow(DirectRead(null, 0))

    /**
     * Reads started, and the latest of them whose answer was shown (see
     * [readConnection]). Confined to the main thread, where every caller runs.
     */
    private var readsStarted = 0
    private var lastShownRead = 0

    /** The same for [readDirect]. */
    private var directReadsStarted = 0
    private var lastShownDirectRead = 0

    /** The server's state as last read: null before the first read, or when one failed. */
    val settings: StateFlow<PlaybackConnectionSettings?> = server.asStateFlow()

    private val directRow = combine(
        directClient, probe.directLeg, directRead, probe.directDropped,
    ) { hasClient, leg, read, dropped ->
        directSpeedRow(hasClient, leg, read.comparison, read.atEpochMs, read.clientKey?.let(dropped::get))
    }

    val state: StateFlow<ConnectionSpeedUiState> =
        combine(
            server, probe.lastMeasurement, probe.parallelMeasurement, probe.networkUpdates, local,
        ) { settings, own, parallel, network, local ->
            val skipped = skipFor(network)
            // Epoch milliseconds: a server time ahead of it counts as now.
            val now = System.currentTimeMillis()
            ConnectionSpeedUiState(
                visible = settings?.connectionSpeed == true,
                reading = parallel?.reading() ?: newer(settings?.connection?.probe?.reading(now), own?.reading())
                    ?: settings?.connection?.playbackSample?.reading(now),
                autoBudgetKbps = settings?.connection?.autoBudgetKbps.takeIf { skipped == null },
                testing = local.testing,
                message = local.message,
                skipped = skipped,
            )
        }.combine(directRow) { shown, direct -> shown.copy(direct = direct.takeIf { shown.skipped == null }) }
            .stateIn(scope, SharingStarted.Eagerly, ConnectionSpeedUiState())

    init {
        // A client made or closed while the page is open: its readings, or none.
        scope.launch { directClient.distinctUntilChanged().collect { readDirect() } }
    }

    /**
     * While Playback settings is open: reads the connection now, and again
     * after every network change, until cancelled. Each read replaces the
     * last **Test speed** answer, which spoke of the connection before it.
     */
    suspend fun follow() {
        merge(flowOf(Unit), probe.networkChanges).collectLatest {
            local.update { it.copy(message = null) }
            read()
        }
    }

    /** Reads the connection; a failed read hides the rows it fed. */
    suspend fun read() = readConnection(keepOnFailure = false)

    /**
     * Reads the connection and shows the answer, unless a read that started
     * after this one was shown already, so a slow answer from before a Reset
     * can't bring the limit back. With [keepOnFailure], a failed read keeps
     * the rows.
     */
    private suspend fun readConnection(keepOnFailure: Boolean) {
        val request = ++readsStarted
        val settings = connection.settingsState()
        if (request <= lastShownRead || (settings == null && keepOnFailure)) return
        lastShownRead = request
        server.value = settings
        readDirect()
    }

    /**
     * Reads the bundle's direct reading again; it asks the bundle nothing that
     * wakes its engine. Like [readConnection], an answer older than one shown is dropped.
     */
    private suspend fun readDirect() {
        val request = ++directReadsStarted
        val (comparison, clientKey) = withContext(bundleDispatcher) { probe.directComparison() to probe.directClientKey() }
        if (request <= lastShownDirectRead) return
        lastShownDirectRead = request
        directRead.value = DirectRead(comparison, System.currentTimeMillis(), clientKey)
    }

    /**
     * Runs the accurate test now (up to 10 seconds, or 8 for each of two legs
     * when a Silo Direct leg follows), reports the result, then
     * reads the connection again so the row shows what the server stored. A
     * second press while one runs is ignored.
     */
    fun testSpeed() {
        if (local.value.testing) return
        local.value = Local(testing = true)
        scope.launch {
            var message: ConnectionSpeedMessage? = null
            // The wait runs from the 429, not from the read after it.
            var waitEnds: TimeMark? = null
            try {
                val outcome = probe.runNow()
                // The reading the test just took, whatever the connection read below comes to.
                readDirect()
                message = when (outcome) {
                    is ProbeOutcome.Measured -> when {
                        !outcome.saved -> ConnectionSpeedMessage.NotSaved
                        outcome.retryAfterSeconds != null -> ConnectionSpeedMessage.TryAgainIn(outcome.retryAfterSeconds)
                        else -> null
                    }
                    is ProbeOutcome.RateLimited -> ConnectionSpeedMessage.TryAgainIn(outcome.retryAfterSeconds)
                    ProbeOutcome.PlaybackActive -> ConnectionSpeedMessage.StopPlayback
                    // The row already says speed tests are skipped here.
                    ProbeOutcome.Metered -> null
                    else -> ConnectionSpeedMessage.Failed
                }
                if (message is ConnectionSpeedMessage.TryAgainIn) {
                    waitEnds = timeSource.markNow() + message.seconds.seconds
                }
                // A read that fails keeps the rows, so the answer stays under them.
                readConnection(keepOnFailure = true)
            } finally {
                if (waitEnds?.hasPassedNow() == true) message = null
                local.update { Local(testing = false, message = message) }
                waitEnds?.let { ends -> (message as? ConnectionSpeedMessage.TryAgainIn)?.let { countDown(it, ends) } }
            }
        }
    }

    /**
     * Counts [message] down to [ends], a new number each time the whole
     * seconds left change, then hides it, unless another answer replaced it.
     */
    private fun countDown(message: ConnectionSpeedMessage.TryAgainIn, ends: TimeMark) {
        scope.launch {
            var shown = message
            while (true) {
                val leftMs = -ends.elapsedNow().inWholeMilliseconds
                val seconds = ((leftMs + 999) / 1_000).toInt()
                val next = when {
                    leftMs <= 0 -> null
                    // The flow drops an equal value and keeps the old instance,
                    // which the check below would take for another answer.
                    seconds == shown.seconds -> shown
                    else -> ConnectionSpeedMessage.TryAgainIn(seconds)
                }
                if (local.value.message !== shown) return@launch
                local.update { it.copy(message = next) }
                if (next == null) return@launch
                shown = next
                delay(leftMs - (next.seconds - 1) * 1_000L)
            }
        }
    }

    private fun skipFor(network: PlaybackNetworkSnapshot): ConnectionSpeedSkip? = when {
        !network.skipsBandwidthProbe -> null
        hasCellularQuality && network.cellular -> ConnectionSpeedSkip.CELLULAR
        else -> ConnectionSpeedSkip.METERED
    }

    private companion object {
        /** A server time, no later than [nowMs]: the server's clock can run ahead of this device's. */
        fun serverTime(measuredAt: String?, nowMs: Long): Long? =
            measuredAt?.let(::parseRfc3339ToEpochMillis)?.coerceAtMost(nowMs)

        fun PlaybackConnectionProbeV2.reading(nowMs: Long) =
            ConnectionSpeedReading(kbps, serverTime(measuredAt, nowMs), transport, lowerBound)

        fun PlaybackConnectionSampleV2.reading(nowMs: Long) = ConnectionSpeedReading(
            kbps,
            serverTime(measuredAt, nowMs),
            transport = null,
            lowerBound = true,
            duringPlayback = true,
        )

        fun BandwidthEstimate.reading() = ConnectionSpeedReading(kbps, measuredAtEpochMs, transport, lowerBound)


        /** The more recent of the two; a reading with a time beats one without. */
        fun newer(server: ConnectionSpeedReading?, own: ConnectionSpeedReading?): ConnectionSpeedReading? {
            if (server == null) return own
            if (own == null) return server
            val serverAt = server.measuredAtEpochMs ?: return own
            return if ((own.measuredAtEpochMs ?: Long.MIN_VALUE) > serverAt) own else server
        }
    }
}
