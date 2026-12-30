package org.siloserver.silo.network.apiv2

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.siloserver.silo.model.catalog.ItemCollections
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.model.catalog.AudiobookGroup
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogBoxSet
import org.siloserver.silo.model.catalog.CatalogBoxSetDetail
import org.siloserver.silo.model.catalog.CatalogEffectiveSort
import org.siloserver.silo.network.ArtworkWidths
import org.siloserver.silo.network.AuthScopeSnapshot

/** The same query is retained for every page; only its opaque cursor changes. */
@Serializable
data class CatalogQueryV2(
    val source: String = "query",
    val scope: String? = null,
    @SerialName("library_id") val libraryId: String? = null,
    @SerialName("collection_id") val collectionId: String? = null,
    @SerialName("person_id") val personId: String? = null,
    @SerialName("section_id") val sectionId: String? = null,
    val type: String? = null,
    val q: String? = null,
    @SerialName("name_prefix") val namePrefix: String? = null,
    val match: String? = null,
    val groups: List<CatalogRuleGroupV2> = emptyList(),
    val sort: String? = null,
    val order: String? = null,
    val group: String? = null,
    @SerialName("query_limit") val queryLimit: Int? = null,
    @SerialName("skip_total") val skipTotal: Boolean = false,
    val limit: Int = 50,
)

/**
 * `POST /api/v2/catalog/letters`: the scope and rules of a query-source
 * browse, which the server always counts in title order.
 */
@Serializable
data class CatalogLettersQueryV2(
    @SerialName("library_id") val libraryId: String? = null,
    val type: String? = null,
    val match: String? = null,
    val groups: List<CatalogRuleGroupV2> = emptyList(),
    val order: String? = null,
)

/**
 * Where each letter's titles sit in a title-ordered browse, for jumping to a
 * letter. Positions are zero-based and count in the browse's order.
 */
@Serializable
data class CatalogLettersV2(
    val total: Int,
    /** Letters with at least one title, in list order. */
    val letters: List<Letter> = emptyList(),
    /**
     * Blocks of consecutive titles under one letter, covering the whole list.
     * A collation can sort some of a letter's titles apart from the rest, so a
     * position's letter comes from these rather than from [letters].
     */
    val runs: List<Run> = emptyList(),
) {
    /** A to Z, or `#` for digits, symbols and other scripts. */
    @Serializable
    data class Letter(val letter: String, val count: Int, val position: Int)

    @Serializable
    data class Run(val letter: String, val position: Int)

    /** The first position of [letter], or null when no title files under it. */
    fun position(of: String): Int? = letters.firstOrNull { it.letter == of }?.position

    /** The letter whose titles the list shows at [position]. */
    fun letterAt(position: Int): String? = runs.lastOrNull { it.position <= position }?.letter
}

@Serializable
data class CatalogRuleGroupV2(val match: String, val rules: List<CatalogRuleV2>)
@Serializable
data class CatalogRuleV2(val field: String, val op: String, val value: JsonElement)

@Serializable
data class CatalogSearchDiagnosticsV2(
    val provider: String,
    val mode: String,
    @SerialName("semantic_used") val semanticUsed: Boolean,
    @SerialName("fallback_reason") val fallbackReason: String? = null,
    @SerialName("result_window_limit") val resultWindowLimit: Int? = null,
    @SerialName("session_expires_at") val sessionExpiresAt: String? = null,
    @SerialName("index_pending_updates") val indexPendingUpdates: Int? = null,
)

@Serializable
data class CatalogSearchCapabilitiesV2(
    val revision: String,
    val state: String,
    /** A server with search unconfigured can omit the provider. */
    val provider: String = "",
    /** People search accepts `media_scope` and filters credits by viewer access. */
    @SerialName("people_media_scope") val peopleMediaScope: Boolean = false,
    @SerialName("result_window_limit") val resultWindowLimit: Int? = null,
    @SerialName("session_ttl_seconds") val sessionTTLSeconds: Int? = null,
    @SerialName("max_sessions_per_account") val maxSessionsPerAccount: Int? = null,
    /** `listCatalogItemCollections` exists: a title page can show the collections holding it. */
    @SerialName("item_collections") val itemCollections: Boolean = false,
    @SerialName("items_batch") val itemsBatch: Boolean = false,
    val allowed: Boolean? = null,
)

/**
 * A `listCatalogItemCollections` body. Both members are required on the wire;
 * a card this client can't open is left out, as on Home.
 */
internal fun decodeItemCollectionsV2(body: JsonObject): ItemCollections {
    val cards = body["items"] as? JsonArray ?: throw IllegalArgumentException("Missing collection items.")
    val preview = body["preview_items"] as? JsonArray ?: throw IllegalArgumentException("Missing preview items.")
    return ItemCollections(
        cards = decodeCollectionCardsV2(cards),
        preview = SiloJson.decodeFromJsonElement<List<BrowseItem>>(preview).filter { it.contentId.isNotBlank() },
    )
}

@Serializable
internal data class CatalogPageWireV2(
    val items: List<BrowseItem>,
    val page: PageInfo,
    val total: Int,
    @SerialName("total_exact") val totalExact: Boolean,
    @SerialName("window_cursor") val windowCursor: String,
    @SerialName("effective_sort") val effectiveSort: CatalogEffectiveSort? = null,
    @SerialName("search_diagnostics") val searchDiagnostics: CatalogSearchDiagnosticsV2? = null,
)

