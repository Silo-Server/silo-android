package org.siloserver.silo.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class NotificationRealtimeDecoderTest {
    @Test
    fun `decodes notification_created event into Created with one row`() {
        val frame = """
            {"type":"event","channel":"notifications","event":"notification.created",
             "event_id":"e1","timestamp":"2026-06-12T09:05:00Z",
             "data":{"id":"c1","type":"episode.available","profile_id":"p",
               "reason_flags":{"favorite":true},
               "created_at":"2026-06-12T09:05:00Z","read_at":null}}
        """.trimIndent()
        val event = decodeRealtimeFrame(SiloJson, frame)
        val created = assertIs<NotificationRealtimeEvent.Created>(event)
        assertEquals("c1", created.row.id)
    }
}
