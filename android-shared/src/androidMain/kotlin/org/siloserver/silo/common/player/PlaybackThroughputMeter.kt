package org.siloserver.silo.common.player

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.IdentityHashMap
import org.siloserver.silo.domain.player.SpeedTestMeter

/** An ending plan's `throughput_kbps` and `headroom_kbps`, either null when not measured. */
data class PlanThroughputMeasurement(
    val throughputKbps: Int?,
    val headroomKbps: Int?,
)

/**
 * `throughput_kbps` for a plan's `plan_summary`: the rate the player's long
 * media requests received data, counted only while a request was receiving
 * (*Playback samples* in the server repo's
 * `docs/design/2026-10-17-buffering-quality.md`). The server keeps the
 * highest as this device's `playback_sample`, a lower bound on the link.
 *
 * Listens to the player's media data sources; only network transfers count. A
 * request receives from its first read to its last, and the bytes of the first
 * read, which arrived before anything timed them, do not count. Only a request
 * that received for at least [MIN_RECEIVING_MS] counts, in bytes and in time:
 * a short one on a warm connection, such as one HLS segment, arrives at the
 * connection's burst rate, which can be twice what the link sustains. Time in
 * which several counted requests were receiving counts once. Pauses inside a
 * request do count: a progressive request held open while the buffer is full
 * reads low, which keeps the figure a lower bound.
 *
 * A rate belongs to one network: the server files it under the connection of
 * the request that reports it. So when the default network ([networkId])
 * changes while a count runs, as seen at a transfer or at [takeKbps], that
 * count reports nothing.
 *
 * `headroom_kbps` ([takePlanMeasurements]) counts only what arrived in the
 * clean window the buffering-quality controller reports, which [resetRecovery]
 * starts over: the higher of the long requests' rate and 0.4 times the rate
 * of the completed media segments ([recordCompletedMediaLoad]) of at least
 * [MIN_HEADROOM_SEGMENT_BYTES] that each took [MIN_HEADROOM_SEGMENT_SPAN_MS],
 * once [MIN_HEADROOM_SEGMENTS] of them took [MIN_HEADROOM_UNION_MS] between
 * them.
 *
 * It also keeps when a media request last received bytes, which the
 * buffering-quality adapter reads to tell a dead link from a slow one.
 */
