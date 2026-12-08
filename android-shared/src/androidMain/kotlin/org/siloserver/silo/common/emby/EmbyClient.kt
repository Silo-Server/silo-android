package org.siloserver.silo.common.emby

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Silo+ Emby: one signed-in Emby (or Jellyfin) account.
 *
 * Sign-in is the server's own username/password login
 * (`POST /Users/AuthenticateByName`). The password is never stored; the access
 * token it returns is kept, encrypted with a key in the Android keystore.
 * Talks to the Emby server directly with its own headers, so the Silo
 * session's cookies and token never reach it.
 */
object EmbyClient {

    data class Account(
        val api: String,
        val serverName: String,
        val serverId: String,
        val userId: String,
        val userName: String,
        val token: String,
        /** [EMBY] or [JELLYFIN]: they share one API, but sign in separately. */
        val kind: String = EMBY,
    )

    class EmbyException(message: String) : IOException(message)

    const val EMBY = "emby"
    const val JELLYFIN = "jellyfin"
    const val PLEX = "plex"
    val KINDS = listOf(EMBY, JELLYFIN, PLEX)

    /** Bumps on every sign-in and sign-out, so Compose screens showing the accounts refresh. */
    val changes = androidx.compose.runtime.mutableIntStateOf(0)

    fun label(kind: String) = when (kind) {
        JELLYFIN -> "Jellyfin"
        PLEX -> "Plex"
        else -> "Emby"
    }

    private const val PREFS = "silo_plus_emby"
    private const val KEY_ALIAS = "silo_plus_emby"
    private const val CLIENT = "Silo+"

    /** Emby keeps the keys it had before Jellyfin was added, so it stays signed in. */
    private fun k(kind: String, name: String) = if (kind == EMBY) name else "${kind}_$name"

    /** For playback reports that must still go out after the player closes. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val cached = HashMap<String, Account?>()

    fun account(context: Context, kind: String = EMBY): Account? = synchronized(cached) {
        if (cached.containsKey(kind)) return cached[kind]
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = decrypt(sp.getString(k(kind, "token"), "").orEmpty())
        val acc = if (token.isEmpty()) {
            null
        } else {
            Account(
                sp.getString(k(kind, "api"), "").orEmpty(), sp.getString(k(kind, "server_name"), "").orEmpty(), sp.getString(k(kind, "server_id"), "").orEmpty(),
                sp.getString(k(kind, "user_id"), "").orEmpty(), sp.getString(k(kind, "user_name"), "").orEmpty(), token, kind,
            ).takeIf { it.api.isNotEmpty() && it.userId.isNotEmpty() }
        }
        cached[kind] = acc
        acc
    }

    /** Every server Silo+ is signed in to. */
    fun accounts(context: Context): List<Account> = KINDS.mapNotNull { account(context, it) }

    /** The last server address typed in, to fill the form after signing out. */
    fun lastAddress(context: Context, kind: String = EMBY): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(k(kind, "typed"), "").orEmpty()

    fun lastUser(context: Context, kind: String = EMBY): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(k(kind, "user_name"), "").orEmpty()

    internal fun deviceId(context: Context): String {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.getString("device_id", null)?.let { return it }
        val id = UUID.randomUUID().toString()
        sp.edit().putString("device_id", id).apply()
        return id
    }

    private var authHeader: String = ""

    private fun authHeader(context: Context): String {
        if (authHeader.isEmpty()) {
            val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "1.0"
            val device = (android.os.Build.MODEL ?: "Android").replace("\"", "")
            authHeader = "MediaBrowser Client=\"$CLIENT\", Device=\"$device\", DeviceId=\"${deviceId(context)}\", Version=\"$version\""
        }
        return authHeader
    }

    /**
     * Signs in with the server address, username and password. The address can
     * be typed loosely ("192.168.1.20", "emby.example.com:8096",
     * "https://emby.example.com/web/index.html"); each likely form is tried.
     */
    suspend fun signIn(context: Context, kind: String, address: String, user: String, password: String): Account = withContext(Dispatchers.IO) {
        val typed = address.trim()
        val name = label(kind)
        if (typed.isEmpty()) throw EmbyException("Enter your $name server address")
        if (user.isBlank()) throw EmbyException("Enter your username")
        var lastError: String? = null
        var found: Pair<String, JSONObject>? = null
        for (api in candidates(typed, kind)) {
            val info = runCatching { request(context, "GET", "$api/System/Info/Public", null, null, timeoutMs = 6000) }
                .onFailure { lastError = it.message }
                .getOrNull()
            if (info is JSONObject && (info.has("Id") || info.has("ServerName"))) {
                found = api to info
                break
            }
        }
        val (api, info) = found ?: throw EmbyException(
            "Couldn't find a $name server at $typed" + (lastError?.let { " ($it)" } ?: "") +
                ". Check the address and port ($name's default is 8096).",
        )
        val body = JSONObject().put("Username", user.trim()).put("Pw", password)
        val r = try {
            request(context, "POST", "$api/Users/AuthenticateByName", null, body.toString()) as JSONObject
        } catch (e: HttpError) {
            throw EmbyException(if (e.code == 401 || e.code == 403) "Wrong username or password" else "Sign-in failed (HTTP ${e.code})")
        }
        val token = r.optString("AccessToken")
        val u = r.optJSONObject("User") ?: JSONObject()
        if (token.isEmpty()) throw EmbyException("The server didn't return a sign-in token")
        val acc = Account(
            api, info.optString("ServerName").ifBlank { URL(api).host }, r.optString("ServerId").ifBlank { info.optString("Id") },
            u.optString("Id"), u.optString("Name").ifBlank { user.trim() }, token, kind,
        )
        save(context, acc, typed)
        acc
    }

