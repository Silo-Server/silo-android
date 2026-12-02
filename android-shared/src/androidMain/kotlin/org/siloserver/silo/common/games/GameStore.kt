package org.siloserver.silo.common.games

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Silo+ Games storage on this device: installed emulators, the game
 * library, BIOS files, saves and box art. Everything lives in the app's
 * private storage, so removing Silo+ removes it all.
 */
object GameStore {

    data class Game(
        val id: String,
        val system: String,
        val title: String,
        /** The file the emulator opens (a .cue for a multi-file disc). */
        val path: String,
        val size: Long,
        val added: Long,
        val lastPlayed: Long = 0,
        val playSeconds: Long = 0,
        val art: String = "",
    )

    private const val CORE_HOST = "https://buildbot.libretro.com/nightly/android/latest"
    private const val THUMBS = "https://raw.githubusercontent.com/libretro-thumbnails"

    private val state = MutableStateFlow<List<Game>>(emptyList())
    val games: StateFlow<List<Game>> = state.asStateFlow()
    @Volatile private var loaded = false

    fun root(context: Context) = File(context.filesDir, "games").apply { mkdirs() }
    fun coresDir(context: Context) = File(root(context), "cores").apply { mkdirs() }
    fun romsDir(context: Context, system: String) = File(root(context), "roms/$system").apply { mkdirs() }
    /** The emulators' system folder: BIOS files go here. */
    fun systemDir(context: Context) = File(root(context), "system").apply { mkdirs() }
    fun savesDir(context: Context) = File(root(context), "saves").apply { mkdirs() }
    fun statesDir(context: Context) = File(root(context), "states").apply { mkdirs() }
    private fun artDir(context: Context) = File(root(context), "art").apply { mkdirs() }
    private fun libraryFile(context: Context) = File(root(context), "library.json")

    // ---------- emulators (cores) ----------

    /** The CPU type libretro builds for on this device. */
    fun abi(): String {
        val supported = Build.SUPPORTED_ABIS.toList()
        return listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86").firstOrNull { it in supported } ?: "arm64-v8a"
    }

    fun coreFile(context: Context, system: GameSystem) = File(coresDir(context), system.coreFile)
    fun isInstalled(context: Context, system: GameSystem) = coreFile(context, system).length() > 0

    /** Systems sharing one emulator (Mega Drive, Master System, Game Gear). */
    fun sharesCore(system: GameSystem) = GameSystems.all.filter { it.core == system.core && it.id != system.id }

