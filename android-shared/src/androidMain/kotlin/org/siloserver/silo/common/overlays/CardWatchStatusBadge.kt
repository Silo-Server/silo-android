package org.siloserver.silo.common.overlays

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextMotion
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.overlays.CardWatchStatus
import kotlin.math.max

object CardWatchedCheckColors {
    /** The disc: Tailwind `emerald-500`. */
    val Disc = Color(0xFF00BC7D)

    /** The check mark. */
    val Check = Color.Black
}

private val WatchedBorder = Color.White.copy(alpha = 0.35f)
private val CountFill = Color.Black.copy(alpha = 0.65f)
private val CountBorder = Color.White.copy(alpha = 0.2f)

/** Tailwind `shadow-sm`: `0 1px 3px 0 rgb(0 0 0 / 0.1), 0 1px 2px -1px rgb(0 0 0 / 0.1)`. */
private val ShadowColor = Color.Black.copy(alpha = 0.1f).toArgb()

/** The check's share of the disc. */
private const val CHECK_SHARE = 0.70f

/** Lucide's `Check` stroke, on its 24-unit grid. */
private const val CHECK_STROKE = 3.25f

/** A standalone status for artwork without metadata, such as the detail episode rail. */
@Composable
fun CardWatchStatusBadge(
    status: CardWatchStatus,
    modifier: Modifier = Modifier,
    variant: CardOverlayVariant = CardOverlayVariant.Poster,
    isTv: Boolean = false,
) {
    if (status == CardWatchStatus.None) return
    if (variant != CardOverlayVariant.Poster && status is CardWatchStatus.EpisodesLeft) return
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopRight) {
        val metrics = WatchStatusMetrics(maxWidth, maxHeight, variant, isTv, LocalConfiguration.current.fontScale)
        WatchStatusContent(status, metrics)
    }
}

/** Includes its own inset so the metadata only gets the space left by the localized count. */
@Composable
internal fun WatchStatusContent(status: CardWatchStatus, metrics: WatchStatusMetrics) {
    val modifier = Modifier.absolutePadding(top = metrics.inset, right = metrics.inset)
    when (status) {
        CardWatchStatus.None -> Unit
        CardWatchStatus.Watched -> WatchedCheck(modifier.size(metrics.checkDiameter))
        is CardWatchStatus.EpisodesLeft -> EpisodesLeftCount(status.count, metrics, modifier)
    }
}

@Composable
private fun WatchedCheck(modifier: Modifier) {
    val description = stringResource(CommonR.string.shell_card_watched)
    Spacer(
        modifier = modifier
            .semantics { contentDescription = description }
            .drawWithCache {
                val diameter = size.width
                val border = density
                val box = diameter * CHECK_SHARE
                val grid = box / 24f
                // Lucide Check: M20 6 9 17l-5-5.
                val check = Path().apply {
                    moveTo(20f * grid, 6f * grid)
                    lineTo(9f * grid, 17f * grid)
                    lineTo(4f * grid, 12f * grid)
                }
                val checkStroke = Stroke(
                    width = CHECK_STROKE * grid,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val radius = diameter / 2f
                val center = Offset(radius, radius)
                val shadows = shadowPaints()
                onDrawBehind {
                    drawShadows(shadows, Offset.Zero, size, radius)
                    drawCircle(CardWatchedCheckColors.Disc, radius, center)
                    drawCircle(WatchedBorder, radius - border / 2f, center, style = Stroke(border))
                    translate(center.x - box / 2f, center.y - box / 2f) {
                        drawPath(check, CardWatchedCheckColors.Check, style = checkStroke)
                    }
                }
            },
    )
}

@Composable
private fun EpisodesLeftCount(count: Int, metrics: WatchStatusMetrics, modifier: Modifier) {
    val text = LocaleFormat.integer(count, currentNumberLocale())
    // The metrics already include the capped system text factor. Use Compose's
    // inverse conversion so Android's nonlinear font scaling is applied once.
    val font = with(LocalDensity.current) { metrics.fontSize.toSp() }
    Box(
        modifier = modifier
            .height(metrics.countHeight)
            .widthIn(min = metrics.countHeight)
            .drawWithCache {
                val border = density
                val radius = size.height / 2f
                val shadows = shadowPaints()
                onDrawBehind {
                    drawShadows(shadows, Offset.Zero, size, radius)
                    drawRoundRect(CountFill, cornerRadius = CornerRadius(radius))
                    drawRoundRect(
                        CountBorder,
                        Offset(border / 2f, border / 2f),
                        Size(size.width - border, size.height - border),
                        CornerRadius(radius - border / 2f),
                        style = Stroke(border),
                    )
                }
            }
            .padding(horizontal = metrics.fontSize * metrics.countPaddingEm),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = TextStyle(
                color = Color.White,
                fontSize = font,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
                lineHeight = font,
                lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
                platformStyle = PlatformTextStyle(includeFontPadding = false),
                textMotion = TextMotion.Animated,
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

private fun androidx.compose.ui.draw.CacheDrawScope.shadowPaints(): Array<android.graphics.Paint> {
    val one = density
    return arrayOf(
        shadowPaint(radius = cssBlurToShadowRadius(3f * one), dy = one),
        // The second layer's -1px spread is left out.
        shadowPaint(radius = cssBlurToShadowRadius(2f * one), dy = one),
    )
}

private fun shadowPaint(radius: Float, dy: Float) =
    android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.BLACK
        setShadowLayer(max(radius, Float.MIN_VALUE), 0f, dy, ShadowColor)
    }

/**
 * The `shadow-sm` layers around a rounded box, outside the box only, as CSS
 * draws them. A hardware canvas draws a shadow layer under shapes only from
 * API 28, so on API 24-27 the status corner draws no shadow; the black shape
 * the layer hangs off is clipped away, so nothing else shows.
 */
private fun DrawScope.drawShadows(paints: Array<android.graphics.Paint>, topLeft: Offset, size: Size, radius: Float) {
    val box = RoundRect(Rect(topLeft, size), CornerRadius(radius))
    val clip = Path().apply { addRoundRect(box) }
    drawIntoCanvas { canvas ->
        canvas.save()
        canvas.clipPath(clip, ClipOp.Difference)
        for (paint in paints) {
            canvas.nativeCanvas.drawRoundRect(box.left, box.top, box.right, box.bottom, radius, radius, paint)
        }
        canvas.restore()
    }
}
