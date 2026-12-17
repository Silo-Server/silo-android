package org.siloserver.silo.common.player.probe

import android.os.SystemClock
import io.ktor.http.URLBuilder
import io.ktor.http.takeFrom
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.domain.player.SpeedTestLimits
import org.siloserver.silo.domain.player.SpeedTestMeter
import org.siloserver.silo.domain.player.SpeedTestMode
import org.siloserver.silo.domain.player.SpeedTestResult
import org.siloserver.silo.network.apiv2.BandwidthProbeResponseV2
import org.siloserver.silo.network.apiv2.ParallelProbeDownload
import org.siloserver.silo.network.apiv2.ProbeHttpProtocol

/*
 * The connection speed test: *Connection speed test* in the server repo's
 * `docs/design/2026-10-17-buffering-quality.md`. [SpeedTestMeter] holds its
 * arithmetic. Only the single connection reading is suitable for Auto.
 */

/** How much one read asks for. */
private const val READ_BUFFER_BYTES = 64 * 1024

/**
 * The fewest whole windows a probe URL's remaining life must hold after the
 * first byte: the ramp-up window and two counted ones, so no rate rests on
 * one half-second window.
 */
private const val MIN_URL_WINDOWS = 3

/** One speed test, timed: a rate or why there is none. */
sealed interface BandwidthProbeResult {
    /** What the windows measured. */
    data class Measured(
        val measurement: SpeedTestResult,
        val comparison: ParallelProbeDownload? = null,
        /** The download's `Silo-Connection-Receipt`, which the report returns to the server. */
        val connectionReceipt: String? = null,
        /** The HTTP version the download negotiated; null when the stack named none of these. */
        val protocol: ProbeHttpProtocol? = null,
    ) : BandwidthProbeResult

    /** HTTP 429: the server allows another probe after [retryAfterSeconds]. */
    data class RateLimited(val retryAfterSeconds: Int) : BandwidthProbeResult

    /**
     * The server refused the download with [status] (0 when no exchange
     * happened), for example when a proxy-only policy has no proxy that
     * serves probes. It never falls back to measuring another path.
     */
    data class Unavailable(val status: Int) : BandwidthProbeResult

    /**
     * No complete window after the ramp-up window and fewer bytes than the
     * test asked for, or under 100 kbps.
     */
    data object TooLittleData : BandwidthProbeResult

    /** The request failed, or no byte arrived by [SpeedTestMeter.FIRST_BYTE_DEADLINE_MS]. */
    data class NetworkError(val cause: Throwable?) : BandwidthProbeResult
}

/** Thrown into a probe that missed [SpeedTestMeter.FIRST_BYTE_DEADLINE_MS]. */
class ProbeFirstByteTimeout : Exception("No probe byte arrived in time.")

/** The advertised `bandwidth_probe_url`, resolved against [serverUrl] when it is relative. */
fun resolveBandwidthProbeUrl(serverUrl: String, advertised: String): String =
    URLBuilder(serverUrl).apply { takeFrom(advertised) }.buildString()

/** [probeUrl] asking for the bytes [mode] reads at most. */
fun bandwidthProbeDownloadUrl(probeUrl: String, mode: SpeedTestMode): String =
    URLBuilder(probeUrl).apply { parameters["size"] = mode.requestBytes.toString() }.buildString()

/**
 * Times one speed test download. [clock] is a monotonic millisecond clock.
 *
 * A test that has not delivered its first byte within
 * [SpeedTestMeter.FIRST_BYTE_DEADLINE_MS] of being asked for is abandoned. From
 * the first byte on, a ticker closes each window on the clock while reads take
 * bytes as they come, so a window with no bytes still closes and counts.
 * Returning from the body ends the transfer: the download closes, and the
 * server stops at its next write.
 */
