package org.siloserver.silo.android.ui.screens.detail

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.android.ui.theme.SiloDetailActionControl
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.RatingEntry
import org.siloserver.silo.common.ui.RatingStar
import org.siloserver.silo.common.ui.RatingStarColor
import org.siloserver.silo.common.ui.WholeTokenRow
import org.siloserver.silo.common.ui.adjustableRating
import org.siloserver.silo.common.ui.display
import org.siloserver.silo.common.ui.drawRatingStar
import org.siloserver.silo.common.ui.isRatingPending
import org.siloserver.silo.model.catalog.DisplayRating
import org.siloserver.silo.model.catalog.RatingScore
import org.siloserver.silo.repository.TitleRatings

/** The viewer's own rating as a movie or series page's hero draws it. */
internal data class TitleRating(
    val saved: RatingScore,
    /** Dims the chip until the server has the rating. */
    val isSaving: Boolean,
    /** Marks the chip while the title is watched but unrated. */
    val isWatched: Boolean,
    val editor: TitleRatingEditor,
)

/** Null on pages that can't be rated: episodes, books, requests, box sets. */
internal val LocalTitleRating = compositionLocalOf<TitleRating?> { null }

/**
 * What the rating control shows and what each action saves. The closed chip
 * opens a row of stars with a draft. Nothing is saved while the row is open,
 * so one visit saves at most once: Done, a tap outside and leaving the page
 * save the draft.
 */
@Stable
internal class TitleRatingEditor(
    private val owner: () -> TitleRatings.Owner,
    private val save: (Int?, TitleRatings.Owner) -> Unit,
) {
    /** A removal that Undo can still restore. */
    class Removal(val previous: RatingScore, val owner: TitleRatings.Owner)

    var isOpen by mutableStateOf(false)
        private set
    var draft by mutableStateOf(RatingScore.None)
        private set
    var removal by mutableStateOf<Removal?>(null)
        private set
    private var original = RatingScore.None

    /** Who opened the row. Switching profile closes the page, which must not save this draft for the next one. */
    private var openedBy: TitleRatings.Owner? = null

    /** The page and the open row, to tell a tap outside the row. */
    var page: LayoutCoordinates? = null
    var row: LayoutCoordinates? = null

    fun open(saved: RatingScore) {
        openedBy = owner()
        original = saved
        draft = saved
        removal = null
        isOpen = true
    }

    fun change(score: RatingScore) {
        if (isOpen) draft = score
    }

    /** Closes the row and saves the draft; an unchanged one saves nothing. */
    fun commit() {
        if (!isOpen) return
        isOpen = false
        val owner = openedBy ?: return
        when {
            draft == original -> Unit
            draft.isRated -> save(draft.value, owner)
            else -> remove(owner)
        }
    }

    /** Closes the row and removes the saved rating. */
    fun clear() {
        if (!isOpen) return
        isOpen = false
        openedBy?.takeIf { original.isRated }?.let(::remove)
    }

    fun cancel() {
        isOpen = false
    }

    fun undo(removal: Removal) {
        if (this.removal !== removal) return
        this.removal = null
        save(removal.previous.value, removal.owner)
    }

    fun dismiss(removal: Removal) {
        if (this.removal === removal) this.removal = null
    }

    private fun remove(owner: TitleRatings.Owner) {
        removal = Removal(original, owner)
        save(null, owner)
    }

    internal fun isInRow(position: Offset): Boolean {
        val page = page?.takeIf { it.isAttached } ?: return false
        val row = row?.takeIf { it.isAttached } ?: return false
        return page.localBoundingBoxOf(row).contains(position)
    }
}

/** Saves an open rating row on a tap anywhere else on the page, which still does what it does. */
internal fun Modifier.savesRatingOnOutsideTap(editor: TitleRatingEditor): Modifier =
    onGloballyPositioned { editor.page = it }.pointerInput(editor) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!editor.isOpen || editor.isInRow(down.position)) return@awaitEachGesture
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                // A scroll leaves the row open.
                if (change == null || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                if (change.changedToUpIgnoreConsumed()) {
                    editor.commit()
                    break
                }
            }
        }
    }

