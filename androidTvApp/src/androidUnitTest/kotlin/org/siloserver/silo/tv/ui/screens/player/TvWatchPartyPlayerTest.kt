package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.watchtogether.WatchPartyPlaybackContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvWatchPartyPlayerTest {
    private val room = WatchPartyPlaybackContext(
        roomId = "room-1",
        selectionRevision = 7L,
        contentId = "movie-1",
        fileId = 42,
        libraryId = 3,
        positionSeconds = 120.0,
        paused = true,
    )

    // ---- Room start and restarts ----------------------------------------------

    @Test
    fun `a restart of the prepared revision resumes where the player was, on the same file`() {
        val start = tvRoomStartContext(
            context = room,
            startPositionOverride = null,
            currentSourcePositionSeconds = 845.5,
            preparedRevision = room.selectionRevision,
        )

        assertEquals(845.5, start?.positionSeconds)
        assertEquals(room.fileId, start?.fileId)
        assertEquals(room.selectionRevision, start?.selectionRevision)
    }

    @Test
    fun `a retry position from the previous title never carries into a new revision`() {
        // Retry passes the player's last position, which still belongs to the
        // previous revision until the new session publishes.
        val start = tvRoomStartContext(
            context = room,
            startPositionOverride = 1_800.0,
            currentSourcePositionSeconds = 1_800.0,
            preparedRevision = room.selectionRevision - 1,
        )

        assertEquals(room, start)
    }

    // ---- Speed ---------------------------------------------------------------

    @Test
    fun `only library playback accepts a SiloCast speed change`() {
        assertNull(tvSiloCastPlaybackSpeed(inWatchParty = true, isChannel = false, requested = 1.5))
        assertNull(tvSiloCastPlaybackSpeed(inWatchParty = false, isChannel = true, requested = 2.0))
        assertEquals(1.5, tvSiloCastPlaybackSpeed(inWatchParty = false, isChannel = false, requested = 1.5))
        assertNull(tvSiloCastPlaybackSpeed(inWatchParty = false, isChannel = false, requested = 0.0))
        assertNull(tvSiloCastPlaybackSpeed(inWatchParty = false, isChannel = false, requested = Double.NaN))
    }

    // ---- Buffered positions ------------------------------------------------------

    @Test
    fun `a seekable window reaches any earlier point but not past the buffer`() {
        // A member 3 s ahead of a paused room seeks back in place.
        assertTrue(
            tvRoomPositionBuffered(
                targetPlayerSeconds = 97.0, currentPlayerSeconds = 100.0, bufferedPlayerSeconds = 130.0,
                seekableBehindPlayhead = true,
            ),
        )
        assertTrue(
            tvRoomPositionBuffered(
                targetPlayerSeconds = 0.0, currentPlayerSeconds = 100.0, bufferedPlayerSeconds = 130.0,
                seekableBehindPlayhead = true,
            ),
        )
        assertFalse(
            tvRoomPositionBuffered(
                targetPlayerSeconds = 131.0, currentPlayerSeconds = 100.0, bufferedPlayerSeconds = 130.0,
                seekableBehindPlayhead = true,
            ),
        )
    }
}
