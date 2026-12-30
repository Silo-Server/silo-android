package org.siloserver.silo.common.player

import android.graphics.Point
import android.view.WindowManager
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R
import org.siloserver.silo.common.settings.SubtitlePositionEditor
import org.siloserver.silo.common.settings.SubtitlePositionFailure
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.settings.SubtitleFontSizePreset
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What a menu shows about the subtitle position, and does with it. */
class SubtitlePositionControls(
    val placement: SubtitlePlacement,
    private val height: SubtitleHeight,
    /** False on a server that can't store a move: only the presets are offered. */
    val offersMove: Boolean,
    /** Why the subtitle on screen can't be moved, or null when it can. */
    private val fixedPlace: FixedSubtitlePlace?,
    /** There is a move to undo. */
    val canReset: Boolean,
    /** Uses a preset, which ends a move unless the subtitle on screen can't be moved. */
    val onPreset: (SubtitlePositionPreset) -> Unit,
    private val onMove: ((SubtitlePlacement) -> SubtitlePlacement) -> Unit,
    val onReset: () -> Unit,
    /** Moves the text on the picture itself; null where there is none. */
    val onMoveOnPicture: (() -> Unit)? = null,
    /** Measures [height] again: another line can have come up since the menu opened. */
    private val heightNow: (SubtitlePlacement) -> SubtitleHeight = { height },
) {
    /** The subtitle on screen can be moved. */
    val canMove: Boolean get() = offersMove && fixedPlace == null

    val canMoveUpAndDown: Boolean get() = canMove && height.canChange

    /** The preset in use; null while the text is somewhere else. */
    val preset: SubtitlePositionPreset? get() = shownPlacement.position.takeUnless { shownPlacement.isMoved }

    /** The height the text is at, also when none was chosen. */
    val shownHeight: Int get() = height.value.coerceIn(SubtitlePlacement.Y_RANGE)

    val shownShift: Int get() = shownPlacement.x ?: 0

    /** Where the subtitle on screen is: one that can't be moved stays at the preset. */
    val shownPlacement: SubtitlePlacement get() = if (canMove) placement else placement.unmoved()

    /** Says why the subtitle on screen can't be moved. */
    @get:StringRes
    val fixedReason: Int?
        get() = when (fixedPlace) {
            null -> null
            FixedSubtitlePlace.Image -> R.string.player_subtitles_move_unavailableImage
            FixedSubtitlePlace.Authored -> R.string.player_subtitles_move_unavailableTrack
        }

    fun step(right: Int = 0, up: Int = 0) = onMove {
        val now = heightNow(it)
        it.movedBy(right, if (now.canChange) up else 0, now.value)
    }

    /** Choosing the height the preset has the text at already isn't a move, nor is one for text that can't go up or down. */
    fun moveToHeight(value: Int) = onMove {
        if ((it.y == null && value == shownHeight) || !heightNow(it).canChange) it else it.atHeight(value)
    }

    fun shiftTo(value: Int) = onMove { it.shiftedTo(value) }
}

/** The controls of a player menu. [menu] is what is open: the height is measured again for each. */
@Composable
fun rememberSubtitlePositionControls(
    editor: SubtitlePositionEditor,
    menu: Any?,
    fixedPlace: FixedSubtitlePlace?,
    heightOf: (SubtitlePlacement) -> SubtitleHeight,
    onMoveOnPicture: () -> Unit,
): SubtitlePositionControls {
    val placement by editor.placement.collectAsState()
    val shown = if (fixedPlace == null) placement else placement.unmoved()
    val height = remember(shown, menu) { heightOf(shown) }
    return subtitlePositionControls(editor, placement, height, fixedPlace, onMoveOnPicture, heightOf)
}

/**
 * What a settings page shows about the subtitle position. [failure] is what
 * went wrong with the last change, [presetHeight] where the player has the preset.
 */
class SubtitlePositionSettings(
    val controls: SubtitlePositionControls,
    val failure: SubtitlePositionFailure?,
    val presetHeight: Int,
)

