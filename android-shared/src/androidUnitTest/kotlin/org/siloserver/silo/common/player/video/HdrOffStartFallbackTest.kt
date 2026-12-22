package org.siloserver.silo.common.player.video

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.player.VideoSessionStartV3
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class HdrOffStartFallbackTest {
    private val sdr = ClientCodecCapabilities(hdr = false)
    private val hdr = ClientCodecCapabilities(hdr = true)
    private val refusal = VideoSessionStartV3.Terminal("hdr_transcode_unsupported", "No tone mapping", false)

    /** Refuses every start that does not report HDR; returns the outcome and the HDR claim of each request. */
    private suspend fun start(
        capabilities: ClientCodecCapabilities,
        videoMayBeHdr: Boolean = true,
        device: ClientCodecCapabilities = hdr,
    ): Pair<ApiResult<VideoSessionStartV3>, List<Boolean>> {
        val requests = mutableListOf<Boolean>()
        val result = startWithHdrFallback(capabilities, videoMayBeHdr, hdrCapabilities = { device }) {
            requests += it.hdr
            ApiResult.Success(if (it.hdr) VideoSessionStartV3.ServerUpgradeRequired else refusal)
        }
        return result to requests
    }

    @Test
    fun aRefusedHdrVideoIsAskedForOnceMoreInHdr() = runTest {
        val (result, requests) = start(sdr)
        assertEquals(listOf(false, true), requests)
        assertIs<ApiResult.Success<VideoSessionStartV3>>(result)
        assertEquals(VideoSessionStartV3.ServerUpgradeRequired, result.data)
    }

    @Test
    fun aRefusalStandsWhenHdrCannotHelp() = runTest {
        assertEquals(listOf(false), start(sdr, videoMayBeHdr = false).second)
        val (result, requests) = start(sdr, device = sdr)
        assertEquals(listOf(false), requests)
        assertEquals(refusal, (result as ApiResult.Success).data)
    }

    @Test
    fun aRefusalThatHdrCannotChangeIsReturnedAfterOneStart() = runTest {
        for (reason in listOf("stream_limit_reached", "source_unavailable", "source_unreadable")) {
            val refused = ApiResult.Success(VideoSessionStartV3.Terminal(reason, "Refused", false))
            var starts = 0
            val result = startWithHdrFallback(sdr, videoMayBeHdr = true, hdrCapabilities = { hdr }) { starts++; refused }
            assertEquals(1, starts, reason)
            assertEquals<ApiResult<VideoSessionStartV3>>(refused, result)
        }
    }

    @Test
    fun aFailedSecondStartKeepsTheRefusal() = runTest {
        val result = startWithHdrFallback(sdr, videoMayBeHdr = true, hdrCapabilities = { hdr }) {
            if (it.hdr) ApiResult.NetworkError(Exception("offline")) else ApiResult.Success(refusal)
        }
        assertEquals(refusal, (result as ApiResult.Success).data)
    }

    @Test
    fun anAcceptedStartIsNotRepeated() = runTest {
        assertEquals(listOf(true), start(hdr).second)
    }
}
