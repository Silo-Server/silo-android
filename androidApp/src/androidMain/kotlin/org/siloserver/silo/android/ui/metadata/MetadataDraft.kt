package org.siloserver.silo.android.ui.metadata

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.serialization.json.*
import org.siloserver.silo.common.R.string as S

internal enum class Field(val key: String, val label: Int, val lock: Int? = null) {
    Title("title", S.curation_fieldTitle, 0),
    SortTitle("sort_title", S.curation_fieldSortTitle, 0),
    OriginalTitle("original_title", S.curation_fieldOriginalTitle, 0),
    ContentRating("content_rating", S.curation_fieldContentRating, 9),
    Season("season_number", S.curation_fieldSeasonNumber),
    Episode("episode_number", S.curation_fieldEpisodeNumber),
    Tagline("tagline", S.curation_fieldTagline, 1),
    Overview("overview", S.curation_fieldOverview, 1),
    Year("year", S.curation_fieldYear, 13),
    Runtime("runtime", S.curation_fieldRuntime, 7),
    Release("release_date", S.curation_fieldReleaseDate, 13),
    FirstAir("first_air_date", S.curation_fieldFirstAirDate, 13),
    LastAir("last_air_date", S.curation_fieldLastAirDate, 13),
    AirDate("air_date", S.curation_fieldAirDate, 13),
    AirTime("air_time", S.curation_fieldAirTime, 11),
    Timezone("air_timezone", S.curation_fieldAirTimezone, 11),
    Imdb("rating_imdb", S.curation_fieldRatingImdb, 6),
    Tmdb("rating_tmdb", S.curation_fieldRatingTmdb, 6),
    Critic("rating_rt_critic", S.curation_fieldRatingRtCritic, 6),
    Audience("rating_rt_audience", S.curation_fieldRatingRtAudience, 6),
    Genres("genres", S.curation_fieldGenres, 2),
    Studios("studios", S.curation_fieldStudios, 3),
    Networks("networks", S.curation_fieldNetworks, 3),
    Countries("countries", S.curation_fieldCountries, 8),
    ImdbId("imdb_id", S.curation_fieldImdbId),
    TmdbId("tmdb_id", S.curation_fieldTmdbId),
    TvdbId("tvdb_id", S.curation_fieldTvdbId);

    val list get() = this in Genres..Countries
    val date get() = this in Release..AirDate

    fun parse(raw: String): JsonElement? {
        val value = raw.trim()
        return when (this) {
            Year, Runtime -> if (value.isEmpty()) JsonPrimitive(0) else value.toIntOrNull()?.takeIf { it >= 0 }?.let(::JsonPrimitive)
            Season, Episode -> value.toIntOrNull()?.takeIf { it >= 0 }?.let(::JsonPrimitive)
            Imdb, Tmdb -> if (value.isEmpty()) JsonNull else value.replace(',', '.').toDoubleOrNull()
                ?.takeIf { it in 0.0..10.0 }?.let(::JsonPrimitive)
            Critic, Audience -> if (value.isEmpty()) JsonNull else value.toIntOrNull()?.takeIf { it in 0..100 }?.let(::JsonPrimitive)
            Release, FirstAir, LastAir, AirDate, AirTime, Timezone -> JsonPrimitive(value.ifEmpty { null })
            ImdbId, TmdbId, TvdbId -> JsonPrimitive(value)
            else -> JsonPrimitive(raw)
        }
    }
}

internal val lockLabels = mapOf(
    0 to S.curation_titles, 1 to S.curation_overview, 2 to S.curation_fieldGenres,
    3 to S.curation_studios, 6 to S.curation_ratings, 7 to S.curation_fieldRuntime,
    8 to S.curation_countries, 9 to S.curation_fieldContentRating, 10 to S.curation_allImages,
    11 to S.curation_schedule, 13 to S.curation_dates, 14 to S.curation_poster,
    15 to S.curation_backdrop, 16 to S.curation_logo, 17 to S.curation_still,
)

internal fun JsonObject.string(key: String) = get(key)?.jsonPrimitive?.contentOrNull.orEmpty()
private fun JsonObject.locks() = get("locked_fields")?.takeUnless { it == JsonNull }
    ?.jsonArray?.map { it.jsonPrimitive.int }?.toSet().orEmpty()

