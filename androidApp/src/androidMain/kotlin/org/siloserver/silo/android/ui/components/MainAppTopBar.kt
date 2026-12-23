package org.siloserver.silo.android.ui.components

import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import org.siloserver.silo.android.R
import org.siloserver.silo.model.profile.Profile

/**
 * Shared floating header for Home, For You and Downloads, led by the Silo
 * wordmark unless a tab has its own title. It matches Libraries: no fill at
 * rest, and progressive glass over the tab content (registered on [hazeState])
 * that fades in by [scrimProgress] as content scrolls beneath it.
 */
@Composable
fun MainAppTopBar(
    activeProfile: Profile?,
    remoteControl: TopBarRemoteControl,
    hazeState: HazeState,
    scrimProgress: Float,
    onSearchClick: () -> Unit,
    onRequestsClick: (() -> Unit)? = null,
    onWatchPartyClick: (() -> Unit)?,
    onSettingsClick: () -> Unit,
    onSwitchProfileClick: () -> Unit,
    onChangeAccountClick: () -> Unit,
    onSignOutClick: (removeServer: Boolean) -> Unit,
    sectionMenu: (@Composable () -> Unit)? = null,
    leadingContent: @Composable () -> Unit = {
        SiloWordmark()
    },
) {
    val statusBarPadding = WindowInsets.statusBars.asPaddingValues()
    val animatedFill by animateFloatAsState(
        targetValue = scrimProgress,
        label = "mainAppTopBarFill",
    )
    val collapse = LocalTabHeaderCollapse.current

    Box(modifier = Modifier.fillMaxWidth()) {
        TabHeaderGlass(hazeState, collapse) { animatedFill }
        Row(
            modifier = Modifier
                .padding(
                    top = statusBarPadding.calculateTopPadding() + TopBarRowTopInset,
                    start = TopBarEdgeMargin,
                    end = TopBarEdgeMargin,
                    bottom = TabContentGap,
                )
                .slidesAwayWith(collapse)
                .fillMaxWidth()
                .height(TabHeaderRowHeight),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                leadingContent()
            }

            TabTopBarActions(
                glass = hazeState,
                pageAction = sectionMenu,
                activeProfile = activeProfile,
                remoteControl = remoteControl,
                onSearchClick = onSearchClick,
                onRequestsClick = onRequestsClick,
                onWatchPartyClick = onWatchPartyClick,
                onSettingsClick = onSettingsClick,
                onSwitchProfileClick = onSwitchProfileClick,
                onChangeAccountClick = onChangeAccountClick,
                onSignOutClick = onSignOutClick,
            )
        }
    }
}

@Composable
fun SiloWordmark(
    modifier: Modifier = Modifier,
    width: Dp = 72.dp,
) {
    androidx.compose.foundation.Image(
        painter = painterResource(id = R.drawable.silo_wordmark),
        contentDescription = stringResource(CommonR.string.app_name),
        contentScale = ContentScale.Fit,
        modifier = modifier
            .width(width)
            .height(width * 0.52f),
    )
}
