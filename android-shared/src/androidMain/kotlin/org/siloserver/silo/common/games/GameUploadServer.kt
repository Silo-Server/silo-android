package org.siloserver.silo.common.games

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Silo+ Games: a small web page on this device, so games can be sent to it
 * from a phone or computer on the same Wi-Fi (TVs rarely have a file
 * browser). Only works while the Add games screen is open, and only with
 * the code shown on screen.
 */
class GameUploadServer(
    private val context: Context,
    /** Called on a background thread with the files of one finished send. */
    private val onBatch: (List<File>) -> Unit,
    /** Called on a background thread as each file arrives. */
    private val onFile: (String) -> Unit,
) {
    val code: String = (1000 + Random.nextInt(9000)).toString()
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val inbox = File(context.cacheDir, "games_upload").apply { deleteRecursively(); mkdirs() }

    /** The address to type on the other device, or null when not on a network. */
    var url: String? = null
        private set

    fun start(): String? {
        val ip = localIp() ?: return null
        val s = listOf(8642, 8643, 8644, 0).firstNotNullOfOrNull { port -> runCatching { ServerSocket(port) }.getOrNull() } ?: return null
        server = s
        url = "http://$ip:${s.localPort}/$code"
        pool.execute {
            while (!s.isClosed) {
                val socket = runCatching { s.accept() }.getOrNull() ?: break
                pool.execute { runCatching { handle(socket) }; runCatching { socket.close() } }
            }
        }
        return url
    }

    fun stop() {
        runCatching { server?.close() }
        pool.shutdownNow()
        inbox.deleteRecursively()
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 60_000
        val input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
        val out = socket.getOutputStream()
        val requestLine = readLine(input) ?: return
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "").split('&').filter { it.contains('=') }
            .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

        // Every address carries the code from the screen.
        if (!path.startsWith("/$code")) {
            send(out, 403, "text/plain", "Use the address shown on your Silo+ screen.".toByteArray())
            return
        }
        val rest = path.removePrefix("/$code")
        when {
            method == "GET" && (rest == "" || rest == "/") -> send(out, 200, "text/html; charset=utf-8", page().toByteArray())
            method == "PUT" && rest == "/file" -> {
                val name = (query["name"] ?: "game").substringAfterLast('/').substringAfterLast('\\')
                    .replace(Regex("""[\\/:*?"<>|]"""), "_").take(200)
                val length = headers["content-length"]?.toLongOrNull() ?: -1L
                if (length <= 0 || length > 4L * 1024 * 1024 * 1024) {
                    send(out, 411, "text/plain", "Size missing or too big".toByteArray())
                    return
                }
                val dest = File(inbox, name)
                dest.outputStream().use { o -> copyExactly(input, o, length) }
                onFile(name)
                send(out, 200, "text/plain", "ok".toByteArray())
            }
            method == "POST" && rest == "/done" -> {
                val files = inbox.listFiles()?.toList().orEmpty()
                send(out, 200, "text/plain", "ok".toByteArray())
                if (files.isNotEmpty()) onBatch(files)
            }
            else -> send(out, 404, "text/plain", "Not found".toByteArray())
        }
    }

    /** Removes files after they've been imported. */
    fun clearInbox() {
        inbox.listFiles()?.forEach { it.delete() }
    }

    private fun copyExactly(input: InputStream, out: OutputStream, length: Long) {
        val buf = ByteArray(256 * 1024)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw java.io.EOFException("The upload stopped early")
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun send(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val status = when (code) { 200 -> "OK"; 403 -> "Forbidden"; 404 -> "Not Found"; 411 -> "Length Required"; else -> "Error" }
        out.write("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(body)
        out.flush()
    }

    private fun localIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    }.getOrNull()

    private fun page(): String = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Send games to Silo+</title>
<style>body{font:16px system-ui,sans-serif;background:#0b0a1e;color:#eeeaff;margin:0;padding:24px;max-width:640px}
h1{font-size:24px}.box{border:2px dashed #7c5cff;border-radius:16px;padding:28px;text-align:center;margin:18px 0}
button,label.btn{background:#7c5cff;color:#fff;border:0;border-radius:999px;padding:12px 22px;font-size:16px;font-weight:600;cursor:pointer;display:inline-block}
li{margin:6px 0}.ok{color:#5eead4}.bad{color:#ff8a9a}small{color:#a9a3cc}progress{width:100%;height:10px}</style></head><body>
<h1>🎮 Send games to Silo+</h1>
<p><small>Pick game files (and BIOS-free discs: the .cue with its .bin files). They're copied to the device showing this address and appear in its Games library.</small></p>
<div class="box" id="drop"><label class="btn">Choose files<input id="f" type="file" multiple hidden></label><p><small>or drop files here</small></p></div>
<progress id="p" value="0" max="1" hidden></progress><ul id="l"></ul>
<script>
var l=document.getElementById('l'),p=document.getElementById('p');
async function send(files){
  p.hidden=false;var total=0,done=0;for(var f of files)total+=f.size;p.max=total||1;
  for(var f of files){var li=document.createElement('li');li.textContent=f.name+' …';l.appendChild(li);
    try{await new Promise(function(ok,bad){var x=new XMLHttpRequest();x.open('PUT','file?name='+encodeURIComponent(f.name));
      x.upload.onprogress=function(e){p.value=done+e.loaded};x.onload=function(){x.status==200?ok():bad(x.responseText)};x.onerror=function(){bad('network')};x.send(f)});
      done+=f.size;li.textContent=f.name+' ✓';li.className='ok';}
    catch(e){li.textContent=f.name+' ✗ '+e;li.className='bad';}}
  await fetch('done',{method:'POST'});var li=document.createElement('li');li.textContent='Done. Check the Games library on your Silo+ screen.';li.className='ok';l.appendChild(li);
}
document.getElementById('f').onchange=function(e){send(Array.from(e.target.files))};
var d=document.getElementById('drop');d.ondragover=function(e){e.preventDefault()};d.ondrop=function(e){e.preventDefault();send(Array.from(e.dataTransfer.files))};
</script></body></html>"""
}
