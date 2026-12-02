package org.siloserver.silo.common.games

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.plus.SiloPlusThemes
import java.io.InputStream
import java.text.DecimalFormat

/**
 * Silo+ Games: browse a saved network location (Windows/NAS share, FTP,
 * SFTP or WebDAV) and bring games into the library, or straight into play.
 */
class RemoteBrowserActivity : Activity() {

    @OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
    private val io = newSingleThreadContext("silo-plus-remote")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var loc: RemoteLocation
    private var fs: RemoteFs? = null
    private var path = "/"
    private var entries: List<RemoteEntry> = emptyList()
    private var showAll = false

    private lateinit var list: LinearLayout
    private lateinit var pathView: TextView
    private lateinit var status: TextView

    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }
    private val p get() = SiloPlusThemes.p
    private val face: Typeface? by lazy { SiloPlusThemes.typeface(this) }
    private val bold: Typeface? by lazy { SiloPlusThemes.typeface(this, bold = true) }
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        GameStore.ensureLoaded(this)
        val found = RemoteLocations.all(this).firstOrNull { it.id == intent.getStringExtra(EXTRA_ID) }
        if (found == null) {
            finish()
            return
        }
        loc = found
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.page.toArgb())
            val inset = if (isTv) SiloPlusThemes.insetFraction else 0f
            val dm = resources.displayMetrics
            val x = (dm.widthPixels * inset).toInt() + dp(if (isTv) 40 else 14)
            val y = (dm.heightPixels * inset).toInt() + dp(if (isTv) 22 else 12)
            setPadding(x, y, x, y)
            fitsSystemWindows = true
        }
        root.addView(text(if (isTv) 26f else 22f, bold = true).apply { text = "🌐 ${loc.name}" })
        pathView = text(14f, muted = true).apply { setPadding(0, dp(2), 0, dp(8)) }
        root.addView(pathView)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(chip("⬆ Up") { if (path != "/" && path.isNotEmpty()) open(parentOf(path)) }, lp())
        bar.addView(chip("＋ Add every game here") { addHere() }, lp())
        bar.addView(chip("Show all files") { showAll = !showAll; render() }.apply { tag = "all" }, lp())
        root.addView(bar)
        status = text(14f, muted = true).apply { setPadding(0, dp(8), 0, dp(4)) }
        root.addView(status)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
        }
        connect()
    }

    override fun onDestroy() {
        val f = fs
        scope.cancel()
        // Hang up off the main thread, then free the connection thread.
        Thread {
            runCatching { f?.close() }
            runCatching { io.close() }
        }.start()
        super.onDestroy()
    }

    @Deprecated("Back goes up a folder")
    @Suppress("DEPRECATION")
    override fun onBackPressed() = goBack()

    private fun goBack() {
        val f = fs
        if (f != null && path != f.start && path != "/" && path.isNotEmpty()) open(parentOf(path)) else finish()
    }

    private fun connect() {
        status.text = "Connecting to ${loc.host}…"
        scope.launch {
            val result = withContext(io) { runCatching { loc.open() } }
            result.onSuccess {
                fs = it
                open(it.start)
            }.onFailure {
                status.text = "Couldn't connect: ${it.message ?: it.javaClass.simpleName}"
                list.removeAllViews()
                list.addView(chip("Try again") { connect() }, lp())
            }
        }
    }

    private fun open(to: String) {
        val f = fs ?: return
        status.text = "Loading…"
        scope.launch {
            val r = withContext(io) { runCatching { f.list(to) } }
            r.onSuccess {
                path = to
                entries = it.sortedWith(compareBy<RemoteEntry>({ !it.isDir }, { it.name.lowercase() }))
                render()
            }.onFailure {
                status.text = "Couldn't open ${to.ifBlank { "/" }}: ${it.message ?: it.javaClass.simpleName}"
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun render() {
        pathView.text = loc.typeLabel + "  ·  " + path.ifBlank { "/" }
        list.removeAllViews()
        val inLibrary = GameStore.games.value.map { java.io.File(it.path).name.lowercase() }.toSet()
        val shown = entries.filter { it.isDir || showAll || GameSystems.forFile(it.name) != null || it.name.lowercase().endsWith(".zip") }
        val games = entries.count { !it.isDir && isGame(it.name) }
        status.text = if (shown.isEmpty()) "No folders or games here" else "${entries.count { it.isDir }} folders · $games games"
        shown.forEach { e ->
            val system = if (e.isDir) null else GameSystems.forFile(e.name)
            val icon = when {
                e.isDir -> "📁"
                isGame(e.name) -> "🎮"
                else -> "📄"
            }
            val sub = when {
                e.isDir -> "Folder"
                else -> listOfNotNull(system?.short, size(e.size), if (e.name.lowercase() in inLibrary) "in your library" else null).joinToString(" · ")
            }
            list.addView(row(icon, e.name, sub) {
                if (e.isDir) open(e.path) else fileOptions(e)
            })
        }
    }

    /** Disc tracks and other helper files aren't games on their own. */
    private fun isGame(name: String) = GameSystems.forFile(name) != null && !(GameSystems.isCompanion(name) && entries.any { it.name.lowercase().endsWith(".cue") })

    private fun size(b: Long): String = when {
        b <= 0 -> ""
        b < 1024 * 1024 -> "${b / 1024} KB"
        b < 1024L * 1024 * 1024 -> DecimalFormat("0.#").format(b / 1048576.0) + " MB"
        else -> DecimalFormat("0.##").format(b / 1073741824.0) + " GB"
    }

    private fun fileOptions(e: RemoteEntry) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(e.name)
            .setItems(arrayOf("▶  Add and play", "＋  Add to library")) { _, which -> fetch(listOf(e), play = which == 0) }
            .show()
    }

    private fun addHere() {
        val games = entries.filter { !it.isDir && isGame(it.name) }
        if (games.isEmpty()) {
            Toast.makeText(this, "No games in this folder", Toast.LENGTH_SHORT).show()
            return
        }
        val total = games.sumOf { it.size }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setMessage("Copy ${games.size} games (${size(total)}) into Silo+ on this device?")
            .setPositiveButton("Add") { _, _ -> fetch(games, play = false) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Copies the chosen games in, with what discs need: a .cue or .m3u brings
     * the other files of its folder along, and the import keeps what it lists.
     */
    private fun fetch(chosen: List<RemoteEntry>, play: Boolean) {
        val f = fs ?: return
        val needsTracks = chosen.any { it.name.lowercase().endsWith(".cue") || it.name.lowercase().endsWith(".m3u") }
        val files = (chosen + if (needsTracks) entries.filter { !it.isDir && GameSystems.isCompanion(it.name) } else emptyList()).distinctBy { it.path }
        val label = TextView(this).apply { text = "Copying…" }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(10))
            addView(label)
            addView(bar)
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setView(box).setCancelable(false).show()
        val total = files.sumOf { it.size }.coerceAtLeast(1)
        var done = 0L
        scope.launch {
            val incoming = files.map { e ->
                GameStore.Incoming(e.name, e.size) {
                    runOnUiThread { label.text = "Copying ${e.name}…" }
                    // Counts bytes for the progress bar as the import reads them.
                    object : java.io.FilterInputStream(f.open(e.path)) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val n = super.read(b, off, len)
                            if (n > 0) {
                                done += n
                                val pct = (done * 1000 / total).toInt()
                                runOnUiThread { bar.progress = pct }
                            }
                            return n
                        }
                    } as InputStream
                }
            }
            val result = withContext(io) { runCatching { GameStore.import(this@RemoteBrowserActivity, incoming) { } } }
            runCatching { dialog.dismiss() }
            result.onFailure {
                AlertDialog.Builder(this@RemoteBrowserActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setMessage("Copying stopped: ${it.message ?: it.javaClass.simpleName}").setPositiveButton("OK", null).show()
            }.onSuccess { r ->
                render()
                val first = r.added.firstOrNull()
                if (play && first != null) {
                    val system = GameSystems.byId(first.system)
                    if (system != null && !GameStore.isInstalled(this@RemoteBrowserActivity, system)) {
                        Toast.makeText(this@RemoteBrowserActivity, "Added. Install the ${system.short} emulator in Games → Systems to play.", Toast.LENGTH_LONG).show()
                    } else {
                        GamePlayerActivity.start(this@RemoteBrowserActivity, first.id, true)
                    }
                    return@onSuccess
                }
                val msg = StringBuilder(if (r.added.isEmpty()) "Nothing new was added." else "Added ${r.added.size} game${if (r.added.size == 1) "" else "s"} to your library.")
                if (r.skipped.isNotEmpty()) msg.append("\n\n").append(r.skipped.take(10).joinToString("\n"))
                AlertDialog.Builder(this@RemoteBrowserActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setMessage(msg.toString()).setPositiveButton("OK", null).show()
            }
        }
    }

    // ---------- views ----------

    private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8); bottomMargin = dp(6) }

    private fun row(icon: String, title: String, sub: String, onClick: () -> Unit): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { onClick() }
        }
        r.addView(text(22f).apply { text = icon }, LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT))
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        words.addView(text(16f, bold = true).apply { text = title; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
        if (sub.isNotBlank()) words.addView(text(13f, muted = true).apply { text = sub })
        r.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val idle = rounded(Color.TRANSPARENT, 0, 12)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x40), p.primary.toArgb(), 12, 2)
        r.background = idle
        r.setOnFocusChangeListener { v, has -> v.background = if (has) focus else idle }
        return r
    }

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        (if (bold) this@RemoteBrowserActivity.bold ?: Typeface.DEFAULT_BOLD else face)?.let { typeface = it }
    }

    private fun chip(label: String, onClick: () -> Unit) = text(14f, bold = true).apply {
        text = label
        isFocusable = true
        isClickable = true
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setOnClickListener { onClick() }
        val idle = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 20)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x55), Color.WHITE, 20, 2)
        background = idle
        setOnFocusChangeListener { v, has -> v.background = if (has) focus else idle }
    }

    private fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    private fun rounded(fill: Int, stroke: Int, radius: Int, width: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(width), stroke)
    }

    companion object {
        private const val EXTRA_ID = "org.siloserver.silo.games.REMOTE"

        fun start(context: Context, id: String) {
            context.startActivity(Intent(context, RemoteBrowserActivity::class.java).putExtra(EXTRA_ID, id))
        }
    }
}
