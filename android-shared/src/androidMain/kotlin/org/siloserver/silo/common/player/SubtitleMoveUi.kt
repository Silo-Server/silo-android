package org.siloserver.silo.common.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R
import org.siloserver.silo.model.settings.SubtitlePlacement
import kotlin.math.abs
import kotlin.math.roundToInt

/** The position in words: "Normal place", "Height 40" or "Height 40, left 5". */
@Composable
fun subtitlePlacementLabel(placement: SubtitlePlacement, height: Int = placement.shownHeight): String {
    val x = placement.x ?: 0
    return when {
        placement.isDefault -> stringResource(R.string.player_subtitles_move_defaultPlace)
        x < 0 -> stringResource(R.string.player_subtitles_move_valueLeft, height, abs(x))
        x > 0 -> stringResource(R.string.player_subtitles_move_valueRight, height, x)
        else -> stringResource(R.string.player_subtitles_move_valueHeight, height)
    }
}

/**
 * Outlines the text being moved and, faintly, its usual place. Goes over the
 * player view, at the same size.
 */
@Composable
fun SubtitleMoveOutlines(layout: SubtitleMoveLayout, modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxSize()) {
        if (layout.usualPlace != layout.text) {
            outline(
                layout.usualPlace,
                Color.White.copy(alpha = 0.35f),
                Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))),
            )
        }
        outline(layout.text, Color.White.copy(alpha = 0.9f), Stroke(2.dp.toPx()))
    }
}

private fun DrawScope.outline(rect: android.graphics.Rect, color: Color, stroke: Stroke) {
    val space = 6.dp.toPx()
    drawRoundRect(
        color = color,
        topLeft = Offset(rect.left - space, rect.top - space),
        size = Size(rect.width() + space * 2, rect.height() + space * 2),
        cornerRadius = CornerRadius(8.dp.toPx()),
        style = stroke,
    )
}

/**
 * Puts [content], a preview of the subtitle text, where [placement] puts
 * subtitles in the player. Needs a bounded size.
 */
@Composable
fun SubtitlePlacementPreview(placement: SubtitlePlacement, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val x = placement.x ?: 0
        val text = measurables.map {
            it.measure(Constraints(maxWidth = (freeLineWidth(x, 0f) * width).roundToInt(), maxHeight = height))
        }
        layout(width, height) {
            text.forEach {
                it.place(
                    x = (width * (50 + x) / 100f - it.width / 2f).roundToInt(),
                    y = freeStackTop(placement.shownHeight, it.height.toFloat(), 0f, height.toFloat()).roundToInt(),
                )
            }
        }
    }
}
