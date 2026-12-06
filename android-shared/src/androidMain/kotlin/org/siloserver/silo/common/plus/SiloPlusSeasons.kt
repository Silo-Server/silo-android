package org.siloserver.silo.common.plus

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.LocalDate
import java.time.MonthDay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Silo+ seasonal decorations: snow and lights at Christmas, confetti at New
 * Year, hearts for Valentine's, and so on, drawn lightly over the app's main
 * screens. Automatic by date, a chosen season, or off. Never over the player:
 * the player screens call [HideWhilePlaying], and Live TV / Multi view run in
 * their own activities, which have no decorations.
 */
object SiloPlusSeasons {

    enum class Season(val id: String, val label: String) {
        CHRISTMAS("christmas", "Christmas"),
        NEW_YEAR("newyear", "New Year"),
        VALENTINES("valentines", "Valentine's Day"),
        ST_PATRICKS("stpatricks", "St Patrick's Day"),
        EASTER("easter", "Easter"),
        HALLOWEEN("halloween", "Halloween"),
        BONFIRE("bonfire", "Bonfire Night"),
    }

    const val AUTO = "auto"
    const val OFF = "off"
    private const val PREFS = "silo_plus_theme"

    /** How many player screens are open; decorations hide while any is. */
    @Volatile var playersOpen: Int = 0
        private set

    /** Hides the decorations while the calling screen (a video player) is showing. */
    @Composable
    fun HideWhilePlaying() {
        DisposableEffect(Unit) {
            playersOpen++
            onDispose { playersOpen = (playersOpen - 1).coerceAtLeast(0) }
        }
    }

