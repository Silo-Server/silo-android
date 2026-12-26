package org.siloserver.silo.common.player.video

/**
 * Live TV channel playback: the tuned file, and where the channel is in it.
 *
 * A channel start plays exactly [fileId] (`allow_alternate_versions: false`),
 * at the channel's position when the start request is built, with
 * client-owned progress and `origin: "tv"`, so it never writes a resume
 * point, history or watched state. It never plays a downloaded copy.
 * [livePositionSeconds] is also the furthest any seek may go.
 */
class ChannelPlaybackContext(
    val fileId: Int,
    /** Seconds into the file where the channel is now. */
    val livePositionSeconds: () -> Double,
)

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
