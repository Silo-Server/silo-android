package org.siloserver.silo.common.emby

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Silo+ Plex: sign-in through plex.tv (a link code or the account's
 * email/username and password), finding the account's servers, and the
 * server API. Plex items are turned into the same shape Emby uses
 * (Id, Name, Type, UserData, MediaSources…) so the Silo+ screens show
 * every server the same way.
 */
object PlexClient {

    private const val PLEX_TV = "https://plex.tv"

    data class Pin(val id: Long, val code: String)

    data class Server(val name: String, val id: String, val token: String, val connections: List<Conn>)
    data class Conn(val uri: String, val local: Boolean, val relay: Boolean)

    class PlexException(message: String) : IOException(message)

    private fun headers(context: Context, c: HttpURLConnection, token: String?) {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "1.0"
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("X-Plex-Client-Identifier", EmbyClient.deviceId(context))
        c.setRequestProperty("X-Plex-Product", "Silo+")
        c.setRequestProperty("X-Plex-Version", version)
        c.setRequestProperty("X-Plex-Platform", "Android")
        c.setRequestProperty("X-Plex-Device", android.os.Build.MODEL ?: "Android")
        c.setRequestProperty("X-Plex-Device-Name", "Silo+ on " + (android.os.Build.MODEL ?: "Android"))
        if (token != null) c.setRequestProperty("X-Plex-Token", token)
    }

    private class HttpError(val code: Int, val body: String) : IOException("HTTP $code")

