package org.siloserver.silo.android.ui.screens.audiobook

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.player.SleepTimerChoice
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import org.siloserver.silo.common.audiobook.AudiobookText

/**
 * Sleep timer picker bottom sheet with Apple's choices: 15, 30 and 60
 * minutes, the end of the chapter with the time it has left, and Off.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudiobookSleepTimerSheet(
    currentChoice: SleepTimerChoice,
    minutesLeft: Int?,
    /** Listening time left in the chapter playing; null when there is none, and the choice is not offered. */
    chapterSecondsLeft: Double?,
    onChoiceSelected: (SleepTimerChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        // Scrolls, or Off is out of reach in a short window.
        Column(modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp).fillMaxWidth()) {
            Text(
                text = stringResource(CommonR.string.player_sleepTimer_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            SleepTimerChoices(
                currentChoice = currentChoice,
                minutesLeft = minutesLeft,
                chapterSecondsLeft = chapterSecondsLeft,
                onChoiceSelected = { onChoiceSelected(it); onDismiss() },
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

/** The running timer and the choices, for the sheet and the wide player's inspector. */
@Composable
internal fun SleepTimerChoices(
    currentChoice: SleepTimerChoice,
    minutesLeft: Int?,
    chapterSecondsLeft: Double?,
    onChoiceSelected: (SleepTimerChoice) -> Unit,
) {
    Column {
        if (minutesLeft != null) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = pluralStringResource(CommonR.plurals.audiobook_sleepTimer_remaining, minutesLeft, minutesLeft),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(modifier = Modifier.height(16.dp))

        val items = listOfNotNull(
            pluralStringResource(CommonR.plurals.player_sleepTimer_minutes, 15, 15) to SleepTimerChoice.Minutes(15),
            pluralStringResource(CommonR.plurals.player_sleepTimer_minutes, 30, 30) to SleepTimerChoice.Minutes(30),
            pluralStringResource(CommonR.plurals.player_sleepTimer_minutes, 60, 60) to SleepTimerChoice.Minutes(60),
            chapterSecondsLeft?.let {
                stringResource(CommonR.string.web_player_sleepTimer_endOfChapter) to SleepTimerChoice.EndOfChapter
            },
            stringResource(CommonR.string.audiobook_sleepTimer_off) to SleepTimerChoice.Off,
        )

        items.forEach { (label, choice) ->
            ChoiceRow(
                label = label,
                detail = AudiobookText.timeLeft(LocalResources.current, chapterSecondsLeft)
                    .takeIf { choice == SleepTimerChoice.EndOfChapter },
                selected = choice == currentChoice,
                onClick = { onChoiceSelected(choice) },
            )
        }
    }
}

@Composable
private fun ChoiceRow(
    label: String,
    detail: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer
                else Color.Transparent,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.Bedtime,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.padding(start = 12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurface,
        )
        if (detail != null) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        if (selected) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = stringResource(CommonR.string.player_menu_selected),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}