@Serializable
internal data class CatalogBoxSetListWireV2(val items: List<CatalogBoxSet>)

/** getCatalogBoxSet: the box set's own fields beside its movies. */
@Serializable
internal data class CatalogBoxSetDetailWireV2(
    val id: String,
    @SerialName("library_id") val libraryId: String,
    val title: String,
    val overview: String? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("poster_thumbhash") val posterThumbhash: String? = null,
    @SerialName("backdrop_url") val backdropUrl: String? = null,
    @SerialName("backdrop_thumbhash") val backdropThumbhash: String? = null,
    @SerialName("movie_count") val movieCount: Int,
    @SerialName("played_count") val playedCount: Int,
    @SerialName("first_year") val firstYear: Int? = null,
    @SerialName("last_year") val lastYear: Int? = null,
    val items: List<BrowseItem>,
) {
    fun toDomain() = CatalogBoxSetDetail(
        CatalogBoxSet(id, libraryId, title, overview, posterUrl, posterThumbhash, backdropUrl, backdropThumbhash,
            movieCount, playedCount, firstYear, lastYear),
        items,
    )
}

/** getCatalogItemBoxSet: `{"box_set": ...}`, or `{}` for a movie in no box set. */
@Serializable
internal data class CatalogItemBoxSetWireV2(@SerialName("box_set") val boxSet: CatalogBoxSetDetailWireV2? = null)

/**
 * Not persisted: a cursor belongs to the query, operation, viewer and artwork
 * widths that read it.
 */
class CatalogContinuationV2 internal constructor(
    internal val requestKey: String,
    internal val cursor: String,
    internal val scope: AuthScopeSnapshot?,
    internal val seen: Set<String>,
    internal val widths: ArtworkWidths? = null,
)

data class CatalogPageV2<T>(
    val items: List<T>,
    val total: Int,
    val totalExact: Boolean,
    val continuation: CatalogContinuationV2?,
    val effectiveSort: CatalogEffectiveSort? = null,
    val searchDiagnostics: CatalogSearchDiagnosticsV2? = null,
    /** Opaque seed for explicit window jumps; never an offset or timestamp. */
    val windowCursor: String? = null,
)

@Serializable
internal data class AudiobookGroupsWireV2(
    val items: List<AudiobookGroup>,
    val page: PageInfo,
    val total: Int,
    @SerialName("total_exact") val totalExact: Boolean,
)

@Serializable
data class CatalogTechnicalFiltersV2(
    val resolutions: List<String>,
    @SerialName("audio_languages") val audioLanguages: List<String>,
    @SerialName("subtitle_languages") val subtitleLanguages: List<String>,
)

@Serializable
data class CatalogFiltersV2(
    val genres: List<String>, val studios: List<String>, val networks: List<String>,
    val countries: List<String>,
    @SerialName("original_languages") val originalLanguages: List<String>,
    @SerialName("content_ratings") val contentRatings: List<String>,
    val authors: List<String>, val narrators: List<String>, val series: List<String>,
    val technical: CatalogTechnicalFiltersV2? = null,
)

@Serializable
data class LibraryCollectionCardV2(
    val id: String, val title: String,
    @SerialName("poster_url") val posterUrl: String,
    @SerialName("poster_thumbhash") val posterThumbhash: String? = null,
    @SerialName("item_count") val itemCount: Int,
    val featured: Boolean = false,
    @SerialName("creator_profile_id") val creatorProfileId: String? = null,
)

@Serializable
data class CuratedCollectionV2(
    val id: String, val title: String,
    @SerialName("library_id") val libraryId: String,
    @SerialName("library_ids") val libraryIds: List<String>,
    @SerialName("collection_type") val collectionType: String,
    @SerialName("poster_url") val posterUrl: String,
    @SerialName("poster_thumbhash") val posterThumbhash: String? = null,
    @SerialName("item_count") val itemCount: Int,
    @SerialName("sort_order") val sortOrder: Int,
    @SerialName("group_id") val groupId: String? = null,
)

@Serializable
data class LibraryCollectionGroupV2(
    val id: String, val name: String, val kind: String,
    @SerialName("sort_mode") val sortMode: String,
    @SerialName("sort_order") val sortOrder: Int,
    val collections: List<LibraryCollectionCardV2>,
)
@Serializable
data class LibraryCollectionUngroupedV2(
    @SerialName("sort_order") val sortOrder: Int,
    val collections: List<LibraryCollectionCardV2>,
)
@Serializable
data class LibraryCollectionTabV2(
    @SerialName("library_id") val libraryId: String,
    val collections: List<CuratedCollectionV2>,
    val groups: List<LibraryCollectionGroupV2>,
    val ungrouped: LibraryCollectionUngroupedV2? = null,
)

/** Scope retained by a facet picker; absent scopes are never guessed. */
data class CatalogFacetScopeV2(val libraryId: String? = null, val source: String? = null, val collectionId: String? = null)
@Serializable
data class CatalogFacetMatchesV2(val matches: List<String>, @SerialName("has_more") val hasMore: Boolean)
