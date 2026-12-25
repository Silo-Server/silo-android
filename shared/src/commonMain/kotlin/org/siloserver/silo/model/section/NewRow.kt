package org.siloserver.silo.model.section

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** A row to add to a page: a recipe with its options, or one or more collections. */
data class NewRow(
    val sectionType: String,
    val title: String,
    val config: JsonObject,
    val itemLimit: Int = DEFAULT_ITEM_LIMIT,
    val featured: Boolean = false,
) {
    /** Whether [row] shows the same titles, whatever its name and size. */
    fun matches(row: ProfileSectionSetting) =
        row.sectionType == sectionType && source(row.config.orEmpty()) == source(config)

    /** What decides a row's titles. The server notes more in a collection's row, such as the template it came from. */
    private fun source(config: Map<String, JsonElement>) =
        if (sectionType == "collection") config.filterKeys { it in RowCollection.ID_KEYS } else config

    /** The hidden row that Add shows again, as it is this one in every way. */
    fun hiddenTwin(rows: List<ProfileSectionSetting>): ProfileSectionSetting? = rows.firstOrNull {
        it.hidden && matches(it) && it.title.equals(title, ignoreCase = true) && it.itemLimit == itemLimit && it.featured == featured
    }

    companion object {
        const val DEFAULT_ITEM_LIMIT = 20

        /** The server refuses a longer title, though a collection's name can be any length. */
        const val MAX_TITLE_LENGTH = 200

        /** The most collections one row takes; the server refuses more. */
        const val MAX_COLLECTIONS = 30

        fun of(collection: RowCollection) = NewRow("collection", collection.title, collection.reference)

        /** One row that shows each of [collections] as a poster. */
        fun of(collections: List<RowCollection>, title: String) =
            NewRow("collection_posters", title, JsonObject(mapOf("collections" to JsonArray(collections.map { it.reference }))))
    }
}

/** A collection a row can show. [libraryName] is null for one of the profile's own. */
data class RowCollection(
    val id: String,
    val isUserCollection: Boolean,
    val title: String,
    val libraryName: String?,
    val itemCount: Int?,
    val posterUrl: String?,
    val posterThumbhash: String?,
) {
    /** How a row's config names this collection. */
    val reference = JsonObject(mapOf((if (isUserCollection) USER_ID_KEY else LIBRARY_ID_KEY) to JsonPrimitive(id)))

    companion object {
        private const val USER_ID_KEY = "user_collection_id"
        private const val LIBRARY_ID_KEY = "library_collection_id"
        val ID_KEYS = setOf(USER_ID_KEY, LIBRARY_ID_KEY)
    }
}

/** What Add Row lets a viewer choose about a recipe, on top of what the preset fixes. */
data class RecipeOptions(
    val libraryIds: Set<Int> = emptySet(),
    /** movie, series or audiobook; null for every kind. */
    val mediaType: String? = null,
    /** A sort key and direction, such as `title:asc`; null for the server's own order. */
    val sort: String? = null,
    val lookbackDays: Int = 30,
    val maxMinutes: Int = 95,
    val milestoneYears: Int = 5,
    val genre: String = "",
    val rotates: Boolean = true,
    /** daily, weekly or monthly. */
    val cadence: String = "weekly",
    /** The person or studio a spotlight that doesn't rotate stays on. */
    val subject: String = "",
    val holidays: Set<String> = HOLIDAYS.toSet(),
) {
    /** False while the row would have nothing to show. */
    fun isComplete(type: String, preset: RecipePreset): Boolean = when {
        type == "editorial_spotlight" && preset.choosesSubject -> rotates || subject.isNotBlank()
        type == "seasonal_themed" && preset.choosesHolidays -> holidays.isNotEmpty()
        else -> true
    }

    fun config(type: String, preset: RecipePreset): JsonObject {
        val config = preset.defaultParams.toMutableMap<String, JsonElement>()
        fun set(key: String, value: String?) {
            if (value == null) config.remove(key) else config[key] = JsonPrimitive(value)
        }
        if (type in LIBRARY_FILTERED && libraryIds.isNotEmpty()) {
            config["filter_library_ids"] = JsonArray(libraryIds.sorted().map { JsonPrimitive(it) })
        }
        when (type) {
            "trending_discover" -> set("filter_type", mediaType)
            "watchlist", "favorites" -> {
                set("filter_type", mediaType)
                if (sort != null) {
                    set("sort", sort.substringBefore(':'))
                    set("order", sort.substringAfter(':'))
                }
            }
            "returning_shows" -> config["lookback_days"] = JsonPrimitive(lookbackDays)
            "short_watches" -> config["max_minutes"] = JsonPrimitive(maxMinutes)
            "anniversaries" -> config["milestone_years"] = JsonPrimitive(milestoneYears)
            "taste_match" -> set("genre", genre.trim().ifEmpty { null })
            "editorial_spotlight" -> if (preset.choosesSubject) {
                config["auto_rotate"] = JsonPrimitive(rotates)
                set("rotation_cadence", cadence.takeIf { rotates })
                set("subject", subject.trim().takeUnless { rotates })
            }
            "seasonal_themed" -> if (preset.choosesHolidays) {
                config["enabled_themes"] = JsonArray(HOLIDAYS.filter { it in holidays }.map { JsonPrimitive(it) })
            }
        }
        return JsonObject(config)
    }

    companion object {
        /** The holidays a Seasonal Picks row can follow, in the order the row stores them. */
        val HOLIDAYS = listOf(
            "halloween", "christmas", "new_year", "valentines", "st_patricks", "easter", "thanksgiving",
            "summer_blockbuster", "saturday_morning",
        )
        val LIBRARY_FILTERED = setOf("recently_added", "recently_released", "watchlist", "favorites")

        /** The options [preset] starts from. */
        fun of(preset: RecipePreset): RecipeOptions {
            fun value(key: String) = preset.defaultParams[key] as? JsonPrimitive
            val start = RecipeOptions()
            return start.copy(
                lookbackDays = value("lookback_days")?.intOrNull ?: start.lookbackDays,
                maxMinutes = value("max_minutes")?.intOrNull ?: start.maxMinutes,
                milestoneYears = value("milestone_years")?.intOrNull ?: start.milestoneYears,
                rotates = value("auto_rotate")?.booleanOrNull ?: start.rotates,
                cadence = value("rotation_cadence")?.contentOrNull ?: start.cadence,
            )
        }
    }
}

/** False for a spotlight on a fixed era. */
val RecipePreset.choosesSubject: Boolean get() = "subject" !in defaultParams

/** False for Family Movie Night, which follows the week and not the calendar. */
val RecipePreset.choosesHolidays: Boolean
    get() = (defaultParams["enabled_themes"] as? JsonArray)?.any { (it as? JsonPrimitive)?.content in RecipeOptions.HOLIDAYS } == true
