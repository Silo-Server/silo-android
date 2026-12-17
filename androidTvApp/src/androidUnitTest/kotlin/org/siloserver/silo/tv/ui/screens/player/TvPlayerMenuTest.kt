package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TvPlayerMenuTest {

    @Test
    fun playbackIsTheOnlyMenuWithNothingElseToChange() {
        assertEquals(
            listOf(TvPlayerMenu.Playback),
            tvPlayerMenuControls(audioTrackCount = 1, audioDelayAvailable = false, hasSubtitleTracks = false, canFindSubtitles = false),
        )
    }

    @Test
    fun audioNeedsAnotherTrackOrADelay() {
        assertEquals(
            listOf(TvPlayerMenu.Audio, TvPlayerMenu.Playback),
            tvPlayerMenuControls(audioTrackCount = 2, audioDelayAvailable = false, hasSubtitleTracks = false, canFindSubtitles = false),
        )
        assertEquals(
            listOf(TvPlayerMenu.Audio, TvPlayerMenu.Playback),
            tvPlayerMenuControls(audioTrackCount = 1, audioDelayAvailable = true, hasSubtitleTracks = false, canFindSubtitles = false),
        )
    }

    @Test
    fun subtitlesNeedATrackOrAWayToFindOne() {
        assertEquals(
            listOf(TvPlayerMenu.Subtitles, TvPlayerMenu.Playback),
            tvPlayerMenuControls(audioTrackCount = 0, audioDelayAvailable = false, hasSubtitleTracks = false, canFindSubtitles = true),
        )
        assertEquals(
            listOf(TvPlayerMenu.Audio, TvPlayerMenu.Subtitles, TvPlayerMenu.Playback),
            tvPlayerMenuControls(audioTrackCount = 3, audioDelayAvailable = true, hasSubtitleTracks = true, canFindSubtitles = false),
        )
    }

    @Test
    fun closingAMenuReturnsToItsButton() {
        val menus = listOf(TvPlayerMenu.Audio, TvPlayerMenu.Playback)
        assertEquals(TvTransportTarget.Menu(TvPlayerMenu.Audio), tvTransportTargetAfterMenu(TvPlayerMenu.Audio, menus))
        // A menu whose button left the row while it was open hands focus to the scrubber.
        assertNull(tvTransportTargetAfterMenu(TvPlayerMenu.Subtitles, menus))
        // Info has no button of its own.
        assertNull(tvTransportTargetAfterMenu(TvPlayerMenu.Info, menus))
    }
}
