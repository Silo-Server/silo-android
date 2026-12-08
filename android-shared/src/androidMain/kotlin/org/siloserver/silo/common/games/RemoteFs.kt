package org.siloserver.silo.common.games

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.BufferedReader
import java.io.Closeable
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.KeyStore
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Silo+ Games network locations: Windows/NAS shares (SMB), FTP, SFTP and
 * WebDAV (Nextcloud, ownCloud). Saved with the password encrypted by the
 * device's keystore; browsed and copied from in [RemoteBrowserActivity].
 */
data class RemoteLocation(
    val id: String,
    val type: String, // smb, ftp, sftp, webdav
    val name: String,
    /** Host name or IP, or for WebDAV the full https:// address. */
    val host: String,
    val port: Int,
    /** SMB: share name then folder ("Games/ROMs"). Others: starting folder. */
    val path: String,
    val user: String,
    val password: String,
    val domain: String = "",
) {
    val typeLabel get() = when (type) { "smb" -> "Windows / NAS share"; "ftp" -> "FTP"; "sftp" -> "SFTP"; else -> "WebDAV" }

    fun open(): RemoteFs = when (type) {
        "smb" -> SmbFs(this)
        "ftp" -> FtpFs(this)
        "sftp" -> SftpFs(this)
        else -> WebDavFs(this)
    }

    companion object {
        fun defaultPort(type: String) = when (type) { "smb" -> 445; "ftp" -> 21; "sftp" -> 22; else -> 443 }
    }
}

data class RemoteEntry(val name: String, val path: String, val isDir: Boolean, val size: Long)

/** One open connection to a location. Not thread-safe: use from one thread at a time. */
interface RemoteFs : Closeable {
    /** The folder to start in. */
    val start: String
    fun list(path: String): List<RemoteEntry>
    fun open(path: String): InputStream

    /**
     * Reads from [offset] on, for streaming video with seeking (Silo+ network
     * shares). Each type overrides this with a real seek; this fallback skips.
     */
    fun openAt(path: String, offset: Long): InputStream {
        val s = open(path)
        var left = offset
        while (left > 0) {
            val n = s.skip(left)
            if (n <= 0) {
                if (s.read() < 0) break
                left--
            } else {
                left -= n
            }
        }
        return s
    }

    /** Whether one connection can serve another request after a read was stopped part way. */
    val reusable: Boolean get() = true
}

fun parentOf(path: String): String {
    val p = path.trimEnd('/')
    val i = p.lastIndexOf('/')
    return if (i <= 0) "/" else p.substring(0, i)
}

fun childOf(path: String, name: String) = (if (path.endsWith("/")) path else "$path/") + name

// ---------- saved locations ----------

object RemoteLocations {
    private const val PREFS = "silo_plus_game_sources"
    private const val KEY_ALIAS = "silo_plus_game_sources"

    fun all(context: Context): List<RemoteLocation> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("list", "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                RemoteLocation(
                    o.optString("id"), o.optString("type"), o.optString("name"), o.optString("host"), o.optInt("port"),
                    o.optString("path"), o.optString("user"), decrypt(o.optString("password")), o.optString("domain"),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, loc: RemoteLocation) = write(context, all(context).filterNot { it.id == loc.id } + loc)
    fun delete(context: Context, id: String) = write(context, all(context).filterNot { it.id == id })

    private fun write(context: Context, list: List<RemoteLocation>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject().put("id", it.id).put("type", it.type).put("name", it.name).put("host", it.host).put("port", it.port)
                    .put("path", it.path).put("user", it.user).put("password", encrypt(it.password)).put("domain", it.domain),
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("list", arr.toString()).apply()
    }

    /** A key kept in the Android keystore, so the saved passwords can't be read off the device. */
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(plain.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        return runCatching {
            val all = Base64.decode(stored, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all.copyOfRange(0, 12)))
            String(c.doFinal(all.copyOfRange(12, all.size)))
        }.getOrDefault("")
    }
}

// ---------- Windows / NAS shares ----------

