package org.siloserver.silo.common.plugins

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.model.section.COLLECTION_POSTERS_SECTION_TYPE
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionCollectionCard
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Silo+: the live channels this device watched most recently, shown as a
 * "Live TV · Recently watched" row at the top of Home on phone and TV.
 *
 * The native player records each channel it tunes, with a poster card drawn
 * from the channel's logo. The row reuses Home's collection row, so it looks
 * like the rest of Home; its cards carry [SOURCE] so Home opens them in the
 * Live TV player instead of a collection page.
 */
object LiveTvRecents {

    const val SECTION_ID = "silo-plus-live-recent"
    const val SOURCE = "silo-plus-live"
    private const val PREFS = "silo_plus_recents"
    private const val KEY = "channels"
    private const val MAX = 15

    data class Recent(
        val id: String,
        val name: String,
        val num: Long,
        val base: String,
        val sports: String,
        val poster: String,
        val at: Long,
    )

    private val state = MutableStateFlow<List<Recent>>(emptyList())
    @Volatile private var loaded = false

    /** The recent channels, newest first. */
    fun flow(context: Context): StateFlow<List<Recent>> {
        ensureLoaded(context)
        return state.asStateFlow()
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            state.value = read(context.applicationContext)
            loaded = true
        }
    }

    private fun read(context: Context): List<Recent> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Recent>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isEmpty()) continue
            out += Recent(id, o.optString("name"), o.optLong("num"), o.optString("base"), o.optString("sports"), o.optString("poster"), o.optLong("at"))
        }
        return out
    }

    private fun write(context: Context, list: List<Recent>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("name", it.name).put("num", it.num)
                    .put("base", it.base).put("sports", it.sports).put("poster", it.poster).put("at", it.at),
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    /**
     * Records a channel the player just tuned. [iconUrl] is the plugin's
     * (cookie-signed) logo URL, used once to draw the channel's poster card.
     */
    suspend fun record(
        context: Context,
        base: String,
        sports: String,
        id: String,
        name: String,
        num: Long,
        iconUrl: String?,
    ) {
        val app = context.applicationContext
        ensureLoaded(app)
        val poster = withContext(Dispatchers.IO) { posterFor(app, id, name, num, iconUrl) }
        val entry = Recent(id, name, num, base, sports, poster, System.currentTimeMillis())
        val list = listOf(entry) + state.value.filter { it.id != id || it.base != base }
        val capped = list.take(MAX)
        // Drop posters of channels that fell off the list.
        list.drop(MAX).forEach { old -> if (capped.none { it.poster == old.poster }) runCatching { File(old.poster.removePrefix("file://")).delete() } }
        state.value = capped
        write(app, capped)
        notifyWidgets(app)
    }

    /** Tells the phone's home-screen widget the list changed (no-op on TV). */
    private fun notifyWidgets(context: Context) {
        runCatching { context.sendBroadcast(Intent(ACTION_CHANGED).setPackage(context.packageName)) }
    }

    const val ACTION_CHANGED = "org.siloserver.silo.plus.LIVE_RECENTS_CHANGED"

    /** Removes every recent channel. */
    fun clear(context: Context) {
        val app = context.applicationContext
        state.value.forEach { runCatching { File(it.poster.removePrefix("file://")).delete() } }
        state.value = emptyList()
        write(app, emptyList())
        notifyWidgets(app)
    }

    /** The Home row, or null when there is nothing to show. */
    fun section(list: List<Recent>): ResolvedSection? {
        if (list.isEmpty()) return null
        return ResolvedSection(
            id = SECTION_ID,
            sectionType = COLLECTION_POSTERS_SECTION_TYPE,
            title = "Live TV · Recently watched",
            totalCount = list.size,
            collections = list.map { r ->
                SectionCollectionCard(
                    id = r.id,
                    source = SOURCE,
                    title = if (r.num > 0) "${r.num} · ${r.name}" else r.name,
                    posterUrl = r.poster.takeIf { it.isNotBlank() },
                    itemCount = 0,
                )
            },
        )
    }

    /** Whether a Home card is one of these channels. */
    fun isRecentCard(card: SectionCollectionCard): Boolean = card.source == SOURCE

    /**
     * Opens a recent channel in the Live TV player. Channel up/down and the
     * guide then go through the recent channels from the same server.
     */
    fun open(context: Context, card: SectionCollectionCard) {
        val spec = specFor(context, card.id, false) ?: return
        LiveTvPlayerActivity.start(context, spec)
    }

    /** The newest recent channels, for the home-screen widget. */
    fun recent(context: Context): List<Recent> {
        ensureLoaded(context)
        return state.value
    }

    /**
     * The player spec for a recent channel: its list is the other recent
     * channels from the same server, in channel-number order. [guide] opens
     * the TV guide straight away.
     */
    fun specFor(context: Context, id: String, guide: Boolean): String? {
        ensureLoaded(context)
        val list = state.value
        val picked = list.firstOrNull { it.id == id } ?: return null
        val same = list.filter { it.base == picked.base }.sortedWith(compareBy<Recent>({ if (it.num > 0) it.num else Long.MAX_VALUE }, { it.name.lowercase() }))
        val items = JSONArray()
        same.forEach { items.put(JSONObject().put("type", "live").put("id", it.id).put("name", it.name).put("num", it.num)) }
        val spec = JSONObject()
            .put("base", picked.base)
            .put("sports", picked.sports)
            .put("index", same.indexOfFirst { it.id == picked.id }.coerceAtLeast(0))
            .put("items", items)
            .put("guide", guide)
        return spec.toString()
    }

    // ---------- poster cards ----------

    private fun posterFor(context: Context, id: String, name: String, num: Long, iconUrl: String?): String {
        val dir = File(context.filesDir, "silo_plus_live").apply { mkdirs() }
        val safe = id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(60)
        val file = File(dir, "ch_$safe.png")
        if (file.exists() && file.length() > 0) return "file://" + file.absolutePath
        val logo = iconUrl?.let { downloadBitmap(it) }
        val bmp = drawPoster(name, num, logo)
        runCatching { file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        bmp.recycle()
        logo?.recycle()
        return if (file.exists()) "file://" + file.absolutePath else ""
    }

    private fun downloadBitmap(url: String): Bitmap? = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /** A 2:3 card: the logo on Silo's dark blue, the channel number and name, a LIVE tag. */
    private fun drawPoster(name: String, num: Long, logo: Bitmap?): Bitmap {
        val w = 400
        val h = 600
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = Paint().apply {
            shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.rgb(34, 30, 92), Color.rgb(8, 10, 26), Shader.TileMode.CLAMP)
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)

        // LIVE tag
        val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(240, 20, 90) }
        c.drawRoundRect(RectF(w - 112f, 24f, w - 24f, 68f), 22f, 22f, tag)
        val tagText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        c.drawText("LIVE", w - 68f, 56f, tagText)

        if (num > 0) {
            val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(200, 255, 255, 255)
                textSize = 34f
                typeface = Typeface.DEFAULT_BOLD
            }
            c.drawText(num.toString(), 28f, 60f, numPaint)
        }

        // Logo, fitted into the upper-middle box on a soft panel.
        val box = RectF(40f, 130f, w - 40f, 370f)
        val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(28, 255, 255, 255) }
        c.drawRoundRect(box, 28f, 28f, panel)
        if (logo != null && logo.width > 0 && logo.height > 0) {
            val inner = RectF(box.left + 24f, box.top + 24f, box.right - 24f, box.bottom - 24f)
            val scale = minOf(inner.width() / logo.width, inner.height() / logo.height)
            val lw = logo.width * scale
            val lh = logo.height * scale
            val dst = RectF(inner.centerX() - lw / 2, inner.centerY() - lh / 2, inner.centerX() + lw / 2, inner.centerY() + lh / 2)
            c.drawBitmap(logo, null, dst, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        } else {
            val initials = name.split(Regex("\\s+")).filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1) }.uppercase().ifBlank { "TV" }
            val ip = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 110f
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            c.drawText(initials, box.centerX(), box.centerY() + 38f, ip)
        }

        // Channel name, up to three lines.
        val np = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 40f
            typeface = Typeface.DEFAULT_BOLD
        }
        val layout = StaticLayout.Builder.obtain(name, 0, name.length, np, w - 56)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(3)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
            .build()
        c.save()
        c.translate(28f, 410f)
        layout.draw(c)
        c.restore()
        return bmp
    }
}
