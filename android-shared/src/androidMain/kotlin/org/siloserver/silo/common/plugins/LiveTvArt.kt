package org.siloserver.silo.common.plugins

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils

/**
 * Silo+ artwork for live channels: a television showing the channel, as a
 * 2:3 poster for Home's cards and a 16:9 backdrop for the TV home screen's
 * hero. Drawn on the device from the channel's logo.
 */
internal object LiveTvArt {

    private val ACCENT = Color.rgb(124, 92, 255)
    private val LIVE_RED = Color.rgb(240, 20, 90)

    /** The 400×600 poster: a TV playing the channel, the number and name under it. */
    fun poster(name: String, num: Long, logo: Bitmap?): Bitmap {
        val w = 400f
        val h = 600f
        val bmp = Bitmap.createBitmap(w.toInt(), h.toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRect(0f, 0f, w, h, Paint().apply {
            shader = LinearGradient(0f, 0f, 0f, h, Color.rgb(26, 22, 70), Color.rgb(6, 8, 20), Shader.TileMode.CLAMP)
        })
        // Light from the screen spilling onto the background.
        c.drawCircle(w / 2, 230f, 230f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(w / 2, 230f, 230f, Color.argb(90, 124, 92, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        })
        television(c, RectF(34f, 92f, w - 34f, 92f + (w - 68f) * 0.66f), name, logo, 1f)

        if (num > 0) {
            c.drawText(num.toString(), 30f, 62f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(220, 255, 255, 255)
                textSize = 36f
                typeface = Typeface.DEFAULT_BOLD
            })
        }
        liveTag(c, w - 30f, 34f, 1f)

        val np = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 40f
            typeface = Typeface.DEFAULT_BOLD
        }
        val layout = StaticLayout.Builder.obtain(name, 0, name.length, np, (w - 56).toInt())
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        c.save()
        c.translate(28f, 440f)
        layout.draw(c)
        c.restore()
        return bmp
    }

