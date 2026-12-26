package org.siloserver.silo.common.player

import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import android.util.Size
import androidx.media3.common.text.Cue
import androidx.media3.common.text.LanguageFeatureSpan
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlin.math.ceil

/** How far the second subtitle's line sits from the first one's, as on the Apple apps. */
internal const val SECONDARY_SLOT_FRACTION = 0.09f

/** Always kept free between the two, also where one line fills nearly the whole [SECONDARY_SLOT_FRACTION]. */
internal const val SECONDARY_GAP_FRACTION = 0.015f

/** What a first subtitle that isn't among the cues (ASS, burned in) is taken to fill. */
private const val UNSEEN_PRIMARY_LINES = 2

/** How small the second subtitle's text may get to fit, tried from its own size down. */
private val SECONDARY_TEXT_SCALES = listOf(1f, 0.9f, 0.8f, 0.7f, 0.6f)

/**
 * [cue] placed beside the first subtitle's [primary] cues: above them, or below
 * them when captions sit at the top. It has its own line, and moves away from
 * it only as far as a taller first subtitle needs.
 *
 * The two never overlap, and the first never gives way: where the canvas under
 * [freeTop] has too little room left, the second one's text gets smaller. Null
 * when even that doesn't fit. Media3 would push such a cue back into the
 * canvas, over the first.
 */
@UnstableApi
internal fun placeSecondaryCue(
    cue: Cue,
    primary: List<Cue>,
    /** How large a first subtitle that isn't among [primary] is drawn; ASS shrinks above the controls. Null when there is none. */
    unseenPrimaryScale: Float?,
    position: SubtitlePositionPreset,
    bottomPaddingFraction: Float,
    /** What controls at the top cover, as a fraction of the canvas height. */
    freeTop: Float,
    canvas: SubtitleCueCanvas,
): Cue? {
    val slot = maxOf(
        SECONDARY_SLOT_FRACTION,
        unseenPrimaryScale?.let { canvas.lineHeight * it * UNSEEN_PRIMARY_LINES + SECONDARY_GAP_FRACTION } ?: 0f,
    )
    val taken = primary.map { canvas.extentOf(it, bottomPaddingFraction) }
    return SECONDARY_TEXT_SCALES.firstNotNullOfOrNull { scale ->
        val scaled = cue.withTextScale(scale)
        val height = canvas.extentOf(scaled, bottomPaddingFraction).height
        if (position == SubtitlePositionPreset.Top) {
            var top = maxOf(SUBTITLE_TOP_LINE_FRACTION + slot, freeTop)
            for (extent in taken.sortedBy { it.top }) {
                val clear = extent.bottom + SECONDARY_GAP_FRACTION
                if (extent.top < top + height && clear > top) top = clear
            }
            if (top + height > 1f) return@firstNotNullOfOrNull null
            scaled.buildUpon().setLine(top, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START).build()
        } else {
            var bottom = 1f - bottomPaddingFraction - slot
            for (extent in taken.sortedByDescending { it.bottom }) {
                val clear = extent.top - SECONDARY_GAP_FRACTION
                if (clear < bottom && extent.bottom > bottom - height) bottom = clear
            }
            if (bottom - height < freeTop) return@firstNotNullOfOrNull null
            scaled.buildUpon().setLine(bottom, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_END).build()
        }
    }
}

