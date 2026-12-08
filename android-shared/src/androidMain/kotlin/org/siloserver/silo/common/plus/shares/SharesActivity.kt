package org.siloserver.silo.common.plus.shares

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.games.RemoteEntry
import org.siloserver.silo.common.games.RemoteFs
import org.siloserver.silo.common.games.RemoteLocation
import org.siloserver.silo.common.games.RemoteLocationForm
import org.siloserver.silo.common.games.RemoteLocations
import org.siloserver.silo.common.plugins.LiveTvPlayerActivity
import org.siloserver.silo.common.plus.SiloPlusThemes
import java.net.HttpURLConnection
import java.net.URL
import java.text.Collator
import java.util.concurrent.Executors

/**
 * Silo+ network shares, as in Infuse: browse a NAS or computer over SMB, FTP,
 * SFTP or WebDAV, see films and episodes with their posters, names and
 * descriptions, and play them in the Silo+ player straight off the share,
 * with resume points, Up Next through the folder, and subtitle files beside
 * the videos.
 *
 * Uses the same saved locations as Silo+ Games.
 */
class SharesActivity : Activity() {

    private val p get() = SiloPlusThemes.p
    private val isTv by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }
    private val scope = MainScope()
    /** One connection, used from one thread: share clients aren't thread-safe. */
    private val fsThread: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private var fs: RemoteFs? = null
    private var fsLocId: String? = null

    private sealed interface Page
    private object Home : Page
    private data class Folder(val loc: RemoteLocation, val path: String?) : Page

    private val stack = ArrayList<Page>()
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private var loadJob: Job? = null
    /** The current folder's listing, kept so coming back from the player only redraws. */
    private var listing: List<RemoteEntry>? = null
    private var listingPath: String? = null

    private val images = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        val root = FrameLayout(this).apply { setBackgroundColor(p.background.toArgb()) }
        val inset = if (isTv) SiloPlusThemes.insetFraction else 0f
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padX = dp(if (isTv) 48 else 18) + (resources.displayMetrics.widthPixels * inset).toInt()
            val padY = dp(if (isTv) 28 else 20) + (resources.displayMetrics.heightPixels * inset).toInt()
            setPadding(padX, padY, padX, padY)
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        root.addView(scroll)
        setContentView(root)
        stack += Home
        // The phone app uses predictive back, which skips onBackPressed on Android 13+.
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
        }
    }

    override fun onResume() {
        super.onResume()
        render(restoreFocus = true)
    }

    override fun onDestroy() {
        scope.cancel()
        val old = fs
        fs = null
        if (old != null) {
            // Close on the share thread, then stop it.
            fsThread.executor.execute { runCatching { old.close() } }
        }
        fsThread.executor.execute { fsThread.close() }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = goBack()

    /** Back goes up a folder, then to the list of shares, then out. */
    private fun goBack() {
        if (stack.size > 1) {
            val leaving = stack.removeAt(stack.size - 1)
            if (leaving is Folder) {
                listing = null
                listingPath = null
            }
            render()
        } else {
            finish()
        }
    }

    private fun push(page: Page) {
        stack += page
        listing = null
        listingPath = null
        render()
    }

    private fun render(restoreFocus: Boolean = false) {
        val focusTag = if (restoreFocus) currentFocus?.tag as? String else null
        loadJob?.cancel()
        content.removeAllViews()
        when (val page = stack.last()) {
            Home -> renderHome()
            is Folder -> renderFolder(page)
        }
        content.post {
            val target = focusTag?.let { t -> content.findViewWithTag<View>(t) } ?: firstFocusable(content)
            target?.requestFocus()
        }
    }

    private fun firstFocusable(v: View): View? {
        if (v.isFocusable && v.visibility == View.VISIBLE) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) firstFocusable(v.getChildAt(i))?.let { return it }
        return null
    }

    // ---------- home: the saved shares ----------

    @SuppressLint("SetTextI18n")
    private fun renderHome() {
        content.addView(text(if (isTv) 28f else 24f, bold = true).apply { text = "Network shares" })
        content.addView(text(14f, muted = true).apply {
            text = "Play films and shows straight from a NAS or computer (Windows / SMB, FTP, SFTP, WebDAV). " +
                "Silo+ finds their posters and descriptions, remembers where you stopped, and picks up subtitle files next to them."
            setPadding(0, dp(6), 0, dp(16))
        })
        val locs = RemoteLocations.all(this)
        locs.forEach { loc ->
            content.addView(
                row("🗄", loc.name, "${loc.typeLabel} · ${loc.host}${if (loc.path.isNotBlank()) " · " + loc.path.trim('/') else ""}", "loc-${loc.id}") {
                    push(Folder(loc, null))
                }.apply {
                    setOnLongClickListener {
                        editShare(loc)
                        true
                    }
                },
                rowLp(),
            )
        }
        if (locs.isNotEmpty()) {
            content.addView(text(13f, muted = true).apply {
                text = if (isTv) "Hold OK on a share to edit or remove it." else "Long-press a share to edit or remove it."
                setPadding(dp(4), 0, 0, dp(12))
            })
        }
        content.addView(row("＋", "Add a network share", "Windows / NAS (SMB), FTP, SFTP or WebDAV", "add") {
            RemoteLocationForm.chooseType(this, RemoteLocationForm.Purpose.VIDEOS) { saved -> push(Folder(saved, null)) }
        }, rowLp())
        val key = ShareMetadata.tmdbKey(this)
        content.addView(row(
            "🖼", "Artwork and descriptions",
            if (key.isBlank()) "Free sources (TVmaze for shows, iTunes for films). Add a TMDB key for better film matches." else "TMDB for films, TVmaze for shows",
            "art",
        ) { artworkSettings() }, rowLp())
    }

    private fun editShare(loc: RemoteLocation) {
        RemoteLocationForm.edit(
            this, loc, RemoteLocationForm.Purpose.VIDEOS,
            onSaved = { saved ->
                dropConnection()
                push(Folder(saved, null))
            },
            onRemoved = {
                dropConnection()
                render()
            },
        )
    }

    private fun artworkSettings() {
        val input = EditText(this).apply {
            setText(ShareMetadata.tmdbKey(this@SharesActivity))
            hint = "TMDB API key (v3)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(TextView(this@SharesActivity).apply {
                text = "Optional. A free key from themoviedb.org (Settings → API) gives better film posters and descriptions. Shows always use TVmaze."
                setPadding(0, 0, 0, dp(8))
            })
            addView(input)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Artwork and descriptions")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                ShareMetadata.setTmdbKey(this, input.text.toString())
                render()
            }
            .setNeutralButton("Look everything up again") { _, _ ->
                ShareMetadata.clearCache(this)
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- a folder ----------

    @SuppressLint("SetTextI18n")
    private fun renderFolder(page: Folder) {
        content.addView(text(if (isTv) 26f else 22f, bold = true).apply {
            text = page.loc.name
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val pathLine = text(13f, muted = true).apply { setPadding(0, dp(2), 0, dp(12)) }
        content.addView(pathLine)
        val status = text(15f, muted = true).apply { text = "Connecting…" }
        content.addView(status)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(list)

        val cached = listing.takeIf { listingPath != null && (page.path == null || listingPath == page.path) }
        loadJob = scope.launch {
            val (path, entries) = try {
                if (cached != null) {
                    listingPath!! to cached
                } else {
                    withContext(fsThread) {
                        val f = connection(page.loc)
                        val at = page.path ?: f.start
                        at to f.list(at)
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                dropConnection()
                status.text = "Couldn't open this share: ${t.message ?: t.javaClass.simpleName}"
                list.addView(row("✎", "Check the share's settings", "Address, share name, username and password", "edit") { editShare(page.loc) }, rowLp())
                list.addView(row("↻", "Try again", "", "retry") { render() }, rowLp())
                return@launch
            }
            if (stack.last() != page) return@launch
            // Remember where we are: the top of a share has no path of its own.
            if (page.path == null) stack[stack.size - 1] = page.copy(path = path)
            listing = entries
            listingPath = path
            pathLine.text = path.ifBlank { "/" }
            fill(list, page.loc, path, entries)
            status.visibility = if (list.childCount == 0) View.VISIBLE else View.GONE
            if (list.childCount == 0) status.text = "No folders or videos here."
            firstFocusable(list)?.takeIf { currentFocus == null || currentFocus !in allViews(list) }?.requestFocus()
        }
    }

    private fun allViews(v: View): List<View> = if (v is ViewGroup) listOf(v) + (0 until v.childCount).flatMap { allViews(v.getChildAt(it)) } else listOf(v)

    private val collator: Collator = Collator.getInstance().apply { strength = Collator.SECONDARY }

    /** Natural order: "Episode 2" before "Episode 10". */
    private fun naturalKey(s: String): String = s.lowercase().replace(Regex("""\d+""")) { it.value.padStart(8, '0') }

    private fun fill(list: LinearLayout, loc: RemoteLocation, path: String, entries: List<RemoteEntry>) {
        val folders = entries.filter { it.isDir && !it.name.startsWith(".") && !it.name.startsWith("@") && it.name != "#recycle" }
            .sortedWith { a, b -> collator.compare(naturalKey(a.name), naturalKey(b.name)) }
        val videos = entries.filter { !it.isDir && ShareMetadata.isVideo(it.name) && !it.name.contains("sample", true) }
            .sortedWith { a, b -> collator.compare(naturalKey(a.name), naturalKey(b.name)) }
        val subs = entries.filter { !it.isDir && ShareMetadata.isSubtitle(it.name) }
        val folderNames = path.trim('/').split('/').filter { it.isNotBlank() }

        if (videos.size > 1) {
            val firstUnwatched = videos.indexOfFirst { !ShareResume.watched(this, ShareResume.key(loc.id, it.path)) }.coerceAtLeast(0)
            val label = if (firstUnwatched > 0) "▶  Continue from ${ShareMetadata.parse(videos[firstUnwatched].name, folderNames).let { ShareMetadata.quickInfo(it).subtitle ?: it.title }}" else "▶  Play all"
            list.addView(row("", label, "${videos.size} videos in this folder", "playall") { play(loc, videos, subs, firstUnwatched, folderNames) }, rowLp())
        }
        folders.forEach { f ->
            list.addView(row("📁", f.name, "", "dir-${f.path}") { push(Folder(loc, f.path)) }, rowLp())
        }
        videos.forEachIndexed { i, v -> list.addView(videoRow(loc, v, i, videos, subs, folderNames), rowLp()) }
    }

    @SuppressLint("SetTextI18n")
    private fun videoRow(loc: RemoteLocation, v: RemoteEntry, index: Int, videos: List<RemoteEntry>, subs: List<RemoteEntry>, folders: List<String>): View {
        val key = ShareResume.key(loc.id, v.path)
        val parsed = ShareMetadata.parse(v.name, folders)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            tag = "vid-${v.path}"
            setPadding(dp(10), dp(10), dp(14), dp(10))
            background = rowBackground()
            setOnClickListener { start(loc, videos, subs, index, folders) }
            setOnLongClickListener {
                options(loc, v, parsed, videos, subs, index, folders)
                true
            }
        }
        val w = dp(if (isTv) 64 else 54)
        val poster = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(p.surfaceVariant.toArgb())
            }
            clipToOutline = true
        }
        row.addView(poster, LinearLayout.LayoutParams(w, (w * 1.5f).toInt()))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        val title = text(if (isTv) 18f else 16f, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = text(14f, muted = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val state = text(13f, muted = true)
        texts.addView(title)
        texts.addView(sub)
        texts.addView(state)
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fun show(info: ShareMetadata.Info) {
            title.text = info.title
            sub.text = info.subtitle ?: v.name
            info.poster?.let { loadImage(poster, it, w) }
        }
        show(ShareMetadata.cached(this, parsed) ?: ShareMetadata.quickInfo(parsed))
        if (ShareMetadata.cached(this, parsed) == null) {
            scope.launch {
                val info = runCatching { ShareMetadata.lookup(this@SharesActivity, parsed) }.getOrNull() ?: return@launch
                if (row.isAttachedToWindow) show(info)
            }
        }
        val prog = ShareResume.progress(this, key)
        state.text = listOfNotNull(
            when {
                ShareResume.watched(this, key) -> "✓ Watched"
                prog != null -> "${(prog * 100).toInt()}% watched"
                else -> null
            },
            size(v.size),
            v.name.substringAfterLast('.').uppercase(),
        ).joinToString("  ·  ")
        if (prog != null) state.setTextColor(p.primary.toArgb())
        return row
    }

    private fun size(b: Long): String? = when {
        b <= 0 -> null
        b >= 1L shl 30 -> "%.1f GB".format(b / 1_073_741_824.0)
        else -> "%d MB".format(b / 1_048_576)
    }

    private fun options(loc: RemoteLocation, v: RemoteEntry, parsed: ShareMetadata.Parsed, videos: List<RemoteEntry>, subs: List<RemoteEntry>, index: Int, folders: List<String>) {
        val key = ShareResume.key(loc.id, v.path)
        val watched = ShareResume.watched(this, key)
        val info = ShareMetadata.cached(this, parsed) ?: ShareMetadata.quickInfo(parsed)
        val choices = listOf(
            "▶  Play from the start" to { play(loc, videos, subs, index, folders, fromStart = true) },
            (if (watched) "Mark as unwatched" else "✓  Mark as watched") to {
                ShareResume.setWatched(this, key, !watched)
                render(restoreFocus = true)
            },
            "About this video" to {
                AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(info.title)
                    .setMessage(listOfNotNull(info.subtitle, info.overview, "\n${v.name}", size(v.size)).joinToString("\n\n"))
                    .setPositiveButton("Play") { _, _ -> start(loc, videos, subs, index, folders) }
                    .setNegativeButton("Close", null)
                    .show()
            },
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(info.title)
            .setItems(choices.map { it.first }.toTypedArray()) { _, w -> choices[w].second() }
            .show()
    }

    /** Tapping a video: offer to resume when there's a resume point, as Infuse does. */
    private fun start(loc: RemoteLocation, videos: List<RemoteEntry>, subs: List<RemoteEntry>, index: Int, folders: List<String>) {
        val at = ShareResume.position(this, ShareResume.key(loc.id, videos[index].path))
        if (at <= 0) {
            play(loc, videos, subs, index, folders)
            return
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(ShareMetadata.quickInfo(ShareMetadata.parse(videos[index].name, folders)).title)
            .setItems(arrayOf("▶  Resume from ${clock(at)}", "Play from the start")) { _, w ->
                play(loc, videos, subs, index, folders, fromStart = w == 1)
            }
            .show()
    }

    private fun play(loc: RemoteLocation, videos: List<RemoteEntry>, subs: List<RemoteEntry>, index: Int, folders: List<String>, fromStart: Boolean = false) {
        val items = JSONArray()
        videos.forEachIndexed { i, v ->
            val key = ShareResume.key(loc.id, v.path)
            val parsed = ShareMetadata.parse(v.name, folders)
            val info = ShareMetadata.cached(this, parsed) ?: ShareMetadata.quickInfo(parsed)
            val name = if (parsed.isEpisode) "${info.title} — ${info.subtitle}" else info.title
            items.put(
                JSONObject()
                    .put("type", "movie")
                    .put("id", key)
                    .put("name", name)
                    .put("url", ShareStreamServer.url(this, loc, v.path, v.size))
                    .put("start", if (i == index && !fromStart) ShareResume.position(this, key) else 0L)
                    .put("emby", ShareResume.spec(loc.id, v.path))
                    .put("subs", sidecars(loc, v, subs)),
            )
        }
        LiveTvPlayerActivity.start(this, JSONObject().put("base", "http://127.0.0.1").put("items", items).put("index", index).toString())
    }

    /** Subtitle files named like the video ("Film.srt", "Film.en.srt", "Film.English.forced.ass"). */
    private fun sidecars(loc: RemoteLocation, v: RemoteEntry, subs: List<RemoteEntry>): JSONArray {
        val base = v.name.substringBeforeLast('.').lowercase()
        val out = JSONArray()
        subs.filter { it.name.lowercase().startsWith(base) }.forEach { s ->
            val tags = s.name.substring(base.length).substringBeforeLast('.').trim('.', ' ', '_', '-').split('.', '_', ' ').filter { it.isNotBlank() }
            val lang = tags.firstOrNull { it.length in 2..3 && it.all(Char::isLetter) && !it.equals("sdh", true) }?.lowercase()
            val label = listOfNotNull(
                lang?.let { java.util.Locale.forLanguageTag(it).displayLanguage.ifBlank { it } },
                if (tags.any { it.equals("forced", true) }) "Forced" else null,
                if (tags.any { it.equals("sdh", true) || it.equals("hi", true) || it.equals("cc", true) }) "SDH" else null,
            ).joinToString(" · ").ifBlank { s.name }
            out.put(
                JSONObject()
                    .put("url", ShareStreamServer.url(this, loc, s.path, s.size))
                    .put("mime", ShareStreamServer.mimeFor(s.name))
                    .put("language", lang ?: "")
                    .put("label", label),
            )
        }
        return out
    }

    // ---------- connection ----------

    /** Runs on [fsThread]. */
    private fun connection(loc: RemoteLocation): RemoteFs {
        val cur = fs
        if (cur != null && fsLocId == loc.id) return cur
        runCatching { cur?.close() }
        val f = loc.open()
        fs = f
        fsLocId = loc.id
        return f
    }

    private fun dropConnection() {
        val old = fs ?: return
        fs = null
        fsLocId = null
        fsThread.executor.execute { runCatching { old.close() } }
    }

    // ---------- images ----------

    private fun loadImage(view: ImageView, url: String, widthPx: Int) {
        view.tag = url
        images.get(url)?.let {
            view.setImageBitmap(it)
            return
        }
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.connectTimeout = 10_000
                    c.readTimeout = 15_000
                    try {
                        val bytes = c.inputStream.use { it.readBytes() }
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        var sample = 1
                        while (bounds.outWidth / (sample * 2) >= widthPx) sample *= 2
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                    } finally {
                        c.disconnect()
                    }
                }.getOrNull()
            } ?: return@launch
            images.put(url, bmp)
            if (view.tag == url) view.setImageBitmap(bmp)
        }
    }

    // ---------- views ----------

    private fun rowLp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }

    private fun row(icon: String, title: String, sub: String, tag: String, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            this.tag = tag
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rowBackground()
            setOnClickListener { onClick() }
        }
        if (icon.isNotEmpty()) {
            row.addView(text(22f).apply {
                text = icon
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (icon.isNotEmpty()) 12 else 0), 0, 0, 0)
        }
        texts.addView(text(if (isTv) 18f else 16f, bold = true).apply {
            text = title
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        if (sub.isNotBlank()) texts.addView(text(13f, muted = true).apply {
            text = sub
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun rowBackground() = StateListDrawable().apply {
        val r = dp(14).toFloat()
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
            cornerRadius = r
            setColor(p.surface.toArgb())
            setStroke(dp(2), p.primary.toArgb())
        })
        addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
            cornerRadius = r
            setColor(p.primary.copy(alpha = 0.25f).toArgb())
        })
        addState(intArrayOf(), GradientDrawable().apply {
            cornerRadius = r
            setColor(p.surface.toArgb())
        })
    }

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        typeface = SiloPlusThemes.typeface(this@SharesActivity, bold = bold) ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, SharesActivity::class.java).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }
}
