package org.siloserver.silo.tv.ui.screens.detail

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.RatingStar
import org.siloserver.silo.common.ui.RatingStarColor
import org.siloserver.silo.common.ui.adjustableRating
import org.siloserver.silo.common.ui.display
import org.siloserver.silo.model.catalog.RatingScore
import org.siloserver.silo.repository.TitleRatings

/**
 * What the star button does with the remote. OK opens an edit in place, from
 * the current rating or three stars; Left and Right move it half a star; OK
 * saves it, and Back or losing focus throws it away.
 */
@Stable
internal class TvRatingEditor(
    private val owner: () -> TitleRatings.Owner,
    private val save: (Int?, TitleRatings.Owner) -> Unit,
) {
    /** What the last OK changed, shown under the row for a few seconds once saved. */
    class Message(val removed: Boolean)

    /** Null while nothing is being edited. */
    var draft by mutableStateOf<RatingScore?>(null)
        private set
    var message by mutableStateOf<Message?>(null)
        private set
    val isEditing: Boolean get() = draft != null

    /** Who started the edit; its rating is never saved for anyone else. */
    private var startedBy: TitleRatings.Owner? = null

    fun select(current: RatingScore) {
        val rating = draft
        if (rating == null) {
            startedBy = owner()
            draft = if (current.isRated) current else RatingScore.UnratedDraft
            message = null
            return
        }
        draft = null
        if (!rating.isRated && !current.isRated) return
        message = Message(removed = !rating.isRated)
        if (rating != current) startedBy?.let { save(rating.serverValue, it) }
    }

    fun step(up: Boolean) {
        draft = draft?.let { if (up) it.steppedUp() else it.steppedDown() }
    }

    fun change(score: RatingScore) {
        if (isEditing) draft = score
    }

    fun cancel() {
        draft = null
    }

    fun expire(message: Message) {
        if (this.message === message) this.message = null
    }
}

/**
 * The hero's star button. At rest it is one of the row's circles; an edit
 * turns the same button into a pill with the stars, so focus never moves.
 */
