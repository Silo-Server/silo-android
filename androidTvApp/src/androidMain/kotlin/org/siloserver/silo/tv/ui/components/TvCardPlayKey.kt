package org.siloserver.silo.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import org.siloserver.silo.model.catalog.isAudiobookItemType

/** Starts a title straight from its card, at [resumePositionSeconds] or, without one, wherever it was left. */
internal fun interface TvCardPlay {
    fun play(contentId: String, type: String, resumePositionSeconds: Double?, libraryId: Int?)
}

/** What the remote's Play button does on a card. Null where a card must not start playback. */
internal val LocalTvCardPlay = staticCompositionLocalOf<TvCardPlay?> { null }

/** A book is one: Play starts its audiobook, or opens its page (see tvPlayTarget). */
private val DirectlyPlayableTypes = setOf("movie", "episode", "book")

/**
 * Starts this card's movie, episode or audiobook when the remote's Play or
 * Play/Pause button is pressed while it is focused, as on Apple TV. A series, a
 * box set or a collection has nothing single to start, so the button does
 * nothing there. On a page of one library, [libraryId] plays that library's
 * versions, as opening the title there does.
 *
 * Pass [positionSeconds] only from rows that reload after playback. A grid keeps
 * its loaded cards, so its position would take the viewer back to an older one.
 */
@Composable
internal fun Modifier.tvCardPlayKey(
    contentId: String,
    type: String,
    libraryId: Int?,
    positionSeconds: Double? = null,
): Modifier {
    val cardPlay = LocalTvCardPlay.current ?: return this
    if (type.lowercase() !in DirectlyPlayableTypes && !isAudiobookItemType(type)) return this
    return tvPlayKey(contentId) {
        // Zero would mean "start over"; without a position the player resumes by itself.
        cardPlay.play(contentId, type, positionSeconds?.takeIf { it > 0 }, libraryId)
    }
}

/**
 * Calls [onPlay] for a press of Play or Play/Pause. It waits for the release,
 * and takes the whole press, so the player that opens doesn't get the end of it
 * and pause. [key] is the item shown: a press that began on another one is dropped.
 */
@Composable
internal fun Modifier.tvPlayKey(key: Any?, onPlay: () -> Unit): Modifier {
    var pressed by remember(key) { mutableStateOf(false) }
    return onPreviewKeyEvent { event ->
        if (event.key != Key.MediaPlay && event.key != Key.MediaPlayPause) return@onPreviewKeyEvent false
        when (event.type) {
            // A repeat belongs to a press that may have begun on another item.
            KeyEventType.KeyDown -> if (event.nativeKeyEvent.repeatCount == 0) pressed = true
            KeyEventType.KeyUp -> if (pressed) {
                pressed = false
                onPlay()
            }
        }
        true
    }
}
