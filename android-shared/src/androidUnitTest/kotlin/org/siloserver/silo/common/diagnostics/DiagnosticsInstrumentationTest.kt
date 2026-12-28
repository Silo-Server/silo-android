package org.siloserver.silo.common.diagnostics

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiagnosticsInstrumentationTest {
    @AfterTest
    fun tearDown() {
        SiloLog.installSink(null)
    }

    @Test
    fun networkEvidenceHasNoQueryBodyOrIdentifier() {
        val lines = mutableListOf<String>()
        SiloLog.installSink { lines += it }

        DiagnosticsNetworkLogger.completed(
            method = "GET",
            rawPath = "/api/v1/items/private-item-id?access_token=secret",
            status = 200,
            durationMs = 42,
        )

        val line = lines.single()
        assertFalse(line.contains("?"))
        assertFalse(line.contains("body", ignoreCase = true))
        assertFalse(line.contains("private-item-id"))
        assertFalse(line.contains("secret"))
        assertTrue(line.contains("duration_ms"))
        assertTrue(line.contains("/api/v1/other"))
    }

    @Test
    fun networkRoutesPreserveOnlyAllowlistedStaticSegments() {
        assertEquals("/api/v1/other", safeDiagnosticsNetworkPath("/api/v1/playback/start?token=secret"))
        assertEquals("/api/v1/playback/route-events", safeDiagnosticsNetworkPath("/api/v1/playback/route-events"))
        assertEquals("/api/v1/playback/{id}/progress", safeDiagnosticsNetworkPath("/api/v1/playback/private-session/progress"))
        assertEquals(
            "/api/v1/other",
            safeDiagnosticsNetworkPath("/api/v1/playback/sessions/private-session/control/ws#fragment"),
        )
        assertEquals("/api/v1/items/{id}", safeDiagnosticsNetworkPath("/api/v1/items/status"))
        // Allowlisted resource, unmatched tail: names the resource so the
        // endpoint is actionable. Unknown resources stay anonymous (below).
        assertEquals("/api/v1/playback/other", safeDiagnosticsNetworkPath("/api/v1/playback/start/status"))
        // The per-item favorite/watchlist probes answer "not a favourite" with a
        // 404, so they are the loudest 4xx the client emits. A template resolves
        // them exactly; without one they were only ever "/api/v1/favorites/other".
        assertEquals("/api/v1/favorites/{id}", safeDiagnosticsNetworkPath("/api/v1/favorites/episode-tvdb-1-1-1"))
        assertEquals("/api/v1/watchlist/{id}", safeDiagnosticsNetworkPath("/api/v1/watchlist/series-tvdb-1"))
        assertEquals("/api/v1/other", safeDiagnosticsNetworkPath("/api/v1/private/private-id"))
        assertEquals("/other", safeDiagnosticsNetworkPath("/not-api/private-id"))
    }

    @Test
    fun pinRequestPathsNameNoRequest() {
        val id = "0b0f6a52-6f0e-4d0c-9d53-2f6f3c1d7a10"
        val paths = listOf("", "/capability", "/lookup", "/verify", "/$id", "/$id/summary", "/$id/verify")
        assertEquals(
            paths.map { "/api/v2/pin-requests" + it.replace(id, "{id}") },
            paths.map { safeDiagnosticsNetworkPath("/api/v2/pin-requests$it") },
        )
    }

    @Test
    fun unknownNavigationRouteCannotBecomeEvidence() {
        val lines = mutableListOf<String>()
        SiloLog.installSink { lines += it }

        DiagnosticsLifecycleLogger.route("private-title/123")

        val line = lines.single()
        assertFalse(line.contains("private-title"))
        assertTrue(line.contains("route:unknown"))
    }

    @Test
    fun scrollContextAllowListsSectionTypesAndBucketsTheOrdinal() {
        assertEquals(
            "content:row_3_4:recently_added",
            homeScrollReason(DiagnosticsHomeScrollRegion.CONTENT, 3, "Recently Added"),
        )
        assertEquals(
            "content:row_17_plus:unknown",
            homeScrollReason(DiagnosticsHomeScrollRegion.CONTENT, 42, "Private Shelf Name"),
        )
    }
}
