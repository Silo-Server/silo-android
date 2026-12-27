package org.siloserver.silo.common.overlays

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/** A CSS box shadow in pixels; [radius] is Android's, see [cssBlurToShadowRadius]. */
internal class BoxShadow(val color: Color, val dx: Float, val dy: Float, val radius: Float)

/**
 * The shadows around a badge, blurred once into a bitmap.
 *
 * A shadow layer on the hardware canvas is blurred again for every badge in
 * every frame, which took most of the frame time on a Fire TV Stick 4K Max.
 * Build this in `drawWithCache` and only [draw] it per frame.
 */
internal class BoxShadowImage private constructor(private val image: ImageBitmap, private val margin: Int) {
    fun draw(scope: DrawScope) = scope.drawImage(image, topLeft = Offset(-margin.toFloat(), -margin.toFloat()))

    companion object {
        /** Null when there is nothing to draw. [outline] starts at the origin and is [size] large. */
        fun of(outline: Path, size: Size, shadows: List<BoxShadow>): BoxShadowImage? {
            if (shadows.isEmpty() || size.width <= 0f || size.height <= 0f) return null
            // A blur fades out within two radii (3 sigma, with Android's sigma of 0.58 radius + 0.5).
            val margin = shadows.maxOf { ceil(it.radius * 2f + 2f + max(abs(it.dx), abs(it.dy))).toInt() }
            val image = ImageBitmap(ceil(size.width).toInt() + margin * 2, ceil(size.height).toInt() + margin * 2)
            val canvas = Canvas(image).nativeCanvas
            canvas.translate(margin.toFloat(), margin.toFloat())
            val path = outline.asAndroidPath()
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            for (shadow in shadows) {
                paint.color = shadow.color.toArgb()
                paint.maskFilter = BlurMaskFilter(max(shadow.radius, Float.MIN_VALUE), BlurMaskFilter.Blur.NORMAL)
                canvas.save()
                canvas.translate(shadow.dx, shadow.dy)
                canvas.drawPath(path, paint)
                canvas.restore()
            }
            // CSS draws a box shadow only outside the box.
            paint.maskFilter = null
            paint.color = android.graphics.Color.BLACK
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
            canvas.drawPath(path, paint)
            return BoxShadowImage(image, margin)
        }
    }
}