class SmbFs(private val loc: RemoteLocation) : RemoteFs {
    private val client = SMBClient(SmbConfig.builder().withTimeout(30, TimeUnit.SECONDS).withSoTimeout(60, TimeUnit.SECONDS).withDfsEnabled(false).build())
    private val connection: Connection
    private val session: Session
    private val share: DiskShare
    private val shareName: String
    override val start: String

    init {
        val parts = loc.path.replace('\\', '/').trim('/').split('/').filter { it.isNotBlank() }
        require(parts.isNotEmpty()) { "Add the share name in the folder box, e.g. Games or Games/ROMs" }
        shareName = parts.first()
        start = "/" + parts.drop(1).joinToString("/")
        connection = client.connect(loc.host, if (loc.port > 0) loc.port else 445)
        val auth = if (loc.user.isBlank()) AuthenticationContext.guest()
        else AuthenticationContext(loc.user, loc.password.toCharArray(), loc.domain.ifBlank { null })
        session = connection.authenticate(auth)
        share = session.connectShare(shareName) as? DiskShare ?: throw IllegalStateException("$shareName isn't a folder share")
    }

    private fun smbPath(path: String) = path.trim('/').replace('/', '\\')

    override fun list(path: String): List<RemoteEntry> =
        share.list(smbPath(path)).filter { it.fileName != "." && it.fileName != ".." }.map {
            val dir = it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
            RemoteEntry(it.fileName, childOf(path, it.fileName), dir, it.endOfFile)
        }

    override fun open(path: String): InputStream {
        val f = share.openFile(
            smbPath(path), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null,
        )
        return object : FilterInputStream(f.inputStream) {
            override fun close() {
                runCatching { super.close() }
                runCatching { f.close() }
            }
        }
    }

    override fun openAt(path: String, offset: Long): InputStream {
        val f = share.openFile(
            smbPath(path), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null,
        )
        return object : InputStream() {
            private var pos = offset
            private val one = ByteArray(1)
            override fun read(): Int = if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                // One SMB read can't be larger than the size the server agreed to (often 64 KB on older NAS boxes).
                val n = f.read(b, pos, off, minOf(len, connection.negotiatedProtocol.maxReadSize.coerceIn(64 * 1024, 1 shl 20)))
                if (n <= 0) return -1
                pos += n
                return n
            }
            override fun close() {
                runCatching { f.close() }
            }
        }
    }

    override fun close() {
        runCatching { share.close() }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
    }
}

// ---------- SFTP ----------

class SftpFs(loc: RemoteLocation) : RemoteFs {
    private val session = JSch().getSession(loc.user, loc.host, if (loc.port > 0) loc.port else 22)
    private val channel: ChannelSftp
    override val start: String

    init {
        session.setPassword(loc.password)
        // Trust the server the first time, like most file managers do.
        session.setConfig("StrictHostKeyChecking", "no")
        session.connect(20_000)
        channel = session.openChannel("sftp") as ChannelSftp
        channel.connect(20_000)
        start = loc.path.ifBlank { runCatching { channel.pwd() }.getOrDefault("/") }
    }

    override fun list(path: String): List<RemoteEntry> =
        channel.ls(path).mapNotNull { e ->
            val n = e.filename
            if (n == "." || n == "..") null else RemoteEntry(n, childOf(path, n), e.attrs.isDir, e.attrs.size)
        }

    override fun open(path: String): InputStream = channel.get(path)

    override fun openAt(path: String, offset: Long): InputStream = channel.get(path, null as com.jcraft.jsch.SftpProgressMonitor?, offset)

    override fun close() {
        runCatching { channel.disconnect() }
        runCatching { session.disconnect() }
    }
}

// ---------- FTP (passive mode) ----------

class FtpFs(private val loc: RemoteLocation) : RemoteFs {
    private val control = Socket()
    private val reader: BufferedReader
    private val writer: OutputStreamWriter
    override val start: String

