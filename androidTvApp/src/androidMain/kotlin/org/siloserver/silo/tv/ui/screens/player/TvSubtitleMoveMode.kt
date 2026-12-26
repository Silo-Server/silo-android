package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.player.SubtitleManager
import org.siloserver.silo.common.player.SubtitleMoveOutlines
import org.siloserver.silo.common.player.subtitlePlacementLabel
import org.siloserver.silo.common.settings.SubtitlePositionEditor

/**
 * Whether the remote is moving the subtitles. A change of any of [endsWith]
 * ends the move. One state for as long as the screen is up, never a new one
 * per title: the remote's key handler keeps the one it was installed with.
 */
@Composable
internal fun rememberSubtitleMoving(vararg endsWith: Any?): MutableState<Boolean> {
    val moving = remember { mutableStateOf(false) }
    LaunchedEffect(*endsWith) { moving.value = false }
    return moving
}

/**
 * What shows while the remote moves the subtitles: the outlined text and a
 * short bar in the half of the screen it isn't in. The player screen handles
 * the keys, ahead of playback.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun TvSubtitleMoveMode(subtitleManager: SubtitleManager, editor: SubtitlePositionEditor) {
    val sample = stringResource(CommonR.string.player_subtitles_move_sample)
    DisposableEffect(subtitleManager, editor, sample) {
        subtitleManager.moveSample = sample
        onDispose {
            subtitleManager.moveSample = null
            editor.flush()
        }
    }
    val layout by subtitleManager.moveLayout.collectAsState()
    val placement by editor.placement.collectAsState()
    val title = stringResource(CommonR.string.player_subtitles_move_title)
    val textIsLow = layout?.let { it.text.centerY() > it.pane.centerY() } ?: true
    Box(Modifier.fillMaxSize().semantics { paneTitle = title }) {
        layout?.let { SubtitleMoveOutlines(it) }
        Column(
            modifier = Modifier
                .align(if (textIsLow) Alignment.TopCenter else Alignment.BottomCenter)
                .padding(vertical = 40.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xF2131417))
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = subtitlePlacementLabel(placement, placement.y ?: layout?.height ?: placement.shownHeight),
                style = TvPlayerType.Row,
                color = Color.White,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Text(
                text = stringResource(CommonR.string.player_subtitles_move_tvHint),
                style = TvPlayerType.Row,
                color = Color.White.copy(alpha = 0.65f),
            )
        }
    }
}
