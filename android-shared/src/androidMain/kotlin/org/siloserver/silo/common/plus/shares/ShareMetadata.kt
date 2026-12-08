package org.siloserver.silo.common.plus.shares

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Names, artwork and descriptions for videos on network shares, as Infuse
 * fetches them: the file and folder names are read for a title and year, or
 * a show, season and episode, then looked up.
 *
 * - Shows: TVmaze (free, no key): poster, show and episode descriptions, stills.
 * - Films: TMDB when you add a TMDB API key (free from themoviedb.org),
 *   otherwise Apple's iTunes search (posters and descriptions, no key).
 *
 * Answers are kept on the device, so each title is looked up once.
 */
object ShareMetadata {

    data class Parsed(val title: String, val year: Int?, val season: Int?, val episode: Int?) {
        val isEpisode get() = season != null && episode != null
    }

    /** What a video shows in the list: [title] always, the rest when found. */
    data class Info(
        val title: String,
        val subtitle: String?,
        val poster: String?,
        val backdrop: String?,
        val overview: String?,
    )

    val VIDEO_EXT = setOf("mkv", "mp4", "m4v", "avi", "mov", "wmv", "ts", "m2ts", "mts", "webm", "mpg", "mpeg", "flv", "3gp", "ogv", "divx", "vob")
    val SUB_EXT = setOf("srt", "ass", "ssa", "vtt")

    fun isVideo(name: String) = name.substringAfterLast('.', "").lowercase() in VIDEO_EXT && !name.startsWith("._")
    fun isSubtitle(name: String) = name.substringAfterLast('.', "").lowercase() in SUB_EXT

    private const val PREFS = "silo_plus_share_meta"
    private val limit = Semaphore(3)

    // ---------- reading names ----------

    private val episodeRx = listOf(
        Regex("""(?i)\bS(\d{1,2})[ ._-]?E(\d{1,3})\b"""),
        Regex("""(?i)\b(\d{1,2})x(\d{2,3})\b"""),
        Regex("""(?i)\bSeason[ ._-]?(\d{1,2})[ ._-]+Episode[ ._-]?(\d{1,3})\b"""),
    )
    private val yearRx = Regex("""(?<![0-9])(19[2-9]\d|20[0-4]\d)(?![0-9])""")
    private val junkRx = Regex(
        """(?i)\b(2160p|1080p|1080i|720p|576p|480p|4k|uhd|hdr10\+?|hdr|dv|dovi|bluray|blu-ray|bdrip|brrip|remux|web[ .-]?dl|webrip|web|hdtv|dvdrip|""" +
            """dvd|x264|x265|h\.?264|h\.?265|hevc|avc|aac|ac3|eac3|dts|truehd|atmos|ddp?5\.1|10bit|proper|repack|extended|unrated|imax|multi)\b""",
    )
    private val seasonFolderRx = Regex("""(?i)^(season|series|staffel|saison|temporada)[ ._-]*\d+$|^s\d{1,2}$""")

