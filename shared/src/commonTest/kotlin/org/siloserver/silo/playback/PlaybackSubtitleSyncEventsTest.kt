package org.siloserver.silo.playback

import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackSubtitleSyncEventsTest {
    @Test
    fun aStoredKeyFindsARowFromAServerThatPublishesNoKey() {
        val row = PlayerSubtitleInfo(index = 3, source = "downloaded", url = "/stream/s/subtitles/3.vtt?downloaded_subtitle_id=9")
        assertTrue(listOf(row).includesSyncKey("stored-9"))
        assertFalse(listOf(row).includesSyncKey("stored-90"))
        // A row with a key is matched by its key only.
        assertFalse(listOf(row.copy(syncKey = "stored-10")).includesSyncKey("stored-9"))
    }
}
