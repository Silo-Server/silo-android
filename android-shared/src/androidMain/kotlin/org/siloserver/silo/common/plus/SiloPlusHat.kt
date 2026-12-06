package org.siloserver.silo.common.plus

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextLayoutResult

/**
 * Silo+: a Santa hat on the S of the logo at Christmas (while the Christmas
 * decorations are showing). The same shape is baked into the Christmas
 * startup splash (res/raw/startup_splash_christmas*.mp4).
 *
 * Shapes are in units of the S's width, with (0, 0) at the S's top-left.
 */
object SiloPlusHat {
    private val red = Color(0xFFD62828)
    private val redDark = Color(0xFFA51C1C)
    private val fur = Color(0xFFF6F6F6)
    private val furShade = Color(0xFFD6D6D6)

    /** True while the hat should show: the Christmas decorations are on. */
    fun showing(): Boolean = SiloPlusSeasons.current() == SiloPlusSeasons.Season.CHRISTMAS

    /** Draws the hat on an S whose top-left is ([left], [top]) and which is [u] wide. */
    fun DrawScope.drawSantaHat(left: Float, top: Float, u: Float) {
        fun x(v: Float) = left + v * u
        fun y(v: Float) = top + v * u
        val cone = Path().apply {
            moveTo(x(0.02f), y(-0.04f))
            cubicTo(x(0.08f), y(-0.46f), x(0.50f), y(-0.70f), x(0.92f), y(-0.60f))
            cubicTo(x(1.08f), y(-0.55f), x(1.20f), y(-0.46f), x(1.25f), y(-0.32f))
            cubicTo(x(1.10f), y(-0.40f), x(0.98f), y(-0.26f), x(1.00f), y(-0.04f))
            close()
        }
        val shade = Path().apply {
            moveTo(x(0.60f), y(-0.04f))
            cubicTo(x(0.64f), y(-0.32f), x(0.80f), y(-0.56f), x(0.92f), y(-0.60f))
            cubicTo(x(1.08f), y(-0.55f), x(1.20f), y(-0.46f), x(1.25f), y(-0.32f))
            cubicTo(x(1.10f), y(-0.40f), x(0.98f), y(-0.26f), x(1.00f), y(-0.04f))
            close()
        }
        // A soft shadow under the fur, so it reads apart from a white S.
        drawRoundRect(
            color = Color.Black.copy(alpha = 0.28f),
            topLeft = Offset(x(-0.06f), y(0.02f)),
            size = Size(1.14f * u, 0.20f * u),
            cornerRadius = CornerRadius(0.12f * u),
        )
        drawPath(cone, red)
        drawPath(shade, redDark)
        drawRoundRect(furShade, Offset(x(-0.08f), y(-0.12f)), Size(1.18f * u, 0.28f * u), CornerRadius(0.14f * u))
        drawRoundRect(fur, Offset(x(-0.08f), y(-0.12f)), Size(1.18f * u, 0.23f * u), CornerRadius(0.12f * u))
        drawCircle(furShade, 0.15f * u, Offset(x(1.25f), y(-0.30f)))
        drawCircle(fur, 0.135f * u, Offset(x(1.235f), y(-0.315f)))
    }

    /**
     * The hat on Silo's wordmark (silo_wordmark: a 764×400 canvas with the S
     * at x 195–393, top 73), drawn with ContentScale.Fit, centred.
     */
    fun Modifier.santaHatOnWordmark(): Modifier = drawWithContent {
        drawContent()
        if (!showing()) return@drawWithContent
        val scale = minOf(size.width / 764f, size.height / 400f)
        val ox = (size.width - 764f * scale) / 2f
        val oy = (size.height - 400f * scale) / 2f
        drawSantaHat(ox + 195f * scale, oy + 73f * scale, 199f * scale)
    }

    /** The hat on the first letter of a text logo, once [layout] is known. */
    fun Modifier.santaHatOnFirstLetter(layout: () -> TextLayoutResult?, lowercase: Boolean = false): Modifier = drawWithContent {
        drawContent()
        val l = layout() ?: return@drawWithContent
        if (!showing() || l.layoutInput.text.isEmpty()) return@drawWithContent
        val box = l.getBoundingBox(0)
        val fontPx = l.layoutInput.style.fontSize.toPx()
        val letterTop = l.getLineBaseline(0) - fontPx * (if (lowercase) 0.53f else 0.71f)
        drawSantaHat(box.left + box.width * 0.06f, letterTop, box.width * 0.88f)
    }
}
