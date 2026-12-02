package org.siloserver.silo.common.games

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/**
 * Silo+ Games: the on-screen controller for touch screens. A D-pad (or an
 * analog stick for N64) on the left, the console's buttons on the right,
 * shoulders in the top corners, Start/Select at the bottom. Multi-touch.
 *
 * Buttons send RetroPad key codes (KEYCODE_BUTTON_A is RetroPad A, the right
 * face button); the D-pad and sticks send axis values. Touches that miss
 * every control fall through to the game (the Nintendo DS touch screen).
 */
@SuppressLint("ViewConstructor")
class TouchPadView(context: Context, private val layout: PadLayout) : View(context) {

    /** A button press or release: RetroPad key code and KeyEvent action. */
    var onKey: ((keyCode: Int, action: Int) -> Unit)? = null
    /** D-pad or stick: source (see [SOURCE_DPAD] etc), x and y in -1..1. */
    var onAxis: ((source: Int, x: Float, y: Float) -> Unit)? = null
    var onMenu: (() -> Unit)? = null

    private enum class Kind { BUTTON, DPAD, STICK, MENU }

    private class Control(
        val kind: Kind,
        val label: String,
        val key: Int = 0,
        /** For sticks: which axis source to send. */
        val source: Int = SOURCE_DPAD,
        /** For axis buttons (N64 C buttons): the direction they push. */
        val axis: Pair<Float, Float>? = null,
        val color: Int = Color.argb(70, 255, 255, 255),
    ) {
        val rect = RectF()
        var pointer = -1
        var x = 0f
        var y = 0f
    }