    private fun tidy(s: String): String =
        s.replace(Regex("""\[[^]]*]"""), " ")
            .replace(Regex("""[._]"""), " ")
            .replace(Regex("""\s*-\s*$"""), "")
            .replace(Regex("""[(){}]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-')

    /** Reads a title from [fileName], using the [folders] above it (nearest last) for shows named only by folder. */
    fun parse(fileName: String, folders: List<String>): Parsed {
        val base = fileName.substringBeforeLast('.')
        for (rx in episodeRx) {
            val m = rx.find(base) ?: continue
            var show = tidy(base.substring(0, m.range.first))
            if (show.isBlank()) {
                show = folders.asReversed().map { it.trim() }.firstOrNull { it.isNotBlank() && !seasonFolderRx.matches(it) }?.let { tidy(it) }.orEmpty()
            }
            val year = yearRx.find(show)?.value?.toIntOrNull()
            if (year != null) show = tidy(show.replace(year.toString(), ""))
            return Parsed(show.ifBlank { tidy(base) }, year, m.groupValues[1].toInt(), m.groupValues[2].toInt())
        }
        val cleaned = base.replace(Regex("""[._]"""), " ")
        val year = yearRx.findAll(cleaned).lastOrNull { it.range.first > 0 }
        val cut = listOfNotNull(year?.range?.first, junkRx.find(cleaned)?.range?.first?.takeIf { it > 0 }).minOrNull()
        val title = tidy(if (cut != null) cleaned.substring(0, cut) else cleaned)
        return Parsed(title.ifBlank { tidy(base) }, year?.value?.toIntOrNull(), null, null)
    }

    /** What to call a video before (or without) a lookup. */
    fun quickInfo(p: Parsed): Info = Info(
        title = if (p.isEpisode) p.title else p.title + (p.year?.let { " ($it)" } ?: ""),
        subtitle = if (p.isEpisode) "Season ${p.season} · Episode ${p.episode}" else null,
        poster = null, backdrop = null, overview = null,
    )

    // ---------- settings ----------

    fun tmdbKey(c: Context): String = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("tmdb_key", "").orEmpty()
    fun setTmdbKey(c: Context, key: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("tmdb_key", key.trim())
            // Films found without the key look better with it: ask again.
            .apply()
        clearCache(c, moviesOnly = true)
    }

    fun clearCache(c: Context, moviesOnly: Boolean = false) {
        val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = sp.edit()
        sp.all.keys.filter { it.startsWith("m:") || (!moviesOnly && it.startsWith("s:")) }.forEach { e.remove(it) }
        e.apply()
    }

    // ---------- looking up ----------

    /** The cached answer for [p], or null when it hasn't been looked up yet. */
    fun cached(c: Context, p: Parsed): Info? {
        val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (p.isEpisode) {
            sp.getString(showKey(p), null)?.let { episodeInfo(p, JSONObject(it)) }
        } else {
            sp.getString(movieKey(p), null)?.let { movieInfo(p, JSONObject(it)) }
        }
    }

    suspend fun lookup(c: Context, p: Parsed): Info = withContext(Dispatchers.IO) {
        cached(c, p)?.let { return@withContext it }
        val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        limit.withPermit {
            if (p.isEpisode) {
                // Offline or the service is down: show the name for now and ask again next time.
                val show = try {
                    tvmaze(p.title)
                } catch (e: java.io.IOException) {
                    return@withPermit quickInfo(p)
                } ?: JSONObject()
                sp.edit().putString(showKey(p), show.toString()).apply()
                episodeInfo(p, show)
            } else {
                val key = tmdbKey(c)
                val movie = try {
                    if (key.isNotBlank()) tmdbMovie(key, p) else itunesMovie(p)
                } catch (e: java.io.IOException) {
                    return@withPermit quickInfo(p)
                } ?: JSONObject()
                sp.edit().putString(movieKey(p), movie.toString()).apply()
                movieInfo(p, movie)
            }
        }
    }

    private fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("""[^a-z0-9]+"""), " ").trim()
    private fun showKey(p: Parsed) = "s:" + norm(p.title)
    private fun movieKey(p: Parsed) = "m:" + norm(p.title) + ":" + (p.year ?: "")

    private fun episodeInfo(p: Parsed, show: JSONObject): Info {
        val ep = show.optJSONObject("episodes")?.optJSONObject("${p.season}:${p.episode}")
        val epName = ep?.optString("name")?.ifBlank { null }
        return Info(
            title = show.optString("name").ifBlank { p.title },
            subtitle = "S${p.season} · E${p.episode}" + (epName?.let { " · $it" } ?: ""),
            poster = ep?.optString("image")?.ifBlank { null } ?: show.optString("poster").ifBlank { null },
            backdrop = show.optString("backdrop").ifBlank { null },
            overview = ep?.optString("summary")?.ifBlank { null } ?: show.optString("summary").ifBlank { null },
        )
    }

    private fun movieInfo(p: Parsed, m: JSONObject): Info {
        val year = m.optInt("year").takeIf { it > 0 } ?: p.year
        return Info(
            title = m.optString("title").ifBlank { p.title } + (year?.let { " ($it)" } ?: ""),
            subtitle = m.optString("genre").ifBlank { null },
            poster = m.optString("poster").ifBlank { null },
            backdrop = m.optString("backdrop").ifBlank { null },
            overview = m.optString("overview").ifBlank { null },
        )
    }

    private fun stripHtml(s: String) = s.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").trim()

    /** TVmaze: the show, and every episode's name, description and still. */
    private fun tvmaze(title: String): JSONObject? {
        val r = getJson("https://api.tvmaze.com/singlesearch/shows?q=${enc(title)}&embed=episodes") as? JSONObject ?: return null
        val out = JSONObject()
            .put("name", r.optString("name"))
            .put("summary", stripHtml(r.optString("summary")))
            .put("poster", r.optJSONObject("image")?.optString("medium").orEmpty())
            .put("backdrop", r.optJSONObject("image")?.optString("original").orEmpty())
        val eps = JSONObject()
        val arr = r.optJSONObject("_embedded")?.optJSONArray("episodes") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            eps.put(
                "${e.optInt("season")}:${e.optInt("number")}",
                JSONObject().put("name", e.optString("name")).put("summary", stripHtml(e.optString("summary")))
                    .put("image", e.optJSONObject("image")?.optString("medium").orEmpty()),
            )
        }
        out.put("episodes", eps)
        // A higher-resolution backdrop: TVmaze lists background images separately.
        runCatching {
            val imgs = getJson("https://api.tvmaze.com/shows/${r.optInt("id")}/images") as? JSONArray
            if (imgs != null) {
                for (i in 0 until imgs.length()) {
                    val im = imgs.optJSONObject(i) ?: continue
                    if (im.optString("type") == "background") {
                        val url = im.optJSONObject("resolutions")?.let { it.optJSONObject("medium") ?: it.optJSONObject("original") }?.optString("url")
                        if (!url.isNullOrBlank()) {
                            out.put("backdrop", url)
                            break
                        }
                    }
                }
            }
        }
        return out
    }

    private fun tmdbMovie(key: String, p: Parsed): JSONObject? {
        val q = "https://api.themoviedb.org/3/search/movie?api_key=${enc(key)}&query=${enc(p.title)}" + (p.year?.let { "&year=$it" } ?: "") +
            "&language=${enc(Locale.getDefault().toLanguageTag())}"
        val results = (getJson(q) as? JSONObject)?.optJSONArray("results") ?: return null
        val m = results.optJSONObject(0) ?: return null
        val img = "https://image.tmdb.org/t/p/"
        return JSONObject()
            .put("title", m.optString("title"))
            .put("year", m.optString("release_date").take(4).toIntOrNull() ?: 0)
            .put("overview", m.optString("overview"))
            .put("poster", m.optString("poster_path").takeIf { it.startsWith("/") }?.let { img + "w342" + it }.orEmpty())
            .put("backdrop", m.optString("backdrop_path").takeIf { it.startsWith("/") }?.let { img + "w780" + it }.orEmpty())
    }

    private fun itunesMovie(p: Parsed): JSONObject? {
        val results = (getJson("https://itunes.apple.com/search?media=movie&entity=movie&limit=10&term=${enc(p.title)}") as? JSONObject)
            ?.optJSONArray("results") ?: return null
        val list = (0 until results.length()).mapNotNull { results.optJSONObject(it) }
        if (list.isEmpty()) return null
        val want = norm(p.title)
        val m = list.firstOrNull { p.year != null && it.optString("releaseDate").take(4).toIntOrNull() == p.year && norm(it.optString("trackName")).startsWith(want) }
            ?: list.firstOrNull { norm(it.optString("trackName")) == want }
            ?: list.firstOrNull { p.year != null && it.optString("releaseDate").take(4).toIntOrNull() == p.year }
            ?: list.first()
        return JSONObject()
            .put("title", m.optString("trackName"))
            .put("year", m.optString("releaseDate").take(4).toIntOrNull() ?: 0)
            .put("overview", m.optString("longDescription").ifBlank { m.optString("shortDescription") })
            .put("genre", m.optString("primaryGenreName"))
            .put("poster", m.optString("artworkUrl100").replace("100x100bb", "600x600bb"))
    }

    private fun getJson(url: String): Any? {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "Silo+ (Android)")
            if (c.responseCode !in 200..299) return null
            val t = c.inputStream.bufferedReader().use { it.readText() }.trim()
            return when {
                t.startsWith("{") -> JSONObject(t)
                t.startsWith("[") -> JSONArray(t)
                else -> null
            }
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
