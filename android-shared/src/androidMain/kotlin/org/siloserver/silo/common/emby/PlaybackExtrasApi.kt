package org.siloserver.silo.common.emby

import android.content.Context
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.emby.EmbyClient.Account
import java.util.Locale

/**
 * What the Silo+ player asks a media server for besides the video itself:
 * skip markers (intro, recap, credits), chapters, the server's own subtitle
 * files, and a subtitle search through the server's subtitle providers
 * (OpenSubtitles), as Infuse does.
 *
 * Works from the report spec the player already gets for each Emby,
 * Jellyfin or Plex item ([EmbyClient.reportSpec] / [MediaApi.reportSpec]).
 */
object PlaybackExtrasApi {

    enum class SegmentKind(val label: String) {
        INTRO("Intro"), RECAP("Recap"), PREVIEW("Preview"), CREDITS("Credits"), COMMERCIAL("Ad"),
    }

    /** A part of the video to offer skipping. [endMs] is [Long.MAX_VALUE] for "to the end". */
    data class Segment(val kind: SegmentKind, val startMs: Long, val endMs: Long)

    data class Chapter(val name: String, val startMs: Long)

    /** A subtitle file kept next to the video on the server, which the original stream doesn't carry. */
    data class ExternalSub(val url: String, val mime: String, val language: String?, val label: String, val key: String)

    data class Extras(
        val segments: List<Segment> = emptyList(),
        val chapters: List<Chapter> = emptyList(),
        val subs: List<ExternalSub> = emptyList(),
    )

    /** One subtitle the server's providers found. */
    data class SubResult(val title: String, val detail: String, val raw: JSONObject)

    private fun isPlex(spec: JSONObject) = spec.optString("kind") == EmbyClient.PLEX

    private fun account(spec: JSONObject) = Account(
        api = spec.optString("api"), serverName = "", serverId = "",
        userId = spec.optString("user"), userName = "", token = spec.optString("token"),
        kind = spec.optString("kind").ifBlank { EmbyClient.EMBY },
    )

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    // ---------- markers, chapters and the server's subtitle files ----------

    suspend fun load(c: Context, spec: JSONObject): Extras =
        if (isPlex(spec)) loadPlex(c, spec) else loadEmby(c, spec)

