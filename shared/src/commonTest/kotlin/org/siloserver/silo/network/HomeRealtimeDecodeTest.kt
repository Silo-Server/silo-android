package org.siloserver.silo.network

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class HomeRealtimeDecodeTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    @Test
    fun userStateChangedDecodesPayload() {
        val event = decodeHomeRealtimeFrame(
            json,
            """{"type":"event","channel":"user_state","event":"user_state.changed",""" +
                """"event_id":"e1","timestamp":"2026-07-07T10:00:00Z",""" +
                """"data":{"profile_id":"p1","content_id":"movie-9","change":"progress"}}""",
        )
        val change = assertIs<HomeRealtimeEvent.UserState>(event).change
        assertEquals("p1", change.profileId)
        assertEquals("movie-9", change.contentId)
        assertEquals("progress", change.change)
    }
}
