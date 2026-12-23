package org.siloserver.silo.common.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import org.siloserver.silo.common.diagnostics.SiloLog
import org.siloserver.silo.common.diagnostics.SiloLogAttribute
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import java.io.EOFException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLKeyException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.math.abs
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException

/**
 * Keeps transient media loads alive and resumes eligible progressive direct
 * play after mid-body transport failures.
 *
 * Eligibility is classified per load URI because the source factories are
 * shared by HLS, progressive, and local media loads. Recoverable HTTP/2 resets,
 * connection shutdowns, HTTP premature EOFs, and mid-body TLS read drops are
 * retried across HTTP media loads (both HLS and progressive) within the outage
 * window, while TLS handshake/certificate/peer/key errors, open-time TLS errors,
 * non-recoverable HTTP/2 resets, non-retryable HTTP statuses, parser/container
 * errors, and local file loads fail fast. Original-file progressive loads
 * additionally track per-open read progress so later outages after sustained
 * recovery get a fresh retry window and resume transparently at their extraction
 * byte offset.
 */
@UnstableApi
internal class SiloMediaLoadErrorHandlingPolicy(
    private val isResumableProgressiveDirectPlay: (Uri) -> Boolean = { false },
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) : DefaultLoadErrorHandlingPolicy() {
    private val attemptBytesTracker = MediaLoadAttemptBytesTracker()

    private data class RetryWindow(
        val startedAtMs: Long,
        val lastSubstantialEndOffset: Long?,
        val failures: Int,
    )

    private val windowsByLoadTask = ConcurrentHashMap<Long, RetryWindow>()

    private data class ReadProgress(val bytes: Long, val sustained: Boolean)

    // ProgressiveMediaPeriod passes the same DataSpec to open() and to its error
    // policy. Weak keys let successful requests go away without a failure callback.
    private val readsByOpen = Collections.synchronizedMap(WeakHashMap<DataSpec, ReadProgress>())

    fun trackDirectPlayReads(factory: DataSource.Factory) = DataSource.Factory {
        val upstream = factory.createDataSource()
        // Outermost, so a small read costs neither this count nor anything below it.
        SmallReadDataSource(object : DataSource by upstream {
            private var request: DataSpec? = null
            private var bytes = 0L
            private var firstReadMs = C.TIME_UNSET
            private var sustained = false

            override fun open(dataSpec: DataSpec): Long {
                request = dataSpec.takeIf { isResumableProgressiveDirectPlay(it.uri) }
                bytes = 0
                firstReadMs = C.TIME_UNSET
                sustained = false
                return upstream.open(dataSpec)
            }

            // `by` does not forward Java default methods; Media3 chooses extractors by these.
            override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = upstream.read(buffer, offset, length)
                if (count > 0 && request != null) {
                    bytes += count
                    if (!sustained) {
                        val now = nowMs()
                        if (firstReadMs == C.TIME_UNSET) firstReadMs = now
                        sustained = now - firstReadMs >= RECOVERY_INTERVAL_MS
                    }
                }
                return count
            }

            override fun close() {
                request?.let { readsByOpen[it] = ReadProgress(bytes, sustained) }
                request = null
                upstream.close()
            }
        })
    }

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val event = loadErrorInfo.loadEventInfo
        if (event.dataSpec.uri.isLocalMediaUri()) return C.TIME_UNSET
        val invalidResponse = loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException
        val cumulativeAttemptBytes = attemptBytesTracker.bytesLoadedForAttempt(event.loadTaskId, event.bytesLoaded)
        val resumableDirectPlay = isResumableProgressiveDirectPlay(event.dataSpec.uri)
        // The task total can include reads before an extractor seek. Only bytes from
        // the DataSpec that failed belong to this request's end offset and body progress.
        val read = readsByOpen.remove(event.dataSpec)
        val bytesLoaded = read?.bytes ?: cumulativeAttemptBytes
        val resumeOffset = event.dataSpec.position + (read?.bytes ?: 0L)
        val now = nowMs()
        val window = checkNotNull(windowsByLoadTask.compute(event.loadTaskId) { _, previous ->
            // A progressive file can stay in the same load task for an entire movie.
            // Repeated short reads or re-reading the same part of the file is one outage.
            val substantialRead = read != null && read.bytes >= RECOVERY_BYTES
            val recovered = previous != null && substantialRead && read.sustained &&
                (previous.lastSubstantialEndOffset == null ||
                    abs(resumeOffset - previous.lastSubstantialEndOffset) >= RECOVERY_BYTES)
            val end = if (substantialRead) resumeOffset else previous?.lastSubstantialEndOffset
            if (previous == null || recovered) {
                RetryWindow(now, end, failures = 1)
            } else {
                previous.copy(lastSubstantialEndOffset = end, failures = previous.failures + 1)
            }
        })
        // Media3 can reset its count after extraction, or carry it across a recovery.
        val attempt = if (resumableDirectPlay) {
            minOf(loadErrorInfo.errorCount, window.failures)
        } else {
            loadErrorInfo.errorCount
        }
        val classification = classifyMediaLoadFailure(
            responseCode = invalidResponse?.responseCode,
            cause = loadErrorInfo.exception,
            bytesLoaded = bytesLoaded,
        )
        val delayMs = mediaLoadRetryDelayMs(
            classification = classification,
            retryAfterHeaders = invalidResponse?.retryAfterHeaders().orEmpty(),
            errorCount = attempt,
            observedElapsedMs = (now - window.startedAtMs).coerceAtLeast(0L),
        )
        logProgressiveResumeDecision(
            transportFailure = (classification as? MediaLoadRetryClassification.Retryable)?.resumableTransport,
            resumableDirectPlay = resumableDirectPlay,
            bytesLoaded = bytesLoaded,
            resumeOffset = resumeOffset,
            attempt = attempt,
            delayMs = delayMs,
        )
        return delayMs
    }

    override fun onLoadTaskConcluded(loadTaskId: Long) {
        attemptBytesTracker.onLoadTaskConcluded(loadTaskId)
        windowsByLoadTask.remove(loadTaskId)
        super.onLoadTaskConcluded(loadTaskId)
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        Int.MAX_VALUE

    private fun logProgressiveResumeDecision(
        transportFailure: Throwable?,
        resumableDirectPlay: Boolean,
        bytesLoaded: Long,
        resumeOffset: Long,
        attempt: Int,
        delayMs: Long,
    ) {
        if (!resumableDirectPlay || transportFailure == null) return
        // Byte counts and offsets ride as attributes, not message text: the
        // hosted collector reads any bare 7-10 digit number as a possible
        // integer-encoded IPv4 address and withholds the whole message, so a
        // 1 MB `bytes_loaded` used to turn this line into a lone redaction
        // marker. "attempt" is likewise a redacted key there, hence "try".
        // The failure is named by class (and HTTP/2 reset code), never by its
        // message, which can carry the stream URL.
        val failure = buildString {
            append(transportFailure.javaClass.simpleName)
            (transportFailure as? StreamResetException)?.let {
                append(' ')
                append(it.errorCode.name)
            }
        }
        val attributes = buildMap {
            put("error_class", SiloLogAttribute.Text(transportFailure.javaClass.simpleName))
            put("bytes_loaded", SiloLogAttribute.Integer(bytesLoaded.coerceAtLeast(0L)))
            put("resume_offset", SiloLogAttribute.Integer(resumeOffset))
            put("attempt", SiloLogAttribute.Integer(attempt.toLong()))
            if (delayMs != C.TIME_UNSET) put("retry_delay_ms", SiloLogAttribute.Integer(delayMs))
        }
        if (delayMs != C.TIME_UNSET) {
            SiloLog.i(
                DiagnosticsLogCategory.PLAYBACK,
                TAG,
                "progressive direct-play retry ($failure, try $attempt, " +
                    "retry_delay_ms=$delayMs)",
                attributes,
            )
        } else {
            SiloLog.w(
                DiagnosticsLogCategory.PLAYBACK,
                TAG,
                "progressive direct-play retry exhausted ($failure, try $attempt)",
                attributes,
            )
        }
    }

    private companion object {
        const val TAG = "MediaLoadRetry"
        const val RECOVERY_BYTES = 512L * 1024L
        const val RECOVERY_INTERVAL_MS = 20_000L
    }
}

