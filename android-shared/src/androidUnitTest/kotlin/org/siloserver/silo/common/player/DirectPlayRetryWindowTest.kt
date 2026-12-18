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
        uri: Uri = original,
        firstReadMs: Long? = null,
        lastReadMs: Long = atMs,
        bytesBeforeSeek: Long = 0,
    ): Long {
        val dataSpec = DataSpec.Builder().setUri(uri).setPosition(position).build()
        now = firstReadMs ?: lastReadMs
        if (bytesBeforeSeek > 0) {
            source.open(DataSpec(uri))
            readBytes(bytesBeforeSeek)
            source.close()
        }
        source.open(dataSpec)
        val bytesThisOpen = totalBytes - lastTotalBytes - bytesBeforeSeek
        readBytes(bytesThisOpen / 2)
        now = lastReadMs
        readBytes(bytesThisOpen - bytesThisOpen / 2)
        lastTotalBytes = totalBytes
        source.close()
        now = atMs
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
    fun extractorSeekDoesNotAddEarlierReadsToTheCutOffset() {
        assertEquals(1_000L, fail(0, 10_000_000, 2_000_000, 1, bytesBeforeSeek = 1_000_000))
        assertEquals(1_000L, fail(660_000, 11_000_000, 3_000_000, 2, firstReadMs = 10_000))
    }

    @Test
    fun burstsSeparatedByReadTimeoutsExhaustTheOriginalWindow() {
        for (i in 0..2) {
            val burst = i * 31_000L
            fail(
                atMs = burst + 30_000, position = i * 1_000_000L, totalBytes = (i + 1) * 1_000_000L,
                count = 2, firstReadMs = burst, lastReadMs = burst + 10,
            )
        }
        assertEquals(
            C.TIME_UNSET,
            fail(123_000, 3_000_000, 4_000_000, 2, firstReadMs = 93_000, lastReadMs = 93_010),
        )
    }

    @Test
    fun frequentCutsExhaustWindowEvenWhenTheyDeliverData() {
        for (i in 0..8) {
            fail(i * 10_000L, i * 2_000_000L, (i + 1) * 2_000_000L, 2)
        }
        assertEquals(C.TIME_UNSET, fail(90_000, 18_000_000, 20_000_000, 2))
    }

    @Test
    fun fewBytesOrLargeNonProgressiveLoadDoNotRenewWindow() {
        assertEquals(1_000L, fail(0, 0, 2_000_000, 1))
        assertEquals(C.TIME_UNSET, fail(100_000, 2_000_000, 2_004_096, 2, firstReadMs = 5_000))
        policy.onLoadTaskConcluded(1L)
        lastTotalBytes = 0L
        val segment = Uri.parse("https://silo.test/segment.ts")
        assertEquals(1_000L, fail(200_000, 0, 2_000_000, 1, segment))
        assertEquals(C.TIME_UNSET, fail(300_000, 2_000_000, 8_000_000, 2, segment, firstReadMs = 220_000))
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

    @Test
    fun openTimeSslAfterExtractorSeekDoesNotInheritPriorReadBytes() {
        // Read bytes from an initial open (e.g. container header), seek internally,
        // then fail the next open with an open-time SSLException.
        source.open(DataSpec(original))
        readBytes(256 * 1024L)
        source.close()

        val seekSpec = DataSpec.Builder().setUri(original).setPosition(10_000_000L).build()
        source.open(seekSpec)
        source.close()

        val event = LoadEventInfo.Builder(350L, seekSpec, now).setBytesLoaded(256 * 1024L).build()
        assertEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(
                LoadErrorHandlingPolicy.LoadErrorInfo(
                    event,
                    MediaLoadData(C.DATA_TYPE_MEDIA),
                    httpError(SSLException("Unsupported or unrecognized SSL message"), seekSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN),
                    1,
                ),
            ),
        )
        // Even a bare SSLException without HttpDataSourceException TYPE_OPEN uses this open's 0-byte count.
        source.open(seekSpec)
        source.close()
        val bareEvent = LoadEventInfo.Builder(351L, seekSpec, now).setBytesLoaded(256 * 1024L).build()
        assertEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(
                LoadErrorHandlingPolicy.LoadErrorInfo(
                    bareEvent,
                    MediaLoadData(C.DATA_TYPE_MEDIA),
                    SSLException("Unsupported or unrecognized SSL message"),
                    1,
                ),
            ),
        )
    }

    @Test
    fun localMediaUrisNeverRetry() {
        listOf(
            Uri.parse("file:///storage/emulated/0/silo/movie.mkv"),
            Uri.parse("content://org.siloserver.silo.downloads/42"),
        ).forEachIndexed { idx, uri ->
            val event = LoadEventInfo.Builder(400L + idx, DataSpec(uri), now).setBytesLoaded(4_096L).build()
            assertEquals(
                C.TIME_UNSET,
                policy.getRetryDelayMsFor(
                    LoadErrorHandlingPolicy.LoadErrorInfo(event, MediaLoadData(C.DATA_TYPE_MEDIA), EOFException("truncated"), 1),
                ),
                uri.toString(),
            )
        }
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
