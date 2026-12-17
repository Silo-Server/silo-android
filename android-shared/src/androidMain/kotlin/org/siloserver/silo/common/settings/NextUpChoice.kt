package org.siloserver.silo.common.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R

/**
 * The Show Next Up picker: one control over `playback.next_up_enabled` and
 * `playback.next_up_prompt_seconds`. A choice is the seconds before the end
 * (0 = at end), or null for Off.
 */
object NextUpChoice {
    private val promptSeconds: List<Int?> = listOf(0, 10, 30, 60, 120)

    /**
     * Off comes first while the server stores the setting, and while this
     * device's last choice is Off and the server's manifest is not read yet,
     * so that choice stays visible and can be changed.
     */
    fun options(offSupported: Boolean, enabled: Boolean): List<Int?> =
        if (offSupported || !enabled) listOf(null) + promptSeconds else promptSeconds

    fun selected(enabled: Boolean, seconds: Int): Int? = if (enabled) seconds.coerceAtLeast(0) else null

    /**
     * Off leaves the seconds alone. A time writes both keys, so the picker's
     * choice is this device's whole choice: one inherited half would follow a
     * later profile change to Off, including one the server reports only after
     * its manifest is read. The flusher holds the key while the manifest is
     * unknown and drops it for a server that lacks it, so that server is never
     * sent it. The time goes first: a refresh between the two writes would
     * otherwise find a held On with no time of this device's beside it, and
     * drop it as a choice cleared elsewhere.
     */
    suspend fun apply(store: PlayerSettingsStore, choice: Int?) {
        if (choice == null) {
            store.setNextUpEnabled(false)
            return
        }
        store.setNextUpPromptSeconds(choice)
        store.setNextUpEnabled(true)
    }
}

/** The phone and TV label for a [NextUpChoice] choice. */
@Composable
fun nextUpChoiceLabel(choice: Int?): String = when {
    choice == null -> stringResource(R.string.settings_off)
    choice <= 0 -> stringResource(R.string.settings_nextUp_atEnd)
    choice < 60 -> pluralStringResource(R.plurals.settings_nextUp_secondsBeforeEnd, choice, choice)
    else -> (choice / 60).let { pluralStringResource(R.plurals.settings_nextUp_minutesBeforeEnd, it, it) }
}