/**
 * Retries for sidecar subtitle loads, kept apart from the media policy above
 * (#458).
 *
 * A sidecar request that times out or is cut off mid-body has made the server
 * extract the track, which on a cold network mount means reading the whole
 * source file, and its retry starts that read again. The media policy's
 * open-ended retries inside [MEDIA_LOAD_RETRY_WINDOW_MS] turned one slow
 * extraction into five or six concurrent whole-file reads. Here a sidecar
 * retries at most [SIDECAR_SUBTITLE_MAX_EXTRACTION_RETRIES] such failures, of
 * which at most [SIDECAR_SUBTITLE_MAX_TIMEOUT_RETRIES] timeouts. A slow first
 * byte is not a failure at all: sidecar requests wait
 * [SIDECAR_SUBTITLE_READ_TIMEOUT_SECONDS] for data
 * ([withSidecarSubtitleTimeouts]) where media waits 30 s.
 *
 * Failures that cost no extraction keep the media policy and its window, so a
 * subtitle rides out a server restart or a network drop as the video does: an
 * error status, a refused connection, and a timeout before the connection
 * opened (a connect or TLS handshake timeout, when no request reached the
 * server).
 *
 * One policy serves one sidecar, and the budget is counted here rather than
 * taken from `errorCount`, which Media3 resets after an attempt that extracted
 * samples: a sidecar that keeps stalling after its first cues would otherwise
 * retry without end. Nor is it kept per load task. For a response of unknown
 * length Media3 declines the retry and restarts the stream from byte zero
 * once the queued cues run out (a deferred retry), under a new load task, and
 * that restart costs the server an extraction like any other. Only the
 * sidecar's period knows when a load starts over on purpose: a seek, a new
 * selection or a new start calls [startFresh].
 *
 * Once the budget is spent the load fails and only the subtitle is lost: the
 * sidecar's period reports itself prepared from its known track
 * ([org.siloserver.silo.common.player.subtitle.NonGatingSidecarPeriod]), so the
 * failure reaches the text renderer, and Media3 disables the text track while
 * the video keeps playing.
 */