    /**
     * Downloads and unpacks a console's emulator. [progress] gets 0..100.
     * Returns null on success, or what went wrong.
     */
    suspend fun installCore(context: Context, system: GameSystem, progress: (Int) -> Unit): String? = withContext(Dispatchers.IO) {
        val target = coreFile(context, system)
        val tmpZip = File(coresDir(context), "${system.core}.download")
        val tmpSo = File(coresDir(context), "${system.coreFile}.part")
        try {
            val url = "$CORE_HOST/${abi()}/${system.coreFile}.zip"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "SiloPlus-Games")
            }
            if (conn.responseCode != 200) return@withContext "libretro's server answered ${conn.responseCode} for ${system.coreLabel}"
            val total = conn.contentLengthLong
            conn.inputStream.use { input -> tmpZip.outputStream().use { out -> copy(input, out, total, progress) } }
            conn.disconnect()
            ZipFile(tmpZip).use { zip ->
                val entry = zip.entries().asSequence().firstOrNull { it.name.endsWith(".so") }
                    ?: return@withContext "The download didn't contain an emulator"
                zip.getInputStream(entry).use { input -> tmpSo.outputStream().use { input.copyTo(it) } }
            }
            if (!tmpSo.renameTo(target)) {
                tmpSo.copyTo(target, overwrite = true)
            }
            target.setReadable(true, true)
            null
        } catch (t: Throwable) {
            target.delete()
            "Couldn't download ${system.coreLabel}: ${t.message ?: t.javaClass.simpleName}"
        } finally {
            tmpZip.delete()
            tmpSo.delete()
        }
    }

    fun removeCore(context: Context, system: GameSystem) {
        coreFile(context, system).delete()
    }

    private fun copy(input: InputStream, out: java.io.OutputStream, total: Long, progress: (Int) -> Unit) {
        val buf = ByteArray(64 * 1024)
        var done = 0L
        var last = -1
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            done += n
            if (total > 0) {
                val pct = (done * 100 / total).toInt()
                if (pct != last) {
                    last = pct
                    progress(pct)
                }
            }
        }
    }

    // ---------- library ----------

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            state.value = read(context)
            loaded = true
        }
    }

    /** Re-reads the library from disk (the game process writes play times). */
    fun reload(context: Context) {
        synchronized(this) {
            state.value = read(context)
            loaded = true
        }
    }

    private fun read(context: Context): List<Game> = runCatching {
        val arr = JSONArray(libraryFile(context).readText())
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Game(
                o.optString("id"), o.optString("system"), o.optString("title"), o.optString("path"),
                o.optLong("size"), o.optLong("added"), o.optLong("lastPlayed"), o.optLong("playSeconds"), o.optString("art"),
            ).takeIf { File(it.path).exists() }
        }
    }.getOrDefault(emptyList())

    private fun write(context: Context, list: List<Game>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject().put("id", it.id).put("system", it.system).put("title", it.title).put("path", it.path)
                    .put("size", it.size).put("added", it.added).put("lastPlayed", it.lastPlayed)
                    .put("playSeconds", it.playSeconds).put("art", it.art),
            )
        }
        val f = libraryFile(context)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(f)) {
            f.writeText(arr.toString())
            tmp.delete()
        }
    }

    private fun update(context: Context, change: (List<Game>) -> List<Game>) {
        synchronized(this) {
            ensureLoaded(context)
            val next = change(state.value)
            state.value = next
            write(context, next)
        }
    }

    fun game(id: String): Game? = state.value.firstOrNull { it.id == id }

    fun markPlayed(context: Context, id: String, seconds: Long) = update(context) { list ->
        list.map { if (it.id == id) it.copy(lastPlayed = System.currentTimeMillis(), playSeconds = it.playSeconds + seconds) else it }
    }

    fun remove(context: Context, id: String) {
        val g = game(id) ?: return
        update(context) { list -> list.filterNot { it.id == id } }
        // A disc's folder holds its tracks; a cartridge is one file.
        val file = File(g.path)
        val parent = file.parentFile
        if (parent != null && parent.name == "disc_${g.id}") parent.deleteRecursively() else file.delete()
        if (g.art.isNotBlank()) File(g.art).delete()
        File(savesDir(context), "${g.id}.srm").delete()
        statesDir(context).listFiles()?.filter { it.name.startsWith(g.id + ".") }?.forEach { it.delete() }
    }

    /** "Super Mario World (USA) [!].sfc" → "Super Mario World (USA)". */
    fun cleanTitle(fileName: String): String {
        var t = fileName.substringBeforeLast('.')
        t = t.replace(Regex("""\s*\[[^\]]*]"""), "").replace('_', ' ').trim()
        return t.ifBlank { fileName }
    }

    private fun newId() = java.lang.Long.toString(System.currentTimeMillis(), 36) + (100..999).random()

    // ---------- importing ----------

    /** One incoming file: a name and a way to read it. */
    class Incoming(val name: String, val size: Long, val open: () -> InputStream?)

    data class ImportResult(val added: List<Game>, val skipped: List<String>)

    /** Files picked with the system file picker. */
    fun fromUris(context: Context, uris: List<Uri>): List<Incoming> = uris.map { uri ->
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "game"
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        Incoming(name, size) { context.contentResolver.openInputStream(uri) }
    }

    /** Every file in a picked folder (and its sub-folders). */
    fun fromTree(context: Context, tree: Uri): List<Incoming> {
        val out = ArrayList<Incoming>()
        val resolver = context.contentResolver
        fun walk(docId: String, depth: Int) {
            if (depth > 4 || out.size > 5000) return
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
            )
            runCatching {
                resolver.query(children, cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2)
                        val size = if (c.isNull(3)) -1L else c.getLong(3)
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            walk(id, depth + 1)
                        } else {
                            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                            out += Incoming(name, size) { resolver.openInputStream(uri) }
                        }
                    }
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), 0)
        return out
    }

    /**
     * Copies games into Silo+ and adds them to the library. Disc games (.cue
     * and .m3u with their tracks) are kept together in a folder of their own.
     */
    suspend fun import(context: Context, files: List<Incoming>, progress: (String) -> Unit): ImportResult = withContext(Dispatchers.IO) {
        ensureLoaded(context)
        val added = ArrayList<Game>()
        val skipped = ArrayList<String>()
        val byName = files.associateBy { it.name.lowercase() }
        val used = HashSet<String>()

        // Discs first: a .cue/.m3u and the files it lists.
        files.filter { it.name.lowercase().endsWith(".cue") || it.name.lowercase().endsWith(".m3u") }.forEach { sheet ->
            progress(sheet.name)
            val text = runCatching { sheet.open()?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull() ?: return@forEach
            val refs = if (sheet.name.lowercase().endsWith(".cue")) {
                Regex("""(?im)^\s*FILE\s+"?([^"\r\n]+?)"?\s+\w+\s*$""").findAll(text).map { it.groupValues[1].trim() }.toList()
            } else {
                text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            }
            val id = newId()
            val dir = File(romsDir(context, "psx"), "disc_$id").apply { mkdirs() }
            var total = 0L
            var ok = true
            for (ref in refs) {
                val part = byName[ref.substringAfterLast('/').substringAfterLast('\\').lowercase()]
                if (part == null) {
                    ok = false
                    skipped += "${sheet.name}: missing ${ref.substringAfterLast('/')}"
                    break
                }
                total += saveTo(part, File(dir, part.name)) ?: run { ok = false; 0L }
                used += part.name.lowercase()
            }
            if (!ok) {
                dir.deleteRecursively()
                return@forEach
            }
            val sheetFile = File(dir, sheet.name)
            total += saveTo(sheet, sheetFile) ?: 0L
            used += sheet.name.lowercase()
            added += Game(id, "psx", cleanTitle(sheet.name), sheetFile.absolutePath, total, System.currentTimeMillis())
        }

        // Everything else: one file, one game.
        files.filter { it.name.lowercase() !in used }.forEach { f ->
            val lower = f.name.lowercase()
            if (GameSystems.isCompanion(lower) && files.any { it.name.lowercase().endsWith(".cue") }) return@forEach
            val ext = lower.substringAfterLast('.', "")
            val inner = if (ext == "zip") zipNames(f) else emptyList()
            val system = GameSystems.forFile(f.name, inner)
            if (system == null) {
                if (!lower.startsWith(".")) skipped += "${f.name}: not a game file Silo+ knows"
                return@forEach
            }
            if (state.value.any { it.system == system.id && File(it.path).name.equals(f.name, ignoreCase = true) } ||
                added.any { it.system == system.id && File(it.path).name.equals(f.name, ignoreCase = true) }
            ) {
                skipped += "${f.name}: already in your library"
                return@forEach
            }
            progress(f.name)
            val id = newId()
            val dest = uniqueFile(romsDir(context, system.id), f.name)
            val size = saveTo(f, dest)
            if (size == null) {
                skipped += "${f.name}: couldn't be copied"
                return@forEach
            }
            added += Game(id, system.id, cleanTitle(f.name), dest.absolutePath, size, System.currentTimeMillis())
        }
        if (added.isNotEmpty()) update(context) { it + added }
        ImportResult(added, skipped)
    }

    private fun zipNames(f: Incoming): List<String> = runCatching {
        f.open()?.use { ins ->
            ZipInputStream(ins).use { z ->
                // Only the first few names: a single-game zip says what it is
                // straight away, and reading on would download the whole file.
                val names = ArrayList<String>()
                while (true) {
                    val e = z.nextEntry ?: break
                    if (!e.isDirectory) names += e.name
                    val ext = e.name.substringAfterLast('.', "").lowercase()
                    if (GameSystems.all.any { it.id != "arcade" && ext in it.extensions } || names.size >= 6) break
                }
                names
            }
        }
    }.getOrNull().orEmpty()

    private fun saveTo(f: Incoming, dest: File): Long? = runCatching {
        val tmp = File(dest.parentFile, dest.name + ".part")
        f.open()?.use { input -> tmp.outputStream().use { input.copyTo(it, 256 * 1024) } } ?: return null
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        dest.length()
    }.getOrNull()

    private fun uniqueFile(dir: File, name: String): File {
        val safe = name.replace(Regex("""[\\/:*?"<>|]"""), "_")
        var f = File(dir, safe)
        var n = 2
        while (f.exists()) {
            f = File(dir, safe.substringBeforeLast('.') + " ($n)." + safe.substringAfterLast('.', "bin"))
            n++
        }
        return f
    }

    // ---------- BIOS ----------

    fun hasBios(context: Context, bios: Bios) = File(systemDir(context), bios.file).length() > 0

    /** Copies a picked file in as [bios] (keeps the name the emulator expects). */
    suspend fun importBios(context: Context, bios: Bios, from: Incoming): Boolean = withContext(Dispatchers.IO) {
        saveTo(from, File(systemDir(context), bios.file)) != null
    }

    // ---------- box art ----------

    /**
     * Fetches the game's box art from the libretro-thumbnails project, which
     * names art after the No-Intro/Redump title the ROM file usually has.
     */
    suspend fun fetchArt(context: Context, game: Game): String? = withContext(Dispatchers.IO) {
        if (game.art.isNotBlank() && File(game.art).exists()) return@withContext game.art
        val system = GameSystems.byId(game.system) ?: return@withContext null
        val repo = if (game.system == "gb" && game.path.lowercase().endsWith(".gb")) "Nintendo_-_Game_Boy" else system.thumbs
        // libretro-thumbnails replaces these characters with underscores.
        val name = game.title.replace(Regex("""[&*/:`<>?\\|"]"""), "_")
        val candidates = listOf(name, name.substringBefore(" (").trim()).distinct()
        for (n in candidates) {
            val url = "$THUMBS/$repo/master/Named_Boxarts/" + URLEncoder.encode(n, "UTF-8").replace("+", "%20") + ".png"
            val bmp = runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 20_000
                }
                try {
                    if (conn.responseCode != 200) null else conn.inputStream.use { BitmapFactory.decodeStream(it) }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull() ?: continue
            val out = File(artDir(context), "${game.id}.jpg")
            runCatching { out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) } }
            bmp.recycle()
            if (out.length() > 0) {
                update(context) { list -> list.map { if (it.id == game.id) it.copy(art = out.absolutePath) else it } }
                return@withContext out.absolutePath
            }
        }
        null
    }

    // ---------- saves ----------

    fun sramFile(context: Context, game: Game) = File(savesDir(context), "${game.id}.srm")
    fun stateFile(context: Context, game: Game, slot: Int) = File(statesDir(context), "${game.id}.state$slot")

    /** Slot 0 is the automatic save made when leaving a game ("Continue"). */
    const val AUTO_SLOT = 0
}
