package org.siloserver.silo.common.player.video

import androidx.annotation.StringRes
import org.siloserver.silo.common.R
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.PlaybackVariant
import org.siloserver.silo.playback.areOnly4K
import org.siloserver.silo.playback.selectChannelVersion

/**
 * Live TV channel playback: the program's file, and where the channel is in it.
 *
 * A channel start picks its version as a library play does, among those that
 * fill the slot, and the server may play another one that the device can play.
 * It starts at the channel's position when the start request is built, with
 * client-owned progress and `origin: "tv"`, so it never writes a resume
 * point, history or watched state. It never plays a downloaded copy.
 *
 * One of these belongs to one play. The next try picks its version again.
 */
class ChannelPlaybackContext(
    /** The file the schedule was built from, which fixes how long the slot is. */
    val fileId: Int,
    /** False while rooms play the channel together: then it stays at live. */
    val maySeek: () -> Boolean = { true },
    /** Seconds into [fileId] where the channel is now. */
    private val scheduledPositionSeconds: () -> Double,
) {
    private class Playing(val fileId: Int, val lengthSeconds: Double, val aheadSeconds: Double)

    // Written by the start and by a replan, read by the player's clock and seeks.
    @Volatile
    private var versions: List<FileVersion> = emptyList()

    @Volatile
    private var playing: Playing? = null

    @Volatile
    private var onlyScheduled = false

    /** Seconds into the version that plays where the channel is now; also the furthest any seek may go. */
    fun livePositionSeconds(): Double = (scheduledPositionSeconds() + aheadSeconds).coerceAtLeast(0.0)

    /** [positionSeconds] of the version that plays, as the same moment of the scheduled file. */
    fun onSchedule(positionSeconds: Double): Double = positionSeconds - aheadSeconds

    /** The way back from [onSchedule], in the version that plays by now. */
    fun offSchedule(positionSeconds: Double): Double = positionSeconds + aheadSeconds

    private val aheadSeconds: Double get() = playing?.aheadSeconds ?: 0.0

    fun version(fileId: Int): FileVersion? = versions.firstOrNull { it.fileId == fileId }

    /** The version to start; a renewal stays on the one that plays. Null when the title no longer lists [fileId]. */
    fun choose(versions: List<FileVersion>, variants: List<PlaybackVariant>, preferredQuality: String?): FileVersion? {
        this.versions = versions
        val scheduled = version(fileId) ?: return null
        val chosen = when {
            onlyScheduled -> scheduled
            else -> playing?.let { version(it.fileId) } ?: selectChannelVersion(fileId, versions, variants, preferredQuality)
        }
        return chosen?.also { play(it.fileId) }
    }

    /** The version picked in place of the scheduled file is gone from disk. False when it was that file itself. */
    fun fallBackToSchedule(): Boolean {
        if (onlyScheduled || playing?.fileId == fileId) return false
        onlyScheduled = true
        playing = null
        return true
    }

    /** [positionSeconds] of the version that plays now, as the same moment of [fileId]. */
    internal fun positionIn(fileId: Int, positionSeconds: Double): Double =
        (positionSeconds + placed(fileId).aheadSeconds - aheadSeconds).coerceAtLeast(0.0)

    /** [fileId] plays now. */
    fun play(fileId: Int) {
        playing = placed(fileId)
    }

    /**
     * Every version ends with the slot, as the server starts them, so one of another length is at another
     * position. A shorter one that isn't due yet starts at once, and stays that far ahead.
     */
    private fun placed(fileId: Int): Playing {
        val now = playing
        if (now?.fileId == fileId) return now
        val from = now?.lengthSeconds ?: version(this.fileId)?.duration ?: 0.0
        val to = version(fileId)?.duration ?: 0.0
        val longer = if (from > 0 && to > 0) to - from else 0.0
        return Playing(fileId, to, maxOf(aheadSeconds + longer, -scheduledPositionSeconds()))
    }
}

/** Where to go on when a replan changes the version on a channel; [positionSeconds] itself in library playback. */
fun ChannelPlaybackContext?.placeIn(fileId: Int, positionSeconds: Double): Double =
    this?.positionIn(fileId, positionSeconds) ?: positionSeconds

/** Why the server refused a channel's program, where the channel can say it better than the shared message does. */
@StringRes
fun channelRefusalMessageRes(channel: ChannelPlaybackContext?, terminalReason: String?, versions: List<FileVersion>): Int? =
    R.string.tv_player_startFailed_only4K.takeIf {
        channel != null && terminalReason == "no_alternate_version" && versions.areOnly4K()
    }

/**
 * Whether a play may change anything in the library: a resume point, watched
 * state, a remembered audio or subtitle track, a series choice, a downloaded
 * or generated subtitle. Watching a channel changes nothing there, so every
 * such write in both player view models asks this one rule.
 */
fun playbackWritesLibraryState(channel: ChannelPlaybackContext?): Boolean = channel == null

/**
 * Whether a channel start that failed may work if tried again in a moment.
 * A server error, an unreachable server, a `503` while the library's storage
 * is away, and a refusal the server marks retryable all may, and are tried
 * again on the channel's start ladder. Any other refusal fails the same way
 * until the schedule moves on, as does a title with no playable version.
 */
fun channelStartFailureIsTransient(
    terminalReason: String?,
    retryable: Boolean,
    diagnosticsCode: PlaybackDiagnosticsCode?,
): Boolean =
    (terminalReason.isNullOrBlank() || retryable) && diagnosticsCode != PlaybackDiagnosticsCode.NO_VERSIONS

/** What a channel's player stopping means to the channel. */
enum class ChannelStop {
    /** The file played to its end: the schedule decides what follows. */
    Ended,

    /** The stream ended short of its file: a failed play, tried again from the live point. */
    Broke,

    /** Not a stop of a play that was showing (it never started, or already reported an error). */
    Ignored,
}

/** A stream may end this far short of the declared length and still be the end of its file. */
const val CHANNEL_END_MARGIN_SECONDS = 10.0

/**
 * Reads the player reaching its end ([videoEnded]) on a channel. A player
 * also stops when its stream is closed early (the server's encoder exits, a
 * playlist ends before the file does). That is not the end of the program:
 * taking it for one would leave the last frame up until the slot ends.
 */
fun channelStop(
    videoEnded: Boolean,
    awaitingFirstFrame: Boolean,
    hasError: Boolean,
    positionSeconds: Double,
    durationSeconds: Double,
): ChannelStop {
    if (!videoEnded || awaitingFirstFrame || hasError) return ChannelStop.Ignored
    val reachedEnd = durationSeconds <= 0.0 || positionSeconds >= durationSeconds - CHANNEL_END_MARGIN_SECONDS
    return if (reachedEnd) ChannelStop.Ended else ChannelStop.Broke
}

/** Whether the server refused a start because every stream is taken. */
fun hasNoStream(terminalReason: String?): Boolean =
    terminalReason == "stream_limit_reached" || terminalReason == "transcode_limit_reached"