/** "Rating removed" with Undo, and why a rating was not saved. */
@Composable
internal fun TitleRatingMessages(
    editor: TitleRatingEditor,
    isRated: Boolean,
    failure: TitleRatings.Failure?,
    onFailureShown: (TitleRatings.Failure) -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = remember { SnackbarHostState() }
    // A removal the server refused puts the rating back, and there is nothing to undo.
    val removal = editor.removal.takeUnless { isRated }
    val removedText = stringResource(CommonR.string.detail_rating_removed)
    val undoText = stringResource(CommonR.string.detail_rating_undo)
    val undoMillis = LocalAccessibilityManager.current
        ?.calculateRecommendedTimeoutMillis(UndoMillis, containsText = true, containsControls = true)
        ?: UndoMillis
    LaunchedEffect(removal) {
        if (removal == null) return@LaunchedEffect
        val result = withTimeoutOrNull(undoMillis) {
            host.showSnackbar(removedText, undoText, duration = SnackbarDuration.Indefinite)
        }
        if (result == SnackbarResult.ActionPerformed) editor.undo(removal) else editor.dismiss(removal)
    }
    val failureText = failure?.let { it.reason?.text() ?: stringResource(CommonR.string.detail_rating_saveFailed) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(failure) {
        if (failure == null || failureText == null) return@LaunchedEffect
        // Only a message that had its time on screen counts as shown.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            host.showSnackbar(failureText, duration = SnackbarDuration.Long)
            onFailureShown(failure)
        }
    }
    SnackbarHost(host, modifier)
}

private const val UndoMillis = 5_000L

/**
 * The hero line under the facts: the external scores, then the rating chip,
 * which opens into the star row in place. Both have the same height, so
 * nothing below moves, and scores drop from the end before the chip does.
 */
@Composable
internal fun TitleRatingLine(
    ratings: List<DisplayRating>,
    rating: TitleRating,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.Center,
) {
    AnimatedContent(
        targetState = rating.editor.isOpen,
        // The old layout clears before the new one shows, so scores and stars never overlap.
        transitionSpec = {
            fadeIn(tween(durationMillis = 160, delayMillis = 60)) togetherWith fadeOut(tween(80)) using null
        },
        contentAlignment = alignment,
        label = "titleRating",
        modifier = modifier.fillMaxWidth().lettingTouchTargetsOverflow(),
    ) { open ->
        Box(Modifier.fillMaxWidth().heightIn(min = TouchTarget), contentAlignment = alignment) {
            if (open) {
                TitleRatingRow(rating.editor)
            } else {
                val style = detailRatingStyle()
                WholeTokenRow(spacing = DetailRatingSpacing) {
                    ratings.forEach { RatingEntry(rating = it, style = style, modifier = Modifier.dropFirst()) }
                    TitleRatingChip(rating)
                }
            }
        }
    }
}