    init {
        control.connect(InetSocketAddress(loc.host, if (loc.port > 0) loc.port else 21), 20_000)
        control.soTimeout = 60_000
        reader = BufferedReader(InputStreamReader(control.getInputStream(), Charsets.UTF_8))
        writer = OutputStreamWriter(control.getOutputStream(), Charsets.UTF_8)
        expect(reply(), 220)
        val user = loc.user.ifBlank { "anonymous" }
        val r = command("USER $user")
        if (r.first == 331) expect(command("PASS ${loc.password.ifBlank { "silo@" }}"), 230)
        else expect(r, 230)
        runCatching { command("OPTS UTF8 ON") }
        expect(command("TYPE I"), 200)
        start = loc.path.ifBlank { pwd() }
    }

    private fun pwd(): String {
        val r = command("PWD")
        return Regex("\"(.*)\"").find(r.second)?.groupValues?.get(1) ?: "/"
    }

    /** One reply: the code and the text (multi-line replies joined). */
    private fun reply(): Pair<Int, String> {
        var line = reader.readLine() ?: throw java.io.IOException("The FTP server closed the connection")
        val code = line.take(3).toIntOrNull() ?: 0
        val sb = StringBuilder(line)
        if (line.length > 3 && line[3] == '-') {
            while (true) {
                line = reader.readLine() ?: break
                sb.append('\n').append(line)
                if (line.startsWith("$code ")) break
            }
        }
        return code to sb.toString()
    }

    private fun command(cmd: String): Pair<Int, String> {
        writer.write(cmd + "\r\n")
        writer.flush()
        return reply()
    }

    private fun expect(r: Pair<Int, String>, vararg codes: Int) {
        if (r.first !in codes) {
            val msg = r.second.lines().last().drop(4)
            throw java.io.IOException(if (r.first == 530) "Wrong username or password" else "FTP: $msg")
        }
    }

    private fun passive(): Socket {
        val r = command("PASV")
        expect(r, 227)
        val n = Regex("""(\d+),(\d+),(\d+),(\d+),(\d+),(\d+)""").find(r.second)?.groupValues?.drop(1)?.map { it.toInt() }
            ?: throw java.io.IOException("FTP: couldn't open a data connection")
        // Many servers report a private address; the control connection's host always works.
        val port = n[4] * 256 + n[5]
        return Socket().apply {
            connect(InetSocketAddress(loc.host, port), 20_000)
            soTimeout = 60_000
        }
    }

    override fun list(path: String): List<RemoteEntry> {
        // MLSD gives clean facts; old servers only have LIST.
        val data = passive()
        val r = command("MLSD $path")
        val lines = if (r.first in setOf(150, 125)) {
            data.getInputStream().bufferedReader().readLines().also { data.close(); expect(reply(), 226, 250) }
        } else {
            data.close()
            val d2 = passive()
            expect(command("LIST $path"), 150, 125)
            d2.getInputStream().bufferedReader().readLines().also { d2.close(); expect(reply(), 226, 250) }.map { "LIST:$it" }
        }
        return lines.mapNotNull { line ->
            if (line.startsWith("LIST:")) {
                val l = line.removePrefix("LIST:")
                val m = Regex("""^([d\-l])\S*\s+\S+\s+\S+\s+\S+\s+(\d+)\s+\S+\s+\S+\s+\S+\s+(.+)$""").find(l) ?: return@mapNotNull null
                val name = m.groupValues[3].substringBefore(" -> ")
                if (name == "." || name == "..") null else RemoteEntry(name, childOf(path, name), m.groupValues[1] == "d", m.groupValues[2].toLongOrNull() ?: 0)
            } else {
                val facts = line.substringBefore(' ').split(';').filter { it.contains('=') }
                    .associate { it.substringBefore('=').lowercase() to it.substringAfter('=') }
                val name = line.substringAfter(' ')
                val type = facts["type"]?.lowercase() ?: return@mapNotNull null
                if (type == "cdir" || type == "pdir" || name == "." || name == "..") null
                else RemoteEntry(name, childOf(path, name), type == "dir", facts["size"]?.toLongOrNull() ?: 0)
            }
        }
    }

