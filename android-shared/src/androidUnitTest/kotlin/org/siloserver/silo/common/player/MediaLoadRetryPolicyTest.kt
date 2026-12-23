package org.siloserver.silo.common.player

import androidx.media3.common.C
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MediaLoadRetryPolicyTest {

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
    fun `non transient response codes do not retry`() {
        assertEquals(C.TIME_UNSET, siloMediaLoadRetryDelayMs(responseCode = 401, errorCount = 1))
        assertEquals(C.TIME_UNSET, siloMediaLoadRetryDelayMs(responseCode = 403, errorCount = 1))
        assertEquals(C.TIME_UNSET, siloMediaLoadRetryDelayMs(responseCode = 416, errorCount = 1))
        assertEquals(C.TIME_UNSET, siloMediaLoadRetryDelayMs(responseCode = 418, errorCount = 1))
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
