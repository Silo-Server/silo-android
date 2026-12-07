package org.siloserver.silo.common.plugins

import android.webkit.CookieManager
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.koin.java.KoinJavaComponent
import java.io.IOException
import java.net.CookieHandler
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Sign-in for plugin pages and the native Live TV player.
 *
 * The server's plugin launch handoff (`POST /api/v2/auth/plugin-launch`)
 * returns a short-lived `silo_plugin_access` cookie scoped to the
 * plugin-content path, renewed on each request that uses it. The WebView's
 * cookie jar is the single store: [CookieBridge] lets plain HTTP calls (the
 * player's API calls and stream requests) read it and write renewals back.
 */
object PluginSession {

    private val client: HttpClient by lazy { KoinJavaComponent.get<HttpClient>(HttpClient::class.java) }

    /** Signs the WebView cookie jar in and returns the server's base URL. */
    suspend fun launch(): String {
        val res = client.post("/api/v2/auth/plugin-launch")
        if (!res.status.isSuccess()) {
            val msg = runCatching { JSONObject(res.bodyAsText()).optString("detail") }.getOrNull().orEmpty()
            throw IllegalStateException(msg.ifBlank { "the server refused (HTTP ${res.status.value})" })
        }
        val reqUrl = res.call.request.url.toString()
        val base = reqUrl.substringBefore("/api/v2/auth/plugin-launch").trimEnd('/')
        val cookies = res.headers.getAll(HttpHeaders.SetCookie).orEmpty()
        if (cookies.isEmpty()) throw IllegalStateException("the server didn't send a sign-in cookie")
        withContext(Dispatchers.Main) {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            for (c in cookies) cm.setCookie(base, c)
            cm.flush()
        }
        return base
    }

    /** Thrown by [getJson] when the plugin sign-in has run out. */
    class SignedOut : IOException("signed out")

    /**
     * GETs JSON from a plugin route with the shared cookie. Signs in again
     * once if the cookie has expired. Call off the main thread.
     */
    suspend fun getJson(url: String): JSONObject = withContext(Dispatchers.IO) {
        try {
            fetch(url)
        } catch (_: SignedOut) {
            launch()
            fetch(url)
        }
    }

    /** POSTs JSON to a plugin route with the shared cookie, signing in again once if needed. */
    suspend fun postJson(url: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        try {
            fetch(url, body.toString())
        } catch (_: SignedOut) {
            launch()
            fetch(url, body.toString())
        }
    }

    /**
     * Signs in and finds the Xtream IPTV plugin on the Silo server: its base
     * URL (what the player and the page use) and the Sports plugin's base, or
     * blank. Null when the plugin isn't installed or the server can't be reached.
     */
    suspend fun liveTvBases(): Pair<String, String>? = withContext(Dispatchers.IO) {
        val server = launch()
        val res = client.get("/api/v2/settings/plugins")
        if (!res.status.isSuccess()) return@withContext null
        val body = JSONObject(res.bodyAsText())
        val items = body.optJSONArray("items") ?: body.optJSONArray("installations") ?: return@withContext null
        var xtream = ""
        var sports = ""
        for (i in 0 until items.length()) {
            val inst = items.optJSONObject(i) ?: continue
            val id = inst.opt("id")?.toString().orEmpty()
            val routes = inst.optJSONArray("routes") ?: continue
            for (j in 0 until routes.length()) {
                var path = routes.optJSONObject(j)?.optString("path").orEmpty()
                if (path.endsWith("/*")) path = path.dropLast(2)
                if (id.isEmpty() || path.isEmpty()) continue
                if (path == "/xtream" && xtream.isEmpty()) xtream = "$server/api/v2/plugin-content/plugins/$id$path"
                if (path == "/sports" && sports.isEmpty()) sports = "$server/api/v2/plugin-content/plugins/$id$path"
            }
        }
        if (xtream.isEmpty()) null else xtream to sports
    }

    private fun fetch(url: String, post: String? = null): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("Accept", "application/json")
            if (post != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
                conn.outputStream.use { it.write(post.toByteArray()) }
            }
            if (post == null) CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
            val code = conn.responseCode
            conn.headerFields?.get("Set-Cookie")?.let { list ->
                val cm = CookieManager.getInstance()
                list.forEach { cm.setCookie(url, it) }
            }
            if (code == 401) throw SignedOut()
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
            if (code !in 200..299) {
                throw IOException(json.optString("error").ifBlank { "HTTP $code" })
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Shares the WebView cookie jar with HttpURLConnection (which Media3's
     * DefaultHttpDataSource uses), so stream requests carry the plugin
     * cookie and its renewals land back in the jar. Installed while the
     * player is open.
     */
    class CookieBridge : CookieHandler() {
        override fun get(uri: URI, requestHeaders: Map<String, List<String>>): Map<String, List<String>> {
            val cookie = runCatching { CookieManager.getInstance().getCookie(uri.toString()) }.getOrNull()
            return if (cookie.isNullOrEmpty()) emptyMap() else mapOf("Cookie" to listOf(cookie))
        }

        override fun put(uri: URI, responseHeaders: Map<String, List<String>>) {
            val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
            for ((key, values) in responseHeaders) {
                if (key != null && (key.equals("Set-Cookie", ignoreCase = true) || key.equals("Set-Cookie2", ignoreCase = true))) {
                    values.forEach { cm.setCookie(uri.toString(), it) }
                }
            }
        }
    }
}
