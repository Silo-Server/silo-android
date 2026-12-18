package org.siloserver.silo.common.overlays

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Artwork dimensions are in dp. A 1080p Android TV uses two Apple TV points per dp. */
internal class WatchStatusMetrics(
    width: Dp,
    height: Dp,
    variant: CardOverlayVariant,
    isTv: Boolean,
    fontScale: Float,
) {
    val checkDiameter: Dp
    val gap = if (isTv) 1.5.dp else 3.dp
    val countPaddingEm = if (isTv && width < 100.dp) 0.25f else 0.4f
    val countHeight: Dp
    val fontSize: Dp
    val inset: Dp

    init {
        val units = if (isTv) 2f else 1f
        val factor = OverlayScale.textFactor(fontScale) / units
        fun sized(length: Dp, fraction: Float, min: Int, max: Int): Dp =
            ((length.value * units * fraction).roundToInt().coerceIn(min, max) * factor).dp

        val wide = variant == CardOverlayVariant.Wide
        if (isTv) {
            checkDiameter = if (wide) sized(height, 0.125f, 24, 30) else sized(width, 0.10f, 24, 30)
            countHeight = sized(width, 0.14f, 34, 40)
            fontSize = sized(width, 0.09f, 23, 26)
            inset = sized(minOf(width, height), 0.045f, 8, 12)
        } else {
            checkDiameter = if (wide) sized(height, 0.125f, 18, 24) else sized(width, 0.11f, 16, 20)
            countHeight = sized(width, 0.14f, 20, 24)
            fontSize = sized(width, 0.085f, 11, 13)
            inset = sized(minOf(width, height), 0.045f, 5, 9)
        }
    }
}
