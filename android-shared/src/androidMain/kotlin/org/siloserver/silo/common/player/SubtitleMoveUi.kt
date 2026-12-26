package org.siloserver.silo.common.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import org.siloserver.silo.model.playback.SubtitleIdentity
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
    /** The subtitle on screen has a place of its own or is part of the video, so there is nothing to move. */
    val fixed: Boolean,
    val onMoveOnPicture: () -> Unit,
    val onChange: ((SubtitlePlacement) -> SubtitlePlacement) -> Unit,
    val onReset: () -> Unit,
)

/**
 * Null while there is nothing to offer. [menu] is what is open: the height is
 * measured again for each. A live track is drawn over a burned-in one.
 */
@Composable
fun rememberSubtitlePositionControls(
    editor: SubtitlePositionEditor,
    menu: Any?,
    fixedPlace: Boolean,
    playing: SubtitleIdentity?,
    hasLiveTrack: Boolean,
    heightOf: (SubtitlePlacement) -> Int,
    onMoveOnPicture: () -> Unit,
): SubtitlePositionControls? {
    val placement by editor.placement.collectAsState()
    val canMove by editor.supported.collectAsState()
    val height = remember(placement, menu) { heightOf(placement) }
    if (!rememberOffersSubtitlePosition(placement, canMove, menu)) return null
    val fixed = fixedPlace || (playing is SubtitleIdentity.ServerBurnIn && !hasLiveTrack)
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

/**
 * What a player does with the position for as long as it is up: saves a move
 * still waiting when it closes, and tells the viewer once about one that
 * couldn't be saved. Picture-in-Picture has no room for a free position.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun SubtitlePositionEffects(
    subtitleManager: SubtitleManager,
    editor: SubtitlePositionEditor,
    inPictureInPicture: Boolean,
    onSaveFailed: () -> Unit,
) {
    LaunchedEffect(subtitleManager, inPictureInPicture) { subtitleManager.freePositionEnabled = !inPictureInPicture }
    DisposableEffect(editor) { onDispose { editor.flush() } }
    val saveFailed by rememberUpdatedState(onSaveFailed)
    LaunchedEffect(editor) {
        editor.saveFailed.collect { failed ->
            if (!failed) return@collect
            saveFailed()
            editor.dismissSaveFailed()
        }
    }
}

/** What a player's move mode shows: [layout] is null while no text is laid out. */
class SubtitleMoveView(val layout: SubtitleMoveLayout?, val placement: SubtitlePlacement) {
    /** The text is in the lower half of the picture, so the bar goes in the upper one. */
    val textIsLow: Boolean = layout?.let { it.text.centerY() > it.pane.centerY() } ?: true

    val label: String
        @Composable get() = subtitlePlacementLabel(placement, placement.y ?: layout?.height ?: placement.shownHeight)
}

/** Keeps a sample line on screen while the subtitles are being moved, and saves the move at the end. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun rememberSubtitleMoveView(subtitleManager: SubtitleManager, editor: SubtitlePositionEditor): SubtitleMoveView {
    val sample = stringResource(R.string.player_subtitles_move_sample)
    DisposableEffect(subtitleManager, editor, sample) {
        subtitleManager.moveSample = sample
        onDispose {
            subtitleManager.moveSample = null
            editor.flush()
        }
    }
    val layout by subtitleManager.moveLayout.collectAsState()
    val placement by editor.placement.collectAsState()
    return SubtitleMoveView(layout, placement)
}

/** One step the way [key] points, from the height the text is at now. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun SubtitlePositionEditor.step(key: SubtitleMoveKey, subtitleManager: SubtitleManager) = move { placement ->
    placement.movedBy(key.right, key.up, subtitleManager.moveLayout.value?.height ?: placement.shownHeight)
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
 * The longest labels [subtitlePlacementLabel] gives. Room kept for all of them
 * keeps what is beside the label from moving while it changes.
 */
@Composable
fun longestSubtitlePlacementLabels(): List<String> = listOf(
    SubtitlePlacement.DEFAULT,
    SubtitlePlacement(x = SubtitlePlacement.X_RANGE.first, y = SubtitlePlacement.Y_RANGE.last),
    SubtitlePlacement(x = SubtitlePlacement.X_RANGE.last, y = SubtitlePlacement.Y_RANGE.last),
).map { subtitlePlacementLabel(it) }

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