    private suspend fun loadEmby(c: Context, spec: JSONObject): Extras {
        val a = account(spec)
        val id = spec.optString("item")
        val item = if (a.userId.isNotEmpty()) {
            EmbyClient.get(c, a, "/Users/${a.userId}/Items/$id?Fields=Chapters,MediaSources")
        } else {
            EmbyClient.get(c, a, "/Items/$id?Fields=Chapters,MediaSources")
        }
        val durationMs = item.optLong("RunTimeTicks") / 10_000

        // Chapters; on Emby, intro and credits markers ride along as chapters too.
        val chapters = ArrayList<Chapter>()
        var introStart = -1L
        var introEnd = -1L
        var creditsStart = -1L
        item.optJSONArray("Chapters").objects().forEachIndexed { i, ch ->
            val at = ch.optLong("StartPositionTicks") / 10_000
            when (ch.optString("MarkerType")) {
                "IntroStart" -> introStart = at
                "IntroEnd" -> introEnd = at
                "CreditsStart" -> creditsStart = at
                else -> chapters += Chapter(ch.optString("Name").ifBlank { "Chapter ${i + 1}" }, at)
            }
        }
        val segments = ArrayList<Segment>()
        if (introEnd > 0) segments += Segment(SegmentKind.INTRO, introStart.coerceAtLeast(0), introEnd)
        if (creditsStart > 0) segments += Segment(SegmentKind.CREDITS, creditsStart, Long.MAX_VALUE)

        // Jellyfin 10.10+ (and newer Emby builds): media segments.
        if (segments.isEmpty()) {
            runCatching {
                EmbyClient.items(EmbyClient.get(c, a, "/MediaSegments/$id")).forEach { s ->
                    val kind = segmentKind(s.opt("Type")) ?: return@forEach
                    val start = s.optLong("StartTicks") / 10_000
                    var end = s.optLong("EndTicks") / 10_000
                    if (kind == SegmentKind.CREDITS && durationMs > 0 && end >= durationMs - 2_000) end = Long.MAX_VALUE
                    if (end > start) segments += Segment(kind, start, end)
                }
            }
        }
        // Older Jellyfin with the Intro Skipper plugin.
        if (segments.isEmpty() && a.kind == EmbyClient.JELLYFIN) {
            runCatching {
                val r = EmbyClient.get(c, a, "/Episode/$id/IntroSkipperSegments")
                listOf("Introduction" to SegmentKind.INTRO, "Recap" to SegmentKind.RECAP, "Credits" to SegmentKind.CREDITS, "Preview" to SegmentKind.PREVIEW)
                    .forEach { (key, kind) ->
                        val s = r.optJSONObject(key) ?: return@forEach
                        if (!s.optBoolean("Valid", true)) return@forEach
                        val start = (s.optDouble("Start", s.optDouble("IntroStart", 0.0)) * 1000).toLong()
                        val end = (s.optDouble("End", s.optDouble("IntroEnd", 0.0)) * 1000).toLong()
                        if (end > start) segments += Segment(kind, start, if (kind == SegmentKind.CREDITS && durationMs > 0 && end >= durationMs - 2_000) Long.MAX_VALUE else end)
                    }
            }
        }

        // Subtitle files next to the video: the original stream carries only the embedded ones.
        val source = spec.optString("source")
        val version = item.optJSONArray("MediaSources").objects().firstOrNull { it.optString("Id") == source }
            ?: item.optJSONArray("MediaSources").objects().firstOrNull()
        val subs = version?.let { embySubs(a, id, it) }.orEmpty()
        return Extras(segments.sortedBy { it.startMs }, chapters, subs)
    }

    private fun segmentKind(type: Any?): SegmentKind? = when (type) {
        "Intro", 5 -> SegmentKind.INTRO
        "Recap", 3 -> SegmentKind.RECAP
        "Preview", 2 -> SegmentKind.PREVIEW
        "Outro", 4 -> SegmentKind.CREDITS
        "Commercial", 1 -> SegmentKind.COMMERCIAL
        else -> null
    }

    private fun embySubs(a: Account, itemId: String, version: JSONObject): List<ExternalSub> {
        val sourceId = version.optString("Id").ifBlank { itemId }
        return version.optJSONArray("MediaStreams").objects()
            .filter { it.optString("Type") == "Subtitle" && it.optBoolean("IsExternal") }
            .mapNotNull { s ->
                val codec = s.optString("Codec").lowercase()
                val (ext, mime) = textFormat(codec) ?: return@mapNotNull null
                val index = s.optInt("Index", -1)
                if (index < 0) return@mapNotNull null
                val delivery = s.optString("DeliveryUrl").takeIf { it.startsWith("/") }
                val url = (delivery?.let { a.api + it } ?: "${a.api}/Videos/$itemId/$sourceId/Subtitles/$index/Stream.$ext")
                    .let { it + (if (it.contains('?')) "&" else "?") + "api_key=" + EmbyClient.enc(a.token) }
                ExternalSub(
                    url, mime, s.optString("Language").ifBlank { null },
                    s.optString("DisplayTitle").ifBlank { s.optString("Title") }.ifBlank { "External" },
                    key = "emby:$index",
                )
            }
    }

