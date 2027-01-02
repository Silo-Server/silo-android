package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.android.ui.components.TopBarGlassButton
import org.siloserver.silo.android.ui.components.TopBarGlassHeight
import dev.chrisbanes.haze.HazeState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.engagedStatus
import org.siloserver.silo.android.ui.theme.SiloPageBackground
import org.siloserver.silo.common.R as CommonR

/** What the top bar needs to draw a page's Play; see [PinnedPlay]. */
internal data class PinnedPlayButton(val label: String, val enabled: Boolean, val onClick: () -> Unit)

/**
 * Gives the top bar a Play for as long as this is composed. The bar shows it
 * once the hero's Play has scrolled under the bar, and a tap does what that
 * Play does. Belongs to the page rather than the hero, which leaves the list.
 */
@Composable
internal fun PinnedPlay(
    label: String,
    /** The hero's own, from [rememberPlayTap]. Null where there is nothing to play. */
    onPlay: (() -> Unit)?,
    enabled: Boolean = true,
) {
    val scroll = LocalDetailScrollState.current ?: return
    val onTap by rememberUpdatedState(onPlay)
    val isLive = LocalDetailActionsReady.current && enabled
    DisposableEffect(scroll, label, isLive, onPlay != null) {
        scroll.pinnedPlay = PinnedPlayButton(label, isLive) { onTap?.invoke() }.takeIf { onPlay != null }
        onDispose { scroll.pinnedPlay = null }
    }
}

/**
 * The controls floating over a detail page's artwork: a back button, an
 * optional trailing control, and a pinned strip, title and ([PinnedPlay])
 * Play that fade in as the hero scrolls away. Shared by library titles and
 * request details, so both pages carry the same chrome. The buttons' glass
 * shows the content registered on [glass], which must not contain this chrome.
 */
@Composable
internal fun DetailTopChrome(
    glass: HazeState,
    title: String,
    scroll: DetailScrollState,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Box(modifier = modifier.fillMaxSize()) {
        // The strip fades in first so the controls gain a backing as the
        // artwork leaves, then the title arrives once the hero is mostly gone —
        // the two ranges and the smoothstep are iOS's.
        val barAlpha = detailHeaderProgress(scroll.offsetDp, HeaderBarFadeFromDp, HeaderBarFadeToDp)
        val titleAlpha = detailHeaderProgress(scroll.offsetDp, HeaderTitleFadeFromDp, HeaderTitleFadeToDp)
        if (barAlpha > 0f) {
            // Runs from the very top of the window, not from below the status
            // bar: the page is edge to edge, so insetting the strip left the
            // status-bar band uncovered above it.
            val statusBarHeight = WindowInsets.statusBars
                .asPaddingValues()
                .calculateTopPadding()
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(statusBarHeight + DetailHeaderBarHeight)
                    .graphicsLayer { alpha = barAlpha }
                    .background(SiloPageBackground)
                    .drawBehind {
                        drawRect(
                            color = Color.White.copy(alpha = 0.10f),
                            topLeft = Offset(0f, size.height - 1f),
                            size = Size(size.width, 1f),
                        )
                    },
            )
        }
        val showsPlay = scroll.isPlayScrolledPast && scroll.pinnedPlay != null
        if (titleAlpha > 0f && title.isNotBlank()) {
            Text(
                text = title,
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .height(DetailHeaderBarHeight)
                    .fillMaxWidth()
                    // Clear of the controls on either side, and centred on
                    // them: both sit in the same strip.
                    .padding(horizontal = if (showsPlay) 124.dp else 72.dp)
                    .wrapContentHeight(Alignment.CenterVertically)
                    .graphicsLayer { alpha = titleAlpha },
            )
        }

        // Same place and size as the Home header's buttons.
        TopBarGlassButton(
            glass = glass,
            onClick = onBackClick,
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(horizontal = 16.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(CommonR.string.common_back),
                tint = Color.White,
            )
        }
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AnimatedVisibility(visible = scroll.isPlayScrolledPast, enter = fadeIn(), exit = fadeOut()) {
                scroll.pinnedPlay?.let { PinnedPlayIcon(it) }
            }
            // Its own box: a trailing button's menu opens over the layout that holds both.
            trailing?.let { Box { it() } }
        }
    }
}

/** The hero's white Play as a bar control. It names the connected TV it plays on, as that Play does. */
@Composable
private fun PinnedPlayIcon(play: PinnedPlayButton) {
    val castState by koinInject<SiloCastController>().state.collectAsState()
    val remoteStatus = castState.engagedStatus()
    IconButton(
        onClick = play.onClick,
        enabled = play.enabled,
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = Color.White,
            contentColor = Color.Black,
            disabledContainerColor = Color.White.copy(alpha = 0.45f),
            disabledContentColor = Color.Black.copy(alpha = 0.7f),
        ),
        modifier = Modifier
            .size(TopBarGlassHeight)
            .semantics { remoteStatus?.let { stateDescription = it } },
    ) {
        Icon(
            imageVector = if (remoteStatus == null) Icons.Filled.PlayArrow else Icons.Filled.OndemandVideo,
            contentDescription = play.label,
        )
    }
}
