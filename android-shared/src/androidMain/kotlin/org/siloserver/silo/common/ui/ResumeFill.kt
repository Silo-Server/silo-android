package org.siloserver.silo.common.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.LayoutDirection

/** Draw inside the button's clip, behind its content, without adding a focus or semantics node. */
fun Modifier.resumeFill(progress: Float?, darkBackground: Boolean = false): Modifier {
    if (progress == null || !progress.isFinite() || progress <= 0f) return this
    val shade = if (darkBackground) Color.White.copy(alpha = 0.20f) else Color.Black.copy(alpha = 0.23f)
    return drawBehind {
        val width = size.width * progress.coerceAtMost(1f)
        val left = if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f
        drawRect(shade, topLeft = Offset(left, 0f), size = Size(width, size.height))
    }
}