    /** Subtitle formats the player can load beside the video, and the extension the server serves them as. */
    private fun textFormat(codec: String): Pair<String, String>? = when (codec) {
        "srt", "subrip" -> "srt" to "application/x-subrip"
        "ass", "ssa" -> "ass" to "text/x-ssa"
        "vtt", "webvtt" -> "vtt" to "text/vtt"
        // Anything else text-based: the server converts to SRT. Picture subtitles (PGS, VobSub) can't be loaded beside the video.
        "pgs", "pgssub", "hdmv_pgs_subtitle", "dvdsub", "dvd_subtitle", "vobsub", "sub", "idx", "dvbsub", "dvb_subtitle" -> null
        else -> "srt" to "application/x-subrip"
    }

    private suspend fun loadPlex(c: Context, spec: JSONObject): Extras {
        val a = account(spec)
        val id = spec.optString("item")
        val m = PlexClient.get(c, a, "/library/metadata/$id?includeMarkers=1&includeChapters=1")
            .optJSONArray("Metadata")?.optJSONObject(0) ?: return Extras()
        val durationMs = m.optLong("duration")
        val segments = m.optJSONArray("Marker").objects().mapNotNull { mk ->
            val kind = when (mk.optString("type")) {
                "intro" -> SegmentKind.INTRO
                "credits" -> SegmentKind.CREDITS
                "commercial" -> SegmentKind.COMMERCIAL
                else -> return@mapNotNull null
            }
            val start = mk.optLong("startTimeOffset")
            var end = mk.optLong("endTimeOffset")
            if (kind == SegmentKind.CREDITS && (mk.optBoolean("final") || (durationMs > 0 && end >= durationMs - 2_000))) end = Long.MAX_VALUE
            if (end > start) Segment(kind, start, end) else null
        }.sortedBy { it.startMs }
        val chapters = m.optJSONArray("Chapter").objects().mapIndexed { i, ch ->
            Chapter(ch.optString("tag").ifBlank { "Chapter ${i + 1}" }, ch.optLong("startTimeOffset"))
        }
        return Extras(segments, chapters, plexSubs(a, m))
    }

    private fun plexStreams(m: JSONObject): List<JSONObject> =
        m.optJSONArray("Media").objects().flatMap { md -> md.optJSONArray("Part").objects().flatMap { it.optJSONArray("Stream").objects() } }

    private fun plexSubs(a: Account, m: JSONObject): List<ExternalSub> =
        plexStreams(m)
            .filter { it.optInt("streamType") == 3 && it.optString("key").isNotBlank() && !it.has("index") }
            .mapNotNull { s ->
                val (_, mime) = textFormat(s.optString("codec").lowercase()) ?: return@mapNotNull null
                val key = s.optString("key")
                ExternalSub(
                    a.api + key + (if (key.contains('?')) "&" else "?") + "X-Plex-Token=" + EmbyClient.enc(a.token),
                    mime, s.optString("languageCode").ifBlank { null },
                    s.optString("displayTitle").ifBlank { s.optString("title") }.ifBlank { "External" },
                    key = "plex:$key",
                )
            }

    // ---------- subtitle search (the server's providers, usually OpenSubtitles) ----------

    /** Languages offered in the search, the device's language first. Pairs of (ISO 639-2 code, name). */
    fun searchLanguages(): List<Pair<String, String>> {
        val codes = listOf(
            Locale.getDefault().isO3Language, "eng", "spa", "fre", "ger", "ita", "por", "dut", "pol", "swe", "nor", "dan", "fin",
            "rus", "ukr", "tur", "ara", "heb", "hin", "chi", "jpn", "kor", "gre", "ron", "hun", "cze",
        ).filter { it.isNotBlank() }.distinct()
        return codes.map { it to languageName(it) }
    }

    fun languageName(code3: String): String {
        val two = twoLetter(code3)
        return Locale(two).getDisplayLanguage(Locale.getDefault()).replaceFirstChar { it.titlecase(Locale.getDefault()) }.ifBlank { code3 }
    }