    private val controls = ArrayList<Control>()
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = Color.argb(150, 255, 255, 255)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 255, 255, 255)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    init {
        build()
        isHapticFeedbackEnabled = true
    }

    private fun b(label: String, key: Int, color: Int = Color.argb(70, 255, 255, 255)) = Control(Kind.BUTTON, label, key, color = color)

    private fun build() {
        val red = Color.argb(90, 230, 60, 70)
        val green = Color.argb(90, 40, 180, 110)
        val blue = Color.argb(90, 60, 120, 230)
        val yellow = Color.argb(90, 230, 190, 40)
        controls.clear()
        if (layout == PadLayout.N64) controls += Control(Kind.STICK, "", source = SOURCE_ANALOG_LEFT)
        else controls += Control(Kind.DPAD, "")
        val face: List<Control> = when (layout) {
            PadLayout.NES, PadLayout.GB, PadLayout.PCE -> listOf(b(if (layout == PadLayout.PCE) "II" else "B", KeyEvent.KEYCODE_BUTTON_B, red), b(if (layout == PadLayout.PCE) "I" else "A", KeyEvent.KEYCODE_BUTTON_A, red))
            PadLayout.SNES, PadLayout.NDS -> listOf(b("Y", KeyEvent.KEYCODE_BUTTON_Y, green), b("X", KeyEvent.KEYCODE_BUTTON_X, blue), b("B", KeyEvent.KEYCODE_BUTTON_B, yellow), b("A", KeyEvent.KEYCODE_BUTTON_A, red))
            PadLayout.GBA -> listOf(b("B", KeyEvent.KEYCODE_BUTTON_B, red), b("A", KeyEvent.KEYCODE_BUTTON_A, red))
            // Mega Drive: A, B, C are RetroPad Y, B, A in Genesis Plus GX.
            PadLayout.GENESIS -> listOf(b("A", KeyEvent.KEYCODE_BUTTON_Y), b("B", KeyEvent.KEYCODE_BUTTON_B), b("C", KeyEvent.KEYCODE_BUTTON_A))
            PadLayout.SMS -> listOf(b("1", KeyEvent.KEYCODE_BUTTON_B), b("2", KeyEvent.KEYCODE_BUTTON_A))
            PadLayout.PSX -> listOf(b("□", KeyEvent.KEYCODE_BUTTON_Y, Color.argb(90, 220, 110, 200)), b("△", KeyEvent.KEYCODE_BUTTON_X, green), b("×", KeyEvent.KEYCODE_BUTTON_B, blue), b("○", KeyEvent.KEYCODE_BUTTON_A, red))
            // N64 (Mupen64Plus-Next): A is RetroPad B, B is RetroPad Y; C buttons are the right stick.
            PadLayout.N64 -> listOf(
                b("B", KeyEvent.KEYCODE_BUTTON_Y, green), b("A", KeyEvent.KEYCODE_BUTTON_B, blue),
                Control(Kind.BUTTON, "C▲", source = SOURCE_ANALOG_RIGHT, axis = 0f to -1f, color = yellow),
                Control(Kind.BUTTON, "C▼", source = SOURCE_ANALOG_RIGHT, axis = 0f to 1f, color = yellow),
                Control(Kind.BUTTON, "C◀", source = SOURCE_ANALOG_RIGHT, axis = -1f to 0f, color = yellow),
                Control(Kind.BUTTON, "C▶", source = SOURCE_ANALOG_RIGHT, axis = 1f to 0f, color = yellow),
            )
            PadLayout.ARCADE -> listOf(b("1", KeyEvent.KEYCODE_BUTTON_B, red), b("2", KeyEvent.KEYCODE_BUTTON_A, yellow), b("3", KeyEvent.KEYCODE_BUTTON_Y, green), b("4", KeyEvent.KEYCODE_BUTTON_X, blue))
            PadLayout.ATARI -> listOf(b("FIRE", KeyEvent.KEYCODE_BUTTON_B, red))
        }
        controls += face
        val shoulders = when (layout) {
            PadLayout.SNES, PadLayout.GBA, PadLayout.NDS -> listOf(b("L", KeyEvent.KEYCODE_BUTTON_L1), b("R", KeyEvent.KEYCODE_BUTTON_R1))
            PadLayout.PSX -> listOf(b("L1", KeyEvent.KEYCODE_BUTTON_L1), b("R1", KeyEvent.KEYCODE_BUTTON_R1), b("L2", KeyEvent.KEYCODE_BUTTON_L2), b("R2", KeyEvent.KEYCODE_BUTTON_R2))
            PadLayout.N64 -> listOf(b("L", KeyEvent.KEYCODE_BUTTON_L1), b("R", KeyEvent.KEYCODE_BUTTON_R1), b("Z", KeyEvent.KEYCODE_BUTTON_L2))
            else -> emptyList()
        }
        controls += shoulders
        val middle = when (layout) {
            PadLayout.N64, PadLayout.SMS, PadLayout.ATARI -> listOf(b("START", KeyEvent.KEYCODE_BUTTON_START))
            PadLayout.ARCADE -> listOf(b("COIN", KeyEvent.KEYCODE_BUTTON_SELECT), b("START", KeyEvent.KEYCODE_BUTTON_START))
            PadLayout.PCE -> listOf(b("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT), b("RUN", KeyEvent.KEYCODE_BUTTON_START))
            PadLayout.GENESIS -> listOf(b("MODE", KeyEvent.KEYCODE_BUTTON_SELECT), b("START", KeyEvent.KEYCODE_BUTTON_START))
            else -> listOf(b("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT), b("START", KeyEvent.KEYCODE_BUTTON_START))
        }
        controls += middle
        controls += Control(Kind.MENU, "☰")
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        place(w.toFloat(), h.toFloat())
    }

    /** Lays the controls out for the screen size: landscape puts them over the sides of the game. */
    private fun place(w: Float, h: Float) {
        val unit = min(w, h) * (if (w > h) 0.115f else 0.13f)
        val margin = dp(18f)
        val padR = unit * 1.55f
        val padCx = margin + padR
        val padCy = h - margin - padR - (if (w > h) 0f else unit * 0.2f)
        controls.firstOrNull { it.kind == Kind.DPAD || it.kind == Kind.STICK }?.rect?.set(padCx - padR, padCy - padR, padCx + padR, padCy + padR)

        val face = controls.filter { it.kind == Kind.BUTTON && it.key != KeyEvent.KEYCODE_BUTTON_START && it.key != KeyEvent.KEYCODE_BUTTON_SELECT && !isShoulder(it) }
        val fr = unit * 0.62f
        val fcx = w - margin - padR
        val fcy = padCy
        // Diamond for four buttons, a slanted pair for two or three, a 2×3 grid for N64.
        val spots: List<Pair<Float, Float>> = when (face.size) {
            1 -> listOf(0f to 0f)
            2 -> listOf(-0.75f to 0.45f, 0.75f to -0.45f)
            3 -> listOf(-1.1f to 0.5f, 0f to 0f, 1.1f to -0.5f)
            4 -> listOf(-1f to 0f, 0f to -1f, 0f to 1f, 1f to 0f)
            else -> listOf(-1.2f to 0.55f, -0.1f to 1.0f, 0.75f to -1.25f, 0.75f to 0.15f, 0.05f to -0.55f, 1.45f to -0.55f)
        }
        face.forEachIndexed { i, c ->
            val (dx, dy) = spots.getOrElse(i) { 0f to 0f }
            val r = if (face.size > 4 && c.axis != null) fr * 0.72f else fr
            val cx = fcx + dx * fr * 1.5f
            val cy = fcy + dy * fr * 1.5f
            c.rect.set(cx - r, cy - r, cx + r, cy + r)
        }

        val sh = controls.filter { isShoulder(it) }
        val sw = unit * 1.5f
        val shh = unit * 0.62f
        sh.forEachIndexed { i, c ->
            val left = c.label.startsWith("L") || c.label == "Z"
            val row = when (c.label) { "L2", "R2" -> 1; "Z" -> 1; else -> 0 }
            val top = if (w > h) margin + row * (shh + dp(8f)) else padCy - padR - shh - margin - row * (shh + dp(8f))
            val x = if (left) margin else w - margin - sw
            c.rect.set(x, top, x + sw, top + shh)
        }

        val mid = controls.filter { it.kind == Kind.BUTTON && (it.key == KeyEvent.KEYCODE_BUTTON_START || it.key == KeyEvent.KEYCODE_BUTTON_SELECT) }
        val mw = unit * 1.15f
        val mh = unit * 0.45f
        val gap = dp(12f)
        val totalW = mid.size * mw + (mid.size - 1) * gap
        mid.forEachIndexed { i, c ->
            val x = w / 2 - totalW / 2 + i * (mw + gap)
            c.rect.set(x, h - margin - mh, x + mw, h - margin)
        }
        controls.first { it.kind == Kind.MENU }.rect.apply {
            val s = unit * 0.6f
            set(w / 2 - s / 2, margin, w / 2 + s / 2, margin + s)
        }
        text.textSize = unit * 0.36f
        invalidate()
    }

    private fun isShoulder(c: Control) = c.key == KeyEvent.KEYCODE_BUTTON_L1 || c.key == KeyEvent.KEYCODE_BUTTON_R1 ||
        c.key == KeyEvent.KEYCODE_BUTTON_L2 || c.key == KeyEvent.KEYCODE_BUTTON_R2

    override fun onDraw(canvas: Canvas) {
        for (c in controls) {
            val pressed = c.pointer >= 0
            when (c.kind) {
                Kind.DPAD -> {
                    val cx = c.rect.centerX()
                    val cy = c.rect.centerY()
                    val r = c.rect.width() / 2
                    fill.color = Color.argb(45, 255, 255, 255)
                    canvas.drawCircle(cx, cy, r, fill)
                    canvas.drawCircle(cx, cy, r, ring)
                    val arm = r * 0.34f
                    fill.color = Color.argb(120, 255, 255, 255)
                    canvas.drawRoundRect(cx - arm, cy - r * 0.85f, cx + arm, cy + r * 0.85f, arm * 0.4f, arm * 0.4f, fill)
                    canvas.drawRoundRect(cx - r * 0.85f, cy - arm, cx + r * 0.85f, cy + arm, arm * 0.4f, arm * 0.4f, fill)
                    if (pressed) {
                        fill.color = Color.argb(160, 124, 92, 255)
                        canvas.drawCircle(cx + c.x * r * 0.6f, cy + c.y * r * 0.6f, arm, fill)
                    }
                }
                Kind.STICK -> {
                    val cx = c.rect.centerX()
                    val cy = c.rect.centerY()
                    val r = c.rect.width() / 2
                    fill.color = Color.argb(45, 255, 255, 255)
                    canvas.drawCircle(cx, cy, r, fill)
                    canvas.drawCircle(cx, cy, r, ring)
                    fill.color = Color.argb(if (pressed) 170 else 110, 255, 255, 255)
                    canvas.drawCircle(cx + c.x * r * 0.55f, cy + c.y * r * 0.55f, r * 0.42f, fill)
                }
                Kind.BUTTON, Kind.MENU -> {
                    fill.color = if (pressed) Color.argb(170, 124, 92, 255) else c.color
                    val round = c.rect.width() > c.rect.height() * 1.3f
                    if (round) {
                        canvas.drawRoundRect(c.rect, c.rect.height() / 2, c.rect.height() / 2, fill)
                        canvas.drawRoundRect(c.rect, c.rect.height() / 2, c.rect.height() / 2, ring)
                    } else {
                        canvas.drawOval(c.rect, fill)
                        canvas.drawOval(c.rect, ring)
                    }
                    val size = text.textSize
                    if (c.label.length > 2) text.textSize = size * 0.72f
                    canvas.drawText(c.label, c.rect.centerX(), c.rect.centerY() + text.textSize * 0.36f, text)
                    text.textSize = size
                }
            }
        }
    }

    private fun hit(x: Float, y: Float): Control? {
        // A little slack around each control makes it easier to hit blind.
        val slack = dp(10f)
        return controls.firstOrNull {
            val r = it.rect
            x >= r.left - slack && x <= r.right + slack && y >= r.top - slack && y <= r.bottom + slack
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                val c = hit(event.getX(i), event.getY(i))
                if (c == null) return event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
                c.pointer = event.getPointerId(i)
                press(c, event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    controls.firstOrNull { it.pointer == id && (it.kind == Kind.DPAD || it.kind == Kind.STICK) }?.let { move(it, event.getX(i), event.getY(i)) }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val id = event.getPointerId(event.actionIndex)
                controls.filter { it.pointer == id }.forEach { release(it) }
            }
            MotionEvent.ACTION_CANCEL -> controls.filter { it.pointer >= 0 }.forEach { release(it) }
        }
        invalidate()
        return controls.any { it.pointer >= 0 } || event.actionMasked == MotionEvent.ACTION_UP
    }

    private fun press(c: Control, x: Float, y: Float) {
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        when (c.kind) {
            Kind.MENU -> onMenu?.invoke()
            Kind.DPAD, Kind.STICK -> move(c, x, y)
            Kind.BUTTON -> {
                val ax = c.axis
                if (ax != null) onAxis?.invoke(c.source, ax.first, ax.second)
                else onKey?.invoke(c.key, KeyEvent.ACTION_DOWN)
            }
        }
    }

    private fun move(c: Control, x: Float, y: Float) {
        val r = c.rect.width() / 2
        var dx = (x - c.rect.centerX()) / r
        var dy = (y - c.rect.centerY()) / r
        val len = hypot(dx, dy)
        if (len > 1f) {
            dx /= len
            dy /= len
        }
        if (c.kind == Kind.DPAD) {
            // Eight directions with a small dead zone in the middle.
            if (len < 0.25f) {
                dx = 0f
                dy = 0f
            } else {
                val angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
                val sector = (((angle + 360 + 22.5) % 360) / 45).toInt()
                val dirs = arrayOf(1f to 0f, 1f to 1f, 0f to 1f, -1f to 1f, -1f to 0f, -1f to -1f, 0f to -1f, 1f to -1f)
                val (sx, sy) = dirs[sector]
                if (sx != c.x || sy != c.y) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                dx = sx
                dy = sy
            }
        }
        if (abs(dx - c.x) > 0.01f || abs(dy - c.y) > 0.01f) {
            c.x = dx
            c.y = dy
            onAxis?.invoke(c.source, dx, dy)
        }
    }

    private fun release(c: Control) {
        c.pointer = -1
        when (c.kind) {
            Kind.DPAD, Kind.STICK -> {
                c.x = 0f
                c.y = 0f
                onAxis?.invoke(c.source, 0f, 0f)
            }
            Kind.BUTTON -> {
                if (c.axis != null) onAxis?.invoke(c.source, 0f, 0f) else onKey?.invoke(c.key, KeyEvent.ACTION_UP)
            }
            Kind.MENU -> Unit
        }
    }

    companion object {
        // Same values as GLRetroView.MOTION_SOURCE_*.
        const val SOURCE_DPAD = 0
        const val SOURCE_ANALOG_LEFT = 1
        const val SOURCE_ANALOG_RIGHT = 2
    }
}
