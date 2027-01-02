package org.siloserver.silo.tv.ui.screens.player

import android.view.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.media3.common.Player
import org.siloserver.silo.common.player.clearFailedSessionStream
import org.siloserver.silo.tv.ui.components.TvErrorScreen
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved

/**
 * The player root's focus target. It holds focus so the first remote press
 * reaches the root's key handling, but only while no error screen shows.
 *
 * Compose moves focus from a focused node with Up/Down only among its
 * siblings, never into its children, and turns Select into a search that
 * favours the child nearest its left edge. A focused root therefore leaves the
 * error screen's buttons out of reach and lets Select run the widest one.
 * While the error shows, the root also must not be focusable for another
 * reason: Back from a focused button is a focus Exit, which would land on a
 * focusable root and use up the press instead of leaving the player.
 */
internal fun Modifier.tvPlayerRootFocusTarget(
    focusRequester: FocusRequester,
    showingError: Boolean,
    onFocusedChange: (Boolean) -> Unit,
): Modifier = this
    .focusRequester(focusRequester)
    .onFocusChanged { onFocusedChange(it.isFocused) }
    .focusProperties { canFocus = !showingError }
    .focusable()

/**
 * Whether a key the root sees should bring up the transport controls. Not
 * while an error shows: there are no controls to draw, and controls marked
 * visible would take the next Back to hide them instead of leaving.
 */
internal fun tvPlayerRootKeyRevealsControls(
    keyCode: Int,
    action: Int,
    showControls: Boolean,
    showingError: Boolean,
): Boolean = action == KeyEvent.ACTION_DOWN &&
    keyCode != KeyEvent.KEYCODE_BACK &&
    // Hidden Left/Right is classified from the complete Android press
    // lifecycle by TvPlayerRemoteKeyBridge. Handling it again here would turn
    // the initial Down into an eager skip and make a 300ms hold impossible to
    // distinguish from a tap.
    keyCode != KeyEvent.KEYCODE_DPAD_LEFT &&
    keyCode != KeyEvent.KEYCODE_DPAD_RIGHT &&
    !showControls &&
    !showingError

/**
 * The player's error screen. [focusRequester] lands on its first button,
 * Retry where there is one. Focus goes there as the screen appears, and again
 * when its buttons change: another error has taken the place of the one that
 * showed. Not when only the text changes, which the Direct stop's does while it
 * stays up; focus then stays where the viewer put it.
 */
@Composable
internal fun TvPlayerErrorScreen(
    /** The shared session player and the stream this screen last put on it. */
    player: Player?,
    ownMountInstanceId: Long?,
    message: String,
    onRetry: (() -> Unit)?,
    secondaryActionLabel: String?,
    onSecondaryAction: (() -> Unit)?,
    onGoBack: () -> Unit,
    /** Set in a Watch Party, where Go Back opens the party panel, as Back does. */
    onOpenPartyPanel: (() -> Unit)?,
    focusRequester: FocusRequester,
    hasFocus: () -> Boolean,
    onHasFocusChange: (Boolean) -> Unit,
) {
    // A failed skip or reload leaves the last stream on the player, sound and all.
    LaunchedEffect(player) { clearFailedSessionStream(player, ownMountInstanceId) }
    // The root loses focus as this screen appears, and Android then focuses a
    // button by itself, before the button listens for focus. It would have focus
    // without showing it, for good where it is the only one. So no button takes
    // focus until the request below.
    var buttonsTakeFocus by remember { mutableStateOf(false) }
    LaunchedEffect(focusRequester, secondaryActionLabel, onRetry == null) {
        buttonsTakeFocus = true
        var asked = false
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            // The first attempt at once, before a frame passes: with nothing
            // focused, Select starts a focus search that picks a button by
            // geometry, the wide second one.
            awaitAttempt = { if (asked) withFrameNanos { } },
            requestFocus = {
                asked = true
                focusRequester.requestFocus()
            },
            // Not before the first request: with other buttons under it,
            // focus on what was the second one belongs on the first.
            isFocused = { asked && hasFocus() },
        )
    }
    TvErrorScreen(
        message = message,
        onRetry = onRetry,
        secondaryActionLabel = secondaryActionLabel,
        onSecondaryAction = onSecondaryAction,
        onGoBack = onOpenPartyPanel ?: onGoBack,
        // A requester on the screen's own (non-focusable) box focuses its
        // first focusable child, in composition order: the first button.
        modifier = Modifier
            .focusRequester(focusRequester)
            .onFocusChanged { onHasFocusChange(it.hasFocus) }
            .focusProperties { canFocus = buttonsTakeFocus },
    )
}
