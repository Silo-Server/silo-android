package org.siloserver.silo.common.games

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.plus.SiloPlusThemes
import java.io.File

/**
 * Silo+ Games: the library (Continue playing, then each console's games),
 * the system store (download or remove each console's emulator, add BIOS
 * files) and Add games (from this device, or sent from a phone/computer).
 */
class GamesActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val artLimit = Semaphore(3)
    private lateinit var content: FrameLayout
    private lateinit var tabs: LinearLayout
    private var tab = "library"
    private var server: GameUploadServer? = null
    private var serverLog: TextView? = null
    private var pendingBios: Pair<GameSystem, Bios>? = null

    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }
    private val p get() = SiloPlusThemes.p
    private val face: Typeface? by lazy { SiloPlusThemes.typeface(this) }
    private val bold: Typeface? by lazy { SiloPlusThemes.typeface(this, bold = true) }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        GameStore.ensureLoaded(this)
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
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(text(if (isTv) 28f else 24f, bold = true).apply { text = "🎮 Games" }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("library" to "Library", "systems" to "Systems", "add" to "Add games").forEach { (id, label) ->
            tabs.addView(chip(label) { show(id) }.apply { tag = id }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
        }
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabs) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10); bottomMargin = dp(10) })
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        show(if (GameStore.games.value.isEmpty()) "add" else "library")
        handleIncoming(intent)
    }

    override fun onResume() {
        super.onResume()
        // Back from a game (its own process): play times and Continue changed.
        GameStore.reload(this)
        if (tab == "library") show("library")
        GameCrashReport.takeReport(this)?.let { report ->
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("The game closed unexpectedly")
                .setMessage("Silo+ is fine; the emulator stopped. Copy this and send it to whoever looks after your Silo+ so it can be fixed:\n\n$report")
                .setPositiveButton("Copy details") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Silo+ game crash", report))
                    Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    override fun onDestroy() {
        server?.stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun show(id: String) {
        if (id != "add") {
            server?.stop()
            server = null
            serverLog = null
        }
        tab = id
        for (i in 0 until tabs.childCount) {
            val c = tabs.getChildAt(i) as TextView
            styleChip(c, c.tag == id)
        }
        content.removeAllViews()
        val v = when (id) {
            "systems" -> systemsView()
            "add" -> addView()
            else -> libraryView()
        }
        content.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ---------- library ----------

    private fun libraryView(): View {
        val games = GameStore.games.value
        val col = column()
        if (games.isEmpty()) {
            col.addView(text(18f, bold = true).apply { text = "No games yet" })
            col.addView(text(14f, muted = true).apply {
                text = "Add games from this device or send them from your phone or computer. Then install the emulator for each console in Systems."
                setPadding(0, dp(6), 0, dp(14))
            })
            col.addView(button("＋ Add games") { show("add") }, wrap())
            return scroll(col)
        }
        val recent = games.filter { it.lastPlayed > 0 }.sortedByDescending { it.lastPlayed }.take(12)
        if (recent.isNotEmpty()) section(col, "Continue playing", null, recent)
        GameSystems.all.forEach { s ->
            val list = games.filter { it.system == s.id }.sortedBy { it.title.lowercase() }
            if (list.isNotEmpty()) section(col, "${s.name} · ${list.size}", s, list)
        }
        return scroll(col)
    }

    private fun section(col: LinearLayout, title: String, system: GameSystem?, list: List<GameStore.Game>) {
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(text(18f, bold = true).apply { text = title }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (system != null && !GameStore.isInstalled(this, system)) {
            head.addView(chip("Install emulator (${system.sizeMb} MB)") { installThen(system) { show("library") } })
        }
        col.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14); bottomMargin = dp(8) })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
            clipToPadding = false
            clipChildren = false
        }
        list.forEach { row.addView(card(it), LinearLayout.LayoutParams(dp(if (isTv) 132 else 116), dp(if (isTv) 210 else 190)).apply { rightMargin = dp(12) }) }
        col.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            clipChildren = false
            addView(row)
        })
    }

    @SuppressLint("SetTextI18n")
    private fun card(game: GameStore.Game): View {
        val system = GameSystems.byId(game.system)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val art = FrameLayout(this).apply {
            background = rounded(system?.color ?: Color.DKGRAY, 0, 12)
            clipToOutline = true
        }
        val placeholder = text(13f, bold = true).apply {
            text = (system?.short ?: "") + "\n\n" + game.title
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }
        art.addView(placeholder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        art.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        box.addView(art, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        box.addView(text(12f).apply {
            text = game.title
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(4), dp(2), 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)))
        val idle = rounded(Color.TRANSPARENT, Color.TRANSPARENT, 14)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x40), p.primary.toArgb(), 14, 3)
        box.background = idle
        box.setOnFocusChangeListener { v, has ->
            v.background = if (has) focus else idle
            v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f).setDuration(120).start()
        }
        box.setOnClickListener { play(game, continueGame = true) }
        box.setOnLongClickListener { gameOptions(game); true }
        box.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_UP && (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_INFO)) {
                gameOptions(game)
                true
            } else {
                false
            }
        }
        // Box art: from disk, or fetched once from libretro's thumbnail project.
        scope.launch {
            val path = artLimit.withPermit {
                game.art.takeIf { it.isNotBlank() && File(it).exists() } ?: GameStore.fetchArt(this@GamesActivity, game)
            } ?: return@launch
            val bmp = withContext(Dispatchers.IO) { decodeSmall(path) } ?: return@launch
            img.setImageBitmap(bmp)
            placeholder.visibility = View.GONE
        }
        return box
    }

    private fun decodeSmall(path: String): Bitmap? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= 240) sample *= 2
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    private fun gameOptions(game: GameStore.Game) {
        val hasContinue = GameStore.stateFile(this, game, GameStore.AUTO_SLOT).length() > 0
        val items = mutableListOf("▶  Play")
        if (hasContinue) items += "↺  Start from the beginning"
        items += "🗑  Remove from Silo+"
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(game.title)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "▶  Play" -> play(game, true)
                    "↺  Start from the beginning" -> play(game, false)
                    else -> AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setMessage("Remove ${game.title} and its saves from this device?")
                        .setPositiveButton("Remove") { _, _ ->
                            GameStore.remove(this, game.id)
                            show("library")
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .show()
    }

    private fun play(game: GameStore.Game, continueGame: Boolean) {
        val system = GameSystems.byId(game.system) ?: return
        if (GameStore.isInstalled(this, system)) {
            GamePlayerActivity.start(this, game.id, continueGame)
            return
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Install the ${system.short} emulator?")
            .setMessage("${system.name} games play with ${system.coreLabel} (about ${system.sizeMb} MB), downloaded from libretro.")
            .setPositiveButton("Install and play") { _, _ -> installThen(system) { GamePlayerActivity.start(this, game.id, continueGame) } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Downloads a console's emulator with a progress dialog, then runs [then]. */
    private fun installThen(system: GameSystem, then: () -> Unit) {
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(8))
            addView(TextView(context).apply { text = "Downloading ${system.coreLabel}…" })
            addView(bar)
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setView(box).setCancelable(false).show()
        scope.launch {
            val err = GameStore.installCore(this@GamesActivity, system) { pct -> runOnUiThread { bar.progress = pct } }
            runCatching { dialog.dismiss() }
            if (err != null) {
                AlertDialog.Builder(this@GamesActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Not installed").setMessage(err).setPositiveButton("OK", null).show()
            } else {
                Toast.makeText(this@GamesActivity, "${system.coreLabel} installed", Toast.LENGTH_SHORT).show()
                then()
            }
        }
    }

    // ---------- systems ----------

    @SuppressLint("SetTextI18n")
    private fun systemsView(): View {
        val col = column()
        col.addView(text(14f, muted = true).apply {
            text = "Nothing is installed until you choose it. Each console's emulator comes from libretro (the emulators RetroArch uses). Remove one any time; your games and saves stay."
            setPadding(0, 0, 0, dp(10))
        })
        val counts = GameStore.games.value.groupingBy { it.system }.eachCount()
        GameSystems.all.forEach { s ->
            val installed = GameStore.isInstalled(this, s)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 14)
            }
            row.addView(View(this).apply { background = rounded(s.color, 0, 8) }, LinearLayout.LayoutParams(dp(10), dp(40)).apply { rightMargin = dp(12) })
            val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            words.addView(text(17f, bold = true).apply { text = s.name + if (installed) "  ✓" else "" })
            val shared = GameStore.sharesCore(s).joinToString(", ") { it.short }
            words.addView(text(13f, muted = true).apply {
                text = "${s.coreLabel} · about ${s.sizeMb} MB · ${counts[s.id] ?: 0} games" + (if (shared.isNotEmpty()) " · also plays $shared" else "") +
                    "\nFiles: " + s.extensions.sorted().joinToString(" ") { ".$it" }
            })
            if (s.bios.isNotEmpty()) {
                val have = s.bios.count { GameStore.hasBios(this, it) }
                words.addView(text(13f, muted = true).apply { text = "BIOS (optional): $have of ${s.bios.size} added" })
            }
            row.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (s.bios.isNotEmpty()) row.addView(chip("Add BIOS") { pickBios(s) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
            row.addView(
                if (installed) {
                    chip("Remove") {
                        GameStore.removeCore(this, s)
                        show("systems")
                    }
                } else {
                    chip("Install") { installThen(s) { show("systems") } }.also { styleChip(it, true) }
                },
            )
            col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }
        return scroll(col)
    }

    private fun pickBios(s: GameSystem) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Which BIOS file?")
            .setItems(s.bios.map { it.label + (if (GameStore.hasBios(this, it)) "  ✓" else "") + "\n" + it.file }.toTypedArray()) { _, which ->
                pendingBios = s to s.bios[which]
                openPicker(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_BIOS)
            }
            .show()
    }

    // ---------- add games ----------

    @SuppressLint("SetTextI18n")
    private fun addView(): View {
        val col = column()
        col.addView(text(14f, muted = true).apply {
            text = "Games are copied into Silo+ on this device. Zipped games are fine. For PlayStation discs add the .cue together with its .bin files (or a .chd/.pbp)."
            setPadding(0, 0, 0, dp(12))
        })
        col.addView(button("📄  Choose game files") {
            openPicker(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_FILES)
        }, wrap())
        col.addView(button("📁  Choose a folder") {
            openPicker(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER)
        }, wrap())
        // Network locations: shares, FTP/SFTP servers and cloud folders.
        col.addView(text(17f, bold = true).apply {
            text = "Network locations"
            setPadding(0, dp(18), 0, dp(4))
        })
        col.addView(text(13f, muted = true).apply {
            text = "Log in to a Windows/NAS share, FTP, SFTP or WebDAV (Nextcloud) folder, browse it and pick games. Passwords are encrypted on this device."
            setPadding(0, 0, 0, dp(8))
        })
        RemoteLocations.all(this).forEach { loc ->
            col.addView(button("🌐  ${loc.name}  ·  ${loc.typeLabel}") { RemoteBrowserActivity.start(this, loc.id) }.apply {
                setOnLongClickListener { editLocation(loc); true }
                setOnKeyListener { _, code, ev ->
                    if (ev.action == KeyEvent.ACTION_UP && (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_INFO)) {
                        editLocation(loc)
                        true
                    } else {
                        false
                    }
                }
            }, wrap())
        }
        col.addView(button("＋  Add a network location") { chooseLocationType() }, wrap())
        if (RemoteLocations.all(this).isNotEmpty()) {
            col.addView(text(12f, muted = true).apply { text = if (isTv) "Press Menu on a location to edit or remove it." else "Press and hold a location to edit or remove it." })
        }
        col.addView(text(13f, muted = true).apply {
            text = "Using a file manager like ES or X-plore? Open or share a game file with Silo+ and it's added here."
            setPadding(0, dp(10), 0, 0)
        })

        col.addView(text(17f, bold = true).apply {
            text = "Send from your phone or computer"
            setPadding(0, dp(18), 0, dp(4))
        })
        val info = text(15f).apply { text = "Starting…" }
        col.addView(info)
        val log = text(13f, muted = true).apply { setPadding(0, dp(8), 0, 0) }
        col.addView(log)
        serverLog = log
        if (server == null) {
            val srv = GameUploadServer(
                this,
                onBatch = { files -> runOnUiThread { importFiles(files.map { f -> GameStore.Incoming(f.name, f.length()) { f.inputStream() } }) { server?.clearInbox() } } },
                onFile = { name -> runOnUiThread { serverLog?.let { it.text = "Received $name\n" + it.text } } },
            )
            srv.start()
            server = srv
        }
        val url = server?.url
        info.text = if (url == null) {
            "Connect this device to Wi-Fi to send games from another device."
        } else {
            "On a phone or computer on the same Wi-Fi, open:\n\n$url\n\nThen choose the game files. Keep this screen open while they send."
        }
        info.setTextIsSelectable(!isTv)
        return scroll(col)
    }

    // ---------- network locations ----------

    private fun chooseLocationType() {
        val types = listOf("smb" to "Windows / NAS share (SMB)", "ftp" to "FTP", "sftp" to "SFTP (SSH)", "webdav" to "WebDAV / Nextcloud / ownCloud")
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Add a network location")
            .setItems(types.map { it.second }.toTypedArray()) { _, which ->
                val t = types[which].first
                editLocation(RemoteLocation("", t, "", "", RemoteLocation.defaultPort(t), "", "", ""))
            }
            .show()
    }

    @SuppressLint("SetTextI18n")
    private fun editLocation(loc: RemoteLocation) {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), 0)
        }
        fun field(label: String, value: String, hint: String, kind: Int = android.text.InputType.TYPE_CLASS_TEXT): android.widget.EditText {
            form.addView(TextView(this).apply { text = label; setPadding(0, dp(8), 0, 0) })
            val e = android.widget.EditText(this).apply {
                setText(value)
                this.hint = hint
                inputType = kind
                setSingleLine(true)
            }
            form.addView(e)
            return e
        }
        val name = field("Name", loc.name, "My games")
        val host = field(
            if (loc.type == "webdav") "Address" else "Server",
            loc.host,
            when (loc.type) {
                "webdav" -> "https://cloud.example.com/remote.php/dav/files/me"
                else -> "192.168.1.20 or nas.local"
            },
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI,
        )
        val port = if (loc.type != "webdav") field("Port", loc.port.toString(), RemoteLocation.defaultPort(loc.type).toString(), android.text.InputType.TYPE_CLASS_NUMBER) else null
        val path = field(
            if (loc.type == "smb") "Share and folder" else "Folder (optional)",
            loc.path,
            if (loc.type == "smb") "Games/ROMs (the first part is the share)" else "/games",
        )
        val user = field("Username", loc.user, if (loc.type == "smb") "Leave empty for guest" else "username")
        val pass = field("Password", loc.password, "password", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val domain = if (loc.type == "smb") field("Domain / workgroup (optional)", loc.domain, "WORKGROUP") else null
        val b = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(loc.typeLabel)
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Save and browse") { _, _ ->
                val h = host.text.toString().trim()
                if (h.isEmpty()) {
                    Toast.makeText(this, "Add the server address", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val saved = loc.copy(
                    id = loc.id.ifBlank { java.lang.Long.toString(System.currentTimeMillis(), 36) },
                    name = name.text.toString().trim().ifBlank { h.removePrefix("https://").removePrefix("http://").substringBefore('/') },
                    host = h,
                    port = port?.text?.toString()?.toIntOrNull() ?: RemoteLocation.defaultPort(loc.type),
                    path = path.text.toString().trim(),
                    user = user.text.toString().trim(),
                    password = pass.text.toString(),
                    domain = domain?.text?.toString()?.trim().orEmpty(),
                )
                RemoteLocations.save(this, saved)
                show("add")
                RemoteBrowserActivity.start(this, saved.id)
            }
            .setNegativeButton("Cancel", null)
        if (loc.id.isNotBlank()) {
            b.setNeutralButton("Remove") { _, _ ->
                RemoteLocations.delete(this, loc.id)
                show("add")
            }
        }
        b.show()
    }

    // ---------- files opened or shared from other apps (ES, X-plore, Files…) ----------

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    private fun handleIncoming(intent: Intent?) {
        intent ?: return
        val uris = ArrayList<Uri>()
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { uris += it }
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri)?.let { uris += it }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<android.os.Parcelable>(Intent.EXTRA_STREAM)?.forEach { (it as? Uri)?.let { u -> uris += u } }
            }
        }
        intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { if (it !in uris) uris += it } }
        if (uris.isEmpty()) return
        // Handled once: rotating the screen mustn't import again.
        intent.action = null
        importFiles(GameStore.fromUris(this, uris))
    }

    private fun openPicker(intent: Intent, req: Int) {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, req)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "This device has no file picker. Use \"Send from your phone or computer\" instead.", Toast.LENGTH_LONG).show()
            if (tab != "add") show("add")
        }
    }

    @Deprecated("Uses the platform result callback")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_FILES -> {
                val uris = ArrayList<Uri>()
                data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris += clip.getItemAt(i).uri }
                if (uris.isEmpty()) data.data?.let { uris += it }
                importFiles(GameStore.fromUris(this, uris))
            }
            REQ_FOLDER -> {
                val tree = data.data ?: return
                scope.launch {
                    val files = withContext(Dispatchers.IO) { GameStore.fromTree(this@GamesActivity, tree) }
                    importFiles(files)
                }
            }
            REQ_BIOS -> {
                val (s, bios) = pendingBios ?: return
                val uri = data.data ?: return
                scope.launch {
                    val ok = GameStore.importBios(this@GamesActivity, bios, GameStore.fromUris(this@GamesActivity, listOf(uri)).first())
                    Toast.makeText(this@GamesActivity, if (ok) "${bios.file} added for ${s.short}" else "Couldn't add that file", Toast.LENGTH_LONG).show()
                    if (tab == "systems") show("systems")
                }
            }
        }
    }

    private fun importFiles(files: List<GameStore.Incoming>, after: () -> Unit = {}) {
        if (files.isEmpty()) return
        val label = TextView(this).apply { text = "Adding games…" }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(12))
            addView(label)
            addView(ProgressBar(context))
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setView(box).setCancelable(false).show()
        scope.launch {
            val result = GameStore.import(this@GamesActivity, files) { name -> runOnUiThread { label.text = "Adding $name…" } }
            after()
            runCatching { dialog.dismiss() }
            val needs = result.added.mapNotNull { GameSystems.byId(it.system) }.distinct().filter { !GameStore.isInstalled(this@GamesActivity, it) }
            val msg = StringBuilder()
            msg.append(if (result.added.isEmpty()) "No games were added." else "Added ${result.added.size} game${if (result.added.size == 1) "" else "s"}.")
            if (needs.isNotEmpty()) msg.append("\n\nInstall these emulators in Systems to play them: ").append(needs.joinToString(", ") { it.short })
            if (result.skipped.isNotEmpty()) msg.append("\n\nSkipped:\n").append(result.skipped.take(12).joinToString("\n"))
            AlertDialog.Builder(this@GamesActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Games")
                .setMessage(msg.toString())
                .setPositiveButton(if (needs.isNotEmpty()) "Open Systems" else "Open library") { _, _ -> show(if (needs.isNotEmpty()) "systems" else "library") }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    // ---------- small view helpers ----------

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(2), 0, dp(2), dp(24))
        clipChildren = false
        clipToPadding = false
    }

    private fun scroll(v: View) = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun wrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        (if (bold) this@GamesActivity.bold ?: Typeface.DEFAULT_BOLD else face)?.let { typeface = it }
    }

    private fun button(label: String, onClick: () -> Unit) = text(16f, bold = true).apply {
        text = label
        isFocusable = true
        isClickable = true
        setPadding(dp(20), dp(12), dp(20), dp(12))
        setOnClickListener { onClick() }
        val idle = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 24)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x55), p.primary.toArgb(), 24, 3)
        background = idle
        setOnFocusChangeListener { v, has -> v.background = if (has) focus else idle }
    }

    private fun chip(label: String, onClick: () -> Unit) = text(14f, bold = true).apply {
        text = label
        isFocusable = true
        isClickable = true
        setPadding(dp(16), dp(8), dp(16), dp(8))
        setOnClickListener { onClick() }
        styleChip(this, false)
    }

    private fun styleChip(v: TextView, selected: Boolean) {
        val idle = rounded(if (selected) p.primary.toArgb() else p.surfaceElevated.toArgb(), if (selected) p.primary.toArgb() else p.border.toArgb(), 20)
        val focus = rounded(if (selected) p.primary.toArgb() else withAlpha(p.primary.toArgb(), 0x55), Color.WHITE, 20, 3)
        v.setTextColor(if (selected) p.onPrimary.toArgb() else p.text.toArgb())
        v.background = idle
        v.setOnFocusChangeListener { x, has -> x.background = if (has) focus else idle }
    }

    private fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    private fun rounded(fill: Int, stroke: Int, radius: Int, width: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(width), stroke)
    }

    companion object {
        private const val REQ_FILES = 41
        private const val REQ_FOLDER = 42
        private const val REQ_BIOS = 43

        fun start(context: Context) {
            context.startActivity(Intent(context, GamesActivity::class.java).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }
}
