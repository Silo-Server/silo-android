package org.siloserver.silo.common.plugins

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import java.text.DateFormat
import java.util.Date
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Silo+ TV guide grid: channels down the side, time across the top, one
 * cell per programme. Works with a remote (D-pad moves between programmes
 * and channels, OK picks) and with touch (drag to scroll, tap to pick).
 *
 * Finished programmes the channel recorded are marked "catch-up" and can be
 * played from the start.
 */
@SuppressLint("ViewConstructor")
class GuideGridView(context: Context, private val tv: Boolean) : View(context) {

    data class Channel(val id: String, val name: String, val num: Long)
    data class Programme(val title: String, val desc: String, val start: Long, val stop: Long, val archive: Boolean)

    /** Called when the focus moves: channel row and the programme there (null if none). */
    var onFocus: ((row: Int, prog: Programme?) -> Unit)? = null

    /** Called on OK or tap. */
    var onPick: ((row: Int, prog: Programme?) -> Unit)? = null

    /** Called when rows without a guide come into view. */
    var onNeedRows: ((from: Int, to: Int) -> Unit)? = null

    /** Which row is playing now (highlighted). */
    var playingRow: Int = -1
        set(v) {
            field = v
            invalidate()
        }

    /** Channels with catch-up, marked ⟲ in the channel column. */
    var archiveIds: Set<String> = emptySet()

    private var channels: List<Channel> = emptyList()
    private val progs = HashMap<String, List<Programme>>()

    // Timeline in seconds.
    private var t0 = 0L
    private var t1 = 0L

