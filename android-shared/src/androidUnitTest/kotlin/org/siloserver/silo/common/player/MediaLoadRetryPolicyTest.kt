package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.ParserException
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLKeyException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException

class MediaLoadRetryPolicyTest {

    @Test
    fun `attempt progress is derived from cumulative load task bytes`() {
        val tracker = MediaLoadAttemptBytesTracker()

        assertEquals(
            1_024L,
            tracker.bytesLoadedForAttempt(loadTaskId = 7L, cumulativeBytesLoaded = 1_024L),
        )
        assertEquals(
            0L,
            tracker.bytesLoadedForAttempt(loadTaskId = 7L, cumulativeBytesLoaded = 1_024L),
        )
        assertEquals(
            2_048L,
            tracker.bytesLoadedForAttempt(loadTaskId = 7L, cumulativeBytesLoaded = 3_072L),
        )

        tracker.onLoadTaskConcluded(loadTaskId = 7L)
        assertEquals(
            3_072L,
            tracker.bytesLoadedForAttempt(loadTaskId = 7L, cumulativeBytesLoaded = 3_072L),
        )
    }

    @Test
    fun `gateway and missing-session statuses retry with exponential backoff`() {
        assertEquals(1_000L, siloMediaLoadRetryDelayMs(responseCode = 503, errorCount = 1))
        assertEquals(2_000L, siloMediaLoadRetryDelayMs(responseCode = 503, errorCount = 2))
        assertEquals(4_000L, siloMediaLoadRetryDelayMs(responseCode = 503, errorCount = 3))
        assertEquals(8_000L, siloMediaLoadRetryDelayMs(responseCode = 503, errorCount = 4))
        assertEquals(8_000L, siloMediaLoadRetryDelayMs(responseCode = 404, errorCount = 5))
        assertEquals(8_000L, siloMediaLoadRetryDelayMs(responseCode = 530, errorCount = 5))
    }

    @Test
    fun `retry-after header wins when it fits retry window`() {
        assertEquals(
            3_000L,
            siloMediaLoadRetryDelayMs(
                responseCode = 503,
                retryAfterHeaders = listOf("3"),
                errorCount = 1,
            ),
        )
    }

    @Test
    fun `retry-after beyond outage window stops retrying`() {
        assertEquals(
            C.TIME_UNSET,
            siloMediaLoadRetryDelayMs(
                responseCode = 503,
                retryAfterHeaders = listOf("120"),
                errorCount = 1,
            ),
        )
    }

    @Test
    fun `non transient response codes do not retry`() {
        assertEquals(C.TIME_UNSET, siloMediaLoadRetryDelayMs(responseCode = 401, errorCount = 1))
        assertEquals(C.TIME_UNSET, siloMediaLoadRetryDelayMs(responseCode = 403, errorCount = 1))
        assertEquals(C.TIME_UNSET, siloMediaLoadRetryDelayMs(responseCode = 416, errorCount = 1))
        assertEquals(C.TIME_UNSET, siloMediaLoadRetryDelayMs(responseCode = 418, errorCount = 1))
    }

    @Test
    fun `connection failures retry but generic IO does not`() {
        assertEquals(
            1_000L,
            siloMediaLoadRetryDelayMs(
                cause = SocketTimeoutException("timeout"),
                errorCount = 1,
            ),
        )
        assertEquals(
            1_000L,
            siloMediaLoadRetryDelayMs(
                cause = ConnectException("connection refused"),
                errorCount = 1,
            ),
        )
        assertEquals(
            C.TIME_UNSET,
            siloMediaLoadRetryDelayMs(
                cause = IOException("parser failed"),
                errorCount = 1,
            ),
        )
    }

    @Test
    fun `wrapped premature response end retries`() {
        assertEquals(
            1_000L,
            siloMediaLoadRetryDelayMs(
                cause = IOException(
                    "Media3 data source read failed",
                    ProtocolException("unexpected end of stream"),
                ),
                errorCount = 1,
            ),
        )
        assertEquals(
            1_000L,
            siloMediaLoadRetryDelayMs(
                cause = ProtocolException("unexpected end of stream"),
                errorCount = 1,
                bytesLoaded = 4_096L,
            ),
        )
        assertEquals(
            1_000L,
            siloMediaLoadRetryDelayMs(
                cause = ProtocolException("unexpected end of stream"),
                errorCount = 1,
                bytesLoaded = 0L,
            ),
        )
        // Bare non-HTTP EOF (e.g. extractor hitting a truncated container after
        // a complete HTTP response) stays fatal even when bytes were loaded.
        assertEquals(
            C.TIME_UNSET,
            siloMediaLoadRetryDelayMs(
                cause = EOFException("truncated container"),
                errorCount = 2,
                bytesLoaded = 8_192L,
            ),
        )
        assertEquals(
            C.TIME_UNSET,
            siloMediaLoadRetryDelayMs(
                cause = EOFException("empty stream"),
                errorCount = 1,
                bytesLoaded = 0L,
            ),
        )
    }