@UnstableApi
internal class SidecarSubtitleLoadErrorHandlingPolicy(
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) : DefaultLoadErrorHandlingPolicy() {
    private val budget = SidecarSubtitleRetryBudget()
    private val attemptBytesTracker = MediaLoadAttemptBytesTracker()
    private val firstErrorAtByLoadTask = ConcurrentHashMap<Long, Long>()

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val loadTaskId = loadErrorInfo.loadEventInfo.loadTaskId
        val error = loadErrorInfo.exception
        val invalidResponse = error as? HttpDataSource.InvalidResponseCodeException
        val firstErrorAt = firstErrorAtByLoadTask.computeIfAbsent(loadTaskId) { nowMs() }
        val bytesLoaded = attemptBytesTracker.bytesLoadedForAttempt(
            loadTaskId = loadTaskId,
            cumulativeBytesLoaded = loadErrorInfo.loadEventInfo.bytesLoaded,
        )
        val failures = budget.record(error, bytesLoaded)
        val delayMs = sidecarSubtitleRetryDelayMs(
            responseCode = invalidResponse?.responseCode,
            retryAfterHeaders = invalidResponse?.retryAfterHeaders().orEmpty(),
            cause = error,
            failures = failures,
            bytesLoaded = bytesLoaded,
            observedElapsedMs = (nowMs() - firstErrorAt).coerceAtLeast(0L),
        )
        val description = "error=${generateSequence<Throwable>(error) { it.cause }.last().javaClass.simpleName} " +
            "status=${invalidResponse?.responseCode} failures=${failures.count} " +
            "timeouts=${failures.timeouts} cut_offs=${failures.cutOffs}"
        if (delayMs == C.TIME_UNSET) {
            SiloLog.w(DiagnosticsLogCategory.PLAYBACK, TAG, "sidecar subtitle load gave up $description")
        } else {
            SiloLog.i(DiagnosticsLogCategory.PLAYBACK, TAG, "sidecar subtitle load retry $description retry_delay_ms=$delayMs")
        }
        return delayMs
    }

    override fun onLoadTaskConcluded(loadTaskId: Long) {
        attemptBytesTracker.onLoadTaskConcluded(loadTaskId)
        firstErrorAtByLoadTask.remove(loadTaskId)
        super.onLoadTaskConcluded(loadTaskId)
    }

    /** The sidecar's load starts over on purpose (a seek, a new selection or a new start): a fresh budget. */
    fun startFresh() = budget.reset()

    /** Failures that are still being retried never surface; a spent budget does, as a fatal load error. */
    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        Int.MAX_VALUE

    private companion object {
        const val TAG = "SidecarSubtitleRetry"
    }
}

/**
 * What one sidecar has failed with since it last started fresh, this failure included.
 * [timeouts] and [cutOffs] are the failures that each cost the server an
 * extraction.
 */
internal data class SidecarSubtitleFailures(
    val count: Int,
    val timeouts: Int = 0,
    val cutOffs: Int = 0,
) {
    val extractions: Int get() = timeouts + cutOffs
}

