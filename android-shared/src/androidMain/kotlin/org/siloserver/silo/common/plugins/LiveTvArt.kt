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

    private val ACCENT = Color.rgb(64, 150, 255)
    private val LIVE_RED = Color.rgb(240, 20, 90)

    /** The 400×600 poster: a TV playing the channel, the number and name under it. */
    fun poster(name: String, num: Long, logo: Bitmap?): Bitmap {
        val w = 400f
        val h = 600f
        val bmp = Bitmap.createBitmap(w.toInt(), h.toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRect(0f, 0f, w, h, Paint().apply {
            shader = LinearGradient(0f, 0f, 0f, h, Color.rgb(14, 32, 72), Color.rgb(4, 10, 22), Shader.TileMode.CLAMP)
        })
        // Light from the screen spilling onto the background.
        c.drawCircle(w / 2, 230f, 230f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(w / 2, 230f, 230f, Color.argb(90, 64, 150, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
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

    /**
     * The 1280×720 backdrop: a family on a sofa, seen from behind, watching
     * a big TV playing the channel. The left stays dark for the title.
     */
    fun backdrop(name: String, logo: Bitmap?): Bitmap {
        val w = 1280f
        val h = 720f
        val bmp = Bitmap.createBitmap(w.toInt(), h.toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        // A dark living room, lit by the TV.
        c.drawRect(0f, 0f, w, h, Paint().apply {
            shader = LinearGradient(0f, 0f, w, h, Color.rgb(6, 12, 26), Color.rgb(12, 34, 74), Shader.TileMode.CLAMP)
        })
        val cx = w * 0.66f
        val cy = h * 0.34f
        c.drawCircle(cx, cy, 620f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(cx, cy, 620f, Color.argb(130, 64, 150, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        })
        // The wall and floor meet behind the sofa.
        c.drawRect(0f, h * 0.60f, w, h, Paint().apply {
            shader = LinearGradient(0f, h * 0.60f, 0f, h, Color.argb(70, 22, 54, 120), Color.argb(200, 4, 4, 12), Shader.TileMode.CLAMP)
        })
        val tvW = 520f
        val tvH = tvW * 0.6f
        // Wall-mounted: no stand.
        television(c, RectF(cx - tvW / 2, cy - tvH / 2, cx + tvW / 2, cy + tvH / 2), name, logo, 1.4f, stand = false)
        liveTag(c, cx + tvW / 2 - 20f, cy - tvH / 2 + 18f, 1.3f)
        family(c, cx, h * 0.62f, 1f)
        return bmp
    }

    /**
     * A sofa with two grown-ups and two children on it, from behind, rim-lit
     * by the screen. [cx] is the sofa's centre, [top] the top of its back.
     */
    private fun family(c: Canvas, cx: Float, top: Float, s: Float) {
        val aa = Paint.ANTI_ALIAS_FLAG
        val body = Paint(aa).apply { color = Color.rgb(6, 6, 14) }
        val rim = Paint(aa).apply {
            color = Color.argb(150, 130, 190, 255)
            style = Paint.Style.STROKE
            strokeWidth = 3f * s
        }
        val glowFill = Paint(aa).apply { color = Color.argb(45, 110, 170, 255) }

        // People first (heads and shoulders above the sofa back), then the sofa over their lower half.
        data class Person(val x: Float, val head: Float, val shoulders: Float, val height: Float)
        val people = listOf(
            Person(cx - 190f * s, 34f * s, 120f * s, 150f * s), // grown-up
            Person(cx - 62f * s, 24f * s, 82f * s, 108f * s), // child
            Person(cx + 52f * s, 22f * s, 76f * s, 98f * s), // child
            Person(cx + 182f * s, 32f * s, 112f * s, 142f * s), // grown-up
        )
        for (p in people) {
            val baseY = top + 40f * s
            val shoulderTop = baseY - p.height + p.head * 2.2f
            val torso = RectF(p.x - p.shoulders / 2, shoulderTop, p.x + p.shoulders / 2, baseY + 60f * s)
            val headY = shoulderTop - p.head * 0.85f
            // Soft glow behind each silhouette, then the outline light, then the body.
            c.drawCircle(p.x, headY, p.head * 1.35f, glowFill)
            c.drawRoundRect(torso, p.shoulders * 0.42f, p.shoulders * 0.42f, rim)
            c.drawCircle(p.x, headY, p.head, rim)
            c.drawRoundRect(torso, p.shoulders * 0.42f, p.shoulders * 0.42f, body)
            c.drawRect(p.x - p.head * 0.45f, headY + p.head * 0.6f, p.x + p.head * 0.45f, shoulderTop + 6f * s, body)
            c.drawCircle(p.x, headY, p.head, body)
        }
        // A grown-up's arm round the child next to them.
        val arm = Path().apply {
            moveTo(cx - 150f * s, top - 46f * s)
            quadTo(cx - 110f * s, top - 70f * s, cx - 80f * s, top - 58f * s)
            lineTo(cx - 80f * s, top - 44f * s)
            quadTo(cx - 112f * s, top - 52f * s, cx - 146f * s, top - 28f * s)
            close()
        }
        c.drawPath(arm, body)

        // The sofa: back, two arms and the seat, with light along the top edge.
        val sofaW = 600f * s
        val back = RectF(cx - sofaW / 2, top, cx + sofaW / 2, top + 150f * s)
        val sofa = Paint(aa).apply {
            shader = LinearGradient(0f, top, 0f, top + 150f * s, Color.rgb(22, 44, 86), Color.rgb(6, 12, 24), Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(back, 34f * s, 34f * s, sofa)
        val armW = 62f * s
        c.drawRoundRect(RectF(back.left - armW * 0.6f, top + 46f * s, back.left + armW * 0.4f, top + 190f * s), 26f * s, 26f * s, sofa)
        c.drawRoundRect(RectF(back.right - armW * 0.4f, top + 46f * s, back.right + armW * 0.6f, top + 190f * s), 26f * s, 26f * s, sofa)
        c.drawRoundRect(RectF(back.left, top + 110f * s, back.right, top + 200f * s), 22f * s, 22f * s, Paint(aa).apply { color = Color.rgb(10, 20, 40) })
        c.drawRoundRect(RectF(back.left + 10f * s, top, back.right - 10f * s, top + 6f * s), 3f * s, 3f * s,
            Paint(aa).apply { color = Color.argb(120, 140, 200, 255) })
        // Cushion seams on the back.
        val seam = Paint(aa).apply { color = Color.argb(60, 0, 0, 0); strokeWidth = 3f * s }
        c.drawLine(cx - sofaW / 6, top + 14f * s, cx - sofaW / 6, top + 108f * s, seam)
        c.drawLine(cx + sofaW / 6, top + 14f * s, cx + sofaW / 6, top + 108f * s, seam)
    }

    /** A flat-screen TV in [frame] (the screen and bezel), on a stand, showing the channel. */
    private fun television(c: Canvas, frame: RectF, name: String, logo: Bitmap?, scale: Float, stand: Boolean = true) {
        if (stand) drawStand(c, frame, scale)
        drawScreen(c, frame, name, logo, scale)
    }

    private fun drawStand(c: Canvas, frame: RectF, scale: Float) {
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
    }

    private fun drawScreen(c: Canvas, frame: RectF, name: String, logo: Bitmap?, scale: Float) {
        val aa = Paint.ANTI_ALIAS_FLAG
        // Bezel, with a soft glow round it.
        val r = 14f * scale
        c.drawRoundRect(RectF(frame.left - 6f, frame.top - 6f, frame.right + 6f, frame.bottom + 6f), r + 6f, r + 6f,
            Paint(aa).apply { color = Color.argb(70, 64, 150, 255) })
        c.drawRoundRect(frame, r, r, Paint(aa).apply { color = Color.rgb(18, 19, 28) })
        val bezel = 10f * scale
        val screen = RectF(frame.left + bezel, frame.top + bezel, frame.right - bezel, frame.bottom - bezel * 1.6f)

        // The picture: the channel's colours behind its logo.
        c.drawRoundRect(screen, r * 0.5f, r * 0.5f, Paint(aa).apply {
            shader = LinearGradient(screen.left, screen.top, screen.right, screen.bottom,
                Color.rgb(24, 74, 160), Color.rgb(12, 60, 92), Shader.TileMode.CLAMP)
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
