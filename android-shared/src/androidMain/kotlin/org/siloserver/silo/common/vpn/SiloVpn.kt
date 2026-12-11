package org.siloserver.silo.common.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.emby.EmbyClient

/**
 * Silo+ VPN (phone and TV): your VPN servers as WireGuard (.conf) and OpenVPN
 * (.ovpn) files, plus your VPN username and password.
 *
 * - WireGuard runs inside Silo+, on WireGuard's own Android library.
 * - OpenVPN runs in the free OpenVPN for Android app ([OpenVpnRemote]); Silo+
 *   fills the username and password into the file before handing it over.
 *
 * Files and the password are kept encrypted with this device's keystore key.
 */
object SiloVpn {
    const val WIREGUARD = "wireguard"
    const val OPENVPN = "openvpn"

    enum class Phase { OFF, CONNECTING, CONNECTED, DISCONNECTING }

    data class Profile(val id: String, val name: String, val type: String, val added: Long)

    /** Bumped on every change, so Compose rows (Settings, sign-in) re-read. */
    val changes = androidx.compose.runtime.mutableIntStateOf(0)

    @Volatile var phase: Phase = Phase.OFF
        private set

    /** The server that's connected or connecting. */
    @Volatile var activeId: String? = null
        private set

    /** The last thing worth telling the user: an error, or what OpenVPN is doing. */
    @Volatile var message: String? = null
        private set

    /** elapsedRealtime when the connection came up, or 0. */
    @Volatile var connectedAt: Long = 0
        private set

    private const val PREFS = "silo_plus_vpn"
    private const val TUNNEL_NAME = "siloplus"
    private const val MAX_FILE = 512 * 1024
    private val main = Handler(Looper.getMainLooper())

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun changed() {
        main.post { changes.intValue++ }
    }

    private fun set(phase: Phase, message: String? = this.message) {
        if (phase == Phase.CONNECTED && this.phase != Phase.CONNECTED) connectedAt = SystemClock.elapsedRealtime()
        if (phase != Phase.CONNECTED) connectedAt = 0
        if (phase == Phase.OFF) activeId = null
        this.phase = phase
        this.message = message
        changed()
    }

    // ---------- VPN account ----------

    fun userName(context: Context): String? = prefs(context).getString("user", null)?.takeIf { it.isNotBlank() }

    fun credentials(context: Context): Pair<String, String>? {
        val user = userName(context) ?: return null
        val pass = EmbyClient.unseal(prefs(context).getString("pass", "").orEmpty())
        return if (pass.isEmpty()) null else user to pass
    }

    fun signIn(context: Context, user: String, password: String) {
        val sealed = EmbyClient.seal(password)
        require(user.isNotBlank()) { "Type your VPN username." }
        require(password.isNotEmpty()) { "Type your VPN password." }
        check(sealed.isNotEmpty()) { "Couldn't save the password on this device." }
        prefs(context).edit().putString("user", user.trim()).putString("pass", sealed).apply()
        changed()
    }

    fun signOut(context: Context) {
        prefs(context).edit().remove("user").remove("pass").apply()
        changed()
    }

    // ---------- servers ----------

    fun profiles(context: Context): List<Profile> {
        val arr = runCatching { JSONArray(prefs(context).getString("profiles", "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Profile(o.optString("id"), o.optString("name"), o.optString("type"), o.optLong("added"))
        }.filter { it.id.isNotEmpty() && it.type in listOf(WIREGUARD, OPENVPN) }
    }

    fun profile(context: Context, id: String?): Profile? = id?.let { i -> profiles(context).firstOrNull { it.id == i } }

    /** The server connected last, offered by the Connect button. */
    fun lastProfile(context: Context): Profile? = profile(context, prefs(context).getString("last", null)) ?: profiles(context).firstOrNull()

    private fun saveList(context: Context, list: List<Profile>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("type", it.type).put("added", it.added)) }
        prefs(context).edit().putString("profiles", arr.toString()).apply()
        changed()
    }

    private fun file(context: Context, id: String) = File(File(context.applicationContext.filesDir, "vpn").apply { mkdirs() }, "$id.cfg")

    fun configText(context: Context, profile: Profile): String {
        val f = file(context, profile.id)
        val text = if (f.exists()) EmbyClient.unseal(f.readText()) else ""
        if (text.isEmpty()) error("${profile.name}'s file is missing on this device. Remove it and add it again.")
        return text
    }

