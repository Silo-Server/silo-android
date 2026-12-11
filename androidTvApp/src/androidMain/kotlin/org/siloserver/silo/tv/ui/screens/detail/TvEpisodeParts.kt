package org.siloserver.silo.tv.ui.screens.detail

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.EpisodeRangeCountTag
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.tv.ui.theme.TvSmoothBringIntoViewSpec

/**
 * One tab per episode of a multi-episode video ("E4", "E5"), just under the
 * hero's synopsis and above its actions. Moving focus onto a tab selects it,
 * so the synopsis shows that episode's title and description in place.
 * Entering the row lands on the selected tab, so Up from the actions does not
 * switch episodes; Down goes to [downFocus] (Play), which geometric search
 * skips from the first tab.
 */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun TvEpisodePartTabs(
    parts: List<EpisodeRange.Part>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    downFocus: FocusRequester? = null,
) {
    val tabFocus = remember(parts.size) { List(parts.size) { FocusRequester() } }
    // Keyed to the row, so another range opens at its first tab.
    val scrollState = key(parts.firstOrNull()?.contentId) { rememberScrollState() }
    // The hero suppresses bring-into-view on the outer LazyColumn while hero
    // controls hold focus; restore horizontal reveal for this pill row so long
    // ranges (up to eleven episodes) still scroll the focused tab into view.
    CompositionLocalProvider(LocalBringIntoViewSpec provides TvSmoothBringIntoViewSpec) {
        Row(
            modifier = modifier
                .focusProperties { enter = { tabFocus.getOrNull(selectedIndex) ?: FocusRequester.Default } }
                .focusGroup()
                .horizontalScroll(scrollState),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            parts.forEachIndexed { index, part ->
                val isSelected = index == selectedIndex
                val spoken = EpisodeRange.partSpoken(part).text()
                TvModeTab(
                    isSelected = isSelected,
                    onActivated = { onSelect(index) },
                    modifier = Modifier
                        .focusRequester(tabFocus[index])
                        .then(if (downFocus != null) Modifier.focusProperties { down = downFocus } else Modifier)
                        .semantics {
                            contentDescription = spoken
                            selected = isSelected
                            role = Role.Tab
                        },
                ) { labelColor, _ ->
                    Text(
                        text = EpisodeRange.partCode(part.episodeNumber).text(),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 14.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = labelColor,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * "2 episodes · Part of S12·E15–E16 · Of Course He's Dead (1)" on the page of an
 * episode folded into [anchor]'s video: a focusable row that opens the anchor.
 */
@Composable
internal fun TvEpisodePartOfLink(
    anchor: EpisodeListItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spoken = EpisodeRange.partOf(anchor, spoken = true).text()
    TvModeTab(
        isSelected = false,
        selectsOnFocus = false,
        onActivated = onClick,
        modifier = modifier
            .widthIn(max = 480.dp)
            .semantics {
                contentDescription = spoken
                role = Role.Button
            },
    ) { labelColor, _ ->
        val style = MaterialTheme.typography.labelSmall
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EpisodeRangeCountTag(
                count = EpisodeRange.count(anchor),
                color = labelColor.copy(alpha = 0.8f),
                fontSize = style.fontSize,
                iconSize = with(LocalDensity.current) { style.fontSize.toDp() },
            )
            Text(
                text = EpisodeRange.partOf(anchor).text(),
                style = style.copy(fontWeight = FontWeight.SemiBold),
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