@Composable
internal fun TvRatingActionButton(
    current: RatingScore,
    isSeries: Boolean,
    /** Rings the star while the title is watched but unrated. */
    isWatched: Boolean,
    /** False on a card's provisional page: the button is in place but can't save yet. */
    isReady: Boolean,
    editor: TvRatingEditor,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val rightToLeft = LocalLayoutDirection.current == LayoutDirection.Rtl
    val draft = editor.draft
    val lit = isFocused || draft != null
    val nudges = isWatched && !current.isRated && !lit
    val fill by animateColorAsState(
        targetValue = if (lit) Color.White else Color.White.copy(alpha = 0.10f),
        animationSpec = tween(180),
        label = "ratingFill",
    )
    val label = when {
        draft != null && isSeries -> stringResource(CommonR.string.detail_rating_yourSeriesRating)
        draft != null -> stringResource(CommonR.string.detail_rating_a11y_label)
        current.isRated && isSeries -> stringResource(CommonR.string.detail_rating_a11y_yoursSeries, current.display())
        current.isRated -> stringResource(CommonR.string.detail_rating_a11y_yours, current.display())
        isSeries -> stringResource(CommonR.string.detail_rating_hint_rateSeries)
        else -> stringResource(CommonR.string.detail_rating_rate)
    }
    val spoken = when {
        draft == null -> null
        draft.isRated -> stringResource(CommonR.string.detail_rating_a11y_value, draft.display())
        else -> stringResource(CommonR.string.detail_rating_a11y_none)
    }
    BackHandler(enabled = draft != null, onBack = editor::cancel)
    Row(
        modifier = modifier
            .height(38.dp)
            .shadow(if (lit) 16.dp else 0.dp, CircleShape, clip = false)
            .drawBehind {
                if (!nudges) return@drawBehind
                // A thin ring just outside the circle.
                val gap = 1.5.dp.toPx()
                drawRoundRect(
                    color = RatingStarColor,
                    topLeft = Offset(-gap, -gap),
                    size = Size(size.width + 2 * gap, size.height + 2 * gap),
                    cornerRadius = CornerRadius(size.height),
                    style = Stroke(1.dp.toPx()),
                )
            }
            .background(fill, CircleShape)
            .clip(CircleShape)
            .focusRequester(focusRequester)
            .onFocusChanged { if (!it.isFocused) editor.cancel() }
            .onPreviewKeyEvent { event ->
                val up = when (event.key) {
                    Key.DirectionRight -> !rightToLeft
                    Key.DirectionLeft -> rightToLeft
                    // Up and Down would leave the button, and drop the edit.
                    Key.DirectionUp, Key.DirectionDown -> null
                    else -> return@onPreviewKeyEvent false
                }
                if (editor.isEditing && up != null && event.type == KeyEventType.KeyDown) editor.step(up)
                editor.isEditing
            }
            .semantics {
                contentDescription = label
                spoken?.let { stateDescription = it }
                // The remote's Left and Right don't reach the button through a screen reader.
                draft?.let { adjustableRating(it, editor::change) }
            }
            .clickable(interactionSource, indication = null, role = Role.Button) {
                if (isReady) editor.select(current)
            }
            .animateContentSize(tween(280))
            .widthIn(min = 38.dp)
            .padding(horizontal = if (lit) 14.dp else 0.dp)
            .clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(if (draft != null) 5.dp else 7.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (draft != null) {
            RatingEdit(draft, isSeries)
        } else {
            RatingStar(
                fill = if (current.isRated) 1f else 0f,
                size = 19.dp,
                outline = if (isFocused) Color.Black else if (nudges) RatingStarColor else Color.White,
                accent = if (isFocused) Color.Black else RatingStarColor,
            )
            if (isFocused) {
                Text(
                    text = stringResource(
                        if (isSeries) CommonR.string.detail_rating_rateSeries else CommonR.string.detail_rating_rate,
                    ),
                    color = Color.Black,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun RatingEdit(draft: RatingScore, isSeries: Boolean) {
    if (isSeries) {
        Text(
            text = stringResource(CommonR.string.detail_rating_seriesCaption),
            color = Color.Black.copy(alpha = 0.6f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.9.sp,
            maxLines = 1,
            modifier = Modifier.padding(end = 4.dp),
        )
    }
    StepArrow(Icons.AutoMirrored.Filled.KeyboardArrowLeft, enabled = draft.isRated)
    repeat(RatingScore.STAR_COUNT) { index ->
        RatingStar(
            fill = draft.fillOfStar(index),
            size = 24.dp,
            outline = Color.Black.copy(alpha = 0.28f),
            accent = Color.Black,
        )
    }
    StepArrow(Icons.AutoMirrored.Filled.KeyboardArrowRight, enabled = !draft.isMax)
    Text(
        text = if (draft.isRated) draft.display() else "–",
        color = Color.Black,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.End,
        maxLines = 1,
        modifier = Modifier.widthIn(min = 26.dp),
    )
}

@Composable
private fun StepArrow(icon: ImageVector, enabled: Boolean) {
    Icon(icon, contentDescription = null, tint = Color.Black.copy(alpha = if (enabled) 0.85f else 0.22f), modifier = Modifier.size(18.dp))
}

/**
 * The line under the action row: how to edit, then whether it was saved. It
 * hangs below the row without taking layout space, so nothing on the page
 * moves when it comes and goes.
 */
@Composable
internal fun TvRatingHint(
    editor: TvRatingEditor,
    isSeries: Boolean,
    /** Holds back "Saved" until the server has the rating. */
    isSaving: Boolean,
    failure: TitleRatings.Failure?,
    onFailureShown: (TitleRatings.Failure) -> Unit,
    modifier: Modifier = Modifier,
) {
    val draft = editor.draft
    val message = editor.message
    LaunchedEffect(message, isSaving) {
        if (message != null && !isSaving) {
            delay(MessageMillis)
            editor.expire(message)
        }
    }
    // Counts only while the line can be read: an edit takes its place, and so can another app.
    val showsFailure = failure != null && draft == null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(failure, showsFailure) {
        if (failure == null || !showsFailure) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(FailureMillis)
            onFailureShown(failure)
        }
    }
    val text = when {
        draft != null -> stringResource(
            when {
                !draft.isRated -> CommonR.string.detail_rating_hint_editingNone
                isSeries -> CommonR.string.detail_rating_hint_editingSeries
                else -> CommonR.string.detail_rating_hint_editing
            },
        )
        failure != null -> failure.reason?.text() ?: stringResource(CommonR.string.detail_rating_saveFailed)
        message == null || isSaving -> return
        message.removed -> stringResource(CommonR.string.detail_rating_removed)
        else -> stringResource(if (isSeries) CommonR.string.detail_rating_savedSeries else CommonR.string.detail_rating_saved)
    }
    Text(
        text = text,
        color = Color.White.copy(alpha = 0.80f),
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier = modifier
            .layout { measurable, _ ->
                val line = measurable.measure(Constraints())
                layout(0, 0) { line.placeRelative(0, HintGap.roundToPx()) }
            }
            // While editing, the button itself says its value.
            .then(if (draft != null) Modifier.clearAndSetSemantics {} else Modifier.semantics { liveRegion = LiveRegionMode.Polite }),
    )
}

private val HintGap = 7.dp
private const val MessageMillis = 3_000L
private const val FailureMillis = 6_000L