/**
 * The position on a settings page, where no subtitle is on screen: a move
 * starts where the preset has text of [fontSize] in a player on this screen
 * held sideways, the way films play, however it is held now.
 * Saves a move still waiting when the page closes. [titleSafe] as in
 * [SubtitlePlacement.shownHeight].
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun rememberSubtitlePositionSettings(
    editor: SubtitlePositionEditor,
    presentation: AndroidSubtitlePresentation,
    fontSize: SubtitleFontSizePreset,
    titleSafe: Float = 0f,
): SubtitlePositionSettings {
    DisposableEffect(editor) {
        onDispose {
            editor.flush()
            // Said on this page; the player shouldn't say it again later.
            editor.dismissFailure()
        }
    }
    val placement by editor.placement.collectAsState()
    val failure by editor.failure.collectAsState()
    val screen = sidewaysScreenSize()
    val metrics = LocalResources.current.displayMetrics
    val presetHeight = remember(placement.position, screen, presentation, fontSize, titleSafe, metrics) {
        val textSizePx = androidSubtitleTextSize(presentation, fontSize, screen.width, screen.height).px(metrics)
        presetHeightOnScreen(placement.position, screen.width, screen.height, textSizePx, titleSafe)
    }
    return SubtitlePositionSettings(
        subtitlePositionControls(editor, placement, SubtitleHeight(placement.y ?: presetHeight)), failure, presetHeight,
    )
}

/** The whole screen, also when the app has only a part of it. */
@Composable
private fun sidewaysScreenSize(): IntSize {
    val context = LocalContext.current
    // Another one after unfolding.
    val configuration = LocalConfiguration.current
    return remember(context, configuration) {
        val size = Point()
        @Suppress("DEPRECATION") // What replaces it needs Android 11.
        context.getSystemService(WindowManager::class.java).defaultDisplay.getRealSize(size)
        IntSize(max(size.x, size.y), min(size.x, size.y))
    }
}

@Composable
private fun subtitlePositionControls(
    editor: SubtitlePositionEditor,
    placement: SubtitlePlacement,
    height: SubtitleHeight,
    fixedPlace: FixedSubtitlePlace? = null,
    onMoveOnPicture: (() -> Unit)? = null,
    heightNow: (SubtitlePlacement) -> SubtitleHeight = { height },
): SubtitlePositionControls {
    val supported by editor.supported.collectAsState()
    val canReset by editor.canReset.collectAsState()
    return SubtitlePositionControls(
        placement = placement,
        height = height,
        offersMove = supported,
        fixedPlace = fixedPlace,
        canReset = canReset,
        onPreset = { editor.usePreset(it, keepMove = fixedPlace != null) },
        onMove = editor::move,
        onReset = editor::reset,
        onMoveOnPicture = onMoveOnPicture,
        heightNow = heightNow,
    )
}

/** Why the subtitle on screen can't be moved. A live track is drawn over a burned-in one. */
fun fixedSubtitlePlace(drawn: FixedSubtitlePlace?, playing: SubtitleIdentity?, hasLiveTrack: Boolean): FixedSubtitlePlace? =
    drawn ?: FixedSubtitlePlace.Authored.takeIf { playing is SubtitleIdentity.ServerBurnIn && !hasLiveTrack }

/** Says what went wrong with the last change. */
@get:StringRes
val SubtitlePositionFailure.message: Int
    get() = when (this) {
        SubtitlePositionFailure.Save -> R.string.player_subtitles_move_saveFailed
        SubtitlePositionFailure.Clear -> R.string.player_subtitles_move_clearFailed
        SubtitlePositionFailure.Reset -> R.string.player_subtitles_move_resetFailed
    }

/**
 * What a player does with the position for as long as it is up: keeps
 * moved text where [editor] has it, saves a move still waiting when it closes,
 * and tells the viewer once about one that couldn't be saved.
 * Picture-in-Picture has no room for a free position.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun SubtitlePositionEffects(
    subtitleManager: SubtitleManager,
    editor: SubtitlePositionEditor,
    inPictureInPicture: Boolean,
    onFailed: (message: Int) -> Unit,
) {
    LaunchedEffect(subtitleManager, inPictureInPicture) { subtitleManager.freePositionEnabled = !inPictureInPicture }
    val placement by editor.placement.collectAsState()
    LaunchedEffect(subtitleManager, placement) { subtitleManager.placement = placement }
    DisposableEffect(editor) { onDispose { editor.flush() } }
    val report by rememberUpdatedState(onFailed)
    LaunchedEffect(editor) {
        editor.failure.collect { failure ->
            if (failure == null) return@collect
            report(failure.message)
            editor.dismissFailure()
        }
    }
}

/** What a player's move mode shows: [layout] is null while no text is laid out. */
class SubtitleMoveView(val layout: SubtitleMoveLayout?, val placement: SubtitlePlacement) {
    /** The text is in the lower half of the player, so the bar goes in the upper one. */
    val textIsLow: Boolean = layout?.let { it.text.exactCenterY() > it.pane.height / 2f } ?: true

