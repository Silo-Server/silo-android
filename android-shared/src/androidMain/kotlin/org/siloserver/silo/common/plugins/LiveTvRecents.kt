package org.siloserver.silo.common.plugins

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.webkit.CookieManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * Silo+: the live channels you watched most recently, shown as a
 * "Live TV · Recently watched" row at the top of Home on phone and TV.
 *
 * The list is kept on the Silo server by the Xtream IPTV plugin (1.8 and
 * later), one per person and profile, so the phone and the TV show the same
 * row. Each device keeps a copy, with the poster cards it drew, so Home shows
 * the row straight away and it still works with an older plugin.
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
        val backdrop: String = "",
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
            val app = context.applicationContext
            state.value = read(app)
            loaded = true
            // Cards drawn by Silo+ before 1.7 are redrawn as the TV artwork.
            if (state.value.any { !it.poster.contains("/$ART_PREFIX") || !it.backdrop.contains("/$BACKDROP_PREFIX") }) {
                Thread { runCatching { migrate(app) } }.start()
            }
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
            out += Recent(
                id, o.optString("name"), o.optLong("num"), o.optString("base"), o.optString("sports"),
                o.optString("poster"), o.optLong("at"), o.optString("backdrop"),
            )
        }
        return out
    }

    private fun write(context: Context, list: List<Recent>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("name", it.name).put("num", it.num)
                    .put("base", it.base).put("sports", it.sports).put("poster", it.poster).put("at", it.at)
                    .put("backdrop", it.backdrop),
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
        val art = withContext(Dispatchers.IO) { artFor(app, id, name, num, iconUrl) }
        val entry = Recent(id, name, num, base, sports, art.first, System.currentTimeMillis(), art.second)
        val list = listOf(entry) + state.value.filter { it.id != id || it.base != base }
        val capped = list.take(MAX)
        // Drop posters of channels that fell off the list.
        list.drop(MAX).forEach { old -> if (capped.none { it.id == old.id }) deleteArt(old) }
        state.value = capped
        write(app, capped)
        notifyWidgets(app)
        // Tell the Silo server, so your other devices show it too.
        io.launch { runCatching { PluginSession.postJson("${base.trimEnd('/')}/api/recents", JSONObject().put("id", id).put("name", name).put("num", num)) } }
    }

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncLock = Mutex()
    @Volatile private var lastSync = 0L

    /** Where a plugin base points, without the server address (LAN and remote addresses match). */
    private fun route(base: String) = base.trimEnd('/').substringAfter("/api/v2/plugin-content/", base.trimEnd('/'))

    /**
     * Brings in the list kept on the Silo server, so a channel watched on
     * another device shows here. Runs at most every [minGapMs]. The first time
     * the server has nothing, this device's list is sent up to start it.
     */
    suspend fun sync(context: Context, minGapMs: Long = 15_000) {
        val app = context.applicationContext
        ensureLoaded(app)
        if (System.currentTimeMillis() - lastSync < minGapMs) return
        syncLock.withLock {
            if (System.currentTimeMillis() - lastSync < minGapMs) return
            lastSync = System.currentTimeMillis()
            val (base, sports) = runCatching { PluginSession.liveTvBases() }.getOrNull() ?: return
            // An older plugin answers 404: keep this device's list.
            val res = runCatching { PluginSession.getJson("$base/api/recents") }.getOrNull() ?: return
            if (!res.optBoolean("storage", false)) return
            val arr = res.optJSONArray("items") ?: JSONArray()
            val local = state.value
            val mine = local.filter { route(it.base) == route(base) }
            if (arr.length() == 0) {
                // Start the server's list from this device's, oldest first.
                mine.sortedBy { it.at }.forEach { r ->
                    runCatching { PluginSession.postJson("$base/api/recents", JSONObject().put("id", r.id).put("name", r.name).put("num", r.num)) }
                }
                return
            }
            val fromServer = ArrayList<Recent>()
            for (i in 0 until minOf(arr.length(), MAX)) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").takeIf { it.isNotEmpty() } ?: continue
                val name = o.optString("name")
                val num = o.optLong("num")
                val at = o.optLong("at") * 1000
                val had = mine.firstOrNull { it.id == id }
                val art = if (had != null && had.poster.isNotBlank() && had.backdrop.isNotBlank()) {
                    had.poster to had.backdrop
                } else {
                    val icon = o.optString("icon").takeIf { it.isNotBlank() }?.let { if (it.startsWith("http")) it else "$base/${it.trimStart('/')}" }
                    withContext(Dispatchers.IO) { artFor(app, id, name, num, icon) }
                }
                fromServer += Recent(id, name.ifBlank { had?.name.orEmpty() }, if (num > 0) num else had?.num ?: 0L, base, sports.ifBlank { had?.sports.orEmpty() }, art.first, at, art.second)
            }
            // Channels from another IPTV server stay; this one's follow the server.
            val others = state.value.filter { route(it.base) != route(base) }
            val merged = (fromServer + others).sortedByDescending { it.at }.take(MAX)
            (state.value - merged.toSet()).forEach { old -> if (merged.none { it.id == old.id }) deleteArt(old) }
            if (merged != state.value) {
                state.value = merged
                write(app, merged)
                notifyWidgets(app)
            }
        }
    }

    /** Tells the phone's home-screen widget the list changed (no-op on TV). */
    private fun notifyWidgets(context: Context) {
        runCatching { context.sendBroadcast(Intent(ACTION_CHANGED).setPackage(context.packageName)) }
    }

    const val ACTION_CHANGED = "org.siloserver.silo.plus.LIVE_RECENTS_CHANGED"

    /** Removes every recent channel. */
    fun clear(context: Context) {
        val app = context.applicationContext
        state.value.map { it.base.trimEnd('/') }.distinct().forEach { b ->
            io.launch { runCatching { PluginSession.postJson("$b/api/recents", JSONObject().put("clear", true)) } }
        }
        state.value.forEach { deleteArt(it) }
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
                    backdropUrl = r.backdrop.takeIf { it.isNotBlank() },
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

    private const val ART_PREFIX = "tv3_"

    /** Backdrops with the family on the sofa, in blue (Silo+ 2.10). Older ones are redrawn. */
    private const val BACKDROP_PREFIX = "bd4_"

    private fun safeId(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(60)
    private fun artDir(context: Context) = File(context.filesDir, "silo_plus_live").apply { mkdirs() }

    /**
     * The channel's poster and backdrop (file:// URLs). The logo is kept
     * beside them so the artwork can be redrawn without the network.
     */
    private fun artFor(context: Context, id: String, name: String, num: Long, iconUrl: String?): Pair<String, String> {
        val dir = artDir(context)
        val safe = safeId(id)
        val posterFile = File(dir, "${ART_PREFIX}$safe.png")
        val backdropFile = File(dir, "$BACKDROP_PREFIX$safe.jpg")
        val logoFile = File(dir, "logo_$safe.png")
        if (posterFile.length() > 0 && backdropFile.length() > 0) {
            return "file://" + posterFile.absolutePath to "file://" + backdropFile.absolutePath
        }
        var logo = if (logoFile.length() > 0) BitmapFactory.decodeFile(logoFile.absolutePath) else null
        if (logo == null) {
            logo = iconUrl?.let { downloadBitmap(it) }
            logo?.let { l -> runCatching { logoFile.outputStream().use { l.compress(Bitmap.CompressFormat.PNG, 100, it) } } }
        }
        drawArt(name, num, logo, posterFile, backdropFile)
        logo?.recycle()
        return (if (posterFile.exists()) "file://" + posterFile.absolutePath else "") to
            (if (backdropFile.exists()) "file://" + backdropFile.absolutePath else "")
    }

    private fun drawArt(name: String, num: Long, logo: Bitmap?, posterFile: File, backdropFile: File) {
        val poster = LiveTvArt.poster(name, num, logo)
        runCatching { posterFile.outputStream().use { poster.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        poster.recycle()
        val backdrop = LiveTvArt.backdrop(name, logo)
        runCatching { backdropFile.outputStream().use { backdrop.compress(Bitmap.CompressFormat.JPEG, 88, it) } }
        backdrop.recycle()
    }

    private fun deleteArt(r: Recent) {
        listOf(r.poster, r.backdrop).filter { it.isNotBlank() }.forEach { runCatching { File(it.removePrefix("file://")).delete() } }
    }

    /**
     * Redraws cards from before the TV artwork. Their logo is cut from the
     * old card (it sat in a box in the upper middle), since the logo link
     * they were drawn from has long expired.
     */
    private fun migrate(context: Context) {
        val dir = artDir(context)
        val updated = state.value.map { r ->
            if (r.poster.contains("/$ART_PREFIX") && r.backdrop.contains("/$BACKDROP_PREFIX")) return@map r
            // An older backdrop goes; the new one is drawn below.
            if (r.backdrop.isNotBlank()) runCatching { File(r.backdrop.removePrefix("file://")).delete() }
            val safe = safeId(r.id)
            val logoFile = File(dir, "logo_$safe.png")
            if (logoFile.length() == 0L) {
                val old = File(r.poster.removePrefix("file://"))
                val oldBmp = if (old.length() > 0) BitmapFactory.decodeFile(old.absolutePath) else null
                if (oldBmp != null && oldBmp.width >= 400 && oldBmp.height >= 370) {
                    val crop = Bitmap.createBitmap(oldBmp, 64, 154, 272, 192)
                    runCatching { logoFile.outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                    crop.recycle()
                }
                oldBmp?.recycle()
            }
            val art = artFor(context, r.id, r.name, r.num, null)
            if (!r.poster.contains("/$ART_PREFIX")) runCatching { File(r.poster.removePrefix("file://")).delete() }
            r.copy(poster = art.first, backdrop = art.second)
        }
        state.value = updated
        write(context, updated)
        notifyWidgets(context)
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

}