    /** auto, off, or a season's id. */
    var mode: String by mutableStateOf(AUTO)
        private set
    @Volatile private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        mode = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("seasonal", AUTO) ?: AUTO
        loaded = true
    }

    fun reload(context: Context) {
        loaded = false
        ensureLoaded(context)
    }

    fun select(context: Context, value: String) {
        mode = value
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("seasonal", value).apply()
    }

    /** What shows now, or null for nothing. */
    fun current(today: LocalDate = LocalDate.now()): Season? = when (mode) {
        OFF -> null
        AUTO -> byDate(today)
        else -> Season.entries.firstOrNull { it.id == mode }
    }

    fun label(value: String = mode): String = when (value) {
        AUTO -> "Automatic" + (byDate(LocalDate.now())?.let { " (${it.label} now)" } ?: "")
        OFF -> "Off"
        else -> Season.entries.firstOrNull { it.id == value }?.label ?: "Automatic"
    }

    /** The season for a date, by the UK calendar. */
    fun byDate(d: LocalDate): Season? {
        val md = MonthDay.from(d)
        fun between(a: MonthDay, b: MonthDay) = !md.isBefore(a) && !md.isAfter(b)
        val easter = easterSunday(d.year)
        return when {
            between(MonthDay.of(12, 1), MonthDay.of(12, 26)) -> Season.CHRISTMAS
            between(MonthDay.of(12, 27), MonthDay.of(12, 31)) || between(MonthDay.of(1, 1), MonthDay.of(1, 2)) -> Season.NEW_YEAR
            between(MonthDay.of(2, 10), MonthDay.of(2, 14)) -> Season.VALENTINES
            between(MonthDay.of(3, 15), MonthDay.of(3, 17)) -> Season.ST_PATRICKS
            !d.isBefore(easter.minusDays(2)) && !d.isAfter(easter.plusDays(1)) -> Season.EASTER
            between(MonthDay.of(10, 24), MonthDay.of(10, 31)) -> Season.HALLOWEEN
            between(MonthDay.of(11, 4), MonthDay.of(11, 5)) -> Season.BONFIRE
            else -> null
        }
    }

    /** Easter Sunday (Gregorian), by the anonymous algorithm. */
    private fun easterSunday(y: Int): LocalDate {
        val a = y % 19
        val b = y / 100
        val c = y % 100
        val d = b / 4
        val e = b % 4
        val f = (b + 8) / 25
        val g = (b - f + 1) / 3
        val h = (19 * a + b - d - g + 15) % 30
        val i = c / 4
        val k = c % 4
        val l = (32 + 2 * e + 2 * i - h - k) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val month = (h + l - 7 * m + 114) / 31
        val day = (h + l - 7 * m + 114) % 31 + 1
        return LocalDate.of(y, month, day)
    }

    /** Lays the decorations over [activity]'s screen. Call once, after setContent. */
    fun attach(activity: Activity) {
        ensureLoaded(activity)
        val v = DecorationsView(activity)
        activity.addContentView(v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
}

/** Draws the season's particles. Takes no touches and no focus. */
@SuppressLint("ViewConstructor")
private class DecorationsView(context: Context) : View(context) {

    private class Bit(var x: Float, var y: Float, var vx: Float, var vy: Float, var size: Float, var rot: Float, var spin: Float, var color: Int, var phase: Float, var life: Float = 1f, val spark: Boolean = false)

    private val density = resources.displayMetrics.density
    private val tv = context.packageManager.hasSystemFeature("android.software.leanback")
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val oval = RectF()
    private val bits = ArrayList<Bit>()
    private var season: SiloPlusSeasons.Season? = null
    private var last = 0L
    private var t = 0f
    private var burstTimer = 0f

    init {
        isFocusable = false
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?) = false

    private fun dp(v: Float) = v * density

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        last = 0L
        if (visibility == VISIBLE) invalidate()
    }

    private fun count() = when (season) {
        SiloPlusSeasons.Season.CHRISTMAS -> if (tv) 70 else 45
        SiloPlusSeasons.Season.BONFIRE, SiloPlusSeasons.Season.NEW_YEAR -> if (tv) 50 else 35
        else -> if (tv) 22 else 14
    }

    private fun spawn(fromTop: Boolean): Bit {
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        val r = Random
        return when (season) {
            SiloPlusSeasons.Season.CHRISTMAS -> Bit(r.nextFloat() * w, if (fromTop) -dp(10f) else r.nextFloat() * h, 0f, dp(18f + r.nextFloat() * 34f),
                dp(1.4f + r.nextFloat() * 2.6f), 0f, 0f, Color.WHITE, r.nextFloat() * 6f)
            SiloPlusSeasons.Season.NEW_YEAR -> Bit(r.nextFloat() * w, if (fromTop) -dp(10f) else r.nextFloat() * h, dp(r.nextFloat() * 10f - 5f), dp(30f + r.nextFloat() * 40f),
                dp(3f + r.nextFloat() * 3f), r.nextFloat() * 360f, r.nextFloat() * 300f - 150f,
                listOf(0xFFFFD54F, 0xFFE0E0E0, 0xFF64B5F6, 0xFFF06292, 0xFF81C784).random().toInt(), 0f)
            SiloPlusSeasons.Season.VALENTINES -> Bit(r.nextFloat() * w, if (fromTop) h + dp(20f) else r.nextFloat() * h, 0f, -dp(18f + r.nextFloat() * 22f),
                dp(6f + r.nextFloat() * 6f), 0f, 0f, listOf(0xFFE91E63, 0xFFF48FB1, 0xFFFF5252).random().toInt(), r.nextFloat() * 6f)
            SiloPlusSeasons.Season.ST_PATRICKS -> Bit(r.nextFloat() * w, if (fromTop) -dp(16f) else r.nextFloat() * h, 0f, dp(16f + r.nextFloat() * 20f),
                dp(4f + r.nextFloat() * 3f), r.nextFloat() * 360f, r.nextFloat() * 60f - 30f, listOf(0xFF43A047, 0xFF66BB6A, 0xFF2E7D32).random().toInt(), r.nextFloat() * 6f)
            SiloPlusSeasons.Season.EASTER -> Bit(r.nextFloat() * w, if (fromTop) -dp(20f) else r.nextFloat() * h, 0f, dp(14f + r.nextFloat() * 16f),
                dp(6f + r.nextFloat() * 4f), r.nextFloat() * 40f - 20f, r.nextFloat() * 30f - 15f,
                listOf(0xFFFFF59D, 0xFFB3E5FC, 0xFFF8BBD0, 0xFFC5E1A5, 0xFFD1C4E9).random().toInt(), r.nextFloat() * 6f)
            SiloPlusSeasons.Season.HALLOWEEN -> if (r.nextFloat() < 0.4f) {
                // A bat crossing
                val left = r.nextBoolean()
                Bit(if (left) -dp(30f) else w + dp(30f), dp(30f) + r.nextFloat() * h * 0.5f, (if (left) 1 else -1) * dp(40f + r.nextFloat() * 50f), dp(r.nextFloat() * 10f - 5f),
                    dp(8f + r.nextFloat() * 6f), 0f, 0f, 0xFF1A1A1A.toInt(), r.nextFloat() * 6f, life = 2f)
            } else {
                Bit(r.nextFloat() * w, if (fromTop) -dp(12f) else r.nextFloat() * h, 0f, dp(16f + r.nextFloat() * 22f),
                    dp(4f + r.nextFloat() * 3f), r.nextFloat() * 360f, r.nextFloat() * 120f - 60f,
                    listOf(0xFFFF9800, 0xFFE65100, 0xFFFFB74D).random().toInt(), r.nextFloat() * 6f)
            }
            else -> Bit(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0, 0f, life = 0f) // Bonfire uses bursts
        }
    }

    private fun burst() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val cx = w * (0.1f + Random.nextFloat() * 0.8f)
        val cy = h * (0.08f + Random.nextFloat() * 0.4f)
        val color = listOf(0xFFFFD54F, 0xFFFF7043, 0xFF4FC3F7, 0xFFBA68C8, 0xFFFFFFFF, 0xFF81C784).random().toInt()
        val n = if (tv) 36 else 26
        repeat(n) { i ->
            val a = (2 * PI * i / n).toFloat()
            val speed = dp(60f + Random.nextFloat() * 50f)
            bits += Bit(cx, cy, cos(a) * speed, sin(a) * speed, dp(1.8f), 0f, 0f, color, 0f, life = 1f, spark = true)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (SiloPlusSeasons.playersOpen > 0) {
            // A video is playing: draw nothing, and look again shortly.
            if (bits.isNotEmpty()) bits.clear()
            last = 0L
            postInvalidateDelayed(400)
            return
        }
        val s = SiloPlusSeasons.current()
        if (s != season) {
            season = s
            bits.clear()
            last = 0L
        }
        if (s == null || width == 0) {
            // Nothing this season: look again now and then, in case it's switched on.
            postInvalidateDelayed(4000)
            return
        }
        val now = System.nanoTime()
        val dt = if (last == 0L) 0f else ((now - last) / 1e9f).coerceAtMost(0.05f)
        last = now
        t += dt
        val h = height.toFloat()
        val w = width.toFloat()

        if (s == SiloPlusSeasons.Season.BONFIRE || s == SiloPlusSeasons.Season.NEW_YEAR) {
            burstTimer -= dt
            if (burstTimer <= 0f) {
                burst()
                burstTimer = 0.9f + Random.nextFloat() * 1.6f
            }
        }
        if (s != SiloPlusSeasons.Season.BONFIRE) {
            val wanted = count()
            val falling = bits.count { !it.spark }
            if (bits.isEmpty()) repeat(wanted) { bits += spawn(false) } else if (falling < wanted) bits += spawn(true)
        }

        val it = bits.iterator()
        while (it.hasNext()) {
            val b = it.next()
            if (b.spark) {
                b.x += b.vx * dt
                b.y += b.vy * dt
                b.vy += dp(60f) * dt
                b.vx *= (1f - 0.9f * dt)
                b.life -= dt * 0.7f
                if (b.life <= 0f) {
                    it.remove()
                    continue
                }
                paint.color = b.color
                paint.alpha = (b.life * 230).toInt().coerceIn(0, 255)
                canvas.drawCircle(b.x, b.y, b.size, paint)
                continue
            }
            b.x += (b.vx + sin(t * 1.3f + b.phase) * dp(14f)) * dt
            b.y += b.vy * dt
            b.rot += b.spin * dt
            val gone = b.y > h + dp(30f) || b.y < -dp(40f) || b.x < -dp(60f) || b.x > w + dp(60f)
            if (gone) {
                it.remove()
                continue
            }
            draw(canvas, s, b)
        }
        if (s == SiloPlusSeasons.Season.CHRISTMAS) lights(canvas, w)
        postInvalidateOnAnimation()
    }

    private fun draw(canvas: Canvas, s: SiloPlusSeasons.Season, b: Bit) {
        paint.color = b.color
        when (s) {
            SiloPlusSeasons.Season.CHRISTMAS -> {
                paint.alpha = 200
                canvas.drawCircle(b.x, b.y, b.size, paint)
            }
            SiloPlusSeasons.Season.NEW_YEAR -> {
                paint.alpha = 220
                canvas.save()
                canvas.rotate(b.rot, b.x, b.y)
                canvas.drawRect(b.x - b.size, b.y - b.size * 0.45f, b.x + b.size, b.y + b.size * 0.45f, paint)
                canvas.restore()
            }
            SiloPlusSeasons.Season.VALENTINES -> {
                paint.alpha = (150 + 60 * sin(t * 2 + b.phase)).toInt()
                heart(canvas, b.x, b.y, b.size)
            }
            SiloPlusSeasons.Season.ST_PATRICKS -> {
                paint.alpha = 210
                canvas.save()
                canvas.rotate(b.rot, b.x, b.y)
                val r = b.size * 0.55f
                canvas.drawCircle(b.x, b.y - r, r, paint)
                canvas.drawCircle(b.x - r * 0.95f, b.y + r * 0.35f, r, paint)
                canvas.drawCircle(b.x + r * 0.95f, b.y + r * 0.35f, r, paint)
                stroke.color = b.color
                stroke.alpha = 210
                stroke.strokeWidth = dp(1.4f)
                canvas.drawLine(b.x, b.y + r * 0.4f, b.x + r * 0.6f, b.y + b.size * 1.4f, stroke)
                canvas.restore()
            }
            SiloPlusSeasons.Season.EASTER -> {
                paint.alpha = 225
                canvas.save()
                canvas.rotate(b.rot, b.x, b.y)
                oval.set(b.x - b.size * 0.75f, b.y - b.size, b.x + b.size * 0.75f, b.y + b.size)
                canvas.drawOval(oval, paint)
                stroke.color = Color.WHITE
                stroke.alpha = 170
                stroke.strokeWidth = dp(1.2f)
                canvas.drawLine(b.x - b.size * 0.7f, b.y, b.x + b.size * 0.7f, b.y, stroke)
                canvas.restore()
            }
            SiloPlusSeasons.Season.HALLOWEEN -> if (b.life >= 2f) bat(canvas, b) else {
                paint.alpha = 200
                canvas.save()
                canvas.rotate(b.rot, b.x, b.y)
                oval.set(b.x - b.size, b.y - b.size * 0.5f, b.x + b.size, b.y + b.size * 0.5f)
                canvas.drawOval(oval, paint)
                canvas.restore()
            }
            SiloPlusSeasons.Season.BONFIRE -> Unit
        }
    }

    private fun heart(canvas: Canvas, x: Float, y: Float, s: Float) {
        path.reset()
        path.moveTo(x, y + s * 0.9f)
        path.cubicTo(x - s * 1.6f, y - s * 0.1f, x - s * 0.7f, y - s * 1.3f, x, y - s * 0.4f)
        path.cubicTo(x + s * 0.7f, y - s * 1.3f, x + s * 1.6f, y - s * 0.1f, x, y + s * 0.9f)
        path.close()
        canvas.drawPath(path, paint)
    }

    private fun bat(canvas: Canvas, b: Bit) {
        val flap = sin(t * 14f + b.phase)
        val s = b.size
        paint.alpha = 210
        path.reset()
        path.moveTo(b.x, b.y)
        path.quadTo(b.x - s * 0.8f, b.y - s * 0.6f * flap - s * 0.2f, b.x - s * 1.8f, b.y - s * 0.5f * flap)
        path.quadTo(b.x - s * 1.1f, b.y + s * 0.1f, b.x - s * 0.9f, b.y + s * 0.35f)
        path.quadTo(b.x - s * 0.5f, b.y + s * 0.15f, b.x, b.y + s * 0.45f)
        path.quadTo(b.x + s * 0.5f, b.y + s * 0.15f, b.x + s * 0.9f, b.y + s * 0.35f)
        path.quadTo(b.x + s * 1.1f, b.y + s * 0.1f, b.x + s * 1.8f, b.y - s * 0.5f * flap)
        path.quadTo(b.x + s * 0.8f, b.y - s * 0.6f * flap - s * 0.2f, b.x, b.y)
        path.close()
        canvas.drawPath(path, paint)
    }

    /** A string of fairy lights along the top edge, twinkling. */
    private fun lights(canvas: Canvas, w: Float) {
        val gap = dp(if (tv) 46f else 34f)
        val sag = dp(7f)
        stroke.color = 0xFF2E3B2E.toInt()
        stroke.alpha = 200
        stroke.strokeWidth = dp(1.5f)
        path.reset()
        var x = 0f
        path.moveTo(0f, dp(4f))
        while (x < w) {
            path.quadTo(x + gap / 2, dp(4f) + sag * 2, x + gap, dp(4f))
            x += gap
        }
        canvas.drawPath(path, stroke)
        val colors = intArrayOf(0xFFFF5252.toInt(), 0xFFFFD740.toInt(), 0xFF69F0AE.toInt(), 0xFF40C4FF.toInt(), 0xFFFF80AB.toInt())
        var i = 0
        x = gap / 2
        while (x < w) {
            val c = colors[i % colors.size]
            val glow = 0.55f + 0.45f * sin(t * 2.2f + i * 1.7f)
            paint.color = c
            paint.alpha = (60 * glow).toInt()
            canvas.drawCircle(x, dp(4f) + sag + dp(4f), dp(7f), paint)
            paint.alpha = (150 + 105 * glow).toInt().coerceAtMost(255)
            oval.set(x - dp(3f), dp(4f) + sag, x + dp(3f), dp(4f) + sag + dp(9f))
            canvas.drawOval(oval, paint)
            x += gap
            i++
        }
    }
}