@UnstableApi
private fun Cue.withTextScale(scale: Float): Cue {
    val text = text
    if (scale == 1f || text == null) return this
    val scaled = SpannableString(text)
    scaled.setSpan(TextScaleSpan(scale), 0, scaled.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    return buildUpon().setText(scaled).build()
}

/**
 * Makes text smaller. The player drops a cue's own styles and text sizes
 * before it draws it; marked as a language feature, this one stays. It also
 * sets the lines' height, because the player puts direction marks around
 * right-to-left text, outside this span, which would keep the full height.
 */
@UnstableApi
private class TextScaleSpan(private val scale: Float) :
    MetricAffectingSpan(), LineHeightSpan.WithDensity, LanguageFeatureSpan {
    override fun updateDrawState(paint: TextPaint) = updateMeasureState(paint)

    override fun updateMeasureState(paint: TextPaint) {
        paint.textSize *= scale
    }

    override fun chooseHeight(
        text: CharSequence, start: Int, end: Int, spanStart: Int, lineHeight: Int, metrics: Paint.FontMetricsInt, paint: TextPaint,
    ) {
        TextPaint(paint).also(::updateMeasureState).getFontMetricsInt(metrics)
    }

    /** Only for layouts that know no density; `StaticLayout` calls the other one. */
    override fun chooseHeight(
        text: CharSequence, start: Int, end: Int, spanStart: Int, lineHeight: Int, metrics: Paint.FontMetricsInt,
    ) = Unit
}

/** The rows a cue covers, as fractions of the canvas height from its top. */
internal class SubtitleCueExtent(val top: Float, val bottom: Float) {
    val height: Float get() = bottom - top
}

/** Measures cues as Media3's `SubtitlePainter` lays them out on a canvas of this size. */
@UnstableApi
internal class SubtitleCueCanvas(
    private val width: Int,
    private val height: Int,
    textSizePx: Float,
    typeface: Typeface?,
) {
    private val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG or TextPaint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = textSizePx
        this.typeface = typeface
    }

    private val textWidth = width - 2 * (textSizePx * 0.125f + 0.5f).toInt()

    val lineHeight: Float = layout("X", textWidth).height / height.toFloat()

    fun extentOf(cue: Cue, bottomPaddingFraction: Float): SubtitleCueExtent {
        val text = cue.text
        val cueHeight: Float
        val firstLineHeight: Float
        if (text != null) {
            val available = if (cue.size == Cue.DIMEN_UNSET) textWidth else (textWidth * cue.size).toInt()
            val layout = layout(text, available)
            cueHeight = layout.height / height.toFloat()
            firstLineHeight = layout.getLineBottom(0) / height.toFloat()
        } else {
            cueHeight = if (cue.bitmapHeight == Cue.DIMEN_UNSET) 0f else cue.bitmapHeight
            firstLineHeight = 0f
        }
        val top = when {
            cue.line == Cue.DIMEN_UNSET -> 1f - bottomPaddingFraction - cueHeight
            cue.lineType == Cue.LINE_TYPE_NUMBER && cue.line >= 0f -> cue.line * firstLineHeight
            cue.lineType == Cue.LINE_TYPE_NUMBER -> 1f + (cue.line + 1f) * firstLineHeight - cueHeight
            cue.lineAnchor == Cue.ANCHOR_TYPE_END -> cue.line - cueHeight
            cue.lineAnchor == Cue.ANCHOR_TYPE_MIDDLE -> cue.line - cueHeight / 2f
            else -> cue.line
        }.coerceAtMost(1f - cueHeight).coerceAtLeast(0f)
        return SubtitleCueExtent(top, top + cueHeight)
    }

    /**
     * [cue] no wider than its longest line: the painter gives a cue with a
     * size a background of that size, however short its text is.
     */
    fun hugged(cue: Cue): Cue {
        val lines = sizeOf(cue).width - (width - textWidth)
        // Half a pixel more, because the painter rounds down.
        return cue.buildUpon().setSize((lines + 0.5f) / textWidth).build()
    }

    /** The box [cue]'s text fills, in pixels. */
    fun sizeOf(cue: Cue): Size {
        val available = if (cue.size == Cue.DIMEN_UNSET) textWidth else (textWidth * cue.size).toInt()
        val layout = layout(cue.text ?: "", available)
        val widestLine = (0 until layout.lineCount).maxOfOrNull { layout.getLineWidth(it) } ?: 0f
        return Size(ceil(widestLine).toInt() + width - textWidth, layout.height)
    }

    private fun layout(text: CharSequence, availableWidth: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, availableWidth.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
}
