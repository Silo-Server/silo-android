package org.siloserver.silo.tv.ui.screens.audiobook

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import org.siloserver.silo.common.player.SleepTimerChoice
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import org.siloserver.silo.common.audiobook.AudiobookText

// Apple's set, as on the phone's AudiobookSleepTimerSheet. End of chapter only
// while a chapter has time left.
private val SLEEP_OPTIONS = listOf(
    SleepTimerChoice.Off,
    SleepTimerChoice.Minutes(15),
    SleepTimerChoice.Minutes(30),
    SleepTimerChoice.Minutes(60),
    SleepTimerChoice.EndOfChapter,
)

@Composable
private fun SleepTimerChoice.label(): String = when (this) {
    SleepTimerChoice.Off -> stringResource(CommonR.string.audiobook_sleepTimer_off)
    is SleepTimerChoice.Minutes -> pluralStringResource(CommonR.plurals.player_sleepTimer_minutes, minutes, minutes)
    SleepTimerChoice.EndOfChapter -> stringResource(CommonR.string.web_player_sleepTimer_endOfChapter)
}

/** Focusable sleep-timer overlay mapping rows to the shared VM's
 *  [SleepTimerChoice]. Replaces the phone SleepTimerSheet (spec §4.9). */
@Composable
fun TvAudiobookSleepPanel(
    currentChoice: SleepTimerChoice,
    /** Listening time left in the chapter playing; null when there is none, and the choice is not offered. */
    chapterSecondsLeft: Double?,
    onSelectSleep: (SleepTimerChoice) -> Unit,
    modifier: Modifier = Modifier,
    onFocusAcquisitionFailed: () -> Unit = {},
) {
    val listState = rememberLazyListState()
    val focusRequester = remember { FocusRequester() }
    val options = SLEEP_OPTIONS.filter { it != SleepTimerChoice.EndOfChapter || chapterSecondsLeft != null }
    val focusIndex = options.indexOfFirst { it == currentChoice }.coerceAtLeast(0)
    // Scroll only; the scaffold retries until focus is observed on the row.
    LaunchedEffect(Unit) { listState.scrollToItem(focusIndex) }

    TvAudiobookOverlayScaffold(
        title = stringResource(CommonR.string.player_sleepTimer_title),
        initialFocus = focusRequester,
        modifier = modifier,
        onAcquisitionFailed = onFocusAcquisitionFailed,
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            itemsIndexed(options) { i, choice ->
                TvAudiobookOverlayRow(
                    label = choice.label(),
                    isCurrent = choice == currentChoice,
                    trailing = AudiobookText.timeLeft(LocalResources.current, chapterSecondsLeft)
                        .takeIf { choice == SleepTimerChoice.EndOfChapter },
                    focusRequester = if (i == focusIndex) focusRequester else null,
                    onSelect = { onSelectSleep(choice) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
