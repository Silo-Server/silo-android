package org.siloserver.silo.common.player

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.StubPlayer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.model.settings.SeekIntervalPair
import org.siloserver.silo.model.settings.SeekIntervalState
import org.siloserver.silo.model.settings.SeekIntervalSupport
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a headset, the lock screen or a notification may do to a scheduled channel. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class LiveSeekLimitTest {

    private val supported = SeekIntervalState(
        support = SeekIntervalSupport.Supported,
        videoIntervals = SeekIntervalPair(5, 45),
        audiobookIntervals = SeekIntervalPair(15, 60),
    )

    @Test
    fun aLiveTvChannelNeverSeeksPastItsPositionFromAnySessionController() {
        // The channel is 50 s into the file; the player is at 20 s.
        val owner = Any()
        LiveSeekLimit.claim(owner) { 50_000L }
        try {
            val inner = RecordingPlayer()
            val player = SeekIntervalForwardingPlayer(inner) { supported }

            // A scrub on the lock screen or notification, past the live point and behind it.
            player.seekTo(240_000L)
            player.seekTo(35_000L)
            // A headset or Bluetooth skip: 20 s + 45 s would be 65 s.
            player.seekForward()
            // Rewinding is always allowed.
            player.seekBack()

            assertEquals(listOf("seekTo:50000", "seekTo:35000", "seekTo:50000", "seekTo:15000"), inner.seeks)

            // The picture-in-picture skip action talks to the unwrapped player.
            val pip = RecordingPlayer()
            assertEquals(50_000L, LiveSeekLimit.clamp(pip.currentPosition + 45_000L, pip.currentPosition))
        } finally {
            LiveSeekLimit.release(owner)
        }
    }

    @Test
    fun aStreamThatStartsPartWayInIsLimitedInItsOwnTimeAndSoughtInTheTitles() {
        // The stream starts 1000 s into the title. The channel is 50 s into the stream.
        val owner = Any()
        LiveSeekLimit.claim(owner) { 50_000L }
        try {
            val inner = RecordingPlayer(timelineOffsetMs = 1_000_000L)
            SeekIntervalForwardingPlayer(inner) { supported }.seekTo(1_240_000L)
            assertEquals(listOf("seekTo:50000"), inner.seeks)

            val asked = mutableListOf<Double>()
            SeekIntervalForwardingPlayer(inner, videoSeek = { asked += it; true }) { supported }.seekTo(1_240_000L)
            assertEquals(listOf(1_050.0), asked)
        } finally {
            LiveSeekLimit.release(owner)
        }
    }

    @Test
    fun aLiveTvChannelStaysAtNormalSpeedWhateverASessionControllerSends() {
        val inner = RecordingPlayer()
        val player = SeekIntervalForwardingPlayer(inner) { supported }
        val owner = Any()
        LiveSeekLimit.claim(owner) { 50_000L }
        try {
            player.setPlaybackSpeed(2f)
            player.setPlaybackParameters(PlaybackParameters(1.5f))
        } finally {
            LiveSeekLimit.release(owner)
        }
        // Library playback keeps the speed it is sent.
        player.setPlaybackSpeed(2f)

        assertEquals(listOf("speed:1.0", "speed:1.0", "speed:2.0"), inner.seeks)
    }

    @Test
    fun whileTheChannelsPositionIsUnknownNothingMovesForward() {
        val owner = Any()
        LiveSeekLimit.claim(owner) { null }
        try {
            val inner = RecordingPlayer()
            SeekIntervalForwardingPlayer(inner) { supported }.seekTo(90_000L)
            assertEquals(listOf("seekTo:20000"), inner.seeks)
        } finally {
            LiveSeekLimit.release(owner)
        }
    }

    @Test
    fun libraryPlaybackIsNotLimitedAndAnOlderPlayersReleaseKeepsTheNewClaim() {
        val inner = RecordingPlayer()
        SeekIntervalForwardingPlayer(inner) { supported }.seekTo(240_000L)
        assertEquals(listOf("seekTo:240000"), inner.seeks)

        // One player per program: the outgoing one releases after the next has claimed.
        val outgoing = Any()
        val incoming = Any()
        LiveSeekLimit.claim(outgoing) { 10_000L }
        LiveSeekLimit.claim(incoming) { 50_000L }
        LiveSeekLimit.release(outgoing)
        try {
            assertEquals(50_000L, LiveSeekLimit.clamp(240_000L, 0L))
        } finally {
            LiveSeekLimit.release(incoming)
        }
        assertEquals(240_000L, LiveSeekLimit.clamp(240_000L, 0L))
    }

    /** Minimal player at 20 s of a 5 min item that records the seeks it receives. */
    private class RecordingPlayer(timelineOffsetMs: Long = 0L) : ForwardingPlayer(StubPlayer()) {
        private val item = MediaItem.Builder()
            .setMediaMetadata(
                MediaMetadata.Builder().setMediaType(MediaMetadata.MEDIA_TYPE_MOVIE)
                    .setExtras(timelineOffsetExtras(timelineOffsetMs)).build(),
            )
            .build()
        val seeks = mutableListOf<String>()

        override fun getCurrentMediaItem(): MediaItem = item
        override fun isCommandAvailable(command: Int): Boolean = true
        override fun getCurrentPosition(): Long = 20_000L
        override fun getDuration(): Long = 300_000L
        override fun isCurrentMediaItemDynamic(): Boolean = false
        override fun seekTo(positionMs: Long) {
            seeks += "seekTo:$positionMs"
        }
        override fun seekBack() {
            seeks += "seekBack"
        }
        override fun setPlaybackSpeed(speed: Float) {
            seeks += "speed:$speed"
        }
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            seeks += "speed:${playbackParameters.speed}"
        }
        override fun seekForward() {
            seeks += "seekForward"
        }
    }
}
