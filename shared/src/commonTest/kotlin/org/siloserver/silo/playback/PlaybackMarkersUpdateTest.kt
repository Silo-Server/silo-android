package org.siloserver.silo.playback

import org.siloserver.silo.model.catalog.MarkerSegment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaybackMarkersUpdateTest {
    private fun payload(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun keepsTheFileTheRangesBelongTo() {
        assertEquals(7, decodeMarkersUpdate(payload("""{"file_id":7}""")).fileId)
        assertNull(decodeMarkersUpdate(payload("""{"intro":null}""")).fileId)
        assertNull(decodeMarkersUpdate(payload("""{"file_id":"7"}""")).fileId)
    }

    @Test fun keepsEveryOccurrenceAndDropsMalformedOnes() {
        val m = decodeMarkersUpdate(payload("""{"file_id":7,"credits":{"start":2975.5,"end":3167.4},"marker_segments":[
            {"kind":"credits","start_seconds":2975.5,"end_seconds":3167.4},
            {"kind":"credits","start_seconds":"3189","end_seconds":3300},
            {"kind":"credits","start_seconds":3189,"end_seconds":3300},
            {"kind":"credits","start_seconds":3300}]}"""))
        assertEquals(
            listOf(MarkerSegment("credits", 2975.5, 3167.4), MarkerSegment("credits", 3189.0, 3300.0)),
            m.markerSegments,
        )
    }
}