    fun signOut(context: Context, kind: String = EMBY) {
        val acc = account(context, kind)
        if (acc != null && kind != PLEX) background.launch { runCatching { request(context, "POST", "${acc.api}/Sessions/Logout", acc.token, "") } }
        val e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        listOf("token", "api", "user_id", "server_id", "server_name").forEach { e.remove(k(kind, it)) }
        e.apply()
        synchronized(cached) { cached[kind] = null }
        changes.intValue++
    }

    internal fun save(context: Context, acc: Account, typed: String) {
        val stored = runCatching { encrypt(acc.token) }.getOrDefault("")
        val kind = acc.kind
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(k(kind, "api"), acc.api).putString(k(kind, "server_name"), acc.serverName).putString(k(kind, "server_id"), acc.serverId)
            .putString(k(kind, "user_id"), acc.userId).putString(k(kind, "user_name"), acc.userName).putString(k(kind, "token"), stored)
            .putString(k(kind, "typed"), typed).apply()
        // If the keystore failed, the account still works until Silo+ closes.
        synchronized(cached) { cached[kind] = acc }
        changes.intValue++
    }

    /** Every address worth trying for what was typed, most likely first. */
    internal fun candidates(typed: String, kind: String = EMBY): List<String> {
        var s = typed.trim().trimEnd('/')
        // Pasted from the browser: drop the web app's page.
        val web = s.indexOf("/web/", ignoreCase = true)
        if (web > 0) s = s.substring(0, web)
        if (s.endsWith("/web", ignoreCase = true)) s = s.dropLast(4)
        s = s.trimEnd('/')
        val hasScheme = s.startsWith("http://", true) || s.startsWith("https://", true)
        val roots = if (hasScheme) {
            listOf(s)
        } else {
            val hostPart = s.substringBefore('/')
            val hasPort = hostPart.contains(':') && !hostPart.startsWith("[")
            if (hasPort) {
                listOf("http://$s", "https://$s")
            } else {
                val path = s.removePrefix(hostPart)
                val local = hostPart.all { it.isDigit() || it == '.' } || !hostPart.contains('.') || hostPart.endsWith(".local", true) || hostPart.endsWith(".lan", true)
                if (local) {
                    listOf("http://$hostPart:8096$path", "http://$s", "https://$hostPart:8920$path", "https://$s")
                } else {
                    listOf("https://$s", "http://$hostPart:8096$path", "http://$s", "https://$hostPart:8920$path")
                }
            }
        }
        val out = LinkedHashSet<String>()
        roots.forEach { r ->
            when {
                r.endsWith("/emby", true) -> {
                    out += r
                    out += r.dropLast(5)
                }
                // Jellyfin answers at the root; Emby prefers /emby.
                kind == JELLYFIN -> out += r
                else -> {
                    out += "$r/emby"
                    out += r
                }
            }
        }
        return out.toList()
    }

    // ---------- library ----------

    fun imageUrl(acc: Account, itemId: String, type: String = "Primary", tag: String = "", maxHeight: Int = 360): String =
        "${acc.api}/Items/$itemId/Images/$type?maxHeight=$maxHeight&quality=85" + (if (tag.isNotEmpty()) "&tag=$tag" else "")

    /** The original file, untouched: the Silo+ player handles MKV, HEVC and every track. */
    fun streamUrl(context: Context, acc: Account, itemId: String, sourceId: String, container: String): String {
        val ext = container.substringBefore(',').trim().lowercase().takeIf { it.isNotEmpty() && it.all(Char::isLetterOrDigit) }
        return "${acc.api}/Videos/$itemId/stream" + (ext?.let { ".$it" } ?: "") +
            "?Static=true&MediaSourceId=${enc(sourceId)}&DeviceId=${enc(deviceId(context))}&api_key=${enc(acc.token)}"
    }

    /** Movies and shows matching [query] across every library on one server. */
    suspend fun searchTitles(context: Context, acc: Account, query: String, limit: Int = 30): List<JSONObject> = items(
        get(
            context, acc,
            "/Users/${acc.userId}/Items?SearchTerm=${enc(query.trim())}&Recursive=true&IncludeItemTypes=Movie,Series" +
                "&Limit=$limit&Fields=PrimaryImageAspectRatio,ProductionYear,UserData&EnableImageTypes=Primary&ImageTypeLimit=1",
        ),
    )