    val label: String
        @Composable get() = subtitlePlacementLabel(placement)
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
fun SubtitlePositionEditor.step(key: SubtitleMoveKey, subtitleManager: SubtitleManager) {
    val layout = subtitleManager.moveLayout.value
    val up = if (layout?.canMoveUpAndDown == false) 0 else key.up
    move { it.movedBy(key.right, up, layout?.height ?: it.shownHeight(subtitleManager.titleSafeFraction)) }
}

/** The position in words: "Bottom", "Height 40", "Height 40, left 5" or "Left 5". */
@Composable
fun subtitlePlacementLabel(placement: SubtitlePlacement): String {
    val x = placement.x ?: 0
    val y = placement.y
    return when {
        !placement.isMoved -> stringResource(
            when (placement.position) {
                SubtitlePositionPreset.Bottom -> R.string.player_subtitles_position_bottom
                SubtitlePositionPreset.LowerThird -> R.string.player_subtitles_position_lowerThird
                SubtitlePositionPreset.Top -> R.string.player_subtitles_position_top
            },
        )
        y == null && x < 0 -> stringResource(R.string.player_subtitles_move_valueOnlyLeft, abs(x))
        y == null -> stringResource(R.string.player_subtitles_move_valueOnlyRight, x)
        x < 0 -> stringResource(R.string.player_subtitles_move_valueLeft, y, abs(x))
        x > 0 -> stringResource(R.string.player_subtitles_move_valueRight, y, x)
        else -> stringResource(R.string.player_subtitles_move_valueHeight, y)
    }
}

/**
 * The longest labels [subtitlePlacementLabel] gives. Room kept for all of them
 * keeps what is beside the label from moving while it changes.
 */
@Composable
fun longestSubtitlePlacementLabels(): List<String> = (
    SubtitlePositionPreset.entries.map { SubtitlePlacement(it) } +
        SubtitlePlacement(x = SubtitlePlacement.X_RANGE.first, y = SubtitlePlacement.Y_RANGE.last) +
        SubtitlePlacement(x = SubtitlePlacement.X_RANGE.last, y = SubtitlePlacement.Y_RANGE.last)
    ).map { subtitlePlacementLabel(it) }

/**
 * Outlines the text being moved, faintly its usual place, and the limits it
 * can be moved in. Goes over what the text is drawn in, at the same size.
 */
@Composable
fun SubtitleMoveOutlines(layout: SubtitleMoveLayout, modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxSize()) {
        val pane = layout.pane
        drawRect(
            color = Color.White.copy(alpha = 0.25f),
            topLeft = Offset(pane.left, 0f),
            size = Size(pane.width, pane.height),
            style = Stroke(1.dp.toPx()),
        )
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
 * subtitles in the player. Needs a bounded size, which stands for the whole
 * player: at height 0 the text is at its bottom edge. [titleSafe] as in
 * [SubtitlePlacement.shownHeight]. With [presetInPlayer], the height the
 * player has the preset at, a moved text is drawn as [heightInPreview] says.
 * A preview too short for the player's distances gives [presetMargin]: its
 * presets keep that far from the edges and count the text as one line.
 */
@Composable
fun SubtitlePlacementPreview(
    placement: SubtitlePlacement,
    modifier: Modifier = Modifier,
    titleSafe: Float = 0f,
    presetInPlayer: Int? = null,
    presetMargin: Dp? = null,
    content: @Composable () -> Unit,
) {
    Layout(content, modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val x = placement.x ?: 0
        val text = measurables.map {
            it.measure(Constraints(maxWidth = (freeLineWidth(x) * width).roundToInt(), maxHeight = height))
        }
        val textHeight = text.maxOf { it.height }
        val room = (height - textHeight).toFloat()
        val unmoved = placement.unmoved()
        val preset = when {
            // A sample that fills the preview says nothing about a line in the player.
            room <= 0f -> unmoved.shownHeight(titleSafe).toFloat()
            presetMargin == null -> unmoved.shownHeight(titleSafe, textHeight / height.toFloat()).toFloat()
            else -> {
                val margin = presetMargin.toPx()
                (margin + unmoved.shownHeight(titleSafe) / 100f * (room - 2 * margin)) / room * 100f
            }
        }.coerceIn(0f, 100f)
        val moved = placement.y
        val shown = when {
            moved == null -> preset
            presetInPlayer == null -> moved.toFloat()
            else -> heightInPreview(moved, presetInPlayer, preset)
        }
        layout(width, height) {
            text.forEach {
                it.place(
                    x = (width * (50 + x) / 100f - it.width / 2f).roundToInt(),
                    y = freeStackTop(shown, it.height.toFloat(), height.toFloat()).roundToInt(),
                )
            }
        }
    }
}
