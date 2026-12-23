package org.siloserver.silo.network

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RoomFrameDecoderTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
        coerceInputValues = true
    }

    @Test
    fun `transport_command with an unreadable execute_at is reported as malformed`() {
        // Running it at once would skip the room's schedule; reconciling is safe.
        val raw = """{"type":"transport_command","command":{"command_id":"cmd-1","action":"seek",
            "position_seconds":42.0,"execute_at":"soon","playback_state":"playing"}}"""
        val valid = raw.replace("\"soon\"", "\"2026-06-12T09:30:00Z\"")
        assertIs<RoomRealtimeEvent.TransportCommandEvent>(decodeRoomFrame(json, valid))
        // An unknown action would be treated as advancing playback, and play and
        // seek decide whether to run or hold from playback_state.
        for (bad in listOf(raw, valid.replace("\"seek\"", "\"rewind\""), valid.replace(""","playback_state":"playing"""", ""))) {
            assertEquals(RoomRealtimeEvent.Malformed("transport_command"), decodeRoomFrame(json, bad), bad)
        }
    }
}
