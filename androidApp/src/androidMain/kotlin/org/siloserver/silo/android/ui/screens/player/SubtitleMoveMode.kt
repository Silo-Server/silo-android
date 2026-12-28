package org.siloserver.silo.android.ui.screens.player

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.player.SubtitleManager
import org.siloserver.silo.common.player.SubtitleMoveKey
import org.siloserver.silo.common.player.SubtitleMoveKeys
import org.siloserver.silo.common.player.SubtitleMoveLayout
import org.siloserver.silo.common.player.longestSubtitlePlacementLabels
import org.siloserver.silo.common.player.rememberSubtitleMoveView
import org.siloserver.silo.common.player.step
import org.siloserver.silo.common.player.subtitleMoveKey
import org.siloserver.silo.common.settings.SubtitlePositionEditor
import org.siloserver.silo.model.settings.SubtitlePlacement
import kotlin.math.abs

/**
 * Moves the subtitles by touch, buttons or a keyboard. Covers the player, so
 * no touch or key reaches playback until the viewer is done. The text itself
 * and its outline are drawn with the picture.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun SubtitleMoveMode(
    subtitleManager: SubtitleManager,
    editor: SubtitlePositionEditor,
    /** On a half-folded phone the bar has the lower half to itself. */
    barBelowVideo: Boolean,
    onDone: () -> Unit,
) {
    val view = rememberSubtitleMoveView(subtitleManager, editor)
    val title = stringResource(CommonR.string.player_subtitles_move_title)
    val canReset by editor.canReset.collectAsState()

    val step = { key: SubtitleMoveKey -> editor.step(key, subtitleManager) }

    // Android's Back, which newer versions don't deliver as a key.
    BackHandler(onBack = onDone)
    val focus = remember { FocusRequester() }
    val keys = remember { SubtitleMoveKeys() }
    LaunchedEffect(focus) { focus.requestFocus() }

    Box(
        Modifier
            .fillMaxSize()
            .semantics { paneTitle = title }
            .onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                // Enter presses the focused button, and Back has its own handler.
                if (subtitleMoveKey(native.keyCode) == SubtitleMoveKey.Done && native.keyCode != KeyEvent.KEYCODE_ESCAPE) {
                    return@onPreviewKeyEvent false
                }
                when (val action = keys.onKey(native)) {
                    null -> return@onPreviewKeyEvent false
                    is SubtitleMoveKeys.Action.Move -> step(action.key)
                    SubtitleMoveKeys.Action.Done -> onDone()
                    SubtitleMoveKeys.Action.Nothing -> Unit
                }
                true
            }
            .focusRequester(focus)
            .focusable(),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) { detectTapGestures { } }
                .pointerInput(subtitleManager, editor) {
                    var from: Pair<SubtitlePlacement, SubtitleMoveLayout>? = null
                    detectSubtitleDrag(
                        onStart = { from = subtitleManager.moveLayout.value?.let { editor.placement.value to it } },
                    ) { moved ->
                        val (placed, start) = from ?: return@detectSubtitleDrag
                        val height = subtitleManager.moveLayout.value?.text?.height() ?: start.text.height()
                        editor.move { start.dragged(placed, moved.x, moved.y, height) }
                    }
                },
        )
        SubtitleMoveBar(
            value = view.label,
            canReset = canReset,
            canMoveUpAndDown = view.layout?.canMoveUpAndDown != false,
            onStep = step,
            onReset = editor::reset,
            onDone = onDone,
            modifier = Modifier
                .align(if (view.textIsLow && !barBelowVideo) Alignment.TopCenter else Alignment.BottomCenter)
                .safeDrawingPadding()
                .padding(12.dp),
        )
    }
}

/** Two taps this close together are one double tap. */
private const val DOUBLE_TAP_MS = 400L

/**
 * Covers the player for a moment after the move: the second tap of a double
 * tap on Done isn't meant for the controls that come back under it.
 */
@Composable
internal fun SubtitleMoveJustEnded(onOver: () -> Unit) {
    LaunchedEffect(Unit) {
        delay(DOUBLE_TAP_MS)
        onOver()
    }
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } })
}

/**
 * One finger's drag: [onDrag] gets how far it is from where the drag began.
 * Fingers that join later don't count, also once the first one lifts. The
 * vertical part stays 0 until the finger has clearly left its level, so a
 * sideways drag leaves the height alone.
 */
internal suspend fun PointerInputScope.detectSubtitleDrag(onStart: () -> Unit, onDrag: (Offset) -> Unit) =
    awaitEachGesture {
        val down = awaitFirstDown()
        var moved = Offset.Zero
        val start = awaitTouchSlopOrCancellation(down.id) { change, overSlop ->
            change.consume()
            moved = overSlop
        }
        if (start?.id != down.id) return@awaitEachGesture
        onStart()
        fun hasLeftItsLevel(change: PointerInputChange) = abs(change.position.y - down.position.y) > viewConfiguration.touchSlop
        var vertical = hasLeftItsLevel(start)
        while (true) {
            onDrag(if (vertical) moved else moved.copy(y = 0f))
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            moved += change.positionChange()
            change.consume()
            if (hasLeftItsLevel(change)) vertical = true
        }
    }

@Composable
internal fun SubtitleMoveBar(
    value: String,
    canReset: Boolean,
    /** False for text that fills the height there is. */
    canMoveUpAndDown: Boolean,
    onStep: (SubtitleMoveKey) -> Unit,
    onReset: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(PlayerChrome.Smoke)
            // A touch beside a button isn't a drag of the text.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Every part can go to a line of its own, for large text and long words.
        FlowRow(horizontalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
            // Left is left in every language.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MOVE_BUTTONS.forEach { (key, icon, label) ->
                        PlayerIconDisc(icon = icon, contentDescription = stringResource(label), enabled = key.up == 0 || canMoveUpAndDown, onClick = { onStep(key) })
                    }
                }
            }
            // As wide as the longest place, or the arrows would slip from under
            // the finger that taps them.
            Box(Modifier.widthIn(min = 128.dp).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                longestSubtitlePlacementLabels().forEach {
                    Text(it, style = PlayerType.Value, modifier = Modifier.alpha(0f).clearAndSetSemantics { })
                }
                Text(
                    text = value,
                    style = PlayerType.Value.copy(color = PlayerChrome.Paper),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            MoveBarButton(stringResource(CommonR.string.player_subtitles_move_reset), onReset, enabled = canReset)
            MoveBarButton(stringResource(CommonR.string.common_done), onDone)
        }
        Text(
            text = stringResource(CommonR.string.player_subtitles_move_hint),
            style = PlayerType.Footnote,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun MoveBarButton(label: String, onClick: () -> Unit, enabled: Boolean = true) {
    Text(
        text = label,
        style = PlayerType.RowTitle,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.4f)
            .heightIn(min = 48.dp)
            .wrapContentHeight()
            .padding(horizontal = 10.dp),
    )
}

// Not the auto-mirrored arrows: these point where the text goes.
@Suppress("DEPRECATION")
private val MOVE_BUTTONS = listOf(
    Triple(SubtitleMoveKey.Left, Icons.Rounded.KeyboardArrowLeft, CommonR.string.player_subtitles_move_left),
    Triple(SubtitleMoveKey.Down, Icons.Rounded.KeyboardArrowDown, CommonR.string.player_subtitles_move_down),
    Triple(SubtitleMoveKey.Up, Icons.Rounded.KeyboardArrowUp, CommonR.string.player_subtitles_move_up),
    Triple(SubtitleMoveKey.Right, Icons.Rounded.KeyboardArrowRight, CommonR.string.player_subtitles_move_right),
)