    suspend fun get(context: Context, acc: Account, path: String): JSONObject = withContext(Dispatchers.IO) {
        when (val r = request(context, "GET", acc.api + path, acc.token, null)) {
            is JSONObject -> r
            is JSONArray -> JSONObject().put("Items", r)
            else -> JSONObject()
        }
    }

    suspend fun send(context: Context, acc: Account, method: String, path: String, body: JSONObject? = null) = withContext(Dispatchers.IO) {
        request(context, method, acc.api + path, acc.token, body?.toString() ?: "")
    }

    fun items(o: JSONObject): List<JSONObject> {
        val a = o.optJSONArray("Items") ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }

    // ---------- playback reports (so Emby keeps resume points and watched state) ----------

    /** What the player needs to report one item: put in the player spec as "emby". */
    fun reportSpec(acc: Account, itemId: String, sourceId: String): JSONObject =
        JSONObject().put("api", acc.api).put("token", acc.token).put("item", itemId).put("source", sourceId)
            // Silo+ player extras (skip markers, chapters, subtitles) ask the server as this user.
            .put("kind", acc.kind).put("user", acc.userId)

    fun reportStart(context: Context, spec: JSONObject, positionMs: Long) = report(context, spec, "/Sessions/Playing", positionMs, false, null)
    fun reportProgress(context: Context, spec: JSONObject, positionMs: Long, paused: Boolean) =
        report(context, spec, "/Sessions/Playing/Progress", positionMs, paused, "timeupdate")
    fun reportStopped(context: Context, spec: JSONObject, positionMs: Long) = report(context, spec, "/Sessions/Playing/Stopped", positionMs, false, null)

    private fun report(context: Context, spec: JSONObject, path: String, positionMs: Long, paused: Boolean, event: String?) {
        val app = context.applicationContext
        // Silo+ network shares: no server, so this device keeps the resume point.
        if (spec.optString("kind") == org.siloserver.silo.common.plus.shares.ShareResume.KIND) {
            org.siloserver.silo.common.plus.shares.ShareResume.report(app, spec, positionMs)
            return
        }
        if (spec.optString("kind") == PLEX) {
            val state = when {
                path.endsWith("Stopped") -> "stopped"
                paused -> "paused"
                else -> "playing"
            }
            background.launch { runCatching { PlexClient.timeline(app, spec, state, positionMs) } }
            return
        }
        val body = JSONObject()
            .put("ItemId", spec.optString("item"))
            .put("MediaSourceId", spec.optString("source"))
            .put("PositionTicks", positionMs.coerceAtLeast(0) * 10_000)
            .put("IsPaused", paused)
            .put("CanSeek", true)
            .put("PlayMethod", "DirectStream")
        if (event != null) body.put("EventName", event)
        background.launch {
            runCatching { request(app, "POST", spec.optString("api") + path, spec.optString("token"), body.toString()) }
        }
    }

    // ---------- HTTP ----------

    private class HttpError(val code: Int) : IOException("HTTP $code")

    private fun request(context: Context, method: String, url: String, token: String?, body: String?, timeoutMs: Int = 20_000): Any? {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs.coerceAtLeast(20_000)
            c.instanceFollowRedirects = true
            val auth = authHeader(context) + (token?.let { ", Token=\"$it\"" } ?: "")
            c.setRequestProperty("X-Emby-Authorization", auth)
            c.setRequestProperty("Authorization", auth)
            if (token != null) c.setRequestProperty("X-Emby-Token", token)
            c.setRequestProperty("Accept", "application/json")
            if (body != null && method != "GET" && method != "DELETE") {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            if (code !in 200..299) throw HttpError(code)
            val text = c.inputStream.bufferedReader().use { it.readText() }.trim()
            return when {
                text.startsWith("{") -> JSONObject(text)
                text.startsWith("[") -> JSONArray(text)
                else -> null
            }
        } finally {
            c.disconnect()
        }
    }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    // ---------- token encryption ----------

    /** Encrypts a token for storage elsewhere (Silo+ profiles), with the same keystore key. */
    internal fun seal(plain: String): String = if (plain.isEmpty()) "" else runCatching { encrypt(plain) }.getOrDefault("")
    internal fun unseal(stored: String): String = decrypt(stored)

    /** Who to sign in as on the server's sign-in screen: name, id and whether a password is needed. */
    internal suspend fun publicUsers(context: Context, api: String): List<JSONObject> = withContext(Dispatchers.IO) {
        when (val r = runCatching { request(context, "GET", "$api/Users/Public", null, null) }.getOrNull()) {
            is JSONArray -> (0 until r.length()).mapNotNull { r.optJSONObject(it) }
            else -> emptyList()
        }
    }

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
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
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
