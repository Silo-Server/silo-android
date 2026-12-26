package org.siloserver.silo.common.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.model.catalog.RatingScore

/** The viewer's own rating, the same gold as on Apple; external scores never use it. */
val RatingStarColor = Color(0xFFF5C24B)
private val RatingStarOutline = Color(0xFF8B8F99)

/** The stars as text, "4" or "4.5", with the language's decimal separator. */
@Composable
@ReadOnlyComposable
fun RatingScore.display(): String = LocaleFormat.decimal(stars, maxFractionDigits = 1, locale = currentFormatLocale())

/** Lets a screen reader move [score] half a star at a time, down to no rating. */
fun SemanticsPropertyReceiver.adjustableRating(score: RatingScore, onChange: (RatingScore) -> Unit) {
    progressBarRangeInfo = ProgressBarRangeInfo(
        current = score.value.toFloat(),
        range = 0f..RatingScore.MAX.toFloat(),
        steps = RatingScore.MAX - 1,
    )
    setProgress { target ->
        onChange(RatingScore.of(target.roundToInt()))
        true
    }
}

/**
 * Whether to show a rating as not saved yet. A dead connection can take a
 * minute to fail, and the page must not pass the rating off as saved until
 * then. An ordinary save is over before this turns true.
 */
@Composable
fun isRatingPending(isSaving: Boolean): Boolean {
    var pending by remember { mutableStateOf(false) }
    LaunchedEffect(isSaving) {
        if (isSaving) delay(PendingAfterMillis)
        pending = isSaving
    }
    return pending && isSaving
}

private const val PendingAfterMillis = 600L

/** One star, [fill] (0 to 1) of it in [accent] from its leading edge. Decorative: callers describe the rating. */
@Composable
fun RatingStar(
    fill: Float,
    size: Dp,
    modifier: Modifier = Modifier,
    outline: Color = RatingStarOutline,
    accent: Color = RatingStarColor,
) {
    Canvas(modifier.size(size)) { drawRatingStar(Offset.Zero, this.size.minDimension, fill, outline, accent) }
}

/** Draws one star in the square of [side] pixels at [topLeft]. */
fun DrawScope.drawRatingStar(
    topLeft: Offset,
    side: Float,
    fill: Float,
    outline: Color = RatingStarOutline,
    accent: Color = RatingStarColor,
) {
    withTransform({
        translate(topLeft.x, topLeft.y)
        scale(side / StarBox, side / StarBox, pivot = Offset.Zero)
    }) {
        if (fill < 1f) drawPath(StarPath, outline, style = StarStroke)
        if (fill > 0f) {
            val filled = StarBox * fill
            val left = if (layoutDirection == LayoutDirection.Rtl) StarBox - filled else 0f
            clipRect(left = left, top = 0f, right = left + filled, bottom = StarBox) {
                drawPath(StarPath, accent)
                drawPath(StarPath, accent, style = StarStroke)
            }
        }
    }
}

private const val StarBox = 24f
private val StarStroke = Stroke(width = 1.6f, join = StrokeJoin.Round)

/** Apple's star, in a 24-unit box. */
private val StarPath = Path().apply {
    moveTo(12f, 2.5f)
    lineTo(14.9f, 8.6f)
    lineTo(21.5f, 9.5f)
    lineTo(16.7f, 14.1f)
    lineTo(17.9f, 20.7f)
    lineTo(12f, 17.5f)
    lineTo(6.1f, 20.7f)
    lineTo(7.3f, 14.1f)
    lineTo(2.5f, 9.5f)
    lineTo(9.1f, 8.6f)
    close()
}