    override fun open(path: String): InputStream = openAt(path, 0L)

    /** FTP can't take another command until a stopped download is cleared, so each stream gets its own connection. */
    override val reusable: Boolean get() = false

    override fun openAt(path: String, offset: Long): InputStream {
        val data = passive()
        if (offset > 0) expect(command("REST $offset"), 350)
        expect(command("RETR $path"), 150, 125)
        return object : FilterInputStream(data.getInputStream()) {
            override fun close() {
                runCatching { super.close() }
                runCatching { data.close() }
                runCatching { reply() }
            }
        }
    }

    override fun close() {
        runCatching { command("QUIT") }
        runCatching { control.close() }
    }
}

// ---------- WebDAV (Nextcloud, ownCloud, others) ----------

class WebDavFs(private val loc: RemoteLocation) : RemoteFs {
    private val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val base: URI
    override val start: String

    init {
        var h = loc.host.trim()
        if (!h.startsWith("http://") && !h.startsWith("https://")) h = "https://$h"
        base = URI(h.trimEnd('/') + "/")
        start = "/" + loc.path.trim('/')
    }

    private fun url(path: String): String {
        val segs = path.trim('/').split('/').filter { it.isNotEmpty() }.joinToString("/") { Uri.encode(it) }
        return base.resolve(segs).toString()
    }

    private fun auth(b: Request.Builder) = b.apply { if (loc.user.isNotBlank()) header("Authorization", Credentials.basic(loc.user, loc.password)) }

    override fun list(path: String): List<RemoteEntry> {
        val body = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/></d:prop></d:propfind>"""
        val req = auth(Request.Builder().url(url(path).trimEnd('/') + "/").method("PROPFIND", body.toRequestBody(null)).header("Depth", "1")).build()
        client.newCall(req).execute().use { res ->
            if (res.code == 401) throw java.io.IOException("Wrong username or password")
            if (!res.isSuccessful) throw java.io.IOException("WebDAV answered ${res.code}")
            val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(res.body!!.byteStream())
            val responses = doc.getElementsByTagNameNS("DAV:", "response")
            val self = URI(url(path).trimEnd('/') + "/").path.trimEnd('/')
            val out = ArrayList<RemoteEntry>()
            for (i in 0 until responses.length) {
                val r = responses.item(i) as Element
                val href = r.getElementsByTagNameNS("DAV:", "href").item(0)?.textContent ?: continue
                val hrefPath = runCatching { URI(href).path }.getOrDefault(URLDecoder.decode(href, "UTF-8")).trimEnd('/')
                if (hrefPath == self || hrefPath.isEmpty()) continue
                val name = hrefPath.substringAfterLast('/')
                val dir = r.getElementsByTagNameNS("DAV:", "collection").length > 0
                val size = r.getElementsByTagNameNS("DAV:", "getcontentlength").item(0)?.textContent?.toLongOrNull() ?: 0
                out += RemoteEntry(name, childOf(path, name), dir, size)
            }
            return out
        }
    }

    override fun open(path: String): InputStream = openAt(path, 0L)

    override fun openAt(path: String, offset: Long): InputStream {
        val b = auth(Request.Builder().url(url(path)))
        if (offset > 0) b.header("Range", "bytes=$offset-")
        val res = client.newCall(b.build()).execute()
        if (!res.isSuccessful) {
            res.close()
            throw java.io.IOException("WebDAV answered ${res.code}")
        }
        val stream = res.body!!.byteStream()
        // A server that ignores Range sends the whole file: skip to the offset here.
        if (offset > 0 && res.code == 200) {
            var left = offset
            while (left > 0) {
                val n = stream.skip(left)
                if (n <= 0) break
                left -= n
            }
        }
        return object : FilterInputStream(stream) {
            override fun close() {
                runCatching { super.close() }
                res.close()
            }
        }
    }

    override fun close() = Unit

    private object Uri {
        fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
