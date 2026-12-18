package org.siloserver.silo.network.apiv2

import kotlinx.serialization.json.jsonObject
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.model.catalog.MarkerSegment
import org.siloserver.silo.model.catalog.TimeRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WatchDetailMarkerV2Test {
    @Test fun selectedFileRangesSurviveWatchProjection() {
        val body = SiloJson.parseToJsonElement("""{
            "content_id":"m1","type":"movie","title":"Film",
            "recap":{"start_seconds":10,"end_seconds":20},
            "versions":[{"file_id":"1","duration_seconds":100,"recap":{"start_seconds":10,"end_seconds":20}},
                {"file_id":"2","duration_seconds":100,"intro":{"start_seconds":1,"end_seconds":9},"recap":{"start_seconds":30,"end_seconds":40},"credits":{"start_seconds":50,"end_seconds":60},"preview":{"start_seconds":70,"end_seconds":80}}]
        }""").jsonObject
        val detail = decodeWatchDetail(body, "m1")
        val selected = detail.versions.last()
        assertEquals(TimeRange(10.0, 20.0), detail.recap)
        assertEquals(TimeRange(1.0, 9.0), selected.intro)
        assertEquals(TimeRange(30.0, 40.0), selected.recap)
        assertEquals(TimeRange(50.0, 60.0), selected.credits)
        assertEquals(TimeRange(70.0, 80.0), selected.preview)
    }

    @Test fun selectedFileClearDoesNotAdoptOtherVersionRange() {
        val body = SiloJson.parseToJsonElement("""{"content_id":"m1","type":"movie","title":"Film",
            "recap":{"start_seconds":10,"end_seconds":20},
            "versions":[{"file_id":"2","duration_seconds":100,"marker_segments":[]}]}""").jsonObject
        val selected = decodeWatchDetail(body, "m1").versions.single()
        assertNull(selected.intro)
        assertNull(selected.recap)
        assertNull(selected.credits)
        assertNull(selected.preview)
    }

    @Test fun eachVersionKeepsEveryMarkerOccurrence() {
        val body = SiloJson.parseToJsonElement("""{"content_id":"e1","type":"episode","title":"Episode",
            "credits":{"start_seconds":2975.5,"end_seconds":3167.4},
            "versions":[{"file_id":"2","duration_seconds":3300,"credits":{"start_seconds":2975.5,"end_seconds":3167.4},
                "marker_segments":[{"kind":"credits","start_seconds":2975.5,"end_seconds":3167.4},
                    {"kind":"credits","start_seconds":3189,"end_seconds":3300}]},
                {"file_id":"3","duration_seconds":3300}]}""").jsonObject
        val detail = decodeWatchDetail(body, "e1")
        assertEquals(
            listOf(MarkerSegment("credits", 2975.5, 3167.4), MarkerSegment("credits", 3189.0, 3300.0)),
            detail.versions.first().markerSegments,
        )
        assertNull(detail.versions.last().markerSegments)
    }

    @Test fun watchPlaybackVariantsDecodeWatchFileVersionDurationSeconds() {
        val body = SiloJson.parseToJsonElement("""{
            "content_id":"m1","type":"movie","title":"Film",
            "versions":[
                {"file_id":"10","duration_seconds":7200,"edition_key":"theatrical","edition_raw":"Theatrical"},
                {"file_id":"20","duration_seconds":8400,"edition_key":"extended","edition_raw":"Extended"}
            ],
            "playback_variants":[
                {
                    "variant_id":"theatrical||","edition_key":"theatrical","edition_raw":"Theatrical",
                    "part_count":1,"default_file_id":"10",
                    "parts":[{"part_index":1,"default_file_id":"10","versions":[
                        {"file_id":"10","duration_seconds":7200,"edition_key":"theatrical","edition_raw":"Theatrical"}
                    ]}]
                }
            ]
        }""").jsonObject
        val detail = decodeWatchDetail(body, "m1")
        assertEquals(1, detail.playbackVariants.size)
        assertEquals(10, detail.playbackVariants.first().defaultFileId)
        assertEquals(7200.0, detail.playbackVariants.first().parts.first().versions.first().duration)
    }
}