internal class SidecarSubtitleRetryBudget {
    private val failures = AtomicReference(SidecarSubtitleFailures(count = 0))

    /** [bytesLoaded] is what this attempt read before it failed. */
    @OptIn(UnstableApi::class)
    fun record(error: Throwable?, bytesLoaded: Long = 0L): SidecarSubtitleFailures {
        val chain = generateSequence(error) { it.cause }.toList()
        val timedOut = chain.any { it is SocketTimeoutException && !it.isBeforeRequest() }
        val isHttpFailure = chain.any { it is HttpDataSource.HttpDataSourceException }
        val isHttpOpenFailure = chain.isHttpOpenFailure()
        val bodyStarted = !isHttpOpenFailure && (bytesLoaded > 0L || chain.isHttpReadFailure())
        // A response that stopped after the request was dispatched or its body
        // had started: a short body, an HTTP EOF while reading headers or body,
        // a post-dispatch HTTP/2 stream reset (anything other than
        // REFUSED_STREAM, which RFC 7540 guarantees was never processed), or a
        // mid-body socket/TLS/GOAWAY cut-off.
        val cutOff = !timedOut && !chain.any(Throwable::isNonRetryableSecurityFailure) && chain.any {
            (it is ProtocolException && it.isUnexpectedEndOfStream()) ||
                (it is EOFException && isHttpFailure) ||
                (it is StreamResetException && it.isRetryableHttp2Reset() && it.errorCode != ErrorCode.REFUSED_STREAM) ||
                (bodyStarted && (
                    it is SocketException ||
                        it is ConnectionShutdownException ||
                        it is SSLException
                    ))
        }
        return failures.updateAndGet { before ->
            SidecarSubtitleFailures(
                count = before.count + 1,
                timeouts = before.timeouts + if (timedOut) 1 else 0,
                cutOffs = before.cutOffs + if (cutOff) 1 else 0,
            )
        }
    }

    fun reset() = failures.set(SidecarSubtitleFailures(count = 0))
}

/**
 * A timeout while the connection was still being set up: no request reached
 * the server, so no extraction started. Android reports a connect timeout as
 * "failed to connect to … after 20000ms", the JVM as "connect timed out", and a
 * stalled TLS handshake as "SSL handshake timed out".
 */
private fun SocketTimeoutException.isBeforeRequest(): Boolean {
    val text = message?.lowercase() ?: return false
    return "failed to connect" in text || "connect timed out" in text || "handshake" in text
}

internal fun sidecarSubtitleRetryDelayMs(
    responseCode: Int? = null,
    retryAfterHeaders: List<String> = emptyList(),
    cause: Throwable? = null,
    failures: SidecarSubtitleFailures,
    bytesLoaded: Long = 0L,
    observedElapsedMs: Long = 0L,
): Long {
    if (failures.timeouts > SIDECAR_SUBTITLE_MAX_TIMEOUT_RETRIES) return C.TIME_UNSET
    if (failures.extractions > SIDECAR_SUBTITLE_MAX_EXTRACTION_RETRIES) return C.TIME_UNSET
    return siloMediaLoadRetryDelayMs(
        responseCode = responseCode,
        retryAfterHeaders = retryAfterHeaders,
        cause = cause,
        errorCount = failures.count,
        bytesLoaded = bytesLoaded,
        observedElapsedMs = observedElapsedMs,
    )
}

/** Retries a sidecar load task gets after failures that each cost the server an extraction. */
internal const val SIDECAR_SUBTITLE_MAX_EXTRACTION_RETRIES = 2

/** Of those, retries after a request that timed out waiting for data. */
internal const val SIDECAR_SUBTITLE_MAX_TIMEOUT_RETRIES = 1

/**
 * How long a sidecar request waits for its next bytes. A cold extraction sends
 * the WebVTT header and then nothing until it reaches the first cue, which on a
 * network mount can take minutes for a sparse track.
 */
internal const val SIDECAR_SUBTITLE_READ_TIMEOUT_SECONDS = 180L

