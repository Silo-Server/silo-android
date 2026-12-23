package org.siloserver.silo.common.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class SidecarSubtitleLoadErrorHandlingPolicyTest {

    @Test
    fun `a deferred retry under a new load task shares the budget until the sidecar starts fresh`() {
        val policy = SidecarSubtitleLoadErrorHandlingPolicy(nowMs = { 0L })
        val timeout = IOException(SocketTimeoutException("timeout"))

        // Media3 declines the retry of a response of unknown length, concludes
        // the task, and restarts the stream from byte zero under a new one.
        assertEquals(1_000L, policy.getRetryDelayMsFor(errorInfo(loadTaskId = 7L, timeout, errorCount = 1)))
        policy.onLoadTaskConcluded(7L)
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(loadTaskId = 8L, timeout, errorCount = 1)))

        // A seek or a new selection starts the load over on purpose.
        policy.startFresh()
        assertEquals(1_000L, policy.getRetryDelayMsFor(errorInfo(loadTaskId = 9L, timeout, errorCount = 1)))
    }

    @Test
    fun `a sidecar load restarts the server's extraction at most twice`() {
        val policy = SidecarSubtitleLoadErrorHandlingPolicy(nowMs = { 0L })
        val cutOff = IOException(ProtocolException("unexpected end of stream"))
        val delays = (1..5).map { policy.getRetryDelayMsFor(errorInfo(loadTaskId = 3L, cutOff, errorCount = it)) }

        assertEquals(listOf(1_000L, 2_000L, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET), delays)
        assertEquals(Int.MAX_VALUE, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))

        val unavailable = HttpDataSource.InvalidResponseCodeException(
            503, "Service Unavailable", null, emptyMap(), DataSpec(Uri.parse(URL)), ByteArray(0),
        )
        val fresh = SidecarSubtitleLoadErrorHandlingPolicy(nowMs = { 0L })
        val restart = (1..5).map { fresh.getRetryDelayMsFor(errorInfo(loadTaskId = 4L, unavailable, errorCount = it)) }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L), restart)
    }

    @Test
    fun `a body cut off by a reset or a closed connection counts against the extraction budget`() {
        // A reset is retryable without end inside the media window, and a
        // chunked body closed between chunks ends in an HTTP EOFException.
        listOf(
            IOException(SocketException("Connection reset")),
            HttpDataSource.HttpDataSourceException(
                EOFException("\n not found: limit=0 content=…"),
                DataSpec(Uri.parse(URL)),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                HttpDataSource.HttpDataSourceException.TYPE_READ,
            ),
            IOException(SSLException("Read error: Connection reset by peer")),
        ).forEach { cutOff ->
            val policy = SidecarSubtitleLoadErrorHandlingPolicy(nowMs = { 0L })
            val delays = (1..4).map { attempt ->
                policy.getRetryDelayMsFor(
                    errorInfo(loadTaskId = 5L, cutOff, errorCount = attempt, bytesLoaded = attempt * 1_000L),
                )
            }
            assertEquals(listOf(1_000L, 2_000L, C.TIME_UNSET, C.TIME_UNSET), delays, cutOff.cause.toString())
        }

        // A mid-read TLS drop before the first cue byte also counts against the extraction budget.
        val readDrop = HttpDataSource.HttpDataSourceException(
            SSLException("Read error: Connection reset by peer"),
            DataSpec(Uri.parse(URL)),
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            HttpDataSource.HttpDataSourceException.TYPE_READ,
        )
        val readPolicy = SidecarSubtitleLoadErrorHandlingPolicy(nowMs = { 0L })
        val readDelays = (1..3).map { attempt ->
            readPolicy.getRetryDelayMsFor(errorInfo(loadTaskId = 6L, readDrop, errorCount = attempt, bytesLoaded = 0L))
        }
        assertEquals(listOf(1_000L, 2_000L, C.TIME_UNSET), readDelays)

        // Post-dispatch HTTP/2 resets and HTTP/1 header-read EOFs (e.g. proxy
        // disconnecting while a slow extraction waits before headers) spend the
        // extraction budget; REFUSED_STREAM and open-time GOAWAY do not.
        listOf(
            HttpDataSource.HttpDataSourceException(
                StreamResetException(ErrorCode.CANCEL),
                DataSpec(Uri.parse(URL)),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            ),
            HttpDataSource.HttpDataSourceException(
                EOFException("\\n not found: limit=0 content=…"),
                DataSpec(Uri.parse(URL)),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            ),
        ).forEachIndexed { idx, postDispatch ->
            val postDispatchPolicy = SidecarSubtitleLoadErrorHandlingPolicy(nowMs = { 0L })
            val postDispatchDelays = (1..3).map { attempt ->
                postDispatchPolicy.getRetryDelayMsFor(
                    errorInfo(loadTaskId = 60L + idx, postDispatch, errorCount = attempt, bytesLoaded = 0L),
                )
            }
            assertEquals(listOf(1_000L, 2_000L, C.TIME_UNSET), postDispatchDelays, postDispatch.cause.toString())
        }

        listOf(
            HttpDataSource.HttpDataSourceException(
                StreamResetException(ErrorCode.REFUSED_STREAM),
                DataSpec(Uri.parse(URL)),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            ),
            HttpDataSource.HttpDataSourceException(
                ConnectionShutdownException(),
                DataSpec(Uri.parse(URL)),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            ),
        ).forEachIndexed { idx, preProcessing ->
            val prePolicy = SidecarSubtitleLoadErrorHandlingPolicy(nowMs = { 0L })
            val preDelays = (1..4).map { attempt ->
                prePolicy.getRetryDelayMsFor(errorInfo(loadTaskId = 62L + idx, preProcessing, errorCount = attempt, bytesLoaded = 0L))
            }
            assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L), preDelays, preProcessing.cause.toString())
        }

        // TLS handshake and peer-verification failures never retry.
        listOf(
            IOException(SSLHandshakeException("untrusted cert")),
            IOException(SSLPeerUnverifiedException("hostname mismatch")),
        ).forEach { fatalTls ->
            val tlsPolicy = SidecarSubtitleLoadErrorHandlingPolicy(nowMs = { 0L })
            assertEquals(
                C.TIME_UNSET,
                tlsPolicy.getRetryDelayMsFor(errorInfo(loadTaskId = 7L, fatalTls, errorCount = 1, bytesLoaded = 1_000L)),
                fatalTls.cause.toString(),
            )
        }

        // Reset before any byte arrived: no extraction is known to have started.
        val beforeBody = SidecarSubtitleRetryBudget().record(IOException(SocketException("Connection reset")))
        assertEquals(0, beforeBody.extractions)
    }

    private fun errorInfo(loadTaskId: Long, error: IOException, errorCount: Int, bytesLoaded: Long = 0L) =
        LoadErrorHandlingPolicy.LoadErrorInfo(
            LoadEventInfo(
                loadTaskId,
                DataSpec(Uri.parse(URL)),
                Uri.parse(URL),
                emptyMap(),
                /* elapsedRealtimeMs= */ 0L,
                /* loadDurationMs= */ 0L,
                bytesLoaded,
            ),
            MediaLoadData(C.DATA_TYPE_MEDIA),
            error,
            errorCount,
        )

    private companion object {
        const val URL = "https://silo.example/api/v2/stream/session/subtitles/3.vtt"
    }
}
