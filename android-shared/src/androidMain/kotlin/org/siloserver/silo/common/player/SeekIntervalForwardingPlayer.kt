package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.model.settings.SeekDirection
import org.siloserver.silo.model.settings.SeekIntervalPair
import org.siloserver.silo.model.settings.SeekIntervalState
import java.util.IdentityHashMap

/**
 * Relative-seek intervals of the shared ExoPlayer (SiloPlayerFactory's builder
 * increments) and of the PiP skip actions before the revision-9 profile
 * setting. Kept for older servers and until discovery answers.
 */
val LEGACY_PLAYER_SEEK_INTERVALS = SeekIntervalPair(backSeconds = 10, forwardSeconds = 30)

/**
 * Session-facing wrapper that makes relative seeks from the lock screen,
 * notification, headset and Bluetooth buttons (`seekBack`/`seekForward`)
 * follow the profile-wide seek intervals without rebuilding the player.
 *
 * ExoPlayer's own increments are fixed at build time, so they stay as the
 * pre-revision-9 behavior when [intervals] answers null.
 *
 * Positions and durations are the title's, not the stream's: a server remux
 * starts part way in and its player counts from there, and a book can be in
 * several files. Seeks on a book go to [audiobookSeekTo], and video skips and seeks
 * go to [videoSkip] and [videoSeek] first (see [VideoSeekRouter]); without a
 * handler they stay within the playing stream.
 *
 * On an audiobook item with profile intervals, [audiobookSeek] gets the seek
 * first so it can cross part files (see [AudiobookSeekRouter]). Without them
 * the built-in increments go to [audiobookSkip], which can too.
 * Previous and Next skip too.
 */