/** The player transport, waiting [SIDECAR_SUBTITLE_READ_TIMEOUT_SECONDS] for each read. */
internal fun okhttp3.OkHttpClient.withSidecarSubtitleTimeouts(): okhttp3.OkHttpClient =
    newBuilder()
        .readTimeout(SIDECAR_SUBTITLE_READ_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        .build()

internal class MediaLoadAttemptBytesTracker {
    private val cumulativeBytesByLoadTask = ConcurrentHashMap<Long, Long>()

    fun bytesLoadedForAttempt(
        loadTaskId: Long,
        cumulativeBytesLoaded: Long,
    ): Long {
        val sanitizedCumulativeBytes = cumulativeBytesLoaded.coerceAtLeast(0L)
        val previousCumulativeBytes = cumulativeBytesByLoadTask.put(
            loadTaskId,
            sanitizedCumulativeBytes,
        ) ?: 0L
        return (sanitizedCumulativeBytes - previousCumulativeBytes).coerceAtLeast(0L)
    }

    fun onLoadTaskConcluded(loadTaskId: Long) {
        cumulativeBytesByLoadTask.remove(loadTaskId)
    }
}

internal fun siloMediaLoadRetryDelayMs(
    responseCode: Int? = null,
    retryAfterHeaders: List<String> = emptyList(),
    cause: Throwable? = null,
    errorCount: Int,
    bytesLoaded: Long = 0L,
    retryWindowMs: Long = MEDIA_LOAD_RETRY_WINDOW_MS,
    observedElapsedMs: Long = 0L,
): Long = mediaLoadRetryDelayMs(
    classification = classifyMediaLoadFailure(
        responseCode = responseCode,
        cause = cause,
        bytesLoaded = bytesLoaded,
    ),
    retryAfterHeaders = retryAfterHeaders,
    errorCount = errorCount,
    retryWindowMs = retryWindowMs,
    observedElapsedMs = observedElapsedMs,
)

private sealed interface MediaLoadRetryClassification {
    data object Fatal : MediaLoadRetryClassification
    data class Retryable(val resumableTransport: Throwable? = null) : MediaLoadRetryClassification
}

private fun mediaLoadRetryDelayMs(
    classification: MediaLoadRetryClassification,
    retryAfterHeaders: List<String>,
    errorCount: Int,
    retryWindowMs: Long = MEDIA_LOAD_RETRY_WINDOW_MS,
    observedElapsedMs: Long = 0L,
): Long {
    if (classification is MediaLoadRetryClassification.Fatal) return C.TIME_UNSET

    val delayMs = retryAfterHeaders.firstNotNullOfOrNull(::parseRetryAfterDelayMs)
        ?: mediaLoadBackoffDelayMs(errorCount)
    // Whichever is larger: the time we can prove has passed, or the sum of the
    // delays we intended between attempts. The measured value includes time
    // spent inside failed attempts (socket timeouts dominate here); the derived
    // one keeps the bound meaningful for callers that cannot measure.
    val elapsedBeforeRetry = maxOf(observedElapsedMs, mediaLoadElapsedBeforeRetryMs(errorCount))
    return if (elapsedBeforeRetry + delayMs <= retryWindowMs) delayMs else C.TIME_UNSET
}

@OptIn(UnstableApi::class)
private fun classifyMediaLoadFailure(
    responseCode: Int?,
    cause: Throwable?,
    bytesLoaded: Long,
): MediaLoadRetryClassification {
    val chain = generateSequence(cause) { it.cause }.toList()
    if (chain.any { it is EntityChangedException }) return MediaLoadRetryClassification.Fatal
    if (responseCode != null) {
        return if (responseCode.isRetryableMediaStatus()) {
            MediaLoadRetryClassification.Retryable()
        } else {
            MediaLoadRetryClassification.Fatal
        }
    }
    if (chain.any(Throwable::isNonRetryableSecurityFailure)) {
        return MediaLoadRetryClassification.Fatal
    }

    val isHttpFailure = chain.any { it is HttpDataSource.HttpDataSourceException }
    val isHttpOpenFailure = chain.isHttpOpenFailure()
    val isHttpReadFailure = chain.isHttpReadFailure()

    chain.firstOrNull { error ->
        error is ConnectionShutdownException ||
            (error is StreamResetException && error.isRetryableHttp2Reset()) ||
            error.isRetryableMidBodySslFailure(
                bytesLoaded = bytesLoaded,
                isHttpOpenFailure = isHttpOpenFailure,
                isHttpReadFailure = isHttpReadFailure,
            )
    }?.let { return MediaLoadRetryClassification.Retryable(resumableTransport = it) }

    if (
        chain.any { error ->
            error is SocketTimeoutException ||
                error is ConnectException ||
                error is SocketException ||
                error is UnknownHostException
        }
    ) {
        return MediaLoadRetryClassification.Retryable()
    }

    if (chain.any { it is ParserException }) return MediaLoadRetryClassification.Fatal

    chain.firstOrNull { error ->
        error.isRetryablePrematureEnd(isHttpFailure = isHttpFailure)
    }?.let { return MediaLoadRetryClassification.Retryable(resumableTransport = it) }

    return MediaLoadRetryClassification.Fatal
}

private fun Throwable.isRetryablePrematureEnd(
    isHttpFailure: Boolean,
): Boolean = when {
    this is ProtocolException && isUnexpectedEndOfStream() -> true
    this is EOFException -> isHttpFailure
    else -> false
}

/**
 * TLS handshake, peer verification, key, and certificate errors indicate a
 * permanent security or configuration failure rather than a dropped transport
 * connection and must never be retried, even mid-stream.
 */
private fun Throwable.isNonRetryableSecurityFailure(): Boolean =
    this is SSLHandshakeException ||
        this is SSLPeerUnverifiedException ||
        this is SSLKeyException ||
        this is GeneralSecurityException

/**
 * Android's Conscrypt TLS stack can surface a peer-reset or proxy-terminated
 * connection during body reads as a bare [SSLException] (`SSL_ERROR_SYSCALL`)
 * or [javax.net.ssl.SSLProtocolException] (`SSL_ERROR_SSL`) with no
 * [SocketException] cause. Retry it only once the response body is already
 * being read (or bytes arrived on this request) and not during `open()`, so
 * handshake/open-time TLS errors remain fatal.
 */
private fun Throwable.isRetryableMidBodySslFailure(
    bytesLoaded: Long,
    isHttpOpenFailure: Boolean,
    isHttpReadFailure: Boolean,
): Boolean =
    this is SSLException &&
        !isNonRetryableSecurityFailure() &&
        !isHttpOpenFailure &&
        (bytesLoaded > 0L || isHttpReadFailure)

private fun StreamResetException.isRetryableHttp2Reset(): Boolean =
    when (errorCode) {
        ErrorCode.NO_ERROR,
        ErrorCode.PROTOCOL_ERROR,
        ErrorCode.INTERNAL_ERROR,
        ErrorCode.REFUSED_STREAM,
        ErrorCode.CANCEL,
        ErrorCode.CONNECT_ERROR,
        ErrorCode.ENHANCE_YOUR_CALM -> true
        else -> false
    }

@OptIn(UnstableApi::class)
private fun List<Throwable>.isHttpOpenFailure(): Boolean = any {
    it is HttpDataSource.HttpDataSourceException &&
        it.type == HttpDataSource.HttpDataSourceException.TYPE_OPEN
}

@OptIn(UnstableApi::class)
private fun List<Throwable>.isHttpReadFailure(): Boolean = any {
    it is HttpDataSource.HttpDataSourceException &&
        it.type == HttpDataSource.HttpDataSourceException.TYPE_READ
}

internal fun Uri.isLocalMediaUri(): Boolean =
    scheme.equals("file", ignoreCase = true) || scheme.equals("content", ignoreCase = true)

private fun ProtocolException.isUnexpectedEndOfStream(): Boolean =
    message?.contains("unexpected end of stream", ignoreCase = true) == true

private fun Int.isRetryableMediaStatus(): Boolean =
    this == 404 ||
        this == 500 ||
        this == 502 ||
        this == 503 ||
        this == 504 ||
        this in 520..527 ||
        this == 530

private fun parseRetryAfterDelayMs(value: String): Long? {
    val seconds = value.trim().toLongOrNull() ?: return null
    if (seconds < 0) return null
    return seconds * 1_000L
}

private fun mediaLoadBackoffDelayMs(errorCount: Int): Long =
    when (errorCount.coerceAtLeast(1)) {
        1 -> 1_000L
        2 -> 2_000L
        3 -> 4_000L
        else -> 8_000L
    }

private fun mediaLoadElapsedBeforeRetryMs(errorCount: Int): Long {
    var elapsed = 0L
    for (count in 1 until errorCount.coerceAtLeast(1)) {
        elapsed += mediaLoadBackoffDelayMs(count)
    }
    return elapsed
}

private fun HttpDataSource.InvalidResponseCodeException.retryAfterHeaders(): List<String> =
    headerFields.entries
        .firstOrNull { (key, _) -> key.equals("Retry-After", ignoreCase = true) }
        ?.value
        .orEmpty()

internal const val MEDIA_LOAD_RETRY_WINDOW_MS: Long = 90_000L
