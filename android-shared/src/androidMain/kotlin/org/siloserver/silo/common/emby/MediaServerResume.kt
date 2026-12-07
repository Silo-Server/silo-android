package org.siloserver.silo.common.emby

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.model.section.COLLECTION_POSTERS_SECTION_TYPE
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionCollectionCard
import java.time.Instant

/**
 * Silo+: a "Continue watching" row on Home for the Emby, Jellyfin and Plex
 * servers you signed in to. Silo's own Continue watching only lists Silo
 * titles, so films and episodes started on a server were missing from Home.
 *
 * The servers keep the resume points (the Silo+ player reports them), so
 * every device signed in to the same server shows the same row. The last
 * answer is kept on the device so Home can show it straight away.
 */
object MediaServerResume {

    const val SECTION_ID = "silo-plus-media-resume"
    const val SOURCE = "silo-plus-media"
    private const val PREFS = "silo_plus_media_resume"
    private const val KEY = "entries"
    private const val MAX = 24
    private const val SEP = "\u0001"

    data class Entry(
        val kind: String,
        val id: String,
        val type: String,
        val title: String,
        val poster: String,
        val backdrop: String,
        val at: Long,
    )

    private val state = MutableStateFlow<List<Entry>>(emptyList())
    @Volatile private var loaded = false

    fun flow(context: Context): StateFlow<List<Entry>> {
        ensureLoaded(context.applicationContext)
        return state.asStateFlow()
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            state.value = read(context)
            loaded = true
        }
    }

    /** Asks every signed-in server what is in progress or up next. */
    suspend fun refresh(context: Context) {
        val app = context.applicationContext
        ensureLoaded(app)
        val accounts = EmbyClient.accounts(app)
        if (accounts.isEmpty()) {
            if (state.value.isNotEmpty()) publish(app, emptyList())
            return
        }
        val results = coroutineScope {
            accounts.map { a -> async { a to fetch(app, a) } }.awaitAll()
        }
        // A server that couldn't be reached keeps what it showed last time.
        val merged = ArrayList<Entry>()
        for ((a, fresh) in results) {
            merged += fresh ?: state.value.filter { it.kind == a.kind }
        }
        val ordered = merged
            .sortedByDescending { it.at }
            .distinctBy { it.kind + SEP + it.id }
            .take(MAX)
        publish(app, ordered)
    }

    private suspend fun fetch(context: Context, a: EmbyClient.Account): List<Entry>? = try {
        val resume = MediaApi.resume(context, a)
        val next = if (a.kind == EmbyClient.PLEX) emptyList() else runCatching { MediaApi.nextUp(context, a) }.getOrDefault(emptyList())
        val started = resume.filter { it.optString("Type") != "Series" }
        val startedShows = started.mapNotNull { it.optString("SeriesId").takeIf { s -> s.isNotEmpty() } }.toSet()
        val out = ArrayList<Entry>()
        started.forEachIndexed { i, item -> entry(a, item, lastPlayed(item) ?: (System.currentTimeMillis() - 60_000L * (i + 1)))?.let { out += it } }
        // Next episodes come after anything started, newest show first.
        next.filter { it.optString("SeriesId") !in startedShows }.forEachIndexed { i, item ->
            entry(a, item, lastPlayed(item) ?: (System.currentTimeMillis() - 86_400_000L * 30 - i))?.let { out += it }
        }
        out
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun lastPlayed(item: JSONObject): Long? {
        val ud = item.optJSONObject("UserData") ?: return null
        ud.optLong("_lastAt").takeIf { it > 0 }?.let { return it }
        val iso = ud.optString("LastPlayedDate").takeIf { it.isNotBlank() } ?: return null
        return runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
    }

    private fun entry(a: EmbyClient.Account, item: JSONObject, at: Long): Entry? {
        val id = item.optString("Id").takeIf { it.isNotEmpty() } ?: return null
        val type = item.optString("Type")
        val title = if (type == "Episode") {
            val show = item.optString("SeriesName").ifBlank { item.optString("Name") }
            val s = item.optInt("ParentIndexNumber", -1)
            val e = item.optInt("IndexNumber", -1)
            if (s >= 0 && e >= 0) "$show · S$s:E$e" else show
        } else {
            item.optString("Name")
        }
        return Entry(
            kind = a.kind,
            id = id,
            type = type,
            title = title + left(item),
            poster = MediaApi.image(a, item, MediaApi.Img.POSTER).orEmpty(),
            backdrop = MediaApi.image(a, item, MediaApi.Img.BACKDROP).orEmpty(),
            at = at,
        )
    }

    /** " · 42m left" for something started. */
    private fun left(item: JSONObject): String {
        val pos = item.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L
        val run = item.optLong("RunTimeTicks")
        if (pos <= 0 || run <= pos) return ""
        val min = ((run - pos) / 600_000_000L).coerceAtLeast(1)
        return if (min >= 60) " · ${min / 60}h ${min % 60}m left" else " · ${min}m left"
    }

    private fun publish(context: Context, list: List<Entry>) {
        state.value = list
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject().put("kind", it.kind).put("id", it.id).put("type", it.type).put("title", it.title)
                    .put("poster", it.poster).put("backdrop", it.backdrop).put("at", it.at),
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    private fun read(context: Context): List<Entry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val signedIn = EmbyClient.accounts(context).map { it.kind }.toSet()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.mapNotNull { o ->
            val kind = o.optString("kind")
            if (kind !in signedIn || o.optString("id").isEmpty()) return@mapNotNull null
            Entry(kind, o.optString("id"), o.optString("type"), o.optString("title"), o.optString("poster"), o.optString("backdrop"), o.optLong("at"))
        }
    }

    /** The Home row, or null when nothing is in progress. */
    fun section(list: List<Entry>): ResolvedSection? {
        if (list.isEmpty()) return null
        val kinds = list.map { it.kind }.distinct()
        val where = if (kinds.size == 1) EmbyClient.label(kinds[0]) else "your servers"
        return ResolvedSection(
            id = SECTION_ID,
            sectionType = COLLECTION_POSTERS_SECTION_TYPE,
            title = "Continue watching on $where",
            totalCount = list.size,
            collections = list.map { e ->
                SectionCollectionCard(
                    id = e.kind + SEP + e.id + SEP + e.type,
                    source = SOURCE,
                    title = e.title,
                    posterUrl = e.poster.takeIf { it.isNotBlank() },
                    backdropUrl = e.backdrop.takeIf { it.isNotBlank() },
                    itemCount = 0,
                )
            },
        )
    }

    fun isCard(card: SectionCollectionCard): Boolean = card.source == SOURCE

    /** Plays the card's film or episode from where it stopped (a show opens its page). */
    fun open(context: Context, card: SectionCollectionCard) {
        val parts = card.id.split(SEP)
        if (parts.size < 3) return
        EmbyActivity.open(context, parts[0], parts[1], parts[2], play = parts[2] != "Series")
    }
}
