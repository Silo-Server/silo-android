package org.siloserver.silo.common.overlays

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.util.LruCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/** Enough for a few hundred badges. */
private const val MAX_SHARED_BYTES = 4 * 1024 * 1024

/** A CSS box shadow in pixels; [radius] is Android's, see [cssBlurToShadowRadius]. */
internal data class BoxShadow(val color: Color, val dx: Float, val dy: Float, val radius: Float)

/**
 * The shadows around a badge, blurred once into a bitmap, with the badge's own
 * box on top when it is given.
 *
 * A shadow layer on the hardware canvas is blurred again for every badge in
 * every frame, which took most of the frame time on a Fire TV Stick 4K Max.
 * Build this in `drawWithCache` and only [draw] it per frame. With the box in
 * the same bitmap, a badge costs one image per frame instead of an image and
 * several shapes, which adds up on a screen full of cards.
 */
internal class BoxShadowImage private constructor(private val image: ImageBitmap, private val margin: Int) {
    fun draw(scope: DrawScope) = scope.drawImage(image, topLeft = Offset(-margin.toFloat(), -margin.toFloat()))

    companion object {
        private val shared = object : LruCache<Any, BoxShadowImage>(MAX_SHARED_BYTES) {
            override fun sizeOf(key: Any, value: BoxShadowImage) = value.image.width * value.image.height * 4
        }

        /**
         * The image [build] made for an equal [key] before, if it is still
         * around. The cards on a screen repeat the same few badges, and blurring
         * them again for each card holds up a row that scrolls into view.
         */
        fun shared(key: Any, build: () -> BoxShadowImage?): BoxShadowImage? =
            shared[key] ?: build()?.also { shared.put(key, it) }

        /**
         * Null when there is nothing to draw. [outline] starts at the origin and is [size] large.
         * [box] draws inside it, in pixels.
         */
        fun of(
            outline: Path,
            size: Size,
            shadows: List<BoxShadow>,
            box: (DrawScope.() -> Unit)? = null,
        ): BoxShadowImage? {
            if ((shadows.isEmpty() && box == null) || size.width <= 0f || size.height <= 0f) return null
            // A blur fades out within two radii (3 sigma, with Android's sigma of 0.58 radius + 0.5).
            // Without one, a clear pixel around the box keeps its edges smooth on a scaled card.
            val margin = shadows.maxOfOrNull { ceil(it.radius * 2f + 2f + max(abs(it.dx), abs(it.dy))).toInt() } ?: 1
            val image = ImageBitmap(ceil(size.width).toInt() + margin * 2, ceil(size.height).toInt() + margin * 2)
            val composeCanvas = Canvas(image)
            val canvas = composeCanvas.nativeCanvas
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
            if (box != null) CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, composeCanvas, size, box)
            return BoxShadowImage(image, margin)
        }
    }
}
