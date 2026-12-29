package org.siloserver.silo.android.ui.screens.profiles

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.UiText

/**
 * Brings the reason a profile form was refused into view. The button is at the
 * bottom of a long form; the name field and the error banner are near its top.
 */
internal class ProfileFormErrors(private val scroll: ScrollState, private val scope: CoroutineScope) {
    private val nameFocus = FocusRequester()
    private val nameView = BringIntoViewRequester()

    /** For the name field, which shows `nameError` under it. */
    val nameField: Modifier = Modifier.bringIntoViewRequester(nameView).focusRequester(nameFocus)

    /** Call after each press: the same refusal twice in a row is no state change. */
    fun reveal(nameError: UiText?, error: UiText?) {
        when {
            nameError != null -> {
                nameFocus.requestFocus()
                // A field that already has focus doesn't scroll by itself.
                scope.launch { nameView.bringIntoView() }
            }
            error != null -> scope.launch { scroll.animateScrollTo(0) }
        }
    }
}

@Composable
internal fun rememberProfileFormErrors(scroll: ScrollState, error: UiText?): ProfileFormErrors {
    val scope = rememberCoroutineScope()
    // A refusal from the server comes after the press.
    LaunchedEffect(error) { if (error != null) scroll.animateScrollTo(0) }
    return remember(scroll, scope) { ProfileFormErrors(scroll, scope) }
}