    @Test
    fun `http2 stream reset and connection shutdown retry across media loads`() {
        listOf(
            StreamResetException(ErrorCode.CANCEL),
            StreamResetException(ErrorCode.PROTOCOL_ERROR),
            StreamResetException(ErrorCode.INTERNAL_ERROR),
            StreamResetException(ErrorCode.REFUSED_STREAM),
            StreamResetException(ErrorCode.NO_ERROR),
            StreamResetException(ErrorCode.CONNECT_ERROR),
            StreamResetException(ErrorCode.ENHANCE_YOUR_CALM),
            ConnectionShutdownException(),
        ).forEach { error ->
            assertEquals(
                1_000L,
                siloMediaLoadRetryDelayMs(cause = error, errorCount = 1, bytesLoaded = 32_768L),
                "mid-body $error",
            )
            assertEquals(
                1_000L,
                siloMediaLoadRetryDelayMs(cause = error, errorCount = 1, bytesLoaded = 0L),
                "zero-progress $error",
            )
        }
    }

    @Test
    fun `non-recoverable http2 resets remain fatal`() {
        listOf(
            StreamResetException(ErrorCode.FRAME_SIZE_ERROR),
            StreamResetException(ErrorCode.COMPRESSION_ERROR),
            StreamResetException(ErrorCode.INADEQUATE_SECURITY),
            StreamResetException(ErrorCode.HTTP_1_1_REQUIRED),
        ).forEach { error ->
            assertEquals(
                C.TIME_UNSET,
                siloMediaLoadRetryDelayMs(cause = error, errorCount = 1, bytesLoaded = 32_768L),
                error.toString(),
            )
        }
    }

    @Test
    fun `mid-body ssl read drops retry while open-time and security failures stay fatal`() {
        listOf(
            SSLException("Read error: I/O error during system call, Connection reset by peer"),
            SSLProtocolException("Read error: Failure in SSL library, usually a protocol error"),
        ).forEach { midBodyError ->
            assertEquals(
                1_000L,
                siloMediaLoadRetryDelayMs(
                    cause = midBodyError,
                    errorCount = 1,
                    bytesLoaded = 32_768L,
                ),
                "mid-body $midBodyError",
            )
            // Before any body read (and not wrapped in HttpDataSourceException TYPE_READ), TLS errors stay fatal.
            assertEquals(
                C.TIME_UNSET,
                siloMediaLoadRetryDelayMs(
                    cause = midBodyError,
                    errorCount = 1,
                    bytesLoaded = 0L,
                ),
                "open-time $midBodyError",
            )
        }
        listOf(
            SSLHandshakeException("Trust anchor not found").apply { initCause(CertificateException("untrusted")) },
            SSLPeerUnverifiedException("Hostname not verified"),
            SSLKeyException("Invalid key"),
            SSLException("cert failure", CertificateException("expired")),
            SocketException("wrapped cert failure").apply { initCause(CertificateException("expired")) },
        ).forEach { error ->
            assertEquals(
                C.TIME_UNSET,
                siloMediaLoadRetryDelayMs(cause = error, errorCount = 1, bytesLoaded = 32_768L),
                error.toString(),
            )
        }
    }

    @Test
    fun `entity changes never retry`() {
        assertEquals(
            C.TIME_UNSET,
            siloMediaLoadRetryDelayMs(
                cause = EntityChangedException(),
                errorCount = 1,
                bytesLoaded = 32_768L,
            ),
        )
    }

    @Test
    fun `parser failures still retry when wrapping a socket failure`() {
        assertEquals(
            1_000L,
            siloMediaLoadRetryDelayMs(
                cause = ParserException.createForMalformedContainer(
                    "parser observed transport failure",
                    SocketException("connection reset"),
                ),
                errorCount = 1,
                bytesLoaded = 32_768L,
            ),
        )
    }

    @Test
    fun `parser failures do not become retries through a nested eof`() {
        assertEquals(
            C.TIME_UNSET,
            siloMediaLoadRetryDelayMs(
                cause = ParserException.createForMalformedContainer(
                    "truncated container metadata",
                    EOFException("parser reached end of input"),
                ),
                errorCount = 1,
                bytesLoaded = 32_768L,
            ),
        )
    }

    @Test
    fun `unrelated protocol errors remain fatal`() {
        assertEquals(
            C.TIME_UNSET,
            siloMediaLoadRetryDelayMs(
                cause = IOException(
                    "Media3 data source read failed",
                    ProtocolException("unexpected status line"),
                ),
                errorCount = 1,
            ),
        )
    }

    @Test
    fun `retry window eventually expires`() {
        assertEquals(C.TIME_UNSET, siloMediaLoadRetryDelayMs(responseCode = 503, errorCount = 20))
    }

    @Test
    fun `time spent inside failed attempts counts against the window`() {
        // The count-derived estimate only sums the delays BETWEEN attempts, so
        // on the second error it believes ~1s has passed. A 30s-socket-timeout
        // server burns far more than that per attempt, and the window silently
        // stretched to minutes of spinner before an error surfaced.
        assertEquals(
            C.TIME_UNSET,
            siloMediaLoadRetryDelayMs(
                responseCode = 503,
                errorCount = 2,
                observedElapsedMs = MEDIA_LOAD_RETRY_WINDOW_MS,
            ),
        )
        // Unmeasured callers keep the previous derived behaviour.
        assertTrue(siloMediaLoadRetryDelayMs(responseCode = 503, errorCount = 2) > 0L)
    }
}
