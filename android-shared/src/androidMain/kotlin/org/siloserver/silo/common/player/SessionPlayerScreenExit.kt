package org.siloserver.silo.common.player

import android.os.Handler
import androidx.media3.common.Player

/**
 * Stops and clears the shared session [player] for a video player screen that
 * is going away, unless the player now holds another screen's mount. Returns
 * whether it stopped.
 *
 * One session player serves every player screen, and a screen replaced by
 * another (a play link over an open player, an Up Next pick) is disposed some
 * time after its successor composes. When the successor has mounted first, the
 * stream on the player is the successor's and must keep playing. When it has
 * not, the stream is still this screen's and stops here, so nothing plays on
 * behind a successor that is slow, fails or never mounts.
 *
 * [ownMountInstanceId] is the mount the screen last put on the player (its
 * backend's [org.siloserver.silo.common.player.backend.VideoPlaybackBackend.activeMountInstanceId]).
 * Ownership is read from the in-process player's current item, which changes
 * in the same main-thread call that mounts it; a MediaController's view of the
 * item can lag behind. Mount ids are unique per process, so a replacement by
 * the same title (another version, quality or track) is told apart too. The
 * stop runs on the player directly for the same reason: a controller command
 * is delivered later and could land on a mount made in between.
 *
 * With [clearsLater] the player stops now and is emptied a moment after
 * ([clearAfterStop]).
 */
fun stopSessionPlayerOnScreenExit(player: Player?, ownMountInstanceId: Long?, clearsLater: Boolean = false): Boolean {
    if (player == null || !player.isOwnedByScreen(ownMountInstanceId)) return false
    runCatching {
        player.pause()
        player.stop()
        if (!clearsLater) player.clearMediaItems()
    }
    if (clearsLater) player.clearAfterStop()
    return true
}

/**
 * Empties the session player a moment after a video screen stopped it. On
 * hearing of the stop, Android 11's Bluetooth service reads the session's
 * queue twice, and crashes when it is gone the second time. A Bluetooth remote
 * then does nothing for about five seconds.
 *
 * Only the item that is on the player now goes. Another screen may have
 * mounted its own meanwhile, or the same title again.
 */
fun Player.clearAfterStop() {
    val stopped = currentSiloMountInstanceId() ?: return
    Handler(applicationLooper).postDelayed({
        if (currentSiloMountInstanceId() == stopped) runCatching { clearMediaItems() }
    }, CLEAR_AFTER_STOP_MS)
}

internal const val CLEAR_AFTER_STOP_MS = 500L

/**
 * Stops and clears [player] for a screen that stays and shows that playback
 * failed, sparing another screen's mount in the same way. Stopping alone keeps
 * the item queued, and Play on a headset or the system's controls would
 * prepare it again and play it behind the error.
 *
 * The exit's pause is left out: a Watch Party would take it for the viewer's
 * own and pause everybody.
 */
fun clearFailedSessionStream(player: Player?, ownMountInstanceId: Long?): Boolean {
    if (player == null || !player.isOwnedByScreen(ownMountInstanceId)) return false
    runCatching {
        player.stop()
        player.clearMediaItems()
    }
    return true
}

private fun Player.isOwnedByScreen(ownMountInstanceId: Long?): Boolean = currentMediaItem.let { current ->
    ownsSessionPlayerOnExit(
        ownMountInstanceId = ownMountInstanceId,
        sessionHoldsItem = current != null,
        sessionMountInstanceId = current?.siloMountInstanceId(),
    )
}

/**
 * A screen owns the session player on exit when the player holds nothing or
 * holds the screen's own mount. Any other item belongs to the screen that put
 * it there: another video mount ([sessionMountInstanceId]), or an item no video
 * screen mounted, such as an audiobook's, which carries no mount id.
 */
internal fun ownsSessionPlayerOnExit(
    ownMountInstanceId: Long?,
    sessionHoldsItem: Boolean,
    sessionMountInstanceId: Long?,
): Boolean = !sessionHoldsItem || (sessionMountInstanceId != null && sessionMountInstanceId == ownMountInstanceId)

/**
 * Whether the session player is on the stream this screen mounted, playing its
 * title [contentId]. Only then does the player's clock tell the screen where its
 * viewer is. The title counts because a recreated screen's backend starts from
 * whichever mount it finds, which can be another screen's.
 */
fun Player.holdsOwnStream(ownMountInstanceId: Long?, contentId: String): Boolean =
    ownMountInstanceId != null && currentSiloMountInstanceId() == ownMountInstanceId &&
        currentMediaItem?.mediaId == contentId
