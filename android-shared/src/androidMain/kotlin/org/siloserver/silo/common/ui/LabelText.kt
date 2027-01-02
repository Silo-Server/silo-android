package org.siloserver.silo.common.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.invalidateMeasurement
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireLayoutDirection
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLocaleList
import androidx.compose.ui.text.Paragraph
import androidx.compose.ui.text.ParagraphIntrinsics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.resolveDefaults
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrain
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * True inside something that describes itself to accessibility services as a
 * whole, such as a poster card. [LabelText] there is drawn and nothing more.
 */
val LocalDescribedAsWhole = staticCompositionLocalOf { false }

/**
 * [BasicText] that is no element of its own where [LocalDescribedAsWhole].
 *
 * Compose keeps an accessibility element for every text, even one its parent
 * hides. With any accessibility service on, which on a TV is often a launcher
 * or a button mapper, it walks all of them several times per D-pad move, and a
 * screen of cards has hundreds.
 */
@Composable
fun LabelText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    /** Overrides the style's color, read while drawing. */
    color: ColorProducer? = null,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
) {
    if (LocalDescribedAsWhole.current && style.brush == null) {
        val element = LabelTextElement(
            text, style, color, overflow, softWrap, maxLines, LocalFontFamilyResolver.current, LocalLocaleList.current,
        )
        Spacer(modifier.then(element))
    } else {
        BasicText(
            text = text,
            modifier = modifier,
            style = style,
            overflow = overflow,
            softWrap = softWrap,
            maxLines = maxLines,
            color = color,
        )
    }
}

private data class LabelTextElement(
    val text: String,
    val style: TextStyle,
    val color: ColorProducer?,
    val overflow: TextOverflow,
    val softWrap: Boolean,
    val maxLines: Int,
    val fonts: FontFamily.Resolver,
    /** Some characters are drawn differently from one language to the next. */
    val locales: LocaleList,
) : ModifierNodeElement<LabelTextNode>() {
    override fun create() = LabelTextNode(this)

    override fun update(node: LabelTextNode) = node.update(this)

    override fun InspectorInfo.inspectableProperties() {
        name = "labelText"
        properties["text"] = text
    }
}

/** Lays out and paints text by the rules of [BasicText]. */
private class LabelTextNode(private var spec: LabelTextElement) :
    Modifier.Node(),
    LayoutModifierNode,
    DrawModifierNode {
    private var intrinsics: ParagraphIntrinsics? = null
    private var paragraph: Paragraph? = null
    private var laidOutFor: Constraints? = null
    private var size = IntSize.Zero

    // A change below asks for exactly what it needs.
    override val shouldAutoInvalidate get() = false

    fun update(new: LabelTextElement) {
        val old = spec
        spec = new
        val sameLayout = old.text == new.text && old.style.hasSameLayoutAffectingAttributes(new.style) &&
            old.overflow == new.overflow && old.softWrap == new.softWrap && old.maxLines == new.maxLines &&
            old.fonts == new.fonts && old.locales == new.locales
        if (sameLayout) invalidateDraw() else layOutAgain()
    }

    override fun onDensityChange() = layOutAgain()

    override fun onLayoutDirectionChange() = layOutAgain()

    private fun layOutAgain() {
        intrinsics = null
        paragraph = null
        laidOutFor = null
        if (isAttached) {
            invalidateMeasurement()
            invalidateDraw()
        }
    }

    private fun intrinsics(): ParagraphIntrinsics {
        intrinsics?.takeUnless { it.hasStaleResolvedFonts }?.let { return it }
        // A font that finished loading, such as the one for emoji, makes all earlier measurements wrong.
        paragraph = null
        laidOutFor = null
        return ParagraphIntrinsics(
            text = spec.text,
            style = resolveDefaults(
                if (spec.style.localeList == null) spec.style.copy(localeList = spec.locales) else spec.style,
                requireLayoutDirection(),
            ),
            annotations = emptyList(),
            density = requireDensity(),
            fontFamilyResolver = spec.fonts,
        ).also { intrinsics = it }
    }

    private fun paragraphIn(constraints: Constraints): Paragraph {
        val widest = intrinsics().maxIntrinsicWidth.toPx()
        val wraps = spec.softWrap || spec.overflow.endsInEllipsis
        val room = if (wraps && constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        return Paragraph(
            paragraphIntrinsics = intrinsics(),
            constraints = Constraints(maxWidth = widest.coerceIn(constraints.minWidth, room), maxHeight = constraints.maxHeight),
            maxLines = if (!spec.softWrap && spec.overflow.endsInEllipsis) 1 else spec.maxLines,
            overflow = spec.overflow,
        )
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        // Forgets the paragraph if it is out of date.
        intrinsics()
        val shown = paragraph?.takeIf { laidOutFor == constraints } ?: paragraphIn(constraints).also {
            paragraph = it
            laidOutFor = constraints
            size = constraints.constrain(IntSize(it.width.toPx(), it.height.toPx()))
            // Compose draws again by itself only if the size changed.
            invalidateDraw()
        }
        val placeable = measurable.measure(Constraints.fixed(size.width, size.height))
        val baselines = mapOf<AlignmentLine, Int>(
            FirstBaseline to shown.firstBaseline.roundToInt(),
            LastBaseline to shown.lastBaseline.roundToInt(),
        )
        return layout(size.width, size.height, baselines) { placeable.place(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        intrinsics().minIntrinsicWidth.toPx()

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        intrinsics().maxIntrinsicWidth.toPx()

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int =
        paragraphIn(Constraints(maxWidth = width)).height.toPx()

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int =
        paragraphIn(Constraints(maxWidth = width)).height.toPx()

    override fun ContentDrawScope.draw() {
        val shown = paragraph ?: return
        val cut = spec.overflow != TextOverflow.Visible && (size.width < shown.width || size.height < shown.height)
        if (cut) clipRect { paint(shown) } else paint(shown)
    }

    private fun DrawScope.paint(shown: Paragraph) = drawIntoCanvas { canvas ->
        shown.paint(
            canvas = canvas,
            color = (spec.color?.invoke() ?: Color.Unspecified).takeOrElse { spec.style.color.takeOrElse { Color.Black } },
            shadow = spec.style.shadow,
            textDecoration = spec.style.textDecoration,
            drawStyle = spec.style.drawStyle,
        )
    }
}

private val TextOverflow.endsInEllipsis: Boolean
    get() = this == TextOverflow.Ellipsis || this == TextOverflow.StartEllipsis || this == TextOverflow.MiddleEllipsis

private fun Float.toPx(): Int = ceil(this).toInt()