    /** ISO 639-2 (B or T) → ISO 639-1, which Plex's search takes. */
    private fun twoLetter(code3: String): String {
        val fixed = mapOf("fre" to "fr", "ger" to "de", "dut" to "nl", "chi" to "zh", "gre" to "el", "cze" to "cs", "ron" to "ro", "rum" to "ro", "per" to "fa")
        fixed[code3]?.let { return it }
        return Locale.getAvailableLocales().firstOrNull { runCatching { it.isO3Language }.getOrNull() == code3 }?.language ?: code3.take(2)
    }

    suspend fun searchSubtitles(c: Context, spec: JSONObject, language3: String): List<SubResult> {
        val a = account(spec)
        val id = spec.optString("item")
        if (isPlex(spec)) {
            val mc = PlexClient.get(c, a, "/library/metadata/$id/subtitles?language=${twoLetter(language3)}&hearingImpaired=0&forced=0")
            return mc.optJSONArray("Stream").objects().map { s ->
                val detail = listOfNotNull(
                    s.optString("providerTitle").ifBlank { null },
                    s.optString("codec").ifBlank { null }?.uppercase(),
                    if (s.optBoolean("hearingImpaired") || s.optInt("hearingImpaired") == 1) "SDH" else null,
                    if (s.optBoolean("perfectMatch")) "exact match" else null,
                    s.optInt("score").takeIf { it > 0 }?.let { "score $it" },
                ).joinToString(" · ")
                SubResult(s.optString("displayTitle").ifBlank { s.optString("title") }.ifBlank { "Subtitle" }, detail, s)
            }
        }
        val r = EmbyClient.get(c, a, "/Items/$id/RemoteSearch/Subtitles/$language3?IsPerfectMatch=false")
        return EmbyClient.items(r).map { s ->
            val downloads = s.optInt("DownloadCount")
            val detail = listOfNotNull(
                s.optString("ProviderName").ifBlank { null },
                s.optString("Format").ifBlank { null }?.uppercase(),
                if (s.optBoolean("IsHashMatch")) "exact match" else null,
                if (s.optBoolean("HearingImpaired")) "SDH" else null,
                downloads.takeIf { it > 0 }?.let { "%,d downloads".format(it) },
            ).joinToString(" · ")
            SubResult(s.optString("Name").ifBlank { "Subtitle" }, detail, s)
        }.sortedWith(compareByDescending<SubResult> { it.raw.optBoolean("IsHashMatch") }.thenByDescending { it.raw.optInt("DownloadCount") })
    }

    /**
     * Has the server download [r] next to the video, then returns it ready to
     * load in the player. The server can take a few seconds to list it.
     */
    suspend fun downloadSubtitle(c: Context, spec: JSONObject, r: SubResult): ExternalSub {
        val before = runCatching { load(c, spec).subs.map { it.key }.toSet() }.getOrDefault(emptySet())
        val a = account(spec)
        val id = spec.optString("item")
        if (isPlex(spec)) {
            val s = r.raw
            PlexClient.put(
                c, a,
                "/library/metadata/$id/subtitles?key=${EmbyClient.enc(s.optString("key"))}&codec=${EmbyClient.enc(s.optString("codec").ifBlank { "srt" })}" +
                    "&language=${EmbyClient.enc(s.optString("languageCode"))}&hearingImpaired=${if (s.optBoolean("hearingImpaired")) 1 else 0}&forced=0" +
                    "&providerTitle=${EmbyClient.enc(s.optString("providerTitle"))}",
            )
        } else {
            EmbyClient.send(c, a, "POST", "/Items/$id/RemoteSearch/Subtitles/${EmbyClient.enc(r.raw.optString("Id"))}")
        }
        repeat(8) {
            delay(if (it == 0) 800 else 1500)
            val now = runCatching { load(c, spec).subs }.getOrDefault(emptyList())
            now.lastOrNull { it.key !in before }?.let { return it }
        }
        throw java.io.IOException("The server downloaded it but hasn't listed it yet. Try Subtitles again in a moment.")
    }
}
