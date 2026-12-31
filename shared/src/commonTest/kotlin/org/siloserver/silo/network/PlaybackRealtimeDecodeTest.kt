package org.siloserver.silo.network

import kotlin.test.assertFalse
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackRealtimeDecodeTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun decodesSeekCommand() {
        val raw = """{"type":"command","command_id":"c1","session_id":"s1","name":"seek","payload":{"position_seconds":42.5}}"""
        val ev = decodePlaybackFrame(json, raw)
        assertTrue(ev is PlaybackRealtimeEvent.Command)
        ev as PlaybackRealtimeEvent.Command
        assertEquals("seek", ev.name)
        assertEquals("c1", ev.commandId)
        assertEquals("s1", ev.sessionId)
    }

    @Test fun aMissingOrMalformedIssuerDecodesAsNone() {
        val base = """{"type":"command","command_id":"c1","session_id":"s1","name":"stop"""
        listOf("", ",\"issued_by\":\"admin\"", ",\"issued_by\":{\"kind\":7}", ",\"issued_by\":{}").forEach { issuer ->
            val ev = decodePlaybackFrame(json, "$base\"$issuer}") as PlaybackRealtimeEvent.Command
            assertNull(ev.issuedBy, issuer)
        }
    }

    @Test fun onlyAnEndedSessionStopsTheControlSocket() {
        fun ended(code: Int, error: String) = PlaybackRealtimeEvent.Closed(
            controlTicketFailureReason(ApiResult.Error(code, error, "")),
        ).sessionEnded

        assertTrue(ended(410, "playback_session_ended"))
        assertTrue(ended(410, "playback_session_paused_timeout"))
        // The session is alive but not rebuilt yet, or the answer says nothing about it.
        assertFalse(ended(503, "dependency_unavailable"))
        assertFalse(ended(404, "not_found"))
        assertFalse(ended(410, "gone"))
        assertFalse(PlaybackRealtimeEvent.Closed(controlTicketFailureReason(ApiResult.NetworkError(Exception()))).sessionEnded)
    }
}