class BandwidthProbe(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {

    /**
     * Runs [download], which issues the request for [mode] and hands its answer
     * to the reader it is given, returning what that reader returns.
     * [targetKbps] is `bandwidth_probe_target_kbps`; the accurate test ignores it.
     * [limits] replace [mode]'s size and time ([SpeedTestMeter]).
     *
     * [urlLifetimeMs] is for a download whose URL stops working that long
     * after this call and whose body is then cut: reading stops by then,
     * after the whole windows that fit, however long the first byte took
     * (nothing is measured when fewer than [MIN_URL_WINDOWS] fit), and a
     * read that fails once bytes were measured ends the transfer early.
     */
    suspend fun measure(
        mode: SpeedTestMode,
        targetKbps: Int?,
        limits: SpeedTestLimits? = null,
        urlLifetimeMs: Long? = null,
        download: suspend (read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult) -> BandwidthProbeResult,
    ): BandwidthProbeResult = coroutineScope {
        val readsUntil = urlLifetimeMs?.let { clock() + it }
        val firstByte = AtomicBoolean(false)
        val missedFirstByte = AtomicBoolean(false)

        /** The meter for a body whose first byte came at [originMs]; null when fewer than [MIN_URL_WINDOWS] are left. */
        fun meterFrom(originMs: Long): SpeedTestMeter? {
            if (readsUntil == null) return SpeedTestMeter(mode, targetKbps, limits)
            val leftMs = (readsUntil - originMs) / SpeedTestMeter.WINDOW_MS * SpeedTestMeter.WINDOW_MS
            if (leftMs < MIN_URL_WINDOWS * SpeedTestMeter.WINDOW_MS) return null
            val bounded = limits ?: SpeedTestLimits(mode.requestBytes, mode.maxMs)
            return SpeedTestMeter(mode, targetKbps, bounded.copy(maxMs = minOf(bounded.maxMs, leftMs)))
        }

        val transfer = async {
            try {
                download { response -> read(response, firstByte, cutEndsTransfer = readsUntil != null, ::meterFrom) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                BandwidthProbeResult.NetworkError(failure)
            }
        }
        // The deadline covers the request as well as the body: a server that
        // never answers is abandoned the same way as one that never sends.
        val deadline = launch {
            delay(SpeedTestMeter.FIRST_BYTE_DEADLINE_MS)
            if (!firstByte.get()) {
                missedFirstByte.set(true)
                transfer.cancel()
            }
        }
        try {
            transfer.await()
        } catch (cancellation: CancellationException) {
            ensureActive()
            if (!missedFirstByte.get()) throw cancellation
            BandwidthProbeResult.NetworkError(ProbeFirstByteTimeout())
        } finally {
            deadline.cancel()
        }
    }

    private class Rejected(val result: BandwidthProbeResult) : Exception()

    /**
     * Count bytes on one clock, never by adding independently timed rates. The
     * scheduler confines the readers to one dispatcher. The deadline includes
     * opening the sockets, and cancellation closes every HTTP response.
     */
    internal suspend fun measureParallel(download: ParallelProbeDownload): BandwidthProbeResult {
        val mode = SpeedTestMode.PARALLEL
        val meter = SpeedTestMeter(mode, null)
        val group = UUID.randomUUID().toString()
        val received = LongArray(4)
        val origin = clock()
        try {
            val complete = withTimeoutOrNull(mode.maxMs) {
                received.indices.map { index ->
                    async {
                        download.download(group) { response ->
                            readMember(response, meter, origin, received, index)
                        }
                    }
                }.awaitAll()
                true
            }
            if (complete == null) meter.advanceTo(mode.maxMs) else meter.onEnd(clock() - origin)
        } catch (failure: Rejected) {
            return failure.result
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            return BandwidthProbeResult.NetworkError(failure)
        }
        if (received.any { it == 0L }) return BandwidthProbeResult.TooLittleData
        val aggregate = meter.result() ?: return BandwidthProbeResult.TooLittleData
        return BandwidthProbeResult.Measured(aggregate)
    }

    private suspend fun readMember(
        response: BandwidthProbeResponseV2,
        meter: SpeedTestMeter,
        origin: Long,
        received: LongArray,
        index: Int,
    ) {
        when (response) {
            is BandwidthProbeResponseV2.RateLimited ->
                throw Rejected(BandwidthProbeResult.RateLimited(response.retryAfterSeconds))
            is BandwidthProbeResponseV2.Unavailable ->
                throw Rejected(BandwidthProbeResult.Unavailable(response.status))
            is BandwidthProbeResponseV2.Body -> {
                val buffer = ByteArray(READ_BUFFER_BYTES)
                while (!meter.stopped && received[index] < SpeedTestMode.BASELINE.requestBytes) {
                    currentCoroutineContext().ensureActive()
                    val count = response.read(buffer)
                    if (count < 0) throw Rejected(BandwidthProbeResult.TooLittleData)
                    received[index] += count
                    meter.onBytes(clock() - origin, count.toLong())
                }
            }
        }
    }

    private suspend fun read(
        response: BandwidthProbeResponseV2,
        firstByte: AtomicBoolean,
        cutEndsTransfer: Boolean,
        meterFrom: (originMs: Long) -> SpeedTestMeter?,
    ): BandwidthProbeResult = when (response) {
        is BandwidthProbeResponseV2.RateLimited -> BandwidthProbeResult.RateLimited(response.retryAfterSeconds)
        is BandwidthProbeResponseV2.Unavailable -> BandwidthProbeResult.Unavailable(response.status)
        is BandwidthProbeResponseV2.Body -> {
            time(response.read, firstByte, cutEndsTransfer, meterFrom)?.result()?.let {
                BandwidthProbeResult.Measured(it, response.parallel, response.connectionReceipt, response.protocol)
            }
                ?: BandwidthProbeResult.TooLittleData
        }
    }

    /**
     * Reads the body into the meter [meterFrom] makes at the first byte until
     * it stops, and returns that meter; null when the body ended before a
     * byte or no time is left to measure. A reader takes bytes as they
     * come while a ticker closes each window on the clock, so a silent window
     * still counts, and cancels the reader once the meter stops. Both run on
     * the caller's dispatcher, which the scheduler keeps single-threaded, so
     * they share the meter without a lock.
     *
     * With [cutEndsTransfer], a read that fails after the first byte ends the
     * transfer there, as a lower bound; when that leaves nothing measured,
     * the failure is thrown after all.
     */
    private suspend fun time(
        read: suspend (ByteArray) -> Int,
        firstByte: AtomicBoolean,
        cutEndsTransfer: Boolean,
        meterFrom: (originMs: Long) -> SpeedTestMeter?,
    ): SpeedTestMeter? {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var first: Int
        do {
            first = read(buffer)
        } while (first == 0)
        if (first < 0) return null
        // The clock starts at the first byte, so request latency does not count.
        val origin = clock()
        firstByte.set(true)
        val meter = meterFrom(origin) ?: return null
        meter.onBytes(0, first.toLong())
        var cut: IOException? = null
        coroutineScope {
            val reader = launch {
                while (!meter.stopped) {
                    val count = try {
                        read(buffer)
                    } catch (failure: IOException) {
                        if (!cutEndsTransfer) throw failure
                        // A read the stop interrupted is no cut.
                        if (!meter.stopped) cut = failure
                        -1
                    }
                    val at = clock() - origin
                    if (count < 0) meter.onEnd(at) else meter.onBytes(at, count.toLong())
                }
            }
            val ticker = launch {
                while (!meter.stopped) {
                    val now = clock() - origin
                    delay((now / SpeedTestMeter.WINDOW_MS + 1) * SpeedTestMeter.WINDOW_MS - now)
                    meter.advanceTo(clock() - origin)
                }
                reader.cancel()
            }
            reader.join()
            ticker.cancel()
        }
        cut?.let { if (meter.result() == null) throw it }
        return meter
    }
}
