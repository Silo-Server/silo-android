package org.siloserver.silo.common.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.ui.LanguageNames
import org.siloserver.silo.playback.LiveSubtitleCoordinator

/** What the player says while an AI subtitle is on its way. */
@Composable
fun LiveSubtitleCoordinator.Notice.playerNotice(): PlayerNotice = PlayerNotice(
    message = stringResource(
        when (this) {
            LiveSubtitleCoordinator.Notice.PreparingPaused -> R.string.player_notice_liveSubtitlesPreparing
            LiveSubtitleCoordinator.Notice.Preparing -> R.string.player_notice_liveSubtitlesPreparingTitle
            LiveSubtitleCoordinator.Notice.Background -> R.string.player_subtitleTools_processingInBackground
        },
    ),
    tone = NoticeTone.Info,
)

/** The subtitle menu's name for the lines on screen: the server's, as the stored subtitle will have. */
@Composable
fun LiveSubtitleCoordinator.Track.menuLabel(): String =
    label ?: language?.let(LanguageNames::displayName) ?: stringResource(R.string.player_tracks_subtitles)
