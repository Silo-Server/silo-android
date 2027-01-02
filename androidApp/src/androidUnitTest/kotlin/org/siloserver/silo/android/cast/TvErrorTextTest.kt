package org.siloserver.silo.android.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.common.R as CommonR

class TvErrorTextTest {
    @Test fun aMessageWithAnAddressReadsAsANetworkError() {
        for (message in listOf(
            "Failed to connect to /10.0.2.2:18642",
            "failed to connect to nas.local/192.168.1.20 (port 443) from /192.168.1.31 (port 40112) after 10000ms",
            "failed to connect to /fe80::1 (port 8096)",
            "Failed to connect to /2001:db8:0:0:0:0:0:1",
            "Connect timeout has expired [url=https://silo.example.test/api/v2/system, connect_timeout=unknown ms]",
            "unexpected end of stream on nas:8096",
            "Unable to resolve host \"silo.example.test\": No address associated with hostname",
            "CLEARTEXT communication to silo.example.test not permitted by network security policy",
            "Hostname silo.example.test not verified:",
            "This TV can't reach 192.168.1.20.",
            "This TV can't reach media.example.test.",
            "Network error: Unable to resolve host \"silo.example.test\"",
        )) assertEquals(SiloCastText.Res(CommonR.string.catalog_error_network), tvErrorText(message, isRoku = false, serverUrl = URL), message)
    }

    @Test fun textWrittenForPeopleIsKept() {
        for (message in listOf(
            "This TV can't reach Home.",
            "This TV can't reach Silo 2.0.",
            "Remote playback handoff was denied.",
            "The TV switched to another profile. Try again.",
            "Too many requests. Try again at 10:30:00.",
            "Server returned HTTP 503.",
            "x".repeat(200_000),
        )) assertEquals(SiloCastText.Verbatim(message), tvErrorText(message, isRoku = false, serverUrl = URL))
    }

    @Test fun aHostWithNoDotOnlyCountsWhereTheTvNamesTheServer() {
        fun shown(message: String) = tvErrorText(message, isRoku = false, serverUrl = "http://tv")
        assertEquals(SiloCastText.Res(CommonR.string.catalog_error_network), shown("This TV can't reach tv."))
        assertEquals(SiloCastText.Verbatim("This TV can't reach Home."), shown("This TV can't reach Home."))
    }

    @Test fun aRokuNamesItsOwnServer() {
        val message = "This Roku plays from 192.168.1.20:8096."
        assertEquals(SiloCastText.Verbatim(message), tvErrorText(message, isRoku = true, serverUrl = URL))
    }

    private companion object {
        const val URL = "https://media.example.test"
    }
}
