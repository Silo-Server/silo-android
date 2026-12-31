package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class TvPlayerMenuTest {
    private val menus = listOf(TvPlayerMenu.Subtitles, TvPlayerMenu.Playback)

    @Test
    fun aQuickPressCountsEveryButtonOfTheRow() {
        val row = tvTransportButtons(menus, returnsToTitle = false, hasNext = true, hasCorner = true)
        assertEquals(TvTransportTarget.Menu(TvPlayerMenu.Playback), tvTransportNeighbour(row, TvTransportTarget.NextEpisode, by = -1))
        assertEquals(TvTransportTarget.Corner, tvTransportNeighbour(row, TvTransportTarget.NextEpisode, by = 1))
        assertEquals(TvTransportTarget.Corner, tvTransportNeighbour(row, TvTransportTarget.Corner, by = 1))
        assertEquals(TvTransportTarget.PlayPause, tvTransportNeighbour(row, TvTransportTarget.PlayPause, by = -1))
    }

    @Test
    fun aTitleWithOneAudioTrackHasNoAudioButton() {
        assertFalse(TvPlayerMenu.Audio in tvPlayerMenuControls(audioTrackCount = 1, hasSubtitleTracks = true, canFindSubtitles = false))
    }
}
