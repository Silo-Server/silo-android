package org.siloserver.silo.common.plugins

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.emby.EmbyClient
import org.siloserver.silo.common.emby.MediaApi
import java.io.File
import java.net.URLEncoder

/**
 * Silo+ Multi view: up to four things at once, live IPTV channels mixed with
 * films and episodes from Emby, Jellyfin and Plex. One tile has the sound;
 * pick a tile to give it the sound, show it full screen, replace or remove it.
 */
@OptIn(UnstableApi::class)
class MultiViewActivity : Activity() {

    /** Something a tile plays. */
    private data class Source(
        val title: String,
        /** live: an IPTV channel; server: a film or episode on a media server. */
        val kind: String,
        val channel: JSONObject? = null,
        val account: EmbyClient.Account? = null,
        val item: JSONObject? = null,
    )

    private inner class Tile(val source: Source) {
        val frame = FrameLayout(this@MultiViewActivity)
        val view = PlayerView(this@MultiViewActivity)
        val label = TextView(this@MultiViewActivity)
        val sound = TextView(this@MultiViewActivity)
        var player: ExoPlayer? = null
        var job: Job? = null
    }

    private val scope = MainScope()
    private lateinit var grid: LinearLayout
    private lateinit var hint: TextView
    private val tiles = ArrayList<Tile>()
    private var soundIndex = 0
    private var fullIndex = -1
    private var base = ""
    private var format = "ts"
    private var channels: List<JSONObject> = emptyList()
    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        format = intent.getStringExtra(EXTRA_FORMAT) ?: "ts"
        val spec = intent.getStringExtra(EXTRA_SPEC)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: loadChannels(this)
        if (spec != null) {
            base = spec.optString("base").trimEnd('/')
            val arr = spec.optJSONArray("items") ?: JSONArray()
            channels = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.filter { it.optString("type", "live") == "live" }
        }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        hint = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 14f else 12f)
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            text = if (isTv) "OK on a tile: sound, full screen, replace or remove  ·  Back to leave" else "Tap a tile: sound, full screen, replace or remove"
        }
        root.addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(8) })
        setContentView(root)
        scope.launch {
            delay(6000)
            hint.animate().alpha(0f).setDuration(600).start()
        }
        intent.getStringExtra(EXTRA_FIRST)?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { first ->
            add(Source(first.optString("name"), "live", channel = first))
        }
        layoutTiles()
        if (tiles.isEmpty()) addSomething()
    }

    override fun onStop() {
        super.onStop()
        tiles.forEach { it.player?.pause() }
    }

    override fun onStart() {
        super.onStart()
        tiles.forEach { it.player?.play() }
    }

    override fun onDestroy() {
        scope.cancel()
        tiles.forEach { it.job?.cancel(); it.player?.release() }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fullIndex >= 0) {
            fullIndex = -1
            layoutTiles()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    // ---------- tiles ----------

    private fun add(source: Source) {
        if (tiles.size >= MAX) return
        val t = Tile(source)
        t.view.useController = false
        t.view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        t.view.setShutterBackgroundColor(Color.BLACK)
        t.frame.addView(t.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        t.label.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 13f else 11f)
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(8), dp(3), dp(8), dp(3))
            maxLines = 1
            text = source.title
        }
        t.frame.addView(t.label, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(dp(6), dp(6), dp(6), 0) })
        t.sound.apply {
            text = "🔊"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 16f else 13f)
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        t.frame.addView(t.sound, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
        t.frame.isFocusable = true
        t.frame.isClickable = true
        t.frame.setOnFocusChangeListener { _, _ -> styleTiles() }
        t.frame.setOnClickListener { tileMenu(t) }
        t.frame.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_UP && code == KeyEvent.KEYCODE_MENU) {
                tileMenu(t)
                true
            } else {
                false
            }
        }
        tiles += t
        if (tiles.size == 1) soundIndex = 0
        start(t)
    }

    private fun start(t: Tile) {
        t.job?.cancel()
        t.label.text = t.source.title + "  ·  loading…"
        t.job = scope.launch {
            try {
                val (url, ua, startMs) = resolve(t.source)
                val p = t.player ?: buildPlayer(ua, t).also {
                    t.player = it
                    t.view.player = it
                }
                val b = MediaItem.Builder().setUri(url)
                if (url.substringBefore('?').endsWith(".m3u8")) b.setMimeType(MimeTypes.APPLICATION_M3U8)
                p.setMediaItem(b.build(), if (startMs > 0) startMs else C.TIME_UNSET)
                p.prepare()
                p.play()
                t.label.text = t.source.title
                applySound()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                t.label.text = t.source.title + "  ·  can't play: " + (e.message ?: "error")
            }
        }
    }

    private fun buildPlayer(ua: String?, t: Tile): ExoPlayer {
        val renderers = SiloPlusAudio.renderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setUserAgent(ua ?: DEFAULT_UA)
        val p = ExoPlayer.Builder(this, renderers).setMediaSourceFactory(DefaultMediaSourceFactory(http)).build()
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // Live streams drop now and then: try again once after a moment.
                t.label.text = t.source.title + "  ·  reconnecting…"
                scope.launch {
                    delay(3000)
                    if (t in tiles) start(t)
                }
            }
        })
        return p
    }

    /** The stream address for a source: (url, user agent, start position). */
    private suspend fun resolve(s: Source): Triple<String, String?, Long> {
        if (s.kind == "server") {
            val a = s.account ?: throw IllegalStateException("Not signed in")
            val item = MediaApi.item(this, a, s.item!!.optString("Id"))
            val v = MediaApi.versions(item).firstOrNull() ?: throw IllegalStateException("No playable file")
            val start = (item.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L) / 10_000
            return Triple(MediaApi.streamUrl(this, a, item, v), null, start)
        }
        val e = s.channel!!
        val direct = e.optString("url")
        if (direct.startsWith("http://") || direct.startsWith("https://")) return Triple(direct, null, 0L)
        if (e.optString("resolve").isNotEmpty()) {
            val r = PluginSession.getJson(absolute(e.optString("resolve")))
            val u = listOf("url", "link", "hls").map { r.optString(it) }.firstOrNull { it.startsWith("http") }
                ?: throw IllegalStateException("No playable link")
            return Triple(u, null, 0L)
        }
        val r = PluginSession.getJson("$base/api/play?type=live&id=${enc(e.opt("id")?.toString().orEmpty())}&ext=${enc(e.optString("ext"))}")
        val link = r.optString(if (format == "hls") "link_hls" else "link")
        val ua = r.optString("user_agent").ifBlank { null }
        val url = when {
            link.isNotBlank() -> link
            r.optString("hls").isNotBlank() -> absolute(r.optString("hls"))
            else -> throw IllegalStateException("This channel only plays on the IPTV page")
        }
        return Triple(url, if (link.isNotBlank()) ua else null, 0L)
    }

    private fun absolute(path: String) = if (path.startsWith("http://") || path.startsWith("https://")) path else "$base/${path.trimStart('/')}"
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun applySound() {
        tiles.forEachIndexed { i, t ->
            val on = i == soundIndex
            t.player?.volume = if (on) 1f else 0f
            t.sound.visibility = if (on) View.VISIBLE else View.GONE
        }
    }

    /** Lays the tiles out: 1 full, 2 side by side, 3–4 in a 2×2 grid, plus an Add tile while there's room. */
    private fun layoutTiles() {
        val focused = tiles.indexOfFirst { it.frame.hasFocus() }
        grid.removeAllViews()
        tiles.forEach { (it.frame.parent as? ViewGroup)?.removeView(it.frame) }
        val cells: List<View> = if (fullIndex in tiles.indices) {
            listOf(tiles[fullIndex].frame)
        } else {
            tiles.map { it.frame } + (if (tiles.size < MAX) listOf(addTile()) else emptyList())
        }
        tiles.forEachIndexed { i, t ->
            t.frame.visibility = if (fullIndex < 0 || i == fullIndex) View.VISIBLE else View.GONE
        }
        val perRow = if (cells.size <= 2) cells.size else 2
        cells.chunked(perRow.coerceAtLeast(1)).forEach { rowCells ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowCells.forEach { c ->
                row.addView(c, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            }
            // Keep a lone tile on the last row the same size as the others.
            if (rowCells.size < perRow) row.addView(View(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (perRow - rowCells.size).toFloat()))
            grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        styleTiles()
        val target = tiles.getOrNull(if (fullIndex >= 0) fullIndex else focused.coerceAtLeast(0))?.frame ?: cells.firstOrNull()
        target?.post { target.requestFocus() }
    }

    private fun addTile(): View = TextView(this).apply {
        text = "+  Add\nchannel, film or show"
        gravity = Gravity.CENTER
        setTextColor(0xCCFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 18f else 14f)
        isFocusable = true
        isClickable = true
        background = GradientDrawable().apply { setColor(0xFF141820.toInt()); cornerRadius = dp(8).toFloat() }
        setOnFocusChangeListener { v, has -> (v.background as GradientDrawable).setStroke(if (has) dp(3) else 0, 0xFF6EC6FF.toInt()) }
        setOnClickListener { addSomething() }
    }

    private fun styleTiles() {
        tiles.forEach { t ->
            t.frame.foreground = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(if (t.frame.hasFocus()) dp(3) else dp(1), if (t.frame.hasFocus()) 0xFF6EC6FF.toInt() else 0xFF222222.toInt())
            }
        }
    }

    private fun tileMenu(t: Tile) {
        val i = tiles.indexOf(t)
        if (i < 0) return
        val items = arrayListOf<Pair<String, () -> Unit>>()
        if (i != soundIndex) items += "🔊  Sound from this one" to { soundIndex = i; applySound() }
        items += (if (fullIndex == i) "⊞  Back to all" else "⛶  Full screen") to {
            fullIndex = if (fullIndex == i) -1 else i
            layoutTiles()
        }
        items += "↻  Replace…" to { pickSource { s -> replace(i, s) } }
        items += "✕  Remove" to { remove(i) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(t.source.title)
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .show()
    }

    private fun replace(i: Int, s: Source) {
        val old = tiles.getOrNull(i) ?: return
        old.job?.cancel()
        old.player?.release()
        tiles.removeAt(i)
        add(s)
        // Back into the same place.
        val t = tiles.removeAt(tiles.size - 1)
        tiles.add(i, t)
        layoutTiles()
    }

    private fun remove(i: Int) {
        val t = tiles.getOrNull(i) ?: return
        t.job?.cancel()
        t.player?.release()
        tiles.removeAt(i)
        if (soundIndex >= tiles.size) soundIndex = 0
        if (fullIndex == i) fullIndex = -1 else if (fullIndex > i) fullIndex--
        if (soundIndex > i) soundIndex--
        applySound()
        layoutTiles()
        if (tiles.isEmpty()) finish()
    }

    private fun addSomething() {
        if (tiles.size >= MAX) return
        pickSource { s ->
            add(s)
            layoutTiles()
        }
    }

    // ---------- choosing what to add ----------

    private fun pickSource(done: (Source) -> Unit) {
        val accounts = EmbyClient.accounts(this)
        val options = arrayListOf<Pair<String, () -> Unit>>()
        if (channels.isNotEmpty()) options += "📺  Live TV channel" to { pickChannel(done) }
        accounts.forEach { a -> options += "🎬  Film or show on ${EmbyClient.label(a.kind)} · ${a.serverName}" to { searchServer(a, done) } }
        if (options.isEmpty()) {
            Toast.makeText(this, "Open Live TV once, or sign in to Emby, Jellyfin or Plex, to have things to add.", Toast.LENGTH_LONG).show()
            if (tiles.isEmpty()) finish()
            return
        }
        if (options.size == 1) return options[0].second()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Add to Multi view")
            .setItems(options.map { it.first }.toTypedArray()) { _, w -> options[w].second() }
            .setOnCancelListener { if (tiles.isEmpty()) finish() }
            .show()
    }

    /** A filterable list: type to narrow it, pick one. */
    private fun <T> chooser(title: String, all: List<T>, name: (T) -> String, search: (suspend (String) -> List<T>)? = null, done: (T) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        val field = EditText(this).apply {
            hint = if (search != null) "Search" else "Type to filter"
            setSingleLine(true)
        }
        val shown = ArrayList(all)
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList(shown.map(name)))
        val list = ListView(this).apply { this.adapter = adapter }
        box.addView(field)
        box.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (isTv) 320 else 380)))
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setOnCancelListener { if (tiles.isEmpty()) finish() }
            .create()
        fun show(items: List<T>) {
            shown.clear()
            shown.addAll(items)
            adapter.clear()
            adapter.addAll(items.map(name))
        }
        var job: Job? = null
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(e: Editable?) {
                val q = e?.toString().orEmpty().trim()
                if (search != null) {
                    job?.cancel()
                    if (q.length < 2) return
                    job = scope.launch {
                        delay(400)
                        show(runCatching { search(q) }.getOrDefault(emptyList()))
                    }
                } else {
                    show(if (q.isEmpty()) all else all.filter { name(it).contains(q, ignoreCase = true) })
                }
            }
        })
        list.setOnItemClickListener { _, _, pos, _ ->
            shown.getOrNull(pos)?.let {
                dialog.dismiss()
                done(it)
            }
        }
        dialog.show()
        if (search != null || all.size > 30) field.requestFocus() else list.requestFocus()
    }

    private fun pickChannel(done: (Source) -> Unit) {
        chooser("Live TV channel", channels, { c ->
            val n = c.optLong("num")
            (if (n > 0) "$n · " else "") + c.optString("name")
        }) { c -> done(Source(c.optString("name"), "live", channel = c)) }
    }

    private fun searchServer(a: EmbyClient.Account, done: (Source) -> Unit) {
        // A few things to start with, then search.
        chooser(
            "Film or show on ${EmbyClient.label(a.kind)}",
            emptyList<JSONObject>(),
            { i ->
                when (i.optString("Type")) {
                    "Episode" -> i.optString("SeriesName") + " — " + episodeCode(i) + i.optString("Name")
                    "Series" -> i.optString("Name") + " (show: next episode)"
                    else -> i.optString("Name") + (i.optInt("ProductionYear").takeIf { it > 0 }?.let { " ($it)" } ?: "")
                }
            },
            search = { q -> MediaApi.search(this, a, q, episodes = true, limit = 40) },
        ) { i ->
            if (i.optString("Type") == "Series") {
                scope.launch {
                    val next = runCatching { MediaApi.nextUp(this@MultiViewActivity, a, i.optString("Id")).firstOrNull() }.getOrNull()
                        ?: runCatching {
                            val s = MediaApi.seasons(this@MultiViewActivity, a, i.optString("Id")).firstOrNull { it.optInt("IndexNumber") > 0 }
                            s?.let { MediaApi.episodes(this@MultiViewActivity, a, i.optString("Id"), it.optString("Id")).firstOrNull() }
                        }.getOrNull()
                    if (next == null) {
                        Toast.makeText(this@MultiViewActivity, "No episodes found", Toast.LENGTH_SHORT).show()
                    } else {
                        done(Source(next.optString("SeriesName") + " — " + episodeCode(next) + next.optString("Name"), "server", account = a, item = next))
                    }
                }
            } else {
                done(Source(i.optString("Name"), "server", account = a, item = i))
            }
        }
    }

    private fun episodeCode(i: JSONObject): String {
        val s = i.optInt("ParentIndexNumber", -1)
        val e = i.optInt("IndexNumber", -1)
        return if (s >= 0 && e >= 0) "S${s}E$e · " else ""
    }

    companion object {
        private const val MAX = 4
        private const val EXTRA_SPEC = "spec"
        private const val EXTRA_FIRST = "first"
        private const val EXTRA_FORMAT = "format"
        private const val DEFAULT_UA = "VLC/3.0.21 LibVLC/3.0.21"
        private const val CHANNELS_FILE = "silo_plus_multiview_channels.json"

        /** Opens Multi view; [spec] and [first] come from the Live TV player when it opens it. */
        fun start(context: Context, spec: String? = null, first: String? = null, format: String? = null) {
            context.startActivity(Intent(context, MultiViewActivity::class.java).apply {
                spec?.let { putExtra(EXTRA_SPEC, it) }
                first?.let { putExtra(EXTRA_FIRST, it) }
                format?.let { putExtra(EXTRA_FORMAT, it) }
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }

        /** Remembers the Live TV channel list, so Multi view can offer it from the menu too. */
        fun saveChannels(context: Context, spec: JSONObject) {
            runCatching {
                val slim = JSONObject().put("base", spec.optString("base"))
                val arr = spec.optJSONArray("items") ?: JSONArray()
                val live = JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("type", "live") == "live") live.put(o)
                }
                slim.put("items", live)
                File(context.filesDir, CHANNELS_FILE).writeText(slim.toString())
            }
        }

        /**
         * A player spec for the last Live TV channel list: the most recently
         * watched channel in it, with the guide open. Null before any list.
         */
        fun liveTvSpec(context: Context, grid: Boolean = false): String? {
            val saved = loadChannels(context) ?: return null
            val base = saved.optString("base").takeIf { it.isNotBlank() } ?: return null
            val items = saved.optJSONArray("items")?.takeIf { it.length() > 0 } ?: return null
            val recents = runCatching { LiveTvRecents.recent(context) }.getOrDefault(emptyList()).filter { it.base.trimEnd('/') == base.trimEnd('/') }
            var index = 0
            run {
                for (r in recents) {
                    for (i in 0 until items.length()) {
                        if (items.optJSONObject(i)?.opt("id")?.toString() == r.id) {
                            index = i
                            return@run
                        }
                    }
                }
            }
            return JSONObject()
                .put("base", base)
                .put("sports", recents.firstOrNull()?.sports.orEmpty())
                .put("index", index)
                .put("items", items)
                .put("guide", true)
                .put("grid", grid)
                .toString()
        }

        private const val FAVOURITES_FILE = "silo_plus_live_favourites.json"

        /** The Xtream page's favourite channels, handed over through the SiloPlus bridge. */
        fun saveFavourites(context: Context, base: String, items: JSONArray) {
            runCatching {
                File(context.filesDir, FAVOURITES_FILE).writeText(JSONObject().put("base", base).put("items", items).toString())
            }
        }

        /** A player spec for the favourite channels, with the guide open. Null when there are none. */
        fun favouritesSpec(context: Context): String? {
            val saved = runCatching { JSONObject(File(context.filesDir, FAVOURITES_FILE).readText()) }.getOrNull() ?: return null
            val base = saved.optString("base").takeIf { it.isNotBlank() } ?: return null
            val items = saved.optJSONArray("items")?.takeIf { it.length() > 0 } ?: return null
            val sports = runCatching { LiveTvRecents.recent(context) }.getOrDefault(emptyList())
                .firstOrNull { it.base.trimEnd('/') == base.trimEnd('/') }?.sports.orEmpty()
            return JSONObject()
                .put("base", base)
                .put("sports", sports)
                .put("index", 0)
                .put("items", items)
                .put("guide", true)
                .toString()
        }

        private fun loadChannels(context: Context): JSONObject? =
            runCatching { JSONObject(File(context.filesDir, CHANNELS_FILE).readText()) }.getOrNull()
    }
}
