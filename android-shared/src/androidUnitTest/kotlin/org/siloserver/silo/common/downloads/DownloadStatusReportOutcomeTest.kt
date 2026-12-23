package org.siloserver.silo.common.downloads

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.network.ApiResult

class DownloadStatusReportOutcomeTest {
    private fun error(code: Int) = ApiResult.Error(code, "", "")

    @Test
    fun `offline and transient answers keep the event for later`() {
        assertEquals(DownloadStatusReportOutcome.RetryLater, downloadStatusReportOutcome(ApiResult.NetworkError(IOException("offline"))))
        // A device clock ahead of the server's makes the event "future" until time catches up.
        for (code in listOf(0, 400, 401, 408, 422, 429, 500, 502, 503)) {
            assertEquals(DownloadStatusReportOutcome.RetryLater, downloadStatusReportOutcome(error(code)), "HTTP $code")
        }
    }

    @Test
    fun `a locked profile keeps its report until PIN verification succeeds`() {
        val locked = ApiResult.Error(403, "profile_verification_required", "Verify the active profile.")
        assertEquals(DownloadStatusReportOutcome.RetryLater, downloadStatusReportOutcome(locked))
        assertEquals(DownloadStatusReportOutcome.Settled, downloadStatusReportOutcome(
            ApiResult.Error(403, "permission_denied", "Downloads are disabled."),
        ))
    }
}
