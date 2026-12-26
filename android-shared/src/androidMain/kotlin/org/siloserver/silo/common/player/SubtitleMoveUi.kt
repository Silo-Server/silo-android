package org.siloserver.silo.common.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import org.siloserver.silo.common.settings.SubtitlePositionEditor
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlin.math.abs
import kotlin.math.roundToInt

/** What the subtitle menus in the player show about the position, and do with it. */
class SubtitlePositionControls(
    val placement: SubtitlePlacement,
    /** The height the text is at, also when none was chosen. */
    val height: Int,
    /** False on a server that can't store a free position: only Reset is left. */
    val canMove: Boolean,
    /** The subtitle on screen has a place of its own, so there is nothing to move. */
    val fixed: Boolean,
    val onMoveOnPicture: () -> Unit,
    val onChange: ((SubtitlePlacement) -> SubtitlePlacement) -> Unit,
    val onReset: () -> Unit,
)

/** Null while there is nothing to offer. [menu] is what is open: the height is measured again for each. */
@Composable
fun rememberSubtitlePositionControls(
    editor: SubtitlePositionEditor,
    menu: Any?,
    fixed: Boolean,
    heightOf: (SubtitlePlacement) -> Int,
    onMoveOnPicture: () -> Unit,
): SubtitlePositionControls? {
    val placement by editor.placement.collectAsState()
    val canMove by editor.supported.collectAsState()
    val height = remember(placement, menu) { heightOf(placement) }
    if (!rememberOffersSubtitlePosition(placement, canMove, menu)) return null
    return SubtitlePositionControls(placement, height, canMove, fixed, onMoveOnPicture, editor::move, editor::reset)
}

/**
 * Whether a menu has anything to offer about the position. A server that can't
 * store a free one still lets the viewer undo an older preset. Stays true for
 * as long as [menu] does, so Reset doesn't take the focused row away.
 */
@Composable
fun rememberOffersSubtitlePosition(placement: SubtitlePlacement, canMove: Boolean, menu: Any? = Unit): Boolean {
    val hadPreset = remember(menu) { mutableStateOf(false) }
    if (placement.position != SubtitlePositionPreset.Bottom) hadPreset.value = true
    return canMove || hadPreset.value
}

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