/** "Rate", outlined in gold once the title is watched, or "You ★ 4.5" when rated. */
@Composable
private fun TitleRatingChip(rating: TitleRating) {
    val score = rating.saved
    val nudges = rating.isWatched && !score.isRated
    // On a card's provisional page the chip only holds its place.
    val ready = LocalDetailActionsReady.current
    val alpha by animateFloatAsState(
        targetValue = if (!ready) 0f else if (isRatingPending(rating.isSaving)) DetailActionDisabledAlpha else 1f,
        label = "titleRatingChip",
    )
    val value = score.display()
    val label = if (score.isRated) {
        stringResource(CommonR.string.detail_rating_a11y_yours, value)
    } else {
        stringResource(CommonR.string.detail_rating_a11y_rateThis)
    }
    Box(
        modifier = Modifier
            .alpha(alpha)
            .clip(CircleShape)
            .clickable(enabled = ready, role = Role.Button) { rating.editor.open(score) }
            .heightIn(min = TouchTarget)
            .clearAndSetSemantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .then(
                    if (score.isRated) {
                        Modifier.padding(horizontal = 4.dp)
                    } else {
                        Modifier
                            .background(if (nudges) Color.Black.copy(alpha = 0.35f) else Color.Transparent, CircleShape)
                            .border(1.dp, if (nudges) RatingStarColor else DetailPrimaryText.copy(alpha = 0.3f), CircleShape)
                            .padding(horizontal = 12.dp)
                    },
                )
                .heightIn(min = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (score.isRated) {
                Text(
                    text = stringResource(CommonR.string.detail_rating_you),
                    color = DetailSecondaryText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
            RatingStar(
                fill = if (score.isRated) 1f else 0f,
                size = with(LocalDensity.current) { 16.sp.toDp() },
                outline = if (nudges) RatingStarColor else DetailSecondaryText,
            )
            Text(
                text = if (score.isRated) value else stringResource(CommonR.string.detail_rating_rate),
                color = if (score.isRated || nudges) DetailPrimaryText else DetailSecondaryText,
                fontSize = if (score.isRated) 16.sp else 14.sp,
                fontWeight = if (score.isRated) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

/** Clear, the stars, the draft's value and Done. */
@Composable
private fun TitleRatingRow(editor: TitleRatingEditor) {
    val draft = editor.draft
    RatingRowLayout(Modifier.onGloballyPositioned { editor.row = it }) {
        val removeLabel = stringResource(CommonR.string.detail_rating_a11y_remove)
        Box(
            // Keeps its place while there are no stars, so the track never shifts.
            modifier = Modifier
                .alpha(if (draft.isRated) 1f else 0f)
                .clip(CircleShape)
                .clickable(enabled = draft.isRated, role = Role.Button, onClick = editor::clear)
                .heightIn(min = TouchTarget)
                .clearAndSetSemantics { if (draft.isRated) contentDescription = removeLabel },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .background(SiloDetailActionControl, CircleShape)
                    .heightIn(min = 36.dp)
                    .widthIn(min = 52.dp)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(CommonR.string.detail_rating_clear),
                    color = DetailPrimaryText.copy(alpha = 0.85f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
        RatingTrack(editor)
        Text(
            text = if (draft.isRated) draft.display() else "",
            color = DetailPrimaryText,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            // The track says the value.
            modifier = Modifier.clearAndSetSemantics {},
        )
        val doneLabel = stringResource(CommonR.string.common_done)
        Box(
            modifier = Modifier
                .size(TouchTarget)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = editor::commit)
                .clearAndSetSemantics { contentDescription = doneLabel },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(36.dp).background(Color.White, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Check, contentDescription = null, tint = Color.Black, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/**
 * Lays out Clear, the track, the value and Done on one line. The stars shrink
 * first, then the value drops, and when large text still leaves the stars too
 * small to hit, the track moves to a line of its own.
 */
@Composable
private fun RatingRowLayout(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { (clear, track, value, done), constraints ->
        val gap = 6.dp.roundToPx()
        // Widths come from the items' own wishes, not their measured size: when a
        // parent only asks how tall this would be, every item measures full width.
        fun Measurable.natural(): Placeable =
            measure(Constraints(maxWidth = maxIntrinsicWidth(Constraints.Infinity).coerceAtMost(constraints.maxWidth)))
        val clearItem = clear.natural()
        val doneItem = done.natural()
        // Room for the widest value ("4.5"), so the row doesn't shift as it changes.
        val valueWidth = maxOf(30.dp.roundToPx(), value.maxIntrinsicWidth(Constraints.Infinity))
        val valueItem = value.natural()
        val fullTrack = (StarCell * RatingScore.STAR_COUNT).roundToPx()
        val smallestTrack = (SmallestStarCell * RatingScore.STAR_COUNT).roundToPx()
        val beside = constraints.maxWidth - clearItem.width - doneItem.width - 2 * gap
        val besideWithValue = beside - valueWidth - gap
        val showsValue = besideWithValue >= smallestTrack
        val stacked = beside < smallestTrack
        val trackWidth = minOf(fullTrack, if (stacked) constraints.maxWidth else if (showsValue) besideWithValue else beside)
        val trackItem = track.measure(Constraints.fixedWidth(trackWidth))
        val buttons = clearItem.width + doneItem.width + valueWidth + 2 * gap
        val width = when {
            stacked -> maxOf(trackWidth, buttons)
            showsValue -> buttons + gap + trackWidth
            else -> clearItem.width + doneItem.width + 2 * gap + trackWidth
        }.coerceIn(constraints.minWidth, constraints.maxWidth)
        val line = maxOf(clearItem.height, trackItem.height, doneItem.height)
        layout(width, if (stacked) trackItem.height + line else line) {
            fun centered(height: Int, top: Int) = top + (line - height) / 2
            val top = if (stacked) trackItem.height else 0
            var x = if (stacked) (width - buttons) / 2 else 0
            clearItem.placeRelative(x, centered(clearItem.height, top))
            x += clearItem.width + gap
            if (stacked) {
                trackItem.placeRelative((width - trackWidth) / 2, 0)
            } else {
                trackItem.placeRelative(x, centered(trackItem.height, top))
                x += trackWidth + gap
            }
            if (stacked || showsValue) {
                valueItem.placeRelative(x + (valueWidth - valueItem.width) / 2, centered(valueItem.height, top))
                x += valueWidth + gap
            }
            doneItem.placeRelative(x, centered(doneItem.height, top))
        }
    }
}

/**
 * Five stars the viewer drags across in half stars, or taps: a tap fills the
 * star, and a second tap on it leaves its half.
 */
@Composable
private fun RatingTrack(editor: TitleRatingEditor) {
    val draft = editor.draft
    val rightToLeft = LocalLayoutDirection.current == LayoutDirection.Rtl
    val view = LocalView.current
    fun change(score: RatingScore) {
        if (score == editor.draft) return
        editor.change(score)
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }
    val currentChange by rememberUpdatedState(::change)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val label = stringResource(CommonR.string.detail_rating_a11y_label)
    val spoken = if (draft.isRated) {
        stringResource(CommonR.string.detail_rating_a11y_value, draft.display())
    } else {
        stringResource(CommonR.string.detail_rating_a11y_none)
    }
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(TouchTarget)
            .semantics {
                contentDescription = label
                stateDescription = spoken
                adjustableRating(draft) { currentChange(it) }
            }
            .focusRequester(focus)
            .onKeyEvent { event ->
                val action: (() -> Unit)? = when (event.key) {
                    Key.DirectionUp -> { { change(draft.steppedUp()) } }
                    Key.DirectionDown -> { { change(draft.steppedDown()) } }
                    Key.DirectionRight -> { { change(if (rightToLeft) draft.steppedDown() else draft.steppedUp()) } }
                    Key.DirectionLeft -> { { change(if (rightToLeft) draft.steppedUp() else draft.steppedDown()) } }
                    Key.Enter, Key.NumPadEnter -> editor::commit
                    Key.Escape -> editor::cancel
                    else -> null
                }
                if (action != null && event.type == KeyEventType.KeyDown) action()
                action != null
            }
            .focusable()
            .pointerInput(rightToLeft) {
                detectTapGestures { currentChange(RatingScore.tapped(starsAt(it.x, rightToLeft), editor.draft)) }
            }
            .pointerInput(rightToLeft) {
                detectHorizontalDragGestures(
                    onDragStart = { currentChange(RatingScore.dragged(starsAt(it.x, rightToLeft))) },
                ) { change, _ ->
                    change.consume()
                    currentChange(RatingScore.dragged(starsAt(change.position.x, rightToLeft)))
                }
            },
    ) {
        val cell = size.width / RatingScore.STAR_COUNT
        val side = cell * StarShareOfCell
        repeat(RatingScore.STAR_COUNT) { index ->
            val start = cell * index + (cell - side) / 2
            drawRatingStar(
                topLeft = Offset(if (rightToLeft) size.width - start - side else start, (size.height - side) / 2),
                side = side,
                fill = draft.fillOfStar(index),
            )
        }
    }
}

/** How many stars lie between the leading edge of the first one and [x], measured from the left. */
private fun PointerInputScope.starsAt(x: Float, rightToLeft: Boolean): Float =
    (if (rightToLeft) size.width - x else x) / size.width * RatingScore.STAR_COUNT

/** The line's height in the hero, closed or open. */
internal val TitleRatingLineHeight = 36.dp
private val TouchTarget = 48.dp

/**
 * Takes [TitleRatingLineHeight] in the hero, so the line sits as close to its
 * neighbors as the others do, while its controls keep a full touch target
 * that reaches into the gaps above and below.
 */
private fun Modifier.lettingTouchTargetsOverflow(): Modifier = layout { measurable, constraints ->
    val overflow = (TouchTarget - TitleRatingLineHeight).roundToPx()
    val line = measurable.measure(constraints)
    layout(line.width, (line.height - overflow).coerceAtLeast(0)) { line.placeRelative(0, -overflow / 2) }
}
private val StarCell = 36.dp
private val SmallestStarCell = 28.dp
private const val StarShareOfCell = 0.89f
