package org.siloserver.silo.common.player

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import org.siloserver.silo.common.R

/**
 * Skip back and skip forward for the notification, the lock screen and other
 * system media controls while a book plays. Without them Media3 offers
 * Previous, which restarts the playing file.
 *
 * Media3 draws 5, 10, 15 and 30 seconds; other lengths get the plain arrow,
 * with the seconds in the spoken label.
 */
@UnstableApi
internal fun audiobookMediaButtons(context: Context, backMs: Long, forwardMs: Long): List<CommandButton> {
    val back = (backMs / 1000).toInt()
    val forward = (forwardMs / 1000).toInt()
    val backIcon = when (back) {
        5 -> CommandButton.ICON_SKIP_BACK_5
        10 -> CommandButton.ICON_SKIP_BACK_10
        15 -> CommandButton.ICON_SKIP_BACK_15
        30 -> CommandButton.ICON_SKIP_BACK_30
        else -> CommandButton.ICON_SKIP_BACK
    }
    val forwardIcon = when (forward) {
        5 -> CommandButton.ICON_SKIP_FORWARD_5
        10 -> CommandButton.ICON_SKIP_FORWARD_10
        15 -> CommandButton.ICON_SKIP_FORWARD_15
        30 -> CommandButton.ICON_SKIP_FORWARD_30
        else -> CommandButton.ICON_SKIP_FORWARD
    }
    // The commands put them on either side of Play.
    return listOf(
        CommandButton.Builder(backIcon)
            .setPlayerCommand(Player.COMMAND_SEEK_BACK)
            .setDisplayName(context.resources.getQuantityString(R.plurals.player_audio_skipBack, back, back))
            .build(),
        CommandButton.Builder(forwardIcon)
            .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
            .setDisplayName(context.resources.getQuantityString(R.plurals.player_audio_skipForward, forward, forward))
            .build(),
    )
}
