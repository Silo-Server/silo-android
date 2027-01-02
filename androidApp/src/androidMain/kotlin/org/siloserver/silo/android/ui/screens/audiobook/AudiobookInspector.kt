package org.siloserver.silo.android.ui.screens.audiobook

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.audiobook.AudiobookText

/** What the wide player's inspector can show. */
internal enum class AudiobookInspectorTab { Chapters, Sleep, Speed }

/**
 * Apple's `AudioInspectorSurface`: Chapters, Sleep and Speed beside or in
 * place of the player, where a phone opens a sheet for each. The footer says
 * how much listening the book has left at this speed.
 */
@Composable
internal fun AudiobookInspector(
    /** Chapters is left out for a book without them. */
    tabs: List<AudiobookInspectorTab>,
    selected: AudiobookInspectorTab,
    onSelect: (AudiobookInspectorTab) -> Unit,
    bookSecondsLeft: Double,
    modifier: Modifier = Modifier,
    content: @Composable (AudiobookInspectorTab) -> Unit,
) {
    val shape = RoundedCornerShape(28.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(Color.Black.copy(alpha = 0.24f))
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.10f), shape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.06f))
                .padding(4.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { tab ->
                InspectorTabButton(tab, tab == selected, { onSelect(tab) }, Modifier.weight(1f))
            }
        }
        HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
        Box(Modifier.fillMaxWidth().weight(1f)) { content(selected) }
        AudiobookText.leftInBook(LocalResources.current, bookSecondsLeft)?.let {
            HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
            Text(
                text = it,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = TabularNumbers),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
            )
        }
    }
}

/** Scrolls the sleep or speed choices when they are taller than the inspector. */
@Composable
internal fun InspectorChoices(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) { content() }
}

@Composable
private fun InspectorTabButton(
    tab: AudiobookInspectorTab,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(if (selected) Color.White.copy(alpha = 0.16f) else Color.Transparent)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = stringResource(
                when (tab) {
                    AudiobookInspectorTab.Chapters -> CommonR.string.options_chapters
                    AudiobookInspectorTab.Sleep -> CommonR.string.audiobook_sleepTimer_button
                    AudiobookInspectorTab.Speed -> CommonR.string.player_settings_speed
                },
            ),
            style = MaterialTheme.typography.labelLarge.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            maxLines = 1,
            // Long labels shrink to the tab instead of losing their end. With the largest text 5sp is still 10dp.
            autoSize = TextAutoSize.StepBased(minFontSize = 5.sp, maxFontSize = 14.sp, stepSize = 0.5.sp),
        )
    }
}
