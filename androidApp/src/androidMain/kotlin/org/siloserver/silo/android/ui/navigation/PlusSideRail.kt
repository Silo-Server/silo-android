package org.siloserver.silo.android.ui.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Width of the Silo+ phone sidebar. */
val PlusSideRailWidth = 76.dp

/** Every section the sidebar lists, top to bottom. */
val plusSideTabs: List<Tab> = listOf(
    Tab.Home,
    Tab.Libraries,
    Tab.LiveTv,
    Tab.MediaServers,
    Tab.Media,
    Tab.ForYou,
    Tab.Calendar,
    Tab.Downloads,
)

/**
 * Silo+ phone sidebar: the menu down the left instead of the bottom bar
 * (Settings › Silo+ › Menu). It scrolls when the screen is too short for
 * every section, e.g. a phone on its side.
 */
@Composable
fun PlusSideRail(currentTab: Tab, onTabSelected: (Tab) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .width(PlusSideRailWidth)
            .fillMaxHeight()
            .background(colors.surfaceContainer)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        plusSideTabs.forEach { tab ->
            val selected = tab == currentTab
            val tint = if (selected) colors.primary else colors.onSurfaceVariant
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(role = Role.Tab) { onTabSelected(tab) }
                    .semantics { this.selected = selected }
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .width(52.dp)
                        .height(32.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (selected) colors.primary.copy(alpha = 0.18f) else colors.surfaceContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (selected) tab.selectedIcon else tab.icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(tab.labelRes),
                    color = tint,
                    fontSize = 11.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * The bottom bar's accessory (now playing, the Libraries dock) while the
 * sidebar is in use: the same card, on its own above the gesture bar.
 * Without one it only keeps content clear of the system navigation bar.
 */
@Composable
fun PlusSideAccessory(accessory: BottomNavAccessory?) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        if (accessory != null) {
            val capsule = accessory.style == BottomNavAccessoryStyle.PageDock
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = PlusSideRailWidth + 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp),
                shape = RoundedCornerShape(if (capsule) 999.dp else 18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shadowElevation = 8.dp,
            ) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                    accessory.content(false)
                }
            }
        }
    }
}
