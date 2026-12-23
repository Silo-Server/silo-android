package org.siloserver.silo.model.catalog

import org.siloserver.silo.network.SiloJson
import kotlin.test.Test
import kotlin.test.assertEquals

class CatalogTrackSerializationTest {

    @Test
    fun `VideoTrack decodes a rational or numeric frame rate`() {
        fun frameRate(value: String) =
            SiloJson.decodeFromString<VideoTrack>("""{"codec":"h264","frame_rate":$value}""").frameRate

        assertEquals(29.97002997002997, frameRate("\"30000/1001\""))
        assertEquals(30.0, frameRate("30.0"))
    }
}
