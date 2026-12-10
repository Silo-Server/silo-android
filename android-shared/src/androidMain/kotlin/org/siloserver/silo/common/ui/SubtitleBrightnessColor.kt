package org.siloserver.silo.common.ui

import androidx.compose.ui.graphics.Color
import org.siloserver.silo.model.settings.SubtitleBrightness

/**
 * This colour as a subtitle dimmed to [percent] draws it: red, green and blue
 * scaled, alpha kept. The subtitle previews use it so they match the player,
 * which dims the same way.
 */
fun Color.withSubtitleBrightness(percent: Int): Color {
    if (percent >= SubtitleBrightness.MAX) return this
    val scale = percent.coerceIn(0, SubtitleBrightness.MAX) / 100f
    return copy(red = red * scale, green = green * scale, blue = blue * scale)
}