    /** The 1280×720 backdrop: a large TV playing the channel on the right, dark on the left for the title. */
    fun backdrop(name: String, logo: Bitmap?): Bitmap {
        val w = 1280f
        val h = 720f
        val bmp = Bitmap.createBitmap(w.toInt(), h.toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRect(0f, 0f, w, h, Paint().apply {
            shader = LinearGradient(0f, 0f, w, h, Color.rgb(8, 10, 24), Color.rgb(30, 22, 78), Shader.TileMode.CLAMP)
        })
        val cx = w * 0.68f
        val cy = h * 0.46f
        c.drawCircle(cx, cy, 560f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(cx, cy, 560f, Color.argb(120, 124, 92, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        })
        // A floor line the TV stands on.
        c.drawRect(0f, h * 0.83f, w, h, Paint().apply {
            shader = LinearGradient(0f, h * 0.83f, 0f, h, Color.argb(60, 124, 92, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        })
        val tvW = 640f
        val tvH = tvW * 0.6f
        television(c, RectF(cx - tvW / 2, cy - tvH / 2 - 20f, cx + tvW / 2, cy + tvH / 2 - 20f), name, logo, 1.6f)
        liveTag(c, cx + tvW / 2 - 24f, cy - tvH / 2 + 2f, 1.5f)
        return bmp
    }

    /** A flat-screen TV in [frame] (the screen and bezel), on a stand, showing the channel. */
    private fun television(c: Canvas, frame: RectF, name: String, logo: Bitmap?, scale: Float) {
        val aa = Paint.ANTI_ALIAS_FLAG
        // Stand.
        val neckW = frame.width() * 0.08f
        val baseW = frame.width() * 0.42f
        val stand = Paint(aa).apply { color = Color.rgb(36, 38, 56) }
        c.drawRect(frame.centerX() - neckW / 2, frame.bottom - 4f, frame.centerX() + neckW / 2, frame.bottom + 26f * scale, stand)
        val base = Path().apply {
            moveTo(frame.centerX() - baseW / 2, frame.bottom + 40f * scale)
            lineTo(frame.centerX() + baseW / 2, frame.bottom + 40f * scale)
            lineTo(frame.centerX() + baseW / 2 - 18f * scale, frame.bottom + 24f * scale)
            lineTo(frame.centerX() - baseW / 2 + 18f * scale, frame.bottom + 24f * scale)
            close()
        }
        c.drawPath(base, stand)

        // Bezel, with a soft glow round it.
        val r = 14f * scale
        c.drawRoundRect(RectF(frame.left - 6f, frame.top - 6f, frame.right + 6f, frame.bottom + 6f), r + 6f, r + 6f,
            Paint(aa).apply { color = Color.argb(70, 124, 92, 255) })
        c.drawRoundRect(frame, r, r, Paint(aa).apply { color = Color.rgb(18, 19, 28) })
        val bezel = 10f * scale
        val screen = RectF(frame.left + bezel, frame.top + bezel, frame.right - bezel, frame.bottom - bezel * 1.6f)

        // The picture: the channel's colours behind its logo.
        c.drawRoundRect(screen, r * 0.5f, r * 0.5f, Paint(aa).apply {
            shader = LinearGradient(screen.left, screen.top, screen.right, screen.bottom,
                Color.rgb(44, 34, 120), Color.rgb(12, 60, 92), Shader.TileMode.CLAMP)
        })
        if (logo != null && logo.width > 0 && logo.height > 0) {
            val inner = RectF(screen.left + screen.width() * 0.16f, screen.top + screen.height() * 0.16f,
                screen.right - screen.width() * 0.16f, screen.bottom - screen.height() * 0.16f)
            val s = minOf(inner.width() / logo.width, inner.height() / logo.height)
            val lw = logo.width * s
            val lh = logo.height * s
            c.drawBitmap(logo, null,
                RectF(inner.centerX() - lw / 2, inner.centerY() - lh / 2, inner.centerX() + lw / 2, inner.centerY() + lh / 2),
                Paint(aa or Paint.FILTER_BITMAP_FLAG))
        } else {
            val initials = name.split(Regex("\\s+")).filter { it.isNotBlank() }.take(2)
                .joinToString("") { it.take(1) }.uppercase().ifBlank { "TV" }
            c.drawText(initials, screen.centerX(), screen.centerY() + screen.height() * 0.14f, Paint(aa).apply {
                color = Color.WHITE
                textSize = screen.height() * 0.42f
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            })
        }
        // Glare across the glass.
        c.save()
        c.clipRect(screen)
        val glare = Path().apply {
            moveTo(screen.left, screen.top)
            lineTo(screen.left + screen.width() * 0.45f, screen.top)
            lineTo(screen.left + screen.width() * 0.2f, screen.bottom)
            lineTo(screen.left, screen.bottom)
            close()
        }
        c.drawPath(glare, Paint(aa).apply { color = Color.argb(22, 255, 255, 255) })
        c.restore()
        // A progress bar along the bottom of the picture, like a channel playing.
        val barY = screen.bottom - 10f * scale
        val bar = Paint(aa).apply { strokeWidth = 4f * scale; strokeCap = Paint.Cap.ROUND }
        bar.color = Color.argb(90, 255, 255, 255)
        c.drawLine(screen.left + 16f * scale, barY, screen.right - 16f * scale, barY, bar)
        bar.color = ACCENT
        c.drawLine(screen.left + 16f * scale, barY, screen.left + screen.width() * 0.62f, barY, bar)
        // Power light.
        c.drawCircle(frame.right - 22f * scale, frame.bottom - bezel * 0.8f, 3f * scale, Paint(aa).apply { color = LIVE_RED })
    }

    /** A red "● LIVE" pill whose top-right corner is at ([right], [top]). */
    private fun liveTag(c: Canvas, right: Float, top: Float, scale: Float) {
        val tw = 104f * scale
        val th = 40f * scale
        val rect = RectF(right - tw, top, right, top + th)
        c.drawRoundRect(rect, th / 2, th / 2, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = LIVE_RED })
        c.drawCircle(rect.left + 20f * scale, rect.centerY(), 6f * scale, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        c.drawText("LIVE", rect.centerX() + 10f * scale, rect.centerY() + 9f * scale, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 24f * scale
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        })
    }
}
