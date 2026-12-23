package org.siloserver.silo.android.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * `URI.path` is already percent-decoded. The parser used to take that decoded
 * value and interpolate it straight back into a route string, so the decoded
 * bytes were re-read as route syntax: an id carrying an encoded `?` became a
 * query argument, and one carrying an encoded `/` truncated.
 *
 * Plain JVM: both sides use java.net encoding precisely so routes stay
 * testable without Robolectric — `android.net.Uri` is stubbed here and would
 * silently yield "item/null".
 */
class ContentDeepLinkEncodingTest {

    @Test
    fun `an id containing an encoded separator cannot inject a route argument`() {
        val route = contentDeepLinkRouteOrNull("silo://item/abc%3FseasonNumber%3D9")

        assertEquals(
            Route.ItemDetail("abc?seasonNumber=9").route,
            route,
            "the whole decoded id must stay one path segment",
        )
        // The literal injection the old code produced.
        assertNotEquals("item/abc?seasonNumber=9", route)
    }

    @Test
    fun malformedQueryEncodingDoesNotCrashPlaybackRouting() {
        assertNull(contentDeepLinkRouteOrNull("silo://play/movie-1?quality=%"))
    }
}