private fun JsonObjectBuilder.putLocks(key: String, locks: Set<Int>) =
    put(key, JsonArray(locks.sorted().map(::JsonPrimitive)))

internal class MetadataDraft(private val original: JsonObject, slotLocks: Boolean) {
    val type = original.string("type")
    private val parent = type in setOf("movie", "series")
    val fields = Field.entries.filter {
        when (it) {
            Field.Title, Field.Overview -> true
            Field.Runtime -> type == "movie" || type == "episode"
            Field.Release -> type == "movie"
            Field.FirstAir, Field.LastAir, Field.AirTime, Field.Timezone, Field.Networks -> type == "series"
            Field.Season, Field.AirDate -> !parent
            Field.Episode -> type == "episode"
            Field.ImdbId, Field.TmdbId -> type != "season"
            Field.TvdbId -> type == "series" || type == "episode"
            else -> parent
        }
    }
    val supported = fields.mapNotNull { it.lock }.toSet() +
        (if (parent) setOf(10) else emptySet()) + when {
            !slotLocks -> emptySet()
            parent -> setOf(14, 15, 16)
            type == "season" -> setOf(14, 15)
            else -> setOf(17)
        }
    private val initialLocks = original.locks()
    private val overrides = mutableStateMapOf<Int, Boolean>()
    private val edits = mutableStateMapOf<Field, String>()
    private val lists = mutableStateMapOf<Field, List<String>>()

    fun text(field: Field) = edits[field] ?: original.string(field.key)
        .takeUnless { (field == Field.Runtime || field == Field.Year) && it == "0" }.orEmpty()

    fun values(field: Field) = lists[field] ?: originalValues(field)

    private fun originalValues(field: Field) = original[field.key]?.takeUnless { it == JsonNull }
        ?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    fun edit(field: Field, value: String) {
        edits[field] = value
    }

    fun edit(field: Field, values: List<String>) {
        lists[field] = values
    }

    private val changed get() = buildMap<Field, JsonElement> {
        edits.forEach { (field, text) ->
            val parsed = field.parse(text) ?: return@forEach
            if (parsed != field.parse(original.string(field.key))) put(field, parsed)
        }
        lists.forEach { (field, values) ->
            if (values != originalValues(field)) put(field, JsonArray(values.map(::JsonPrimitive)))
        }
    }
    val invalid get() = edits.keys.firstOrNull { it.parse(text(it)) == null }
    private val automatic get() = changed.keys.mapNotNull { it.lock }.toSet()
    // Turning off an automatic lock means nothing once its edit is undone.
    private val removed get() = overrides.filterValues { !it }.keys.filter { it in initialLocks || it in automatic }.toSet()
    private val added get() = automatic + overrides.filterValues { it }.keys - removed
    val locks: Set<Int> get() = mergeLocks(initialLocks)
    val pending = mutableStateMapOf<Field, String>()
    val dirty get() = pending.values.any { it.isNotBlank() } || invalid != null || changed.isNotEmpty() || locks != initialLocks

    fun setLock(id: Int, value: Boolean) {
        require(id in supported)
        if (value == (id in initialLocks || id in automatic)) overrides.remove(id) else overrides[id] = value
    }

    // Rebase only this draft's intent. Other clients can add locks, including
    // newer ids this build has no control for, while the editor is open.
    private fun mergeLocks(latest: Set<Int>): Set<Int> = latest + added - removed

    /**
     * With no [latest], sends single lock changes, for servers that take them.
     * Otherwise replaces the lock list, merged with the one in [latest].
     */
    fun patch(latest: JsonObject?): JsonObject {
        require(invalid == null)
        return buildJsonObject {
            changed.forEach { (field, value) -> put(field.key, value) }
            if (latest == null) {
                if (added.isNotEmpty()) putLocks("lock_fields", added)
                if (removed.isNotEmpty()) putLocks("unlock_fields", removed)
            } else {
                require(latest.string("content_id") == original.string("content_id") && latest.string("type") == type)
                val current = latest.locks()
                val merged = mergeLocks(current)
                if (merged != current) putLocks("locked_fields", merged)
            }
        }
    }
}
