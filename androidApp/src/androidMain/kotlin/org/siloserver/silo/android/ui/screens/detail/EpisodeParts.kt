package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.theme.PillShape
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.EpisodeRangeCountTag
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange

/**
 * The episode tabs above a multi-episode video's description: one pill per
 * episode ("E4", "E5"), then the selected episode's title on its own line.
 * Selecting a tab swaps the description below in place, so the page keeps
 * its height whatever the number of episodes.
 */
@Composable
internal fun EpisodePartTabs(
    parts: List<EpisodeRange.Part>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // A long range (E1–E10) scrolls sideways rather than squeezing the
        // later tabs off a narrow phone. Keyed to the row, so another range
        // opens at its first tab instead of where the last one was scrolled.
        val scrollState = key(parts.firstOrNull()?.contentId) { rememberScrollState() }
        Row(
            modifier = Modifier.horizontalScroll(scrollState).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(SmallPadding),
        ) {
            parts.forEachIndexed { index, part ->
                val isSelected = index == selectedIndex
                val spoken = EpisodeRange.partSpoken(part).text()
                // The season chips' pill, smaller: these sit inside the hero.
                Surface(
                    shape = PillShape,
                    color = if (isSelected) Color.White else Color.White.copy(alpha = 0.06f),
                    border = if (isSelected) null else BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                    modifier = Modifier
                        .height(32.dp)
                        .selectable(selected = isSelected, enabled = enabled, role = Role.Tab, onClick = { onSelect(index) })
                        .clearAndSetSemantics {
                            contentDescription = spoken
                            selected = isSelected
                            role = Role.Tab
                        },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = EpisodeRange.partCode(part.episodeNumber).text(),
                            fontSize = 14.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isSelected) Color.Black else Color.White,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            }
        }
        val title = parts.getOrNull(selectedIndex)?.title?.trim().orEmpty()
        Text(
            text = title,
            fontSize = 16.sp,
            lineHeight = 21.sp,
            fontWeight = FontWeight.SemiBold,
            color = DetailPrimaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The space [EpisodePartTabs] takes, left empty for an episode without tabs
 * in a season that has a tabbed one, so the hero keeps its height and the
 * episode carousel below it does not jump while a swipe passes that row.
 */
@Composable
internal fun EpisodePartTabsSpace(modifier: Modifier = Modifier) {
    Box(modifier.alpha(0f).clearAndSetSemantics {}) {
        EpisodePartTabs(
            parts = listOf(EpisodeRange.Part(contentId = "", episodeNumber = 1, title = null, overview = null)),
            selectedIndex = 0,
            onSelect = {},
            enabled = false,
        )
    }
}

/**
 * "2 episodes · Part of S12·E15–E16 · Of Course He's Dead (1)" under the title of
 * an episode whose video is listed as [anchor]; opens the anchor's page.
 */
@Composable
internal fun EpisodePartOfLink(
    anchor: EpisodeListItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spoken = EpisodeRange.partOf(anchor, spoken = true).text()
    Row(
        modifier = modifier
            .clickable(role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = spoken
                role = Role.Button
            }
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EpisodeRangeCountTag(
            count = EpisodeRange.count(anchor),
            color = DetailSecondaryText,
            fontSize = 13.sp,
            iconSize = 13.dp,
        )
        Text(
            text = EpisodeRange.partOf(anchor).text(),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = DetailPrimaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}