@OptIn(UnstableApi::class)
class PlaybackThroughputMeter(
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    /** The default network, `PlaybackNetworkSnapshot.networkId`. */
    private val networkId: () -> Long? = { null },
) : TransferListener {
    private class Request(var firstMs: Long) {
        var lastMs = firstMs
        var bytes = 0L
        var cleanStarted = true
        var cleanFirstMs = firstMs
        var cleanLastMs = firstMs
        var cleanBytes = 0L
    }

    private val lock = Any()

    /** Requests that have had their first byte and not ended. */
    private val receiving = IdentityHashMap<DataSource, Request>()

    /** The receiving spans of the requests counted since the last [takeKbps], and their bytes. */
    private val counted = mutableListOf<LongRange>()
    private var countedBytes = 0L

    /** Post-stall sustained (>= 1 s) and short-segment recovery accumulators. */
    private var recoveryResetAtMs = Long.MIN_VALUE
    private val cleanCounted = mutableListOf<LongRange>()
    private var cleanCountedBytes = 0L
    private val cleanSegmentSpans = mutableListOf<LongRange>()
    private var cleanSegmentBytes = 0L
    private var cleanSegmentCount = 0

    /** When a request last received bytes, on [clock]; see [lastByteAtMs]. */
    @Volatile private var lastByteAt: Long? = null

    /** A parallel read shows life but cannot establish a single connection's capacity. */
    internal fun activityOnly(): TransferListener = object : TransferListener by this {
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (isNetwork && bytesTransferred > 0) lastByteAt = clock()
        }
    }

    /** The network this count started on, and whether another was seen since. */
    private var countNetwork: Long? = networkId()
    private var networkChanged = false

    private fun noteNetwork() {
        if (networkId() != countNetwork) networkChanged = true
    }

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        if (!isNetwork || bytesTransferred <= 0) return
        val now = clock()
        lastByteAt = now
        synchronized(lock) {
            noteNetwork()
            val request = receiving[source]
            if (request == null) {
                receiving[source] = Request(now)
            } else {
                request.bytes += bytesTransferred
                request.lastMs = now
                if (!request.cleanStarted) {
                    request.cleanStarted = true
                    request.cleanFirstMs = now
                    request.cleanLastMs = now
                    request.cleanBytes = 0L
                } else {
                    request.cleanBytes += bytesTransferred
                    request.cleanLastMs = now
                }
            }
        }
    }

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        synchronized(lock) {
            receiving.remove(source)?.let {
                count(it)
                countClean(it)
            }
        }
    }

    /**
     * Records one completed main media load (from Media3 `onLoadCompleted`)
     * for headroom. It counts when it carried [MIN_HEADROOM_SEGMENT_BYTES] over
     * at least [MIN_HEADROOM_SEGMENT_SPAN_MS], all of it in the clean window.
     */
    fun recordCompletedMediaLoad(
        bytesLoaded: Long,
        loadDurationMs: Long,
        completedAtMs: Long = clock(),
    ): Unit = synchronized(lock) {
        noteNetwork()
        if (bytesLoaded < MIN_HEADROOM_SEGMENT_BYTES || loadDurationMs < MIN_HEADROOM_SEGMENT_SPAN_MS) return
        val startMs = completedAtMs - loadDurationMs
        if (startMs < recoveryResetAtMs) return
        cleanSegmentBytes += bytesLoaded
        cleanSegmentSpans += startMs..completedAtMs
        cleanSegmentCount += 1
    }

    /**
     * A new clean window starts (a counted stall, a pause or an outage): the
     * headroom counts drop everything received before it.
     */
    fun resetRecovery() = synchronized(lock) {
        recoveryResetAtMs = clock()
        cleanCounted.clear()
        cleanCountedBytes = 0L
        cleanSegmentSpans.clear()
        cleanSegmentBytes = 0L
        cleanSegmentCount = 0
        for (request in receiving.values) {
            request.cleanStarted = false
            request.cleanBytes = 0L
        }
    }

    /** When any media request last received bytes, on [clock]; null before the first. Any thread. */
    fun lastByteAtMs(): Long? = lastByteAt

    /**
     * The rate since the last call, then starts over: kbps, at most
     * [SpeedTestMeter.MAX_KBPS], or null when no request received for
     * [MIN_RECEIVING_MS], the rate is under [SpeedTestMeter.MIN_KBPS] (the
     * bounds the server accepts, as for a speed test), or the network changed.
     */
    fun takeKbps(): Int? = takePlanMeasurements(cleanPlayedMs = 0L).throughputKbps

    /**
     * Returns both sustained `throughput_kbps` and conservative post-stall
     * `headroom_kbps` for the ending plan, then resets all per-plan counts.
     */
    fun takePlanMeasurements(cleanPlayedMs: Long): PlanThroughputMeasurement = synchronized(lock) {
        val throughput = kbpsSoFar()
        val headroom = headroomKbpsSoFar(cleanPlayedMs)
        // A long request still open has been counted so far and carries on
        // into the next count from its last byte.
        for (request in receiving.values) {
            if (counts(request)) {
                request.firstMs = request.lastMs
                request.bytes = 0
            }
            if (request.cleanStarted && countsClean(request)) {
                request.cleanFirstMs = request.cleanLastMs
                request.cleanBytes = 0
            } else if (!request.cleanStarted) {
                request.cleanStarted = true
                request.cleanFirstMs = request.lastMs
                request.cleanLastMs = request.lastMs
                request.cleanBytes = 0
            }
        }
        counted.clear()
        countedBytes = 0
        recoveryResetAtMs = clock()
        cleanCounted.clear()
        cleanCountedBytes = 0L
        cleanSegmentSpans.clear()
        cleanSegmentBytes = 0L
        cleanSegmentCount = 0
        countNetwork = networkId()
        networkChanged = false
        PlanThroughputMeasurement(throughputKbps = throughput, headroomKbps = headroom)
    }

    /**
     * What [takeKbps] would answer now, without starting over: the playing
     * plan's throughput so far, which a lowering sends as
     * `observed_throughput_kbps`.
     */
    fun peekKbps(): Int? = synchronized(lock) { kbpsSoFar() }

    /** The rate of the counted requests and the long ones still open; see [takeKbps]. Under [lock]. */
    private fun kbpsSoFar(): Int? {
        noteNetwork()
        if (networkChanged) return null
        val open = receiving.values.filter(::counts)
        val ms = unionMs(counted + open.map { it.firstMs..it.lastMs })
        if (ms < MIN_RECEIVING_MS) return null
        val kbps = (countedBytes + open.sumOf { it.bytes }) * 8 / ms
        return kbps.takeIf { it >= SpeedTestMeter.MIN_KBPS }?.coerceAtMost(SpeedTestMeter.MAX_KBPS.toLong())?.toInt()
    }

    /** Conservative post-stall headroom once [cleanPlayedMs] reaches [MIN_HEADROOM_CLEAN_PLAYED_MS]. Under [lock]. */
    private fun headroomKbpsSoFar(cleanPlayedMs: Long): Int? {
        noteNetwork()
        if (networkChanged || cleanPlayedMs < MIN_HEADROOM_CLEAN_PLAYED_MS) return null
        val openClean = receiving.values.filter { it.cleanStarted && countsClean(it) }
        val sustainedMs = unionMs(cleanCounted + openClean.map { it.cleanFirstMs..it.cleanLastMs })
        val sustained = if (sustainedMs >= MIN_RECEIVING_MS) {
            val kbps = (cleanCountedBytes + openClean.sumOf { it.cleanBytes }) * 8 / sustainedMs
            kbps.takeIf { it >= SpeedTestMeter.MIN_KBPS }?.coerceAtMost(SpeedTestMeter.MAX_KBPS.toLong())?.toInt()
        } else {
            null
        }
        val segmentsMs = unionMs(cleanSegmentSpans)
        val shortFloor = if (cleanSegmentCount >= MIN_HEADROOM_SEGMENTS && segmentsMs >= MIN_HEADROOM_UNION_MS) {
            // floor(0.4 × bytes × 8 / ms), in exact integers.
            val discounted = cleanSegmentBytes * 8 * HEADROOM_BURST_NUMERATOR / (segmentsMs * HEADROOM_BURST_DENOMINATOR)
            discounted.takeIf { it >= SpeedTestMeter.MIN_KBPS }?.coerceAtMost(SpeedTestMeter.MAX_KBPS.toLong())?.toInt()
        } else {
            null
        }
        return when {
            sustained == null -> shortFloor
            shortFloor == null -> sustained
            else -> maxOf(sustained, shortFloor)
        }
    }

    /** [request] received for [MIN_RECEIVING_MS], so it counts. */
    private fun counts(request: Request): Boolean = request.lastMs - request.firstMs >= MIN_RECEIVING_MS

    private fun countsClean(request: Request): Boolean = request.cleanLastMs - request.cleanFirstMs >= MIN_RECEIVING_MS

    /** Counts a finished [request] if it received long enough. */
    private fun count(request: Request) {
        if (!counts(request)) return
        counted += request.firstMs..request.lastMs
        countedBytes += request.bytes
    }

    private fun countClean(request: Request) {
        if (!request.cleanStarted || !countsClean(request)) return
        cleanCounted += request.cleanFirstMs..request.cleanLastMs
        cleanCountedBytes += request.cleanBytes
    }

    companion object {
        /** A request that received for less than this does not count, and neither does less than this in all. */
        const val MIN_RECEIVING_MS = 1_000L
        /** Minimum completed main media segment size to count toward post-stall headroom. */
        const val MIN_HEADROOM_SEGMENT_BYTES = 262_144L
        /** Minimum completed media segments required before emitting short-segment headroom. */
        const val MIN_HEADROOM_SEGMENTS = 8
        /** A completed segment that took less than this does not count: its rate is clock quantization. */
        const val MIN_HEADROOM_SEGMENT_SPAN_MS = 10L
        /** The counted segments must take this long between them before they give a headroom. */
        const val MIN_HEADROOM_UNION_MS = 100L
        /** The clean playing time (`clean_played_ms`) a headroom needs, here and on the server. */
        const val MIN_HEADROOM_CLEAN_PLAYED_MS = 120_000L
        /** Conservative 0.4x burst-discount factor for short HLS segments (exact integer * 4 / 10). */
        private const val HEADROOM_BURST_NUMERATOR = 4L
        private const val HEADROOM_BURST_DENOMINATOR = 10L

        /** How long [spans] cover between them, overlaps once. */
        private fun unionMs(spans: List<LongRange>): Long {
            var total = 0L
            var end = Long.MIN_VALUE
            for (span in spans.sortedBy { it.first }) {
                if (span.last > end) {
                    total += span.last - maxOf(span.first, end)
                    end = span.last
                }
            }
            return total
        }
    }
}