    private fun call(context: Context, method: String, url: String, token: String?, form: String? = null, timeoutMs: Int = 15_000): Any? {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs.coerceAtLeast(15_000)
            headers(context, c, token)
            if (form != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                c.outputStream.use { it.write(form.toByteArray()) }
            }
            val code = c.responseCode
            if (code !in 200..299) {
                val err = runCatching { c.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                throw HttpError(code, err)
            }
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

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------- sign in ----------

    /** A 4-character code to enter at plex.tv/link. */
    suspend fun newPin(context: Context): Pin = withContext(Dispatchers.IO) {
        val r = call(context, "POST", "$PLEX_TV/api/v2/pins", null, "strong=false") as? JSONObject
            ?: throw PlexException("Plex didn't give a code")
        Pin(r.optLong("id"), r.optString("code"))
    }

    /** The account token once the code has been entered, otherwise null. */
    suspend fun checkPin(context: Context, pin: Pin): String? = withContext(Dispatchers.IO) {
        val r = call(context, "GET", "$PLEX_TV/api/v2/pins/${pin.id}", null) as? JSONObject
        r?.optString("authToken")?.takeIf { it.isNotEmpty() && it != "null" }
    }

    /** Signs in with the Plex account's email or username and password (plus a 2FA code if it uses one). */
    suspend fun signIn(context: Context, login: String, password: String, code: String): String = withContext(Dispatchers.IO) {
        if (login.isBlank()) throw PlexException("Enter your Plex email or username")
        var form = "login=${enc(login.trim())}&password=${enc(password)}&rememberMe=true"
        if (code.isNotBlank()) form += "&verificationCode=${enc(code.trim())}"
        val r = try {
            call(context, "POST", "$PLEX_TV/api/v2/users/signin", null, form) as? JSONObject
        } catch (e: HttpError) {
            val msg = runCatching { JSONObject(e.body).optJSONArray("errors")?.optJSONObject(0)?.optString("message") }.getOrNull()
            throw PlexException(
                when {
                    e.body.contains("1029") || (msg ?: "").contains("verification", true) ->
                        "This account uses two-factor sign-in. Enter the 6-digit code from your authenticator app and try again."
                    e.code == 401 -> msg ?: "Wrong email/username or password"
                    else -> msg ?: "Plex sign-in failed (HTTP ${e.code})"
                },
            )
        }
        r?.optString("authToken")?.takeIf { it.isNotEmpty() } ?: throw PlexException("Plex didn't return a sign-in token")
    }

    /** Plex Home: the people on this Plex account (name, uuid, and whether a PIN protects them). */
    suspend fun homeUsers(context: Context, accountToken: String): List<JSONObject> = withContext(Dispatchers.IO) {
        val r = call(context, "GET", "$PLEX_TV/api/v2/home/users", accountToken)
        val arr = when (r) {
            is JSONArray -> r
            is JSONObject -> r.optJSONArray("users") ?: JSONArray()
            else -> JSONArray()
        }
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    /** Switches to a Plex Home user, with their PIN if they have one. Returns that user's token. */
    suspend fun switchHomeUser(context: Context, accountToken: String, uuid: String, pin: String): String = withContext(Dispatchers.IO) {
        val r = try {
            call(context, "POST", "$PLEX_TV/api/v2/home/users/${enc(uuid)}/switch", accountToken, if (pin.isNotBlank()) "pin=${enc(pin)}" else "") as? JSONObject
        } catch (e: HttpError) {
            throw PlexException(if (e.code == 401 || e.code == 403) "Wrong PIN" else "Plex couldn't switch user (HTTP ${e.code})")
        }
        r?.optString("authToken")?.takeIf { it.isNotEmpty() } ?: throw PlexException("Plex didn't return a token for that user")
    }

    /** The Plex Media Servers the account can use. */
    suspend fun servers(context: Context, accountToken: String): List<Server> = withContext(Dispatchers.IO) {
        val arr = call(context, "GET", "$PLEX_TV/api/v2/resources?includeHttps=1&includeRelay=1", accountToken) as? JSONArray
            ?: return@withContext emptyList()
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .filter { it.optString("provides").split(',').contains("server") }
            .map { r ->
                val cs = r.optJSONArray("connections") ?: JSONArray()
                Server(
                    r.optString("name"), r.optString("clientIdentifier"),
                    r.optString("accessToken").ifBlank { accountToken },
                    (0 until cs.length()).mapNotNull { cs.optJSONObject(it) }.map { Conn(it.optString("uri"), it.optBoolean("local"), it.optBoolean("relay")) },
                )
            }
    }

    suspend fun userName(context: Context, accountToken: String): String = withContext(Dispatchers.IO) {
        runCatching { (call(context, "GET", "$PLEX_TV/api/v2/user", accountToken) as? JSONObject)?.let { it.optString("username").ifBlank { it.optString("title") } } }
            .getOrNull().orEmpty().ifBlank { "Plex" }
    }

    /** Finds an address of [server] this device can reach (home network first, then remote, then Plex's relay) and saves the account. */
    suspend fun connect(context: Context, server: Server, user: String): EmbyClient.Account = withContext(Dispatchers.IO) {
        val ordered = server.connections.sortedBy { if (it.relay) 2 else if (it.local) 0 else 1 }
        for (conn in ordered) {
            val ok = runCatching { call(context, "GET", conn.uri.trimEnd('/') + "/identity", server.token, timeoutMs = 5000) }.isSuccess
            if (ok) {
                val acc = EmbyClient.Account(conn.uri.trimEnd('/'), server.name, server.id, "plex", user, server.token, EmbyClient.PLEX)
                EmbyClient.save(context, acc, server.name)
                return@withContext acc
            }
        }
        throw PlexException("Couldn't reach ${server.name}. Check it's switched on and Remote Access is on in its Plex settings.")
    }

    // ---------- server API ----------

    internal suspend fun get(context: Context, a: EmbyClient.Account, path: String): JSONObject = withContext(Dispatchers.IO) {
        val sep = if (path.contains('?')) '&' else '?'
        (call(context, "GET", a.api + path + sep + "X-Plex-Token=" + a.token, a.token) as? JSONObject)?.optJSONObject("MediaContainer") ?: JSONObject()
    }

    /** A PUT to the server (Plex answers most changes to PUT), e.g. choosing a subtitle it found. */
    internal suspend fun put(context: Context, a: EmbyClient.Account, path: String) = withContext(Dispatchers.IO) {
        val sep = if (path.contains('?')) '&' else '?'
        call(context, "PUT", a.api + path + sep + "X-Plex-Token=" + a.token, a.token, form = "")
    }

    private fun metadata(mc: JSONObject): List<JSONObject> {
        val arr = mc.optJSONArray("Metadata") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map(::toItem)
    }

    suspend fun libraries(context: Context, a: EmbyClient.Account): List<JSONObject> {
        val arr = get(context, a, "/library/sections").optJSONArray("Directory") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { d ->
            JSONObject().put("Id", d.optString("key")).put("Name", d.optString("title")).put("IsFolder", true).put("Type", "CollectionFolder")
                .put("CollectionType", when (d.optString("type")) {
                    "movie" -> "movies"
                    "show" -> "tvshows"
                    "artist" -> "music"
                    "photo" -> "photos"
                    else -> d.optString("type")
                })
        }
    }

    suspend fun resume(context: Context, a: EmbyClient.Account): List<JSONObject> {
        val hub = runCatching { get(context, a, "/hubs/home/continueWatching?count=24") }.getOrNull()
        val fromHub = hub?.optJSONArray("Hub")?.optJSONObject(0)?.let { metadata(it) }.orEmpty()
        if (fromHub.isNotEmpty()) return fromHub
        return metadata(get(context, a, "/library/onDeck?X-Plex-Container-Start=0&X-Plex-Container-Size=24"))
    }

    suspend fun nextUp(context: Context, a: EmbyClient.Account, seriesId: String): List<JSONObject> {
        val show = get(context, a, "/library/metadata/$seriesId?includeOnDeck=1").optJSONArray("Metadata")?.optJSONObject(0) ?: return emptyList()
        val deck = show.optJSONObject("OnDeck")?.optJSONArray("Metadata") ?: return emptyList()
        return (0 until deck.length()).mapNotNull { deck.optJSONObject(it) }.map(::toItem)
    }

    suspend fun latest(context: Context, a: EmbyClient.Account, libraryId: String): List<JSONObject> =
        metadata(get(context, a, "/library/sections/$libraryId/recentlyAdded?X-Plex-Container-Start=0&X-Plex-Container-Size=20"))

    suspend fun browse(context: Context, a: EmbyClient.Account, parentId: String, library: Boolean, collectionType: String, sort: String, start: Int, limit: Int): Pair<List<JSONObject>, Int> {
        val order = when (sort) {
            "added" -> "addedAt:desc"
            "year" -> "year:desc"
            "rating" -> "audienceRating:desc"
            else -> "titleSort:asc"
        }
        val page = "X-Plex-Container-Start=$start&X-Plex-Container-Size=$limit"
        val mc = if (library) {
            val type = when (collectionType) {
                "movies" -> "&type=1"
                "tvshows" -> "&type=2"
                else -> ""
            }
            get(context, a, "/library/sections/$parentId/all?sort=$order$type&$page")
        } else {
            get(context, a, "/library/metadata/$parentId/children?$page")
        }
        val list = metadata(mc)
        return list to mc.optInt("totalSize", mc.optInt("size", start + list.size))
    }

    suspend fun search(context: Context, a: EmbyClient.Account, query: String, episodes: Boolean, limit: Int): List<JSONObject> {
        val hubs = get(context, a, "/hubs/search?query=${enc(query)}&limit=$limit").optJSONArray("Hub") ?: return emptyList()
        val wanted = if (episodes) setOf("movie", "show", "episode") else setOf("movie", "show")
        val out = ArrayList<JSONObject>()
        for (i in 0 until hubs.length()) {
            val h = hubs.optJSONObject(i) ?: continue
            if (h.optString("type") !in wanted) continue
            out += metadata(h)
        }
        return out
    }

    suspend fun item(context: Context, a: EmbyClient.Account, id: String): JSONObject =
        metadata(get(context, a, "/library/metadata/$id")).firstOrNull() ?: throw PlexException("Plex couldn't find this item")

    /** Trailers and other extras of a film or show (Plex Pass extras and local ones). */
    suspend fun extras(context: Context, a: EmbyClient.Account, id: String): List<JSONObject> =
        runCatching { metadata(get(context, a, "/library/metadata/$id/extras")) }.getOrDefault(emptyList()).onEach { x ->
            x.put("_extra", when (x.optString("_subtype")) {
                "trailer" -> "Trailer"
                "behindTheScenes" -> "Behind the scenes"
                "deletedScene" -> "Deleted scene"
                "interview" -> "Interview"
                "featurette" -> "Featurette"
                "short" -> "Short"
                "sceneOrSample" -> "Scene"
                else -> "Extra"
            })
        }

    suspend fun children(context: Context, a: EmbyClient.Account, id: String): List<JSONObject> =
        metadata(get(context, a, "/library/metadata/$id/children"))

    suspend fun setPlayed(context: Context, a: EmbyClient.Account, id: String, played: Boolean) {
        get(context, a, "/:/${if (played) "scrobble" else "unscrobble"}?key=$id&identifier=com.plexapp.plugins.library")
    }

    private val deletionAllowed = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** Whether the server's owner allows deleting media (Settings › Library › Allow media deletion). */
    suspend fun allowsDeletion(context: Context, a: EmbyClient.Account): Boolean {
        deletionAllowed[a.api]?.let { return it }
        val root = runCatching { get(context, a, "/") }.getOrNull() ?: return false
        val v = root.opt("allowMediaDeletion")
        val allowed = v == true || v?.toString() == "1" || v?.toString().equals("true", ignoreCase = true)
        deletionAllowed[a.api] = allowed
        return allowed
    }

    /** Deletes a movie, show, season or episode and its files from the server. */
    suspend fun delete(context: Context, a: EmbyClient.Account, id: String) = withContext(Dispatchers.IO) {
        call(context, "DELETE", "${a.api}/library/metadata/$id?X-Plex-Token=${enc(a.token)}", a.token)
    }

    fun image(a: EmbyClient.Account, path: String, w: Int, h: Int): String =
        "${a.api}/photo/:/transcode?width=$w&height=$h&minSize=1&upscale=1&url=${enc(path)}&X-Plex-Token=${enc(a.token)}"

    fun streamUrl(a: EmbyClient.Account, version: JSONObject): String =
        a.api + version.optString("_part") + (if (version.optString("_part").contains('?')) "&" else "?") + "X-Plex-Token=" + enc(a.token)

    /** Tells the server where playback is, so On Deck and watched marks stay right. */
    suspend fun timeline(context: Context, spec: JSONObject, state: String, positionMs: Long) = withContext(Dispatchers.IO) {
        val api = spec.optString("api")
        val token = spec.optString("token")
        val id = spec.optString("item")
        val duration = spec.optLong("duration")
        call(
            context, "GET",
            "$api/:/timeline?ratingKey=$id&key=${enc("/library/metadata/$id")}&state=$state&time=$positionMs&duration=$duration&X-Plex-Token=${enc(token)}",
            token,
        )
        // Plex marks watched itself near the end; make sure of it when stopping there.
        if (state == "stopped" && duration > 0 && positionMs >= duration * 0.9) {
            runCatching { call(context, "GET", "$api/:/scrobble?key=$id&identifier=com.plexapp.plugins.library&X-Plex-Token=${enc(token)}", token) }
        }
    }

    // ---------- Plex → the shape the Silo+ screens use ----------

    private fun toItem(m: JSONObject): JSONObject {
        val type = m.optString("type")
        val o = JSONObject()
        o.put("Id", m.optString("ratingKey"))
        o.put("Name", m.optString("title"))
        o.put("Type", when (type) {
            "movie" -> "Movie"
            "show" -> "Series"
            "season" -> "Season"
            "episode" -> "Episode"
            "collection" -> "BoxSet"
            "clip" -> "Video"
            else -> "Folder"
        })
        o.put("IsFolder", type !in setOf("movie", "episode", "clip"))
        if (m.optInt("year") > 0) o.put("ProductionYear", m.optInt("year"))
        o.put("Overview", m.optString("summary"))
        if (m.optLong("duration") > 0) o.put("RunTimeTicks", m.optLong("duration") * 10_000)
        o.put("OfficialRating", m.optString("contentRating"))
        val rating = m.optDouble("audienceRating", m.optDouble("rating", 0.0))
        if (rating > 0) o.put("CommunityRating", rating)
        m.optJSONArray("Genre")?.let { g -> o.put("Genres", JSONArray((0 until g.length()).map { g.optJSONObject(it)?.optString("tag").orEmpty() })) }
        // Watched state
        val ud = JSONObject()
        val leaf = m.optInt("leafCount", -1)
        val viewedLeaf = m.optInt("viewedLeafCount", 0)
        if (leaf >= 0) {
            ud.put("Played", leaf > 0 && viewedLeaf >= leaf)
            ud.put("UnplayedItemCount", (leaf - viewedLeaf).coerceAtLeast(0))
        } else {
            ud.put("Played", m.optInt("viewCount") > 0)
        }
        val offset = m.optLong("viewOffset")
        if (offset > 0) {
            ud.put("PlaybackPositionTicks", offset * 10_000)
            if (m.optLong("duration") > 0) ud.put("PlayedPercentage", offset * 100.0 / m.optLong("duration"))
        }
        // When it was last watched, for Silo+'s Continue watching row on Home.
        if (m.optLong("lastViewedAt") > 0) ud.put("_lastAt", m.optLong("lastViewedAt") * 1000)
        o.put("UserData", ud)
        // Episodes and seasons
        when (type) {
            "episode" -> {
                o.put("SeriesName", m.optString("grandparentTitle"))
                o.put("SeriesId", m.optString("grandparentRatingKey"))
                o.put("SeasonId", m.optString("parentRatingKey"))
                if (m.has("parentIndex")) o.put("ParentIndexNumber", m.optInt("parentIndex"))
                if (m.has("index")) o.put("IndexNumber", m.optInt("index"))
            }
            "season" -> {
                o.put("SeriesId", m.optString("parentRatingKey"))
                o.put("SeriesName", m.optString("parentTitle"))
                if (m.has("index")) o.put("IndexNumber", m.optInt("index"))
            }
        }
        // Artwork paths (made into URLs by MediaApi.image)
        val thumb = m.optString("thumb")
        val art = m.optString("art").ifBlank { m.optString("grandparentArt") }
        when (type) {
            "episode" -> {
                o.put("_poster", m.optString("grandparentThumb").ifBlank { m.optString("parentThumb") })
                o.put("_still", thumb)
                o.put("_wide", thumb.ifBlank { art })
            }
            else -> {
                o.put("_poster", thumb)
                o.put("_wide", art)
            }
        }
        o.put("_backdrop", art)
        // Extras (trailers, featurettes) say what they are.
        m.optString("subtype").takeIf { it.isNotBlank() }?.let { o.put("_subtype", it) }
        // People, in Emby's shape, for the title page.
        val people = JSONArray()
        m.optJSONArray("Director")?.let { d -> for (i in 0 until d.length()) d.optJSONObject(i)?.optString("tag")?.takeIf { it.isNotBlank() }?.let { people.put(JSONObject().put("Name", it).put("Type", "Director")) } }
        m.optJSONArray("Role")?.let { r ->
            for (i in 0 until r.length()) {
                val x = r.optJSONObject(i) ?: continue
                val n = x.optString("tag")
                if (n.isBlank()) continue
                people.put(JSONObject().put("Name", n).put("Role", x.optString("role")).put("Type", "Actor"))
            }
        }
        if (people.length() > 0) o.put("People", people)
        // Versions
        val media = m.optJSONArray("Media")
        if (media != null) {
            val sources = JSONArray()
            for (i in 0 until media.length()) {
                val md = media.optJSONObject(i) ?: continue
                val part = md.optJSONArray("Part")?.optJSONObject(0) ?: continue
                sources.put(
                    JSONObject()
                        .put("Id", md.optString("id"))
                        .put("Container", md.optString("container"))
                        .put("Size", part.optLong("size"))
                        .put("Bitrate", md.optLong("bitrate") * 1000)
                        .put("_part", part.optString("key"))
                        .put("_res", md.optString("videoResolution"))
                        .put("_vcodec", md.optString("videoCodec"))
                        .put("_acodec", md.optString("audioCodec"))
                        .put("_channels", md.optInt("audioChannels"))
                        .put("_file", part.optString("file").substringAfterLast('/')),
                )
            }
            o.put("MediaSources", sources)
        }
        return o
    }
}