    private fun px(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private val rowH = px(if (tv) 38f else 36f)
    private val headerH = px(if (tv) 26f else 24f)
    private val chanW = px(if (tv) 150f else 92f)
    private val pxPerSec = px(if (tv) 5.5f else 3.6f) / 60f // dp per minute
    private val gap = px(2f)

    private var scrollSec = 0L // time at the left edge of the programme area
    private var scrollPx = 0f // vertical scroll in px
    private var focusRow = 0
    private var focusTime = 0L // the focused cell is the one that covers this time

    private val bg = Paint().apply { color = Color.argb(250, 6, 18, 38) }
    private val headerBg = Paint().apply { color = Color.rgb(12, 34, 66) }
    private val cellFuture = Paint().apply { color = Color.rgb(20, 52, 92) }
    private val cellNow = Paint().apply { color = Color.rgb(38, 110, 178) }
    private val cellPast = Paint().apply { color = Color.rgb(14, 34, 62) }
    private val cellArchive = Paint().apply { color = Color.rgb(18, 76, 112) }
    private val chanPaint = Paint().apply { color = Color.rgb(14, 40, 74) }
    private val chanPlaying = Paint().apply { color = Color.rgb(44, 124, 196) }
    private val focusStroke = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = px(2.5f)
        color = Color.rgb(176, 228, 255)
        isAntiAlias = true
    }
    private val nowLine = Paint().apply {
        color = Color.rgb(120, 210, 255)
        strokeWidth = px(2f)
    }
    private val tick = Paint().apply { color = Color.argb(60, 255, 255, 255) }
    // Text sizes are capped by the row height, so large system text or a
    // tall font still fits inside each box. The font is Silo+'s pick.
    private val face = run {
        org.siloserver.silo.common.plus.SiloPlusThemes.ensureLoaded(context)
        org.siloserver.silo.common.plus.SiloPlusThemes.typeface(context)
    }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = minOf(sp(if (tv) 14f else 12f), rowH * 0.36f)
        face?.let { typeface = it }
    }
    private val subText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(168, 206, 240)
        textSize = minOf(sp(if (tv) 11f else 10f), rowH * 0.28f)
        face?.let { typeface = it }
    }
    private val badge = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(130, 214, 255)
        textSize = minOf(sp(if (tv) 10f else 9f), rowH * 0.25f)
        isFakeBoldText = true
    }
    private val rect = RectF()
    private val timeFmt = DateFormat.getTimeInstance(DateFormat.SHORT)

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    private fun now() = System.currentTimeMillis() / 1000

    /** Sets the channel list and the time window (hours before and after now). */
    fun setChannels(list: List<Channel>, pastHours: Int, aheadHours: Int, startRow: Int) {
        channels = list
        val n = now()
        t0 = (n - pastHours * 3600L) / 1800 * 1800
        t1 = n + aheadHours * 3600L
        focusRow = startRow.coerceIn(0, max(0, list.size - 1))
        focusTime = n
        scrollSec = (n - 1800).coerceAtLeast(t0) / 1800 * 1800
        scrollPx = 0f
        post {
            ensureRowVisible()
            requestRows()
            notifyFocus()
            invalidate()
        }
    }

    fun setProgrammes(id: String, list: List<Programme>) {
        progs[id] = list.sortedBy { it.start }
        invalidate()
        if (channels.getOrNull(focusRow)?.id == id) notifyFocus()
    }

    fun hasProgrammes(id: String) = progs.containsKey(id)

    private val areaW get() = width - chanW
    private val visibleRows get() = max(1, ((height - headerH) / rowH).toInt())
    private val visibleSec get() = (areaW / pxPerSec).toLong()

    private fun focusedProg(): Programme? {
        val ch = channels.getOrNull(focusRow) ?: return null
        return progs[ch.id]?.firstOrNull { it.start <= focusTime && it.stop > focusTime }
    }

    private fun notifyFocus() = onFocus?.invoke(focusRow, focusedProg())

    private fun requestRows() {
        val first = (scrollPx / rowH).toInt().coerceAtLeast(0)
        val from = (first - 5).coerceAtLeast(0)
        val to = min(channels.size, first + visibleRows + 15)
        if (from < to) onNeedRows?.invoke(from, to)
    }

    private fun ensureRowVisible() {
        val top = focusRow * rowH
        val bottom = top + rowH
        val viewH = height - headerH
        if (top < scrollPx) scrollPx = top
        if (bottom > scrollPx + viewH) scrollPx = bottom - viewH
        clampScroll()
    }

    private fun ensureTimeVisible(p: Programme?) {
        val start = p?.start ?: focusTime
        val stop = p?.stop ?: focusTime
        val span = visibleSec
        if (start < scrollSec && stop <= scrollSec + span) scrollSec = start
        else if (start < scrollSec) scrollSec = focusTime - span / 4
        else if (min(stop, start + span) > scrollSec + span) scrollSec = start - span / 8
        clampScroll()
    }

    private fun clampScroll() {
        val maxPx = max(0f, channels.size * rowH - (height - headerH))
        scrollPx = scrollPx.coerceIn(0f, maxPx)
        scrollSec = scrollSec.coerceIn(t0, max(t0, t1 - visibleSec))
    }

    private fun moveRow(delta: Int) {
        if (channels.isEmpty()) return
        focusRow = (focusRow + delta).coerceIn(0, channels.size - 1)
        ensureRowVisible()
        ensureTimeVisible(focusedProg())
        requestRows()
        notifyFocus()
        invalidate()
    }

    private fun moveTime(dir: Int) {
        val list = channels.getOrNull(focusRow)?.let { progs[it.id] }.orEmpty()
        val cur = focusedProg()
        val target = if (dir > 0) {
            list.firstOrNull { it.start >= (cur?.stop ?: (focusTime + 1)) }
        } else {
            list.lastOrNull { it.stop <= (cur?.start ?: focusTime) }
        }
        val next = if (target != null) {
            // Aim at the middle of the part of the programme in the window.
            (max(target.start, t0) + min(target.stop, t1)) / 2
        } else {
            focusTime + dir * 1800L
        }
        focusTime = next.coerceIn(t0, t1 - 1)
        ensureTimeVisible(focusedProg())
        notifyFocus()
        invalidate()
    }

    /** The remote's keys for the grid; true when used. Called by the player whatever has focus. */
    fun handleKey(keyCode: Int, event: KeyEvent): Boolean = onKeyDown(keyCode, event)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            // Always consumed, so focus never slips to the list underneath.
            KeyEvent.KEYCODE_DPAD_UP -> { moveRow(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { moveRow(1); return true }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { moveRow(-visibleRows); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { moveRow(visibleRows); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { moveTime(-1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { moveTime(1); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { focusTime = (focusTime - 3 * 3600).coerceAtLeast(t0); ensureTimeVisible(focusedProg()); notifyFocus(); invalidate(); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { focusTime = (focusTime + 3 * 3600).coerceAtMost(t1 - 1); ensureTimeVisible(focusedProg()); notifyFocus(); invalidate(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                onPick?.invoke(focusRow, focusedProg())
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollPx += dy
            scrollSec += (dx / pxPerSec).roundToInt()
            clampScroll()
            invalidate()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (e.y < headerH) return false
            val row = ((e.y - headerH + scrollPx) / rowH).toInt()
            if (row !in channels.indices) return false
            focusRow = row
            if (e.x > chanW) focusTime = scrollSec + ((e.x - chanW) / pxPerSec).toLong()
            else focusTime = now()
            notifyFocus()
            invalidate()
            onPick?.invoke(focusRow, focusedProg())
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) requestRows()
        return handled || super.onTouchEvent(event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        ensureRowVisible()
        ensureTimeVisible(focusedProg())
        requestRows()
    }

    private fun xOf(t: Long) = chanW + (t - scrollSec) * pxPerSec

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bg)
        val n = now()
        val first = (scrollPx / rowH).toInt().coerceAtLeast(0)
        val last = min(channels.size - 1, ((scrollPx + h - headerH) / rowH).toInt())
        val endSec = scrollSec + visibleSec

        // Programme cells.
        canvas.save()
        canvas.clipRect(chanW, headerH, w, h)
        for (row in first..last) {
            val ch = channels[row]
            val top = headerH + row * rowH - scrollPx
            val list = progs[ch.id]
            if (list.isNullOrEmpty()) {
                rect.set(chanW + gap, top + gap, w - gap, top + rowH - gap)
                canvas.drawRoundRect(rect, px(6f), px(6f), cellPast)
                val label = if (list == null) "…" else "No guide information"
                canvas.drawText(label, chanW + px(12f), top + rowH / 2 + text.textSize / 3, subText)
                if (row == focusRow && hasFocus()) canvas.drawRoundRect(rect, px(6f), px(6f), focusStroke)
                continue
            }
            for (p in list) {
                if (p.stop <= scrollSec || p.start >= endSec) continue
                val l = max(chanW, xOf(p.start)) + gap
                val r = min(w, xOf(p.stop)) - gap
                if (r <= l) continue
                rect.set(l, top + gap, r, top + rowH - gap)
                val fill = when {
                    p.start <= n && p.stop > n -> cellNow
                    p.stop <= n && p.archive -> cellArchive
                    p.stop <= n -> cellPast
                    else -> cellFuture
                }
                canvas.drawRoundRect(rect, px(6f), px(6f), fill)
                val pad = px(10f)
                val avail = r - l - pad * 2
                if (avail > px(16f)) {
                    text.color = if (p.stop <= n && !p.archive) Color.rgb(128, 160, 196) else Color.WHITE
                    val t = TextUtils.ellipsize(p.title, text, avail, TextUtils.TruncateAt.END).toString()
                    canvas.drawText(t, l + pad, top + rowH * 0.45f, text)
                    val sub = if (p.stop <= n && p.archive) "▶ CATCH-UP · ${timeFmt.format(Date(p.start * 1000))}"
                    else "${timeFmt.format(Date(p.start * 1000))} – ${timeFmt.format(Date(p.stop * 1000))}"
                    val paint = if (p.stop <= n && p.archive) badge else subText
                    canvas.drawText(TextUtils.ellipsize(sub, paint, avail, TextUtils.TruncateAt.END).toString(), l + pad, top + rowH * 0.78f, paint)
                }
                if (row == focusRow && p.start <= focusTime && p.stop > focusTime && hasFocus()) {
                    canvas.drawRoundRect(rect, px(6f), px(6f), focusStroke)
                }
            }
        }
        // The "now" line.
        val nx = xOf(n)
        if (nx > chanW && nx < w) canvas.drawLine(nx, headerH, nx, h, nowLine)
        canvas.restore()

        // Channel column.
        canvas.save()
        canvas.clipRect(0f, headerH, chanW, h)
        for (row in first..last) {
            val ch = channels[row]
            val top = headerH + row * rowH - scrollPx
            rect.set(0f, top + gap, chanW - gap, top + rowH - gap)
            canvas.drawRect(rect, if (row == playingRow) chanPlaying else chanPaint)
            val pad = px(10f)
            text.color = if (row == focusRow) Color.rgb(140, 214, 255) else Color.WHITE
            canvas.save()
            canvas.clipRect(rect)
            val name = TextUtils.ellipsize(ch.name, text, chanW - pad * 2 - gap, TextUtils.TruncateAt.END).toString()
            canvas.drawText(name, pad, top + rowH * 0.45f, text)
            val bits = listOfNotNull(
                ch.num.takeIf { it > 0 }?.toString(),
                if (row == playingRow) "● playing" else null,
            ).joinToString("  ")
            if (bits.isNotEmpty()) canvas.drawText(bits, pad, top + rowH * 0.78f, subText)
            if (ch.id in archiveIds) {
                // Short badge when the number is long, so the two never overlap.
                val tag = if (subText.measureText(bits) + badge.measureText("⟲ catch-up") + pad * 3 > chanW) "⟲" else "⟲ catch-up"
                canvas.drawText(tag, chanW - pad - gap - badge.measureText(tag), top + rowH * 0.78f, badge)
            }
            canvas.restore()
        }
        canvas.restore()
        text.color = Color.WHITE

        // Time header.
        canvas.drawRect(0f, 0f, w, headerH, headerBg)
        canvas.drawText(DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(max(scrollSec, t0) * 1000)), px(10f), headerH * 0.65f, subText)
        var t = scrollSec / 1800 * 1800
        while (t < endSec) {
            val x = xOf(t)
            if (x >= chanW) {
                canvas.drawLine(x, headerH * 0.6f, x, headerH, tick)
                canvas.drawText(timeFmt.format(Date(t * 1000)), x + px(4f), headerH * 0.65f, subText)
            }
            t += 1800
        }
        if (nx > chanW && nx < w) canvas.drawLine(nx, 0f, nx, headerH, nowLine)
    }
}
