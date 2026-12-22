package org.siloserver.silo.common.images

import coil3.network.HttpException
import coil3.network.NetworkResponse
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ArtworkRetryPolicyTest {

    private fun status(code: Int) = HttpException(NetworkResponse(code = code))

    @Test
    fun onlyFailuresThatCanPassAreRetried() {
        for (error in listOf(IOException("reset"), SocketTimeoutException(), UnknownHostException()) + listOf(408, 500, 502, 503, 504).map(::status)) {
            assertTrue(ArtworkRetryPolicy.isRetryable(error), "$error")
        }
        // 404 is also what the server answers for an expired artwork signature.
        for (error in listOf(SSLHandshakeException("untrusted"), IllegalStateException("decode")) + listOf(400, 401, 403, 404, 410, 429, 501).map(::status)) {
            assertFalse(ArtworkRetryPolicy.isRetryable(error), "$error")
        }
    }

    @Test
    fun waitsGrowThenStop() {
        assertEquals(listOf(2.seconds, 5.seconds, 15.seconds), (1..3).map(ArtworkRetryPolicy::delayAfter))
        assertNull(ArtworkRetryPolicy.delayAfter(4))
    }
}