    /** WireGuard or OpenVPN, from the file's contents; null if it's neither. */
    fun detectType(text: String): String? = when {
        Regex("^\\s*\\[Interface]", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)).containsMatchIn(text) &&
            Regex("^\\s*\\[Peer]", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)).containsMatchIn(text) -> WIREGUARD
        Regex("^\\s*(remote|client|dev\\s+tun|<ca>)", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)).containsMatchIn(text) -> OPENVPN
        else -> null
    }

    /** Saves one server file; throws with a reason to show when it isn't a usable config. */
    fun add(context: Context, name: String, text: String): Profile {
        val clean = text.replace("\r\n", "\n").trim() + "\n"
        val type = detectType(clean) ?: error("\"$name\" isn't a WireGuard (.conf) or OpenVPN (.ovpn) file.")
        if (type == WIREGUARD) {
            try {
                Config.parse(BufferedReader(StringReader(clean)))
            } catch (e: BadConfigException) {
                error("\"$name\" isn't a valid WireGuard file (${e.reason.name.lowercase().replace('_', ' ')} in ${e.location.name.lowercase()}).")
            }
        }
        val sealed = EmbyClient.seal(clean)
        check(sealed.isNotEmpty()) { "Couldn't save \"$name\" on this device." }
        val p = Profile(UUID.randomUUID().toString(), name.ifBlank { "Server" }.take(60), type, System.currentTimeMillis())
        file(context, p.id).writeText(sealed)
        saveList(context, profiles(context) + p)
        return p
    }

    fun rename(context: Context, id: String, name: String) {
        if (name.isBlank()) return
        saveList(context, profiles(context).map { if (it.id == id) it.copy(name = name.trim().take(60)) else it })
    }

    fun remove(context: Context, id: String) {
        file(context, id).delete()
        saveList(context, profiles(context).filterNot { it.id == id })
    }

    /**
     * Adds every server in [bytes]: one .conf/.ovpn file, or a .zip of them
     * (how many VPN shops hand out their server list). Returns what was added
     * and why anything was skipped.
     */
    fun addAll(context: Context, fileName: String, bytes: ByteArray): Pair<List<Profile>, List<String>> {
        val added = ArrayList<Profile>()
        val skipped = ArrayList<String>()
        val isZip = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        if (isZip) {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val base = e.name.substringAfterLast('/')
                    if (e.isDirectory || base.startsWith(".") || !(base.endsWith(".conf", true) || base.endsWith(".ovpn", true))) continue
                    val data = readCapped(zip) ?: run { skipped += "$base is too big"; null } ?: continue
                    runCatching { add(context, base.substringBeforeLast('.'), String(data)) }
                        .onSuccess { added += it }.onFailure { skipped += it.message ?: base }
                }
            }
            if (added.isEmpty() && skipped.isEmpty()) skipped += "No .conf or .ovpn files in $fileName."
        } else {
            runCatching { add(context, fileName.substringBeforeLast('.').ifBlank { fileName }, String(bytes)) }
                .onSuccess { added += it }.onFailure { skipped += it.message ?: fileName }
        }
        return added to skipped
    }

    fun readCapped(input: InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_FILE * 8) return null
        }
        return out.toByteArray()
    }

    /** Downloads a server file (or a .zip of them) from a link, e.g. your VPN shop's download link. */
    suspend fun download(url: String): Pair<String, ByteArray> = withContext(Dispatchers.IO) {
        var target = URL(url.trim().let { if ("://" in it) it else "https://$it" })
        repeat(5) {
            val c = target.openConnection() as HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.instanceFollowRedirects = false
            try {
                val code = c.responseCode
                if (code in 300..399) {
                    target = URL(target, c.getHeaderField("Location") ?: error("The link redirected nowhere."))
                    return@repeat
                }
                if (code !in 200..299) error("The link answered $code.")
                val disposition = c.getHeaderField("Content-Disposition").orEmpty()
                val name = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)").find(disposition)?.groupValues?.get(1)
                    ?: target.path.substringAfterLast('/').ifBlank { target.host }
                val bytes = c.inputStream.use { readCapped(it) } ?: error("That download is too big for a server file.")
                return@withContext java.net.URLDecoder.decode(name, "UTF-8") to bytes
            } finally {
                c.disconnect()
            }
        }
        error("The link redirected too many times.")
    }

    // ---------- connecting ----------

    private var backend: GoBackend? = null
    private var remote: OpenVpnRemote? = null
    private var remoteCallback: IBinder? = null

    private val tunnel = object : Tunnel {
        override fun getName() = TUNNEL_NAME

        override fun onStateChange(newState: Tunnel.State) {
            if (newState == Tunnel.State.DOWN && activeType == WIREGUARD && phase != Phase.OFF) {
                activeType = null
                set(Phase.OFF, message)
            }
        }
    }

    @Volatile private var activeType: String? = null
    @Volatile private var openVpnStartedAt = 0L

    /** The OpenVPN server last connected, remembered for adopting a running connection. */
    @Volatile private var lastOpenVpn: String? = null

    private fun backend(context: Context): GoBackend = backend ?: GoBackend(context.applicationContext).also { backend = it }

    /** Picks up an OpenVPN connection left running from before (call when the VPN page opens). */
    suspend fun refresh(context: Context) {
        if (activeType == null && OpenVpnRemote.isInstalled(context) && lastProfile(context)?.type == OPENVPN) {
            runCatching { withContext(Dispatchers.IO) { remote(context) } }
        }
    }

    /** Android's VPN permission for WireGuard; non-null means show this first. */
    fun wireGuardPermission(context: Context): Intent? = VpnService.prepare(context)

    /** OpenVPN for Android: first may Silo+ control it, then its own VPN permission. */
    suspend fun openVpnApiPermission(context: Context): Intent? = withContext(Dispatchers.IO) {
        remote(context).prepare(context.packageName)
    }

    suspend fun openVpnServicePermission(context: Context): Intent? = withContext(Dispatchers.IO) {
        remote(context).prepareVpnService()
    }

    private suspend fun remote(context: Context): OpenVpnRemote {
        remote?.takeIf { it.isAlive }?.let { return it }
        lastOpenVpn = lastProfile(context)?.takeIf { it.type == OPENVPN }?.id
        val r = OpenVpnRemote.bind(context)
        remote = r
        remoteCallback = runCatching { r.registerStatus(::onOpenVpnStatus) }.getOrNull()
        return r
    }

    internal fun onOpenVpnLost() {
        remote = null
        remoteCallback = null
        if (activeType == OPENVPN && phase != Phase.OFF) set(phase, "Lost contact with OpenVPN for Android.")
    }

    /** OpenVPN for Android's status levels (ConnectionStatus names). */
    private fun onOpenVpnStatus(state: String, message: String, level: String) {
        // Silo+ was restarted while OpenVPN stayed up: show it again.
        if (activeType == null && phase == Phase.OFF && level == "LEVEL_CONNECTED") {
            val last = lastOpenVpn ?: return
            activeType = OPENVPN
            activeId = last
            set(Phase.CONNECTED, null)
            return
        }
        if (activeType != OPENVPN) return
        val words = message.ifBlank { state.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() } }
        when (level) {
            "LEVEL_CONNECTED" -> set(Phase.CONNECTED, null)
            // The status it had before this start can still arrive just after it.
            "LEVEL_NOTCONNECTED" -> if (phase != Phase.OFF &&
                !(phase == Phase.CONNECTING && SystemClock.elapsedRealtime() - openVpnStartedAt < 4_000)
            ) {
                activeType = null
                set(Phase.OFF, if (phase == Phase.DISCONNECTING) null else this.message)
            }
            "LEVEL_AUTH_FAILED" -> {
                runCatching { remote?.disconnect() }
                activeType = null
                set(Phase.OFF, "The VPN turned down your username or password. Check them under VPN account.")
            }
            "LEVEL_NONETWORK" -> set(Phase.CONNECTING, "Waiting for a network…")
            "LEVEL_WAITING_FOR_USER_INPUT" -> set(Phase.CONNECTING, "OpenVPN for Android is asking for something. Open it to answer.")
            "LEVEL_VPNPAUSED" -> set(Phase.CONNECTING, "Paused in OpenVPN for Android.")
            else -> if (phase != Phase.DISCONNECTING && phase != Phase.OFF) set(Phase.CONNECTING, "$words…".replace("……", "…"))
        }
    }

    /** The .ovpn as handed to OpenVPN: the VPN username and password filled in where it asks for them. */
    fun openVpnConfig(context: Context, text: String): String {
        if (Regex("<auth-user-pass>", RegexOption.IGNORE_CASE).containsMatchIn(text)) return text
        val line = Regex("^[ \\t]*auth-user-pass([ \\t].*)?$", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)).find(text) ?: return text
        val (user, pass) = credentials(context)
            ?: error("This server needs your VPN username and password. Sign in under VPN account first.")
        val block = "<auth-user-pass>\n$user\n$pass\n</auth-user-pass>"
        return text.substring(0, line.range.first) + block + text.substring(line.range.last + 1)
    }

    /** Connects to [profile] once its permissions are granted; throws with a reason to show. */
    suspend fun connect(context: Context, profile: Profile) {
        if (phase != Phase.OFF) disconnect(context)
        val text = configText(context, profile)
        prefs(context).edit().putString("last", profile.id).apply()
        activeId = profile.id
        activeType = profile.type
        set(Phase.CONNECTING, null)
        try {
            withContext(Dispatchers.IO) {
                when (profile.type) {
                    WIREGUARD -> {
                        val config = Config.parse(BufferedReader(StringReader(text)))
                        backend(context).setState(tunnel, Tunnel.State.UP, config)
                    }
                    else -> {
                        val config = openVpnConfig(context, text)
                        val r = remote(context)
                        // Registering fails until Silo+ is allowed to control OpenVPN, so retry now.
                        if (remoteCallback == null) remoteCallback = r.registerStatus(::onOpenVpnStatus)
                        openVpnStartedAt = SystemClock.elapsedRealtime()
                        r.startVpn(config)
                    }
                }
            }
            if (profile.type == WIREGUARD) set(Phase.CONNECTED, null)
        } catch (t: Throwable) {
            activeType = null
            set(Phase.OFF, t.message ?: "Couldn't connect.")
            throw t
        }
    }

    suspend fun disconnect(context: Context) {
        val type = activeType
        if (phase == Phase.OFF || type == null) {
            set(Phase.OFF, null)
            return
        }
        set(Phase.DISCONNECTING, null)
        withContext(Dispatchers.IO) {
            runCatching {
                if (type == WIREGUARD) backend(context).setState(tunnel, Tunnel.State.DOWN, null) else remote(context).disconnect()
            }
        }
        if (type == WIREGUARD) {
            activeType = null
            set(Phase.OFF, null)
        } else {
            // OpenVPN reports NOTCONNECTED; don't hang on it if it doesn't.
            main.postDelayed({ if (phase == Phase.DISCONNECTING) { activeType = null; set(Phase.OFF, null) } }, 6_000)
        }
    }

    /** Received and sent bytes, for WireGuard (OpenVPN for Android shows its own). */
    fun traffic(context: Context): Pair<Long, Long>? {
        if (activeType != WIREGUARD || phase != Phase.CONNECTED) return null
        return runCatching { backend(context).getStatistics(tunnel).let { it.totalRx() to it.totalTx() } }.getOrNull()
    }

    /** The address websites see now, to show the VPN is in use. */
    suspend fun publicIp(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL("https://api.ipify.org").openConnection() as HttpURLConnection
            c.connectTimeout = 6_000
            c.readTimeout = 6_000
            try {
                c.inputStream.bufferedReader().readText().trim().takeIf { it.length in 3..45 }
            } finally {
                c.disconnect()
            }
        }.getOrNull()
    }

    /** One line for Settings and sign-in rows. */
    fun statusLine(context: Context): String {
        val name = profile(context, activeId)?.name
        val count = profiles(context).size
        return when (phase) {
            Phase.CONNECTED -> "Connected" + (name?.let { " · $it" } ?: "")
            Phase.CONNECTING -> "Connecting" + (name?.let { " to $it" } ?: "") + "…"
            Phase.DISCONNECTING -> "Disconnecting…"
            Phase.OFF -> when {
                count == 0 && userName(context) == null -> "Sign in and add your servers"
                count == 0 -> "Signed in as ${userName(context)} · add your servers"
                else -> "Off · $count server" + (if (count == 1) "" else "s")
            }
        }
    }

    // ---------- Set up a TV (copied with the other Silo+ settings) ----------

    fun export(context: Context): JSONObject? {
        val list = profiles(context)
        val creds = credentials(context)
        if (list.isEmpty() && creds == null) return null
        val servers = JSONArray()
        list.forEach { p ->
            runCatching { configText(context, p) }.getOrNull()?.let {
                servers.put(JSONObject().put("name", p.name).put("config", it))
            }
        }
        return JSONObject().put("user", creds?.first ?: JSONObject.NULL).put("pass", creds?.second ?: JSONObject.NULL).put("servers", servers)
    }

    fun summary(vpn: JSONObject?): String? {
        vpn ?: return null
        val n = vpn.optJSONArray("servers")?.length() ?: 0
        val user = vpn.optString("user").takeIf { !vpn.isNull("user") && it.isNotBlank() }
        return "VPN: " + listOfNotNull(user?.let { "signed in as $it" }, if (n > 0) "$n server" + (if (n == 1) "" else "s") else null).joinToString(", ")
    }

    fun importFrom(context: Context, vpn: JSONObject?) {
        vpn ?: return
        val user = vpn.optString("user")
        val pass = vpn.optString("pass")
        if (!vpn.isNull("user") && !vpn.isNull("pass") && user.isNotBlank() && pass.isNotEmpty()) runCatching { signIn(context, user, pass) }
        val have = profiles(context).map { it.name }.toSet()
        val servers = vpn.optJSONArray("servers") ?: JSONArray()
        for (i in 0 until servers.length()) {
            val s = servers.optJSONObject(i) ?: continue
            val name = s.optString("name")
            if (name in have) continue
            runCatching { add(context, name, s.optString("config")) }
        }
    }
}
