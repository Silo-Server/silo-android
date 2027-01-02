package org.siloserver.silo.common.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.common.R
import org.siloserver.silo.common.player.backend.VideoPlaybackBackend

/**
 * Low on the picture while a styled subtitle waits for the fonts attached to
 * its video, with the spinner's timing so a quick load shows nothing. It moves
 * up with the captions when the controls reach [controlsReachPx] up the screen.
 */
@UnstableApi
@Composable
fun BoxScope.SubtitleFontsNotice(backend: VideoPlaybackBackend, controlsReachPx: Int) {
    val loading by remember(backend) { backend.loadingSubtitleFonts }.collectAsState(initial = false)
    if (!rememberPlayerSpinnerVisible(loading)) return
    BasicText(
        text = stringResource(R.string.player_subtitles_loadingFonts),
        style = TextStyle(color = Color.White, fontSize = 16.sp, textAlign = TextAlign.Center),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = with(LocalDensity.current) { controlsReachPx.toDp() }.coerceAtLeast(40.dp))
            .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(8.dp))
            .padding(12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}
