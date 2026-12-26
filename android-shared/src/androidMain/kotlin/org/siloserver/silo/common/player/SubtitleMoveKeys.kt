package org.siloserver.silo.common.player

import android.view.KeyEvent

/** What a key on a remote or keyboard does while the subtitles are being moved. */
enum class SubtitleMoveKey(val right: Int, val up: Int) {
    Left(-1, 0),
    Right(1, 0),
    Up(0, 1),
    Down(0, -1),
    Done(0, 0),
}

/** The move [keyCode] stands for, or null for a key that has no part in it. */
fun subtitleMoveKey(keyCode: Int): SubtitleMoveKey? = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_LEFT -> SubtitleMoveKey.Left
    KeyEvent.KEYCODE_DPAD_RIGHT -> SubtitleMoveKey.Right
    KeyEvent.KEYCODE_DPAD_UP -> SubtitleMoveKey.Up
    KeyEvent.KEYCODE_DPAD_DOWN -> SubtitleMoveKey.Down
    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER,
    KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_BUTTON_A,
    KeyEvent.KEYCODE_BUTTON_B,
    KeyEvent.KEYCODE_BACK,
    KeyEvent.KEYCODE_ESCAPE,
    -> SubtitleMoveKey.Done
    else -> null
}

/** Between two steps of a held key: at most about 15 a second. */
private const val REPEAT_INTERVAL_MS = 66L

/**
 * The keys of a remote or keyboard while the subtitles are being moved. A press belongs to
 * whoever got its start: the end of the one that began the move, or of one
 * held since, isn't an answer to it.
 */
class SubtitleMoveKeys {
    private var donePress = NO_PRESS
    private var nextRepeat = 0L

    /** What the key event does; null when it has no part in moving. */
    fun onKey(event: KeyEvent): Action? =
        onKey(event.keyCode, event.action, event.downTime, event.eventTime, event.repeatCount)

    internal fun onKey(keyCode: Int, action: Int, downTime: Long, eventTime: Long, repeatCount: Int): Action? {
        val key = subtitleMoveKey(keyCode) ?: return null
        return when {
            key != SubtitleMoveKey.Done ->
                if (action == KeyEvent.ACTION_DOWN && takesStep(eventTime, repeatCount)) Action.Move(key) else Action.Nothing
            action == KeyEvent.ACTION_DOWN -> {
                donePress = downTime
                Action.Nothing
            }
            action == KeyEvent.ACTION_UP && donePress == downTime -> {
                donePress = NO_PRESS
                Action.Done
            }
            else -> Action.Nothing
        }
    }

    private fun takesStep(eventTime: Long, repeatCount: Int): Boolean {
        if (repeatCount > 0 && eventTime < nextRepeat) return false
        // Counted from when the step was due, or uneven repeats would halve the pace.
        nextRepeat = maxOf(nextRepeat, eventTime - REPEAT_INTERVAL_MS) + REPEAT_INTERVAL_MS
        return true
    }

    sealed interface Action {
        data class Move(val key: SubtitleMoveKey) : Action
        data object Done : Action

        /** Part of a press that is ours: nobody else gets it. */
        data object Nothing : Action
    }

    private companion object {
        const val NO_PRESS = -1L
    }
}
