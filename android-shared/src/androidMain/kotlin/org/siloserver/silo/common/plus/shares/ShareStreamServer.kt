package org.siloserver.silo.common.plus.shares

import android.content.Context
import org.siloserver.silo.common.games.RemoteFs
import org.siloserver.silo.common.games.RemoteLocation
import org.siloserver.silo.common.games.RemoteLocations
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Plays videos straight off network shares (SMB, FTP, SFTP, WebDAV), the way
 * Infuse does: a tiny web server on this device, reachable only from the
 * device itself (127.0.0.1) and only with a secret in the address, that hands
 * the player byte ranges read from the share. Seeking asks for a new range.
 *
 * Connections to a share are kept a minute after use, so seeking doesn't sign
 * in to the NAS again each time.
 */
object ShareStreamServer {

    @Volatile private var server: ServerSocket? = null
    private val secret: String by lazy {
        val b = ByteArray(16)
        SecureRandom().nextBytes(b)
        b.joinToString("") { "%02x".format(it) }
    }
    private val workers = Executors.newCachedThreadPool { r -> Thread(r, "silo-plus-share").apply { isDaemon = true } }
    private lateinit var app: Context

    private class Idle(val fs: RemoteFs, val since: Long)
    private val pool = ConcurrentHashMap<String, MutableList<Idle>>()

    /** The address the player streams [path] on [loc] from. [size] is the file's size in bytes. */
    fun url(context: Context, loc: RemoteLocation, path: String, size: Long): String {
        val port = start(context)
        val ext = path.substringAfterLast('.', "").lowercase().takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) } ?: "bin"
        return "http://127.0.0.1:$port/$secret/${enc(loc.id)}/$size/file.$ext?p=${enc(path)}"
    }

    @Synchronized
    private fun start(context: Context): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        app = context.applicationContext
        val s = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = s
        Thread({
            while (!s.isClosed) {
                val socket = runCatching { s.accept() }.getOrNull() ?: continue
                workers.execute { runCatching { handle(socket) }; runCatching { socket.close() } }
            }
        }, "silo-plus-share-accept").apply { isDaemon = true }.start()
        return s.localPort
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 120_000
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        val requestLine = readLine(input) ?: return
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        val target = parts[1]
        val pathPart = target.substringBefore('?')
        val query = target.substringAfter('?', "")
        val seg = pathPart.trim('/').split('/')
        if (seg.size < 4 || seg[0] != secret || (method != "GET" && method != "HEAD")) {
            status(out, 404, "Not found")
            return
        }
        val loc = RemoteLocations.all(app).firstOrNull { it.id == dec(seg[1]) } ?: run {
            status(out, 404, "Share not found")
            return
        }
        val size = seg[2].toLongOrNull() ?: -1L
        val path = query.split('&').firstOrNull { it.startsWith("p=") }?.let { dec(it.removePrefix("p=")) } ?: run {
            status(out, 400, "No path")
            return
        }

        // Range: bytes=a-b
        var start = 0L
        var end = if (size > 0) size - 1 else -1L
        var partial = false
        headers["range"]?.let { r ->
            Regex("""bytes=(\d*)-(\d*)""").find(r)?.let { m ->
                val a = m.groupValues[1]
                val b = m.groupValues[2]
                if (a.isNotEmpty()) {
                    start = a.toLong()
                    if (b.isNotEmpty()) end = minOf(b.toLong(), if (size > 0) size - 1 else Long.MAX_VALUE)
                } else if (b.isNotEmpty() && size > 0) {
                    start = (size - b.toLong()).coerceAtLeast(0)
                }
                partial = true
            }
        }
        if (size > 0 && start >= size) {
            val h = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(h.toByteArray())
            out.flush()
            return
        }
        val length = if (end >= 0) end - start + 1 else -1L
        val sb = StringBuilder()
        sb.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: ").append(mimeFor(path)).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (length >= 0) sb.append("Content-Length: ").append(length).append("\r\n")
        if (partial && size > 0) sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        if (method == "HEAD") {
            out.write(sb.toString().toByteArray())
            out.flush()
            return
        }

        val fs = borrow(loc)
        var ok = false
        try {
            val stream = try {
                fs.openAt(path, start)
            } catch (t: Throwable) {
                status(out, 502, "Couldn't open the file: ${t.message}")
                return
            }
            out.write(sb.toString().toByteArray())
            stream.use { copy(it, out, length) }
            out.flush()
            ok = true
        } catch (_: java.io.IOException) {
            // The player stopped reading (a seek, or playback ended): normal.
            ok = fs.reusable
        } finally {
            if (ok && fs.reusable) giveBack(loc.id, fs) else runCatching { fs.close() }
        }
    }

    private fun copy(input: InputStream, out: OutputStream, length: Long) {
        val buf = ByteArray(256 * 1024)
        var left = if (length >= 0) length else Long.MAX_VALUE
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) break
            out.write(buf, 0, n)
            left -= n
        }
    }

    // ---------- connections ----------

    private fun borrow(loc: RemoteLocation): RemoteFs {
        val now = System.currentTimeMillis()
        val list = pool[loc.id]
        if (list != null) {
            synchronized(list) {
                // Close connections idle too long; reuse the freshest.
                val stale = list.filter { now - it.since > IDLE_MS }
                stale.forEach { runCatching { it.fs.close() } }
                list.removeAll(stale)
                if (list.isNotEmpty()) return list.removeAt(list.size - 1).fs
            }
        }
        return loc.open()
    }

    private fun giveBack(id: String, fs: RemoteFs) {
        val list = pool.getOrPut(id) { ArrayList() }
        synchronized(list) {
            if (list.size >= 3) runCatching { fs.close() } else list += Idle(fs, System.currentTimeMillis())
        }
    }

    // ---------- helpers ----------

    private fun status(out: OutputStream, code: Int, msg: String) {
        val body = msg.toByteArray()
        out.write("HTTP/1.1 $code $msg\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(body)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) return null
            sb.append(c.toChar())
        }
    }

    fun mimeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "mkv" -> "video/x-matroska"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "webm" -> "video/webm"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "wmv" -> "video/x-ms-wmv"
        "flv" -> "video/x-flv"
        "mpg", "mpeg" -> "video/mpeg"
        "srt" -> "application/x-subrip"
        "ass", "ssa" -> "text/x-ssa"
        "vtt" -> "text/vtt"
        else -> "application/octet-stream"
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun dec(s: String) = URLDecoder.decode(s, "UTF-8")

    private const val IDLE_MS = 60_000L
}
