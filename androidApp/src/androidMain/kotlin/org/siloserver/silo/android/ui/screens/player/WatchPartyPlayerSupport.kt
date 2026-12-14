package org.siloserver.silo.android.ui.screens.player

import androidx.media3.common.Player
import org.siloserver.silo.common.player.seek.PlaybackSeekDecision
import org.siloserver.silo.common.player.seek.decideSeek
import org.siloserver.silo.common.player.watchparty.WatchPartyPlayback
import org.siloserver.silo.model.playback.PlaybackAvailableQualityV3
import org.siloserver.silo.model.playback.PlaybackTimeline
import org.siloserver.silo.model.playback.isSourceQualityEntry
import org.siloserver.silo.playback.PlaybackAction
import org.siloserver.silo.watchtogether.RoomPlayerObservation
import org.siloserver.silo.watchtogether.RoomPlayerPort
import org.siloserver.silo.watchtogether.RoomPlayerState
import org.siloserver.silo.watchtogether.RoomTransportResult
import kotlinx.coroutines.flow.StateFlow

/**
 * The phone player's side of the Watch Party binding. It reports what
 * [PlayerViewModel] observes from Media3 and applies what the binding asks,
 * through paths that never count as the viewer's own transport intent.
 */
internal class MobileRoomPlayerPort(private val viewModel: PlayerViewModel) : RoomPlayerPort {
    override val observations: StateFlow<RoomPlayerObservation> = viewModel.roomObservation

    override fun seekTo(sourceSeconds: Double) = viewModel.applyRoomSeek(sourceSeconds)

    override fun setPlaying(playing: Boolean) = viewModel.applyRoomPlaying(playing)

    override fun setCorrectionRate(rate: Double?) = viewModel.setRoomCorrectionRate(rate)

    override fun isBuffered(sourceSeconds: Double): Boolean = viewModel.isRoomPositionBuffered(sourceSeconds)

    override suspend fun confirmPartyPlayback(sessionId: String) = viewModel.confirmPartyPlayback(sessionId)
}

/**
 * The room seek a relative skip of [deltaSeconds] asks for from
 * [originSeconds], kept at or after 0 and, when [durationSeconds] is known,
 * at or before the end.
 */
internal fun roomSkipTarget(originSeconds: Double, deltaSeconds: Double, durationSeconds: Double): Double {
    val target = (originSeconds + deltaSeconds).coerceAtLeast(0.0)
    return if (durationSeconds > 0.0) target.coerceAtMost(durationSeconds) else target
}

internal fun roomPlayerState(playbackState: Int): RoomPlayerState = when (playbackState) {
    Player.STATE_BUFFERING -> RoomPlayerState.Buffering
    Player.STATE_READY -> RoomPlayerState.Ready
    Player.STATE_ENDED -> RoomPlayerState.Ended
    else -> RoomPlayerState.Idle
}

/**
 * Whether the mounted stream can reach [targetSourceSeconds] without
 * rebuilding it: the target maps natively onto the current plan's timeline
 * (no re-anchor) and lands no further ahead than the buffered position.
 * Behind the playhead, anything within [backwardSlackSeconds] counts, and with
 * [seekableBehindPlayhead] (the mounted item is seekable) so does any earlier
 * point of the item, as on Apple and web. False whenever that cannot be shown.
 * [mountedSeekableSourceRange] is the extent the mounted stream provably
 * holds; pass the same range to the seek that follows, so a target judged
 * reachable is not re-anchored.
 */
internal fun roomTargetBufferedLocally(
    timeline: PlaybackTimeline?,
    targetSourceSeconds: Double,
    playerPositionSeconds: Double,
    bufferedPlayerSeconds: Double,
    backwardSlackSeconds: Double = 1.0,
    mountedSeekableSourceRange: ClosedRange<Double>? = null,
    seekableBehindPlayhead: Boolean = false,
): Boolean {
    if (timeline == null) return false
    if (!targetSourceSeconds.isFinite() || targetSourceSeconds < 0.0) return false
    if (!playerPositionSeconds.isFinite() || !bufferedPlayerSeconds.isFinite()) return false
    if (bufferedPlayerSeconds < playerPositionSeconds) return false
    val native = timeline.decideSeek(targetSourceSeconds, mountedSeekableSourceRange) as? PlaybackSeekDecision.NativeSeek
        ?: return false
    val target = native.targetPlayerPositionSeconds
    if (target > bufferedPlayerSeconds) return false
    return target >= playerPositionSeconds - backwardSlackSeconds || (seekableBehindPlayhead && target >= 0.0)
}

/**
 * One rung below the current one on the same file's quality ladder, or null
 * when nothing lower exists. An unmatched [selectedLabel] (Auto, or none) is
 * treated as the source: at [sourceHeight] when the plan reports it, else at
 * the source entry older servers list, else at the top rung. That source
 * entry is never offered.
 */
internal fun lowerQualityRung(
    available: List<PlaybackAvailableQualityV3>,
    selectedLabel: String?,
    sourceHeight: Int = 0,
): PlaybackAvailableQualityV3? {
    val (sourceEntries, rungs) = available
        .filter { it.height > 0 }
        .partition { it.isSourceQualityEntry() }
    val currentHeight = rungs.firstOrNull { it.label == selectedLabel }?.height
        ?: sourceHeight.takeIf { it > 0 }
        ?: sourceEntries.firstOrNull()?.height
        ?: rungs.maxOfOrNull { it.height }
        ?: return null
    return rungs
        .filter { it.height < currentHeight }
        .maxByOrNull { it.height }
}

/** Routes a playback-control socket transport command through the room's permission decision. */
internal fun routeRemoteTransportToRoom(
    action: PlaybackAction,
    party: WatchPartyPlayback,
    locallyPaused: Boolean,
): Boolean = when (action) {
    PlaybackAction.Pause -> party.requestPlayPause(pause = true)
    PlaybackAction.Unpause -> party.requestPlayPause(pause = false)
    PlaybackAction.TogglePlayPause -> party.requestPlayPause(pause = !locallyPaused)
    is PlaybackAction.SeekTo -> party.requestSeek(action.positionSeconds)
    else -> RoomTransportResult.Ignored
} == RoomTransportResult.Sent
