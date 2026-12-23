package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubtitleTrackSelectionTest {

    private fun track(index: Int) = PlayerSubtitleInfo(
        index = index,
        language = "en",
        codec = "srt",
        label = "T$index",
        url = "/stream/s/subtitles/$index.vtt",
    )

    @Test
    fun replanSelectionUsesStableServerTrackIndex() {
        val tracks = listOf(track(3), track(7))

        assertEquals(7, selectedServerSubtitleTrackIndex(1, tracks))
        assertEquals(-1, selectedServerSubtitleTrackIndex(-1, tracks))
        assertNull(selectedServerSubtitleTrackIndex(2, tracks))
    }
}
