package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.Text
import kotlinx.coroutines.delay

/**
 * A name of at most [lines] lines. One that is longer rolls up in its own room
 * while [rolling], so all of it can be read: a pause, a line a second, time for
 * the end, and back. The text is laid out once for that and only moved.
 */
@Composable
internal fun TvRollingText(text: String, style: TextStyle, lines: Int, rolling: Boolean, modifier: Modifier = Modifier) {
    var overflows by remember(text, lines) { mutableStateOf(false) }
    val rolls = rolling && overflows
    Box(modifier.clipToBounds()) {
        var room by remember { mutableFloatStateOf(0f) }
        Text(
            text = text,
            style = style,
            maxLines = lines,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = {
                overflows = it.hasVisualOverflow
                room = it.size.height.toFloat()
            },
            modifier = Modifier.graphicsLayer { alpha = if (rolls) 0f else 1f },
        )
        if (rolls) {
            var full by remember(text) { mutableFloatStateOf(0f) }
            val rolled = remember(text) { Animatable(0f) }
            Text(
                text = text,
                style = style,
                onTextLayout = { full = it.size.height.toFloat() },
                modifier = Modifier
                    .matchParentSize()
                    .wrapContentHeight(Alignment.Top, unbounded = true)
                    .graphicsLayer { translationY = -rolled.value },
            )
            val hidden = full - room
            LaunchedEffect(hidden) {
                if (hidden <= 0f) return@LaunchedEffect
                val ms = (hidden / (room / lines) * LINE_MS).toInt().coerceAtLeast(LINE_MS)
                while (true) {
                    delay(START_MS)
                    rolled.animateTo(hidden, tween(ms, easing = LinearEasing))
                    delay(END_MS)
                    rolled.animateTo(0f, tween(BACK_MS))
                }
            }
        }
    }
}

private const val START_MS = 1_500L
private const val LINE_MS = 1_000
private const val END_MS = 2_500L
private const val BACK_MS = 400
