package org.siloserver.silo.model.notifications

import org.siloserver.silo.network.SiloJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationModelsSerializationTest {

    @Test
    fun `unknown type decodes to a renderable row, never throws`() {
        val payload = """
            {"id":"dlv-2","type":"webhook.auto_disabled","profile_id":"prof-7",
             "reason_flags":{},"created_at":"2026-06-12T09:31:00Z","read_at":null}
        """.trimIndent()

        val row = SiloJson.decodeFromString(NotificationRow.serializer(), payload)

        assertEquals("dlv-2", row.id)
        assertEquals(NotificationType.Unknown, row.type)
        assertEquals("webhook.auto_disabled", row.rawType)
        // absent optionals default cleanly
        assertNull(row.libraryId)
        assertNull(row.seriesId)
        assertEquals("", row.seriesTitle)
        assertTrue(row.reasonFlags.isEmpty())
    }

    @Test
    fun `partial preferences update sends only set fields`() {
        // A null written for an untouched preference would reset it on the server.
        val body = SiloJson.encodeToString(
            NotificationPreferencesUpdate.serializer(),
            NotificationPreferencesUpdate(notifyNextUp = true),
        )
        assertEquals("""{"notify_next_up":true}""", body)
    }
}
