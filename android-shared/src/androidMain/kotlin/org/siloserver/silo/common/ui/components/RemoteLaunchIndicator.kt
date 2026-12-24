package org.siloserver.silo.common.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.progressSemantics
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import org.siloserver.silo.common.ui.marquee.rememberReduceMotion

/** A single travelling highlight. No percentage is implied while a receiver prepares media. */
@Composable
fun RemoteLaunchIndicator(modifier: Modifier, color: Color, reduced: Boolean = rememberReduceMotion()) {
    val turn = if (reduced) null else rememberInfiniteTransition(label = "remotePlayback")
        .animateFloat(
            0f, 360f, infiniteRepeatable(tween(1600, easing = LinearEasing)),
            label = "receiverReady",
        )
    Canvas(modifier.progressSemantics()) {
        val radius = size.minDimension * .45f
        val stroke = Stroke(radius * .045f, cap = StrokeCap.Round)
        val corner = Offset(center.x - radius, center.y - radius)
        val diameter = Size(radius * 2, radius * 2)
        drawCircle(color.copy(alpha = .09f), radius)
        drawCircle(color.copy(alpha = .21f), radius, style = stroke)
        rotate(turn?.value ?: 210f) {
            drawArc(
                Brush.sweepGradient(0f to Color.Transparent, .34f to color, 1f to Color.Transparent),
                0f, 122f, false, corner, diameter, style = stroke,
            )
            drawCircle(color, radius * .073f, center + Offset(-.53f * radius, .848f * radius))
        }
    }
}
