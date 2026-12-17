package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun SiloDialogWindow(
    onDismissRequest: () -> Unit,
    compact: Boolean,
    press: IntOffset?,
    verticalMargin: Dp = 22.dp,
    content: @Composable () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = !compact),
    ) {
        if (!compact) {
            content()
            return@Dialog
        }

        // A full window shares the activity's coordinates. Android still dims the
        // activity and handles Back, but outside taps now land inside this window.
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.matchParentSize().pointerInput(onDismissRequest) {
                detectTapGestures { onDismissRequest() }
            })
            Box(
                Modifier.safeDrawingPadding()
                    .padding(horizontal = 22.dp, vertical = verticalMargin)
                    .placeDialog(press)
                    .trackMenuPress(),
            ) {
                content()
            }
        }
    }
}

private fun Modifier.placeDialog(press: IntOffset?) = layout { measurable, constraints ->
    val card = measurable.measure(constraints)
    val width = constraints.maxWidth
    val height = constraints.maxHeight
    val gap = 8.dp.roundToPx()
    layout(width, height) {
        val origin = coordinates?.positionInWindow()?.round()
        val maxX = width - card.width
        val maxY = height - card.height
        if (press == null || origin == null) {
            card.place(maxX / 2, maxY / 2)
        } else {
            val point = press - origin
            val x = (point.x - card.width / 2).coerceIn(0, maxX)
            val y = (point.y - card.height / 2).coerceIn(0, maxY)
            val below = point.y + gap
            val above = point.y - gap - card.height
            val right = point.x + gap
            val left = point.x - gap - card.width
            when {
                below <= maxY -> card.place(x, below.coerceAtLeast(0))
                above >= 0 -> card.place(x, above.coerceAtMost(maxY))
                right <= maxX -> card.place(right.coerceAtLeast(0), y)
                left >= 0 -> card.place(left.coerceAtMost(maxX), y)
                else -> card.place(x, if (point.y <= height / 2) maxY else 0)
            }
        }
    }
}
