package org.siloserver.silo.common.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.PlaceholderDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLProtocolException
import kotlin.test.Test
import kotlin.test.assertEquals
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class DirectPlayRetryWindowTest {
    private val original = Uri.parse("https://silo.test/original")
    private var now = 0L
    private val policy = SiloMediaLoadErrorHandlingPolicy({ it == original }, { now })

    private val source = policy.trackDirectPlayReads(DataSource.Factory {
        object : DataSource by PlaceholderDataSource.INSTANCE {
            override fun open(dataSpec: DataSpec): Long = C.LENGTH_UNSET.toLong()
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = length
        }
    }).createDataSource()

    private var lastTotalBytes = 0L
    private val buffer = ByteArray(64 * 1024)

    private fun readBytes(bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            remaining -= source.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
        }
    }

    private fun fail(
        atMs: Long,
        position: Long,
        totalBytes: Long,
        count: Int,
        firstReadMs: Long = atMs,
    ): Long {
        val dataSpec = DataSpec.Builder().setUri(original).setPosition(position).build()
        now = firstReadMs
        source.open(dataSpec)
        val bytesThisOpen = totalBytes - lastTotalBytes
        readBytes(bytesThisOpen / 2)
        now = atMs
        readBytes(bytesThisOpen - bytesThisOpen / 2)
        lastTotalBytes = totalBytes
        source.close()
        val event = LoadEventInfo.Builder(1L, dataSpec, now).setBytesLoaded(totalBytes).build()
        return policy.getRetryDelayMsFor(
            LoadErrorHandlingPolicy.LoadErrorInfo(event, MediaLoadData(C.DATA_TYPE_MEDIA), SocketTimeoutException(), count),
        )
    }

    @Test
    fun laterOutageGetsFreshWindowAfterSustainedProgress() {
        assertEquals(1_000L, fail(0, 0, 1_000_000, 1))
        assertEquals(1_000L, fail(660_000, 1_000_000, 1_001_000_000, 2, firstReadMs = 1_000))
        assertEquals(2_000L, fail(690_000, 1_001_000_000, 1_001_000_000, 3))
        assertEquals(C.TIME_UNSET, fail(750_000, 1_001_000_000, 1_001_000_000, 4))
    }

    @Test
    fun rereadingSameBytesAfterFailedReopenDoesNotRenewWindow() {
        assertEquals(1_000L, fail(0, 0, 2_000_000, 1))
        assertEquals(2_000L, fail(60_000, 0, 2_000_000, 2))
        assertEquals(C.TIME_UNSET, fail(100_000, 0, 4_000_000, 3, firstReadMs = 61_000))
    }

    @Test
    fun frequentCutsExhaustWindowEvenWhenTheyDeliverData() {
        for (i in 0..8) {
            fail(i * 10_000L, i * 2_000_000L, (i + 1) * 2_000_000L, 2)
        }
        assertEquals(C.TIME_UNSET, fail(90_000, 18_000_000, 20_000_000, 2))
    }

    @Test
    fun hlsAndDirectPlayRetryProxyReloadTransportDropsWithinWindow() {
        val segment = Uri.parse("https://silo.test/hls/seg_001.m4s")
        val segmentSpec = DataSpec(segment)
        val reloadErrors: List<Pair<String, IOException>> = listOf(
            "hls stream reset" to httpError(StreamResetException(ErrorCode.CANCEL), segmentSpec, HttpDataSource.HttpDataSourceException.TYPE_READ),
            "hls connection shutdown" to httpError(ConnectionShutdownException(), segmentSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN),
            "hls http eof at zero bytes" to httpError(EOFException("unexpected EOF"), segmentSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN),
            "hls http eof mid-body" to httpError(EOFException("unexpected EOF"), segmentSpec, HttpDataSource.HttpDataSourceException.TYPE_READ),
            "hls mid-body ssl drop" to httpError(SSLException("Read error: Connection reset by peer"), segmentSpec, HttpDataSource.HttpDataSourceException.TYPE_READ),
            "hls mid-body ssl protocol drop" to httpError(SSLProtocolException("Read error: UNEXPECTED_EOF"), segmentSpec, HttpDataSource.HttpDataSourceException.TYPE_READ),
        )
        reloadErrors.forEachIndexed { idx, (label, error) ->
            val taskId = 100L + idx
            val event = LoadEventInfo.Builder(taskId, segmentSpec, now).setBytesLoaded(0L).build()
            assertEquals(
                1_000L,
                policy.getRetryDelayMsFor(
                    LoadErrorHandlingPolicy.LoadErrorInfo(event, MediaLoadData(C.DATA_TYPE_MEDIA), error, 1),
                ),
                label,
            )
            policy.onLoadTaskConcluded(taskId)
        }

        // Open-time bare SSLException, SSLProtocolException, and handshake errors stay fatal on both HLS and direct play.
        listOf(
            httpError(SSLException("Unsupported or unrecognized SSL message"), segmentSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN),
            httpError(SSLProtocolException("WRONG_VERSION_NUMBER"), segmentSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN),
            httpError(SSLHandshakeException("cert untrusted"), DataSpec(original), HttpDataSource.HttpDataSourceException.TYPE_OPEN),
        ).forEachIndexed { idx, error ->
            val taskId = 200L + idx
            val event = LoadEventInfo.Builder(taskId, error.dataSpec, now).setBytesLoaded(0L).build()
            assertEquals(
                C.TIME_UNSET,
                policy.getRetryDelayMsFor(
                    LoadErrorHandlingPolicy.LoadErrorInfo(event, MediaLoadData(C.DATA_TYPE_MEDIA), error, 1),
                ),
            )
        }

        // A bare extractor EOFException after a complete HLS response (no HttpDataSourceException) stays fatal.
        val truncatedSegmentEvent = LoadEventInfo.Builder(250L, segmentSpec, now).setBytesLoaded(65_536L).build()
        assertEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(
                LoadErrorHandlingPolicy.LoadErrorInfo(truncatedSegmentEvent, MediaLoadData(C.DATA_TYPE_MEDIA), EOFException("truncated container"), 1),
            ),
        )

        // Mid-body SSLException on progressive direct play retries and respects recovery windows.
        val directSpec = DataSpec.Builder().setUri(original).setPosition(1_000_000L).build()
        val directSslRead = httpError(
            SSLException("Read error: Connection reset by peer"),
            directSpec,
            HttpDataSource.HttpDataSourceException.TYPE_READ,
        )
        val directEvent = LoadEventInfo.Builder(300L, directSpec, now).setBytesLoaded(2_000_000L).build()
        assertEquals(
            1_000L,
            policy.getRetryDelayMsFor(
                LoadErrorHandlingPolicy.LoadErrorInfo(directEvent, MediaLoadData(C.DATA_TYPE_MEDIA), directSslRead, 1),
            ),
        )
    }

    private fun httpError(
        cause: IOException,
        dataSpec: DataSpec,
        type: Int,
    ): HttpDataSource.HttpDataSourceException = HttpDataSource.HttpDataSourceException(
        cause,
        dataSpec,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        type,
    )
}