@UnstableApi
class SeekIntervalForwardingPlayer(
    player: Player,
    private val audiobookSeek: (SeekDirection) -> Boolean = { false },
    private val audiobookSkip: (deltaSeconds: Double) -> Boolean = { false },
    private val audiobookSeekTo: (bookSeconds: Double) -> Boolean = { false },
    private val videoSeek: (titleSeconds: Double) -> Boolean = { false },
    private val videoSkip: (deltaSeconds: Double) -> Boolean = { false },
    private val intervals: () -> SeekIntervalState,
) : ForwardingPlayer(player) {

    private fun mediaType(): Int? = currentMediaItem?.mediaMetadata?.mediaType

    private fun activePair(): SeekIntervalPair? = resolve(intervals(), mediaType())

    private fun offsetMs(): Long = currentMediaItem?.timelineOffsetMs ?: 0L

    override fun getCurrentPosition(): Long = super.getCurrentPosition() + offsetMs()

    override fun getContentPosition(): Long = super.getContentPosition() + offsetMs()

    override fun getBufferedPosition(): Long = super.getBufferedPosition() + offsetMs()

    override fun getContentBufferedPosition(): Long = super.getContentBufferedPosition() + offsetMs()

    override fun getDuration(): Long = titleDuration(super.getDuration())

    override fun getContentDuration(): Long = titleDuration(super.getContentDuration())

    /**
     * The title's own length. Without one, a stream the server is still writing
     * only knows how much there is so far, so its length stays unknown.
     */
    private fun titleDuration(streamDurationMs: Long): Long =
        currentMediaItem?.mediaMetadata?.durationMs?.takeIf { it > 0L }
            ?: if (streamDurationMs == C.TIME_UNSET || isCurrentMediaItemDynamic) {
                C.TIME_UNSET
            } else {
                streamDurationMs + offsetMs()
            }

    /**
     * Media3 calls a playlist the server is still writing live, and the system
     * then shows no time and no seek bar for it. Silo only plays whole titles.
     */
    override fun isCurrentMediaItemLive(): Boolean = false

    override fun seekTo(positionMs: Long) {
        // A Live TV channel never plays past its own position, whichever
        // controller asks. [LiveSeekLimit] counts in the stream's time.
        val streamMs = LiveSeekLimit.clamp(positionMs - offsetMs(), super.getCurrentPosition())
        val seconds = (streamMs + offsetMs()).coerceAtLeast(0L) / 1000.0
        if (if (routesToAudiobook()) audiobookSeekTo(seconds) else videoSeek(seconds)) return
        super.seekTo(streamMs.coerceAtLeast(0L))
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        // One item is ever queued. C.TIME_UNSET asks for its default position.
        if (mediaItemIndex == currentMediaItemIndex && positionMs != C.TIME_UNSET) {
            seekTo(positionMs)
        } else {
            super.seekTo(mediaItemIndex, positionMs)
        }
    }

    /** The wrapped player would go to the start of its stream, not of the title. */
    override fun seekToPrevious() {
        if (routesToAudiobook()) {
            seekBack()
        } else if (!isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) {
            super.seekToPrevious()
        } else {
            seekTo(0L)
        }
    }

    /** One video is ever queued. On a growing stream the wrapped player would jump to its live edge. */
    override fun seekToNext() {
        if (routesToAudiobook()) seekForward()
    }

    /**
     * Media3 calls this before Play when the stream has ended, to start it over.
     * A book that stopped at the end of a file has more to play, so it goes on.
     */
    override fun seekToDefaultPosition() {
        val isBookLeft = routesToAudiobook() && duration - currentPosition > PART_END_MARGIN_MS
        if (playbackState != Player.STATE_ENDED || !isBookLeft) super.seekToDefaultPosition()
    }

    override fun getSeekBackIncrement(): Long = activePair()?.backMs ?: super.getSeekBackIncrement()

    override fun getSeekForwardIncrement(): Long =
        activePair()?.forwardMs ?: super.getSeekForwardIncrement()

    // A Live TV channel never plays faster than its own position: a session controller may send a speed
    // (COMMAND_SET_SPEED_AND_PITCH), and anything above 1x would run a channel
    // past its own position.
    override fun setPlaybackSpeed(speed: Float) =
        super.setPlaybackSpeed(if (LiveSeekLimit.isActive) 1f else speed)

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) =
        super.setPlaybackParameters(
            if (LiveSeekLimit.isActive) PlaybackParameters.DEFAULT else playbackParameters,
        )

    override fun seekBack() {
        if (routesToAudiobook() && activePair() != null && audiobookSeek(SeekDirection.Back)) return
        if (!isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return
        if (skipByRouter(-seekBackIncrement / 1000.0)) return
        seekTo(clampedTarget(currentPosition, -seekBackIncrement, duration))
    }

    override fun seekForward() {
        if (routesToAudiobook() && activePair() != null && audiobookSeek(SeekDirection.Forward)) return
        if (!isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return
        if (skipByRouter(seekForwardIncrement / 1000.0)) return
        seekTo(clampedTarget(currentPosition, seekForwardIncrement, duration))
    }

    private fun skipByRouter(deltaSeconds: Double): Boolean =
        if (routesToAudiobook()) audiobookSkip(deltaSeconds) else videoSkip(deltaSeconds)

    private fun routesToAudiobook(): Boolean = mediaType() == MediaMetadata.MEDIA_TYPE_AUDIO_BOOK

    // A book is one queued item, so Previous would restart its file and Next
    // would do nothing. Headset, car and remote keys skip instead.

    override fun getAvailableCommands(): Player.Commands {
        val commands = super.getAvailableCommands()
        if (!routesToAudiobook()) return commands
        return commands.buildUpon()
            .addIf(Player.COMMAND_SEEK_TO_NEXT, commands.contains(Player.COMMAND_SEEK_FORWARD))
            .build()
    }

    override fun isCommandAvailable(command: Int): Boolean =
        super.isCommandAvailable(
            if (command == Player.COMMAND_SEEK_TO_NEXT && routesToAudiobook()) Player.COMMAND_SEEK_FORWARD else command,
        )

    // ForwardingPlayer passes the wrapped player's own commands on when they
    // change, and the session hands them to connected controllers as they are.
    private val ownCommands = IdentityHashMap<Player.Listener, OwnCommands>()

    override fun addListener(listener: Player.Listener) {
        super.addListener(listener)
        super.addListener(ownCommands.getOrPut(listener) { OwnCommands(listener) })
    }

    override fun removeListener(listener: Player.Listener) {
        super.removeListener(listener)
        ownCommands.remove(listener)?.let { super.removeListener(it) }
    }

    /** Tells [listener] this player's commands wherever they differ from what it was last told. */
    private inner class OwnCommands(private val listener: Player.Listener) : Player.Listener {
        private var told = availableCommands

        override fun onAvailableCommandsChanged(commands: Player.Commands) {
            told = commands
            tell()
        }

        // A book can follow a video without the wrapped player's commands changing.
        override fun onEvents(player: Player, events: Player.Events) = tell()

        private fun tell() {
            val own = availableCommands
            if (own == told) return
            told = own
            listener.onAvailableCommandsChanged(own)
        }
    }

    override fun seekToPreviousMediaItem() =
        if (routesToAudiobook()) seekBack() else super.seekToPreviousMediaItem()

    override fun seekToNextMediaItem() =
        if (routesToAudiobook()) seekForward() else super.seekToNextMediaItem()

    companion object {
        /** The end of the last file can be this far from the end of the book. */
        private const val PART_END_MARGIN_MS = 1_000L

        /**
         * The pair a session seek uses, or null to keep the wrapped player's
         * built-in increments (server without the revision-9 keys, or no
         * answer yet). Audiobook items are tagged
         * [MediaMetadata.MEDIA_TYPE_AUDIO_BOOK]; everything else is video.
         */
        fun resolve(state: SeekIntervalState, mediaType: Int?): SeekIntervalPair? {
            if (!state.isSupported) return null
            return if (mediaType == MediaMetadata.MEDIA_TYPE_AUDIO_BOOK) {
                state.audiobookIntervals
            } else {
                state.videoIntervals
            }
        }

        /** [position] moved by [deltaMs], kept inside `0..duration` when known. */
        fun clampedTarget(position: Long, deltaMs: Long, duration: Long): Long {
            var target = position + deltaMs
            if (duration != C.TIME_UNSET && duration > 0) target = target.coerceAtMost(duration)
            return target.coerceAtLeast(0L)
        }
    }
}
