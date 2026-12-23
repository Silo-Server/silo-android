package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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

        val side = remember(press) { DialogSideHolder() }
        // A full window shares the activity's coordinates. Android still dims the
        // activity and handles Back, but outside taps now land inside this window.
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.matchParentSize().pointerInput(onDismissRequest) {
                detectTapGestures { onDismissRequest() }
            })
            Box(
                Modifier.safeDrawingPadding()
                    .padding(horizontal = 22.dp, vertical = verticalMargin)
                    .placeDialog(press, side)
                    .trackMenuPress(),
            ) {
                content()
            }
        }
    }
}

private enum class DialogSide { Below, Above, Right, Left, Over }

private class DialogSideHolder(var side: DialogSide? = null)

/**
 * Opens the card beside the tap. It stays on the side it opened on, so a list
 * that loads or a keyboard that opens slides the card instead of flipping it.
 */
private fun Modifier.placeDialog(press: IntOffset?, holder: DialogSideHolder) = layout { measurable, constraints ->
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
            val below = point.y + gap
            val above = point.y - gap - card.height
            val right = point.x + gap
            val left = point.x - gap - card.width
            val side = holder.side ?: when {
                below <= maxY -> DialogSide.Below
                above >= 0 -> DialogSide.Above
                right <= maxX -> DialogSide.Right
                left >= 0 -> DialogSide.Left
                else -> DialogSide.Over
            }.also { holder.side = it }
            val x = when (side) {
                DialogSide.Right -> right
                DialogSide.Left -> left
                else -> point.x - card.width / 2
            }
            val y = when (side) {
                DialogSide.Below -> below
                DialogSide.Above -> above
                DialogSide.Over -> if (point.y <= height / 2) maxY else 0
                else -> point.y - card.height / 2
            }
            card.place(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
        }
    }
}
