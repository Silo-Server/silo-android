package org.siloserver.silo.common.plus

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.emby.EmbyClient
import org.siloserver.silo.common.games.RemoteLocation
import org.siloserver.silo.common.games.RemoteLocations
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Silo+ Set up a TV: copies a phone's Silo+ settings to a TV on the same
 * Wi-Fi. The TV shows a 6-digit code; the phone sends everything encrypted
 * with a key only the two of them can work out (an ECDH key exchange, tied to
 * the code so nobody else on the network can take the TV's place).
 *
 * What travels: theme, font, logo, custom CSS, Emby/Jellyfin/Plex sign-ins,
 * recent searches and games network locations. TV-only settings (screen fit,
 * menu layout) and game files stay where they are.
 */
object SiloPlusTransfer {

    const val SERVICE_TYPE = "_siloplus._tcp."
    private const val THEME_PREFS = "silo_plus_theme"
    private val random = SecureRandom()

    // ---------- what is copied ----------

    data class Summary(val lines: List<String>)

    /** Everything to send, as JSON. */
    fun export(context: Context): JSONObject {
        val sp = context.applicationContext.getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE)
        val o = JSONObject().put("v", 1)
        o.put("look", JSONObject()
            .put("theme", sp.getString("theme", null) ?: JSONObject.NULL)
            .put("css", sp.getString("css", null) ?: JSONObject.NULL)
            .put("font", sp.getString("font", null) ?: JSONObject.NULL)
            .put("logo", sp.getString("logo", null) ?: JSONObject.NULL)
            .put("seasonal", sp.getString("seasonal", null) ?: JSONObject.NULL))
        SiloPlusLogo.customBytes(context)?.let { o.put("logoPng", Base64.encodeToString(it, Base64.NO_WRAP)) }
        val servers = JSONArray()
        EmbyClient.accounts(context).forEach { a ->
            servers.put(JSONObject().put("kind", a.kind).put("api", a.api).put("serverName", a.serverName).put("serverId", a.serverId)
                .put("userId", a.userId).put("userName", a.userName).put("token", a.token).put("typed", EmbyClient.lastAddress(context, a.kind)))
        }
        o.put("servers", servers)
        SiloPlusSearchHistory.ensureLoaded(context)
        o.put("search", JSONArray(SiloPlusSearchHistory.items.toList()))
        val games = JSONArray()
        RemoteLocations.all(context).forEach { l ->
            games.put(JSONObject().put("id", l.id).put("type", l.type).put("name", l.name).put("host", l.host).put("port", l.port)
                .put("path", l.path).put("user", l.user).put("password", l.password).put("domain", l.domain))
        }
        o.put("games", games)
        org.siloserver.silo.common.vpn.SiloVpn.export(context)?.let { o.put("vpn", it) }
        return o
    }

    /** What [bundle] holds, in words, for both screens. */
    fun summary(bundle: JSONObject): Summary {
        val lines = ArrayList<String>()
        val look = bundle.optJSONObject("look")
        val theme = look?.optString("theme")?.takeIf { it.isNotBlank() && it != "null" }
        val themeName = SiloPlusThemes.all.firstOrNull { it.id == theme }?.name ?: "Silo"
        lines += "Theme: $themeName" + (if (!look?.optString("css").isNullOrBlank() && look?.optString("css") != "null") ", with your custom CSS" else "")
        val logo = look?.optString("logo")?.takeIf { it.isNotBlank() && it != "null" } ?: SiloPlusLogo.SILO
        lines += "Logo: " + SiloPlusLogo.name(logo)
        val servers = bundle.optJSONArray("servers") ?: JSONArray()
        if (servers.length() > 0) {
            lines += "Sign-ins: " + (0 until servers.length()).joinToString(", ") {
                val s = servers.optJSONObject(it)
                EmbyClient.label(s.optString("kind")) + " (" + s.optString("serverName") + ")"
            }
        }
        val search = bundle.optJSONArray("search")?.length() ?: 0
        if (search > 0) lines += "$search recent search" + if (search == 1) "" else "es"
        val games = bundle.optJSONArray("games")?.length() ?: 0
        if (games > 0) lines += "$games games network location" + if (games == 1) "" else "s"
        org.siloserver.silo.common.vpn.SiloVpn.summary(bundle.optJSONObject("vpn"))?.let { lines += it }
        return Summary(lines)
    }

    /** Applies a bundle from a phone to this device. */
    fun importBundle(context: Context, bundle: JSONObject) {
        val look = bundle.optJSONObject("look")
        if (look != null) {
            val e = context.applicationContext.getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE).edit()
            for (k in listOf("theme", "css", "font", "seasonal")) {
                val v = look.optString(k)
                if (look.isNull(k)) e.remove(k) else e.putString(k, v)
            }
            e.apply()
        }
        val png = bundle.optString("logoPng").takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.NO_WRAP) }
        val logo = look?.takeIf { !it.isNull("logo") }?.optString("logo") ?: SiloPlusLogo.SILO
        SiloPlusLogo.importFrom(context, png, if (logo == SiloPlusLogo.CUSTOM && png == null) SiloPlusLogo.SILO else logo)
        val servers = bundle.optJSONArray("servers") ?: JSONArray()
        for (i in 0 until servers.length()) {
            val s = servers.optJSONObject(i) ?: continue
            val kind = s.optString("kind").takeIf { it in EmbyClient.KINDS } ?: continue
            EmbyClient.save(
                context,
                EmbyClient.Account(s.optString("api"), s.optString("serverName"), s.optString("serverId"), s.optString("userId"), s.optString("userName"), s.optString("token"), kind),
                s.optString("typed"),
            )
        }
        val search = bundle.optJSONArray("search")
        if (search != null) SiloPlusSearchHistory.importFrom(context, (0 until search.length()).map { search.optString(it) }.filter { it.isNotBlank() })
        val games = bundle.optJSONArray("games") ?: JSONArray()
        for (i in 0 until games.length()) {
            val g = games.optJSONObject(i) ?: continue
            RemoteLocations.save(
                context,
                RemoteLocation(g.optString("id"), g.optString("type"), g.optString("name"), g.optString("host"), g.optInt("port"),
                    g.optString("path"), g.optString("user"), g.optString("password"), g.optString("domain")),
            )
        }
        org.siloserver.silo.common.vpn.SiloVpn.importFrom(context, bundle.optJSONObject("vpn"))
        SiloPlusThemes.reload(context)
        SiloPlusSeasons.reload(context)
    }

    // ---------- crypto ----------

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun publicKey(b64: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(b64, Base64.NO_WRAP)))

    /** The shared key: ECDH, mixed with the code and both public keys. */
    private fun sessionKey(mine: KeyPair, theirs: PublicKey, code: String, tvPub: ByteArray, phonePub: ByteArray): SecretKeySpec {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(mine.private)
        ka.doPhase(theirs, true)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ka.generateSecret())
        md.update("silo+ setup v1".toByteArray())
        md.update(code.toByteArray())
        md.update(tvPub)
        md.update(phonePub)
        return SecretKeySpec(md.digest(), "AES")
    }

    // ---------- the TV: receiving ----------

    /**
     * The TV's side: listens on the Wi-Fi, announces itself so phones can
     * find it, and takes one setup. [onDone] runs on a background thread with
     * what was copied; [onWrongCode] after a send with the wrong code.
     */
    class Receiver(
        private val context: Context,
        private val name: String,
        private val onDone: (Summary) -> Unit,
        private val onWrongCode: () -> Unit,
        private val onNewCode: (String) -> Unit,
    ) {
        @Volatile var code: String = newCode()
            private set
        private var keys = keyPair()
        private var fails = 0
        private var server: ServerSocket? = null
        private val pool = Executors.newCachedThreadPool()
        private var nsd: NsdManager? = null
        private var registration: NsdManager.RegistrationListener? = null

        /** "192.168.1.50:48710", or null without a network. */
        var address: String? = null
            private set

        private fun newCode() = (0 until 6).joinToString("") { random.nextInt(10).toString() }

        fun start(): String? {
            val ip = localIp() ?: return null
            val s = listOf(48710, 48711, 48712, 0).firstNotNullOfOrNull { runCatching { ServerSocket(it) }.getOrNull() } ?: return null
            server = s
            address = "$ip:${s.localPort}"
            pool.execute {
                while (!s.isClosed) {
                    val socket = runCatching { s.accept() }.getOrNull() ?: break
                    pool.execute { runCatching { handle(socket) }; runCatching { socket.close() } }
                }
            }
            runCatching {
                val m = context.getSystemService(Context.NSD_SERVICE) as NsdManager
                val info = NsdServiceInfo().apply {
                    serviceName = name
                    serviceType = SERVICE_TYPE
                    port = s.localPort
                }
                val l = object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(info: NsdServiceInfo) = Unit
                    override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) = Unit
                    override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
                    override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
                }
                m.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
                nsd = m
                registration = l
            }
            return address
        }

        fun stop() {
            runCatching { registration?.let { nsd?.unregisterService(it) } }
            runCatching { server?.close() }
            pool.shutdownNow()
        }

        private fun handle(socket: Socket) {
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()
            val requestLine = readLine(input) ?: return
            var length = 0
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                if (line.lowercase().startsWith("content-length:")) length = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            when {
                parts[0] == "GET" && parts[1] == "/hello" -> {
                    val pub = Base64.encodeToString(keys.public.encoded, Base64.NO_WRAP)
                    send(out, 200, JSONObject().put("v", 1).put("name", name).put("pub", pub))
                }
                parts[0] == "POST" && parts[1] == "/setup" -> {
                    if (length <= 0 || length > 32 * 1024 * 1024) return send(out, 413, JSONObject().put("error", "Too big"))
                    val body = JSONObject(String(readExactly(input, length)))
                    val phonePub = Base64.decode(body.optString("pub"), Base64.NO_WRAP)
                    val bundle = try {
                        val key = sessionKey(keys, publicKey(body.optString("pub")), code, keys.public.encoded, phonePub)
                        val c = Cipher.getInstance("AES/GCM/NoPadding")
                        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(body.optString("iv"), Base64.NO_WRAP)))
                        JSONObject(String(c.doFinal(Base64.decode(body.optString("data"), Base64.NO_WRAP))))
                    } catch (t: Throwable) {
                        fails++
                        // A few wrong tries and the code changes, so it can't be guessed.
                        if (fails >= 3) {
                            fails = 0
                            code = newCode()
                            keys = keyPair()
                            onNewCode(code)
                        }
                        onWrongCode()
                        return send(out, 403, JSONObject().put("error", "Wrong code. Check the code on the TV and try again."))
                    }
                    importBundle(context, bundle)
                    val summary = summary(bundle)
                    send(out, 200, JSONObject().put("ok", true).put("summary", JSONArray(summary.lines)))
                    // Used once: a new code for any further setup.
                    code = newCode()
                    keys = keyPair()
                    onNewCode(code)
                    onDone(summary)
                }
                else -> send(out, 404, JSONObject().put("error", "Not found"))
            }
        }
    }

    // ---------- the phone: sending ----------

    /** Sends this phone's settings to the TV at [address] ("ip:port"); returns what was copied. */
    suspend fun send(context: Context, address: String, code: String): List<String> = withContext(Dispatchers.IO) {
        val base = "http://" + address.trim().removePrefix("http://").trimEnd('/')
        val hello = call("GET", "$base/hello", null)
        val tvPubB64 = hello.optString("pub").takeIf { it.isNotEmpty() } ?: throw IOException("That isn't a Silo+ TV waiting for setup")
        val mine = keyPair()
        val tvPub = Base64.decode(tvPubB64, Base64.NO_WRAP)
        val key = sessionKey(mine, publicKey(tvPubB64), code.trim(), tvPub, mine.public.encoded)
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val data = c.doFinal(export(context).toString().toByteArray())
        val r = call("POST", "$base/setup", JSONObject()
            .put("pub", Base64.encodeToString(mine.public.encoded, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(data, Base64.NO_WRAP)).toString())
        val lines = r.optJSONArray("summary") ?: JSONArray()
        (0 until lines.length()).map { lines.optString(it) }
    }

    private fun call(method: String, url: String, body: String?): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 8000
            c.readTimeout = 30_000
            if (body != null) {
                val bytes = body.toByteArray()
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val o = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (code !in 200..299) throw IOException(o.optString("error").ifBlank { "The TV answered HTTP $code" })
            return o
        } finally {
            c.disconnect()
        }
    }

    // ---------- finding TVs ----------

    /** A TV waiting for setup, found on the Wi-Fi. */
    data class FoundTv(val name: String, val address: String)

    /** Looks for TVs; [onFound] runs on a background thread for each. Returns a stop function. */
    fun discover(context: Context, onFound: (FoundTv) -> Unit): () -> Unit {
        val m = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return {}
        val resolving = Executors.newSingleThreadExecutor()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                // One resolve at a time: older Android refuses overlapping ones.
                resolving.execute {
                    val done = java.util.concurrent.CountDownLatch(1)
                    @Suppress("DEPRECATION")
                    runCatching {
                        m.resolveService(info, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = done.countDown()
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = info.host?.hostAddress
                                if (host != null && !host.contains(':')) onFound(FoundTv(info.serviceName, "$host:${info.port}"))
                                done.countDown()
                            }
                        })
                    }.onFailure { done.countDown() }
                    done.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }
        runCatching { m.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
        return {
            runCatching { m.stopServiceDiscovery(l) }
            resolving.shutdownNow()
        }
    }

    // ---------- small HTTP helpers ----------

    private fun localIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    }.getOrNull()

    private fun readLine(input: InputStream): String? {
        val sb = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.size() == 0) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.size() > 8192) return null
            sb.write(b)
        }
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw IOException("Connection closed")
            off += r
        }
        return buf
    }

    private fun send(out: OutputStream, status: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray()
        val reason = when (status) { 200 -> "OK"; 403 -> "Forbidden"; 404 -> "Not Found"; else -> "Error" }
        out.write("HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(bytes)
        out.flush()
    }
}
