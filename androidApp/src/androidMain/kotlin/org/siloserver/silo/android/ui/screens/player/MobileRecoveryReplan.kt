package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.VideoSessionStartV3
import org.siloserver.silo.common.player.isPlaybackSessionEnded
import org.siloserver.silo.common.player.seek.PlaybackReplanMountPosition
import org.siloserver.silo.common.player.seek.forcedSeekMountPosition
import org.siloserver.silo.model.playback.PlaybackTimelineV3
import org.siloserver.silo.model.playback.SUBTITLE_SELECTION_FAILURE_CLASSIFICATIONS
import org.siloserver.silo.network.ApiResult

/** A deferred replan keeps the selected subtitle ordinal until its recovery can run. */
internal data class MobileRecoveryReplan(
    val classification: String,
    val notice: String,
    val subtitleTrackIndexOverride: Int? = null,
) {
    val shouldQueue: Boolean
        get() = classification in PlaybackSessionManager.USER_INVALIDATION_CLASSIFICATIONS ||
            classification in SUBTITLE_SELECTION_FAILURE_CLASSIFICATIONS

    /**
     * A failed subtitle replan keeps the current video playing, except when
     * the server ended the session (410 `playback_session_ended`): the player
     * then leaves instead.
     */
    fun isNonfatalFailure(result: ApiResult<VideoSessionStartV3>): Boolean =
        classification in SUBTITLE_SELECTION_FAILURE_CLASSIFICATIONS &&
            result !is ApiResult.Success &&
            !result.isPlaybackSessionEnded()
}

/**
 * An opened Direct route retired the previous URLs. If a seek overtakes it
 * while adoption waits for the lifecycle lock, mount it at the latest target
 * it can serve before running the newer seek. A regular result can be dropped.
 */
internal suspend fun PlaybackTimelineV3.adoptMobileSeekMount(
    plannedSourceSeconds: Double,
    openedDirect: Boolean,
    ownsSession: () -> Boolean,
    isCurrentSeek: () -> Boolean,
    latestTarget: () -> Double?,
    adopt: suspend (sourceSeconds: Double, isCurrent: () -> Boolean) -> Boolean,
): PlaybackReplanMountPosition? {
    fun requiredMount(): PlaybackReplanMountPosition? {
        if (!ownsSession()) return null
        val target = when {
            isCurrentSeek() -> null
            openedDirect -> latestTarget()
            else -> return null
        }
        return forcedSeekMountPosition(plannedSourceSeconds, target)
    }

    var mount = requiredMount() ?: return null
    while (true) {
        if (adopt(mount.sourcePositionSeconds) { requiredMount() == mount }) return mount
        // Retry only for a changed target. Never re-adopt after teardown.
        mount = requiredMount()?.takeUnless { it == mount } ?: return null
    }
}
