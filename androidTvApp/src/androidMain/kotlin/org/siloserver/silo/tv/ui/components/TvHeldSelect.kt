package org.siloserver.silo.tv.ui.components

import android.os.SystemClock
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val SelectKeys = setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

/** Lets a remote that does send repeats send its own first. */
private const val OwnRepeatGraceMillis = 100L

/**
 * Makes a held Select work on remotes that send no key repeats.
 *
 * TV Material reports a long press only for a key-down whose repeat count is 1. Without one, the
 * release counts as a normal press. This sends that repeat when none has come in time, and TV
 * Material does the rest. Foundation's `combinedClickable` times the hold itself and does not
 * need this.
 *
 * A card that can get other content while it keeps its focus remembers a [press] for each content
 * and runs its click through it. A press that began on the old content then does nothing to the new.
 *
 * A card without a menu passes [enabled] false rather than leaving this out, since its menu can become
 * available while Select is down.
 */
internal fun Modifier.tvHeldSelect(enabled: Boolean, press: TvSelectPress? = null): Modifier =
    this then TvHeldSelectElement(enabled, press)

/** Select presses on one content of a card. See [tvHeldSelect]. */
internal class TvSelectPress {
    /** Select went down on the content before this one and is not up yet. */
    var isStale = false

    /**
     * Runs [action] unless the press is stale. The release itself must reach TV Material, or the
     * card keeps its pressed look.
     */
    fun click(action: () -> Unit) {
        if (isStale) isStale = false else action()
    }
}

/**
 * For a menu that a held Select opens. It takes focus while Select is still down, so the end of that
 * press would choose the focused entry. This ignores Select until it comes up or is pressed anew.
 */
@Composable
internal fun rememberTvOpeningPressGuard(): Modifier {
    var opening by remember { mutableStateOf(true) }
    return Modifier.onPreviewKeyEvent { event ->
        if (!opening || event.key !in SelectKeys) return@onPreviewKeyEvent false
        val released = event.type == KeyEventType.KeyUp
        val freshPress = !released && event.nativeKeyEvent.repeatCount == 0
        if (released || freshPress) opening = false
        !freshPress
    }
}

private data class TvHeldSelectElement(
    val enabled: Boolean,
    val press: TvSelectPress?,
) : ModifierNodeElement<TvHeldSelectNode>() {
    override fun create() = TvHeldSelectNode(enabled, press)

    override fun update(node: TvHeldSelectNode) {
        node.enabled = enabled
        node.changeContent(press)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "tvHeldSelect"
    }
}

private class TvHeldSelectNode(
    var enabled: Boolean,
    private var press: TvSelectPress?,
) : Modifier.Node(),
    KeyInputModifierNode,
    FocusEventModifierNode,
    CompositionLocalConsumerModifierNode {
    private var waitForRepeat: Job? = null

    /** Select went down on this card and has not come up. */
    private var isDown = false

    /** The card has opened its menu on this press's first repeat, from the remote or from here. */
    private var isHeld = false
    private var sending = false

    fun changeContent(press: TvSelectPress?) {
        if (press === this.press) return
        this.press = press
        waitForRepeat?.cancel()
        press?.isStale = isDown && !isHeld
    }

    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        if (sending || event.key !in SelectKeys) return false
        val native = event.nativeKeyEvent
        val released = native.action == AndroidKeyEvent.ACTION_UP
        if (!released && native.repeatCount == 0) {
            onPress(native)
            return false
        }
        waitForRepeat?.cancel()
        // The rest of a press that began on another card.
        if (!isDown) return true
        if (released) {
            isDown = false
            return false
        }
        if (native.repeatCount == 1) {
            // TV Material opens the menu on every first repeat, and the card may have had ours.
            if (isHeld || press?.isStale == true) return true
            isHeld = enabled
        }
        return false
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    override fun onFocusEvent(focusState: FocusState) {
        if (!focusState.hasFocus) forgetPress()
    }

    override fun onDetach() = forgetPress()

    private fun onPress(event: AndroidKeyEvent) {
        forgetPress()
        isDown = true
        waitForRepeat = coroutineScope.launch {
            delay(currentValueOf(LocalViewConfiguration).longPressTimeoutMillis + OwnRepeatGraceMillis)
            // Losing focus cancels this wait, also when it is over and about to resume, so the
            // repeat can only reach this card.
            if (enabled) sendRepeat(event)
        }
    }

    private fun forgetPress() {
        waitForRepeat?.cancel()
        isDown = false
        isHeld = false
        press?.isStale = false
    }

    private fun sendRepeat(event: AndroidKeyEvent) {
        isHeld = true
        sending = true
        try {
            currentValueOf(LocalView).dispatchKeyEvent(
                AndroidKeyEvent.changeTimeRepeat(event, SystemClock.uptimeMillis(), 1),
            )
        } finally {
            sending = false
        }
    }
}
