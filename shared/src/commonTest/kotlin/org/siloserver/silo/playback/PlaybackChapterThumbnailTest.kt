package org.siloserver.silo.playback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.siloserver.silo.network.PlaybackRealtimeEvent
import org.siloserver.silo.network.decodePlaybackFrame

class PlaybackChapterThumbnailTest {
    private fun decode(json: String) = decodeChapterThumbnail(Json.parseToJsonElement(json).jsonObject)

    @Test
    fun aPictureNamesItsFileAndChapter() {
        assertEquals(
            PlaybackChapterThumbnail(7, 0, "/pictures/1", "hash"),
            decode("""{"file_id":7,"chapter_index":0,"thumbnail_url":"/pictures/1","thumbnail_thumbhash":"hash"}"""),
        )
        assertNull(decode("""{"file_id":7,"chapter_index":0,"thumbnail_url":""}"""))
        assertNull(decode("""{"file_id":7,"thumbnail_url":"/pictures/1"}"""))
    }

    @Test
    fun aPictureTheServerKeepsItselfComesWithTheServersAddress() {
        val frame = """{"type":"event","session_id":"s","name":"chapter_thumbnail_ready",""" +
            """"payload":{"file_id":7,"chapter_index":3,"thumbnail_url":"/pictures/3?sig=a%2Fb"}}"""
        val event = decodePlaybackFrame(Json, frame, "https://silo.example") as PlaybackRealtimeEvent.ServerEvent
        assertEquals("https://silo.example/pictures/3?sig=a%2Fb", decodeChapterThumbnail(event)?.url)
    }
}
