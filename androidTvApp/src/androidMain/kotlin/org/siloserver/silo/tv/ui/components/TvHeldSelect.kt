package org.siloserver.silo.tv.ui.components

import android.os.SystemClock
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val TvSelectKeys = setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

/** Lets a remote that does send repeats send its own first. */
private const val OwnRepeatGraceMillis = 100L

/**
 * Makes a held Select work on remotes that send no key repeats.
 *
 * TV Material reports a long press only for a key-down whose repeat count is 1. Without one, the
 * release counts as a normal press. This sends that repeat when none has come in time, and TV
 * Material does the rest. Foundation's `combinedClickable` times the hold itself and does not
 * need this.
 */
internal fun Modifier.tvHeldSelect(enabled: Boolean): Modifier =
    if (enabled) this then TvHeldSelectElement else this

private data object TvHeldSelectElement : ModifierNodeElement<TvHeldSelectNode>() {
    override fun create() = TvHeldSelectNode()

    override fun update(node: TvHeldSelectNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "tvHeldSelect"
    }
}

private class TvHeldSelectNode :
    Modifier.Node(),
    KeyInputModifierNode,
    FocusEventModifierNode,
    CompositionLocalConsumerModifierNode {
    private var waitForRepeat: Job? = null
    private var repeatSent = false
    private var sending = false

    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        if (sending || event.key !in TvSelectKeys) return false
        val native = event.nativeKeyEvent
        return when {
            native.action == AndroidKeyEvent.ACTION_UP -> onRelease(native)
            native.repeatCount == 0 -> {
                onPress(native)
                false
            }
            native.repeatCount == 1 -> {
                waitForRepeat?.cancel()
                // The remote's own repeat came after ours: the card must not see a second one.
                repeatSent
            }
            else -> false
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    override fun onFocusEvent(focusState: FocusState) {
        if (!focusState.hasFocus) waitForRepeat?.cancel()
    }

    private fun onPress(event: AndroidKeyEvent) {
        repeatSent = false
        waitForRepeat?.cancel()
        waitForRepeat = coroutineScope.launch {
            delay(holdMillis())
            sendRepeat(event)
        }
    }

    /** A busy screen can handle the release of a long hold before the wait ends. It still counts as held. */
    private fun onRelease(event: AndroidKeyEvent): Boolean {
        val waiting = waitForRepeat?.isActive == true
        waitForRepeat?.cancel()
        if (!waiting || event.isCanceled || event.eventTime - event.downTime < holdMillis()) return false
        coroutineScope.launch {
            sendRepeat(event)
            send(event)
        }
        return true
    }

    private fun holdMillis(): Long =
        currentValueOf(LocalViewConfiguration).longPressTimeoutMillis + OwnRepeatGraceMillis

    private fun sendRepeat(event: AndroidKeyEvent) {
        repeatSent = true
        val down = AndroidKeyEvent.changeAction(event, AndroidKeyEvent.ACTION_DOWN)
        send(AndroidKeyEvent.changeTimeRepeat(down, SystemClock.uptimeMillis(), 1))
    }

    private fun send(event: AndroidKeyEvent) {
        sending = true
        try {
            currentValueOf(LocalView).dispatchKeyEvent(event)
        } finally {
            sending = false
        }
    }
}
