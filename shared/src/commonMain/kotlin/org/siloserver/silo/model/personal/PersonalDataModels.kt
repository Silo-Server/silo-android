package org.siloserver.silo.model.personal

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.QueryDefinition

/**
 * Favorite items reuse [BrowseItem] from the catalog models.
 * This typealias makes intent clear at call sites.
 */
typealias FavoriteItem = BrowseItem

@Serializable
data class Collection(
    val id: String,
    @SerialName("profile_id") val profileId: String? = null,
    @SerialName("creator_profile_id") val creatorProfileId: String? = null,
    val name: String,
    val description: String? = null,
    @SerialName("collection_type") val collectionType: String = "manual",
    @SerialName("is_shared") val isShared: Boolean = false,
    @SerialName("allowed_profile_ids") val allowedProfileIds: List<String> = emptyList(),
    @SerialName("query_definition") val queryDefinition: QueryDefinition? = null,
    @SerialName("sort_config") val sortConfig: Map<String, JsonElement>? = null,
    @SerialName("sort_order") val sortOrder: Int = 0,
    @SerialName("group_id") val groupId: String? = null,
    @SerialName("item_count") val itemCount: Int? = null,
    @SerialName("include_in_server_collections") val includeInServerCollections: Boolean? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("poster_thumbhash") val posterThumbhash: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    /** Absent unless the server marked membership for a particular title. */
    val contains: Boolean? = null,
)

@Serializable
data class CollectionGroup(
    val id: String,
    val name: String,
    val slug: String = "",
    @SerialName("default_sort_mode") val defaultSortMode: String = "manual",
    @SerialName("sort_order") val sortOrder: Int = 0,
)

@Serializable
data class CreateCollectionRequest(
    val name: String,
    @SerialName("collection_type") val collectionType: String? = null,
    @SerialName("is_shared") val isShared: Boolean? = null,
    @SerialName("allowed_profile_ids") val allowedProfileIds: List<String>? = null,
    @SerialName("query_definition") val queryDefinition: QueryDefinition? = null,
    @SerialName("sort_config") val sortConfig: Map<String, JsonElement>? = null
)

@Serializable
data class UpdateCollectionRequest(
    val name: String? = null,
    val description: String? = null,
    @SerialName("is_shared") val isShared: Boolean? = null,
    @SerialName("allowed_profile_ids") val allowedProfileIds: List<String>? = null,
    @SerialName("query_definition") val queryDefinition: QueryDefinition? = null,
    @SerialName("sort_config") val sortConfig: Map<String, JsonElement>? = null,
    @SerialName("include_in_server_collections") val includeInServerCollections: Boolean? = null,
    // group_id deliberately omitted — use [CollectionApi.moveCollectionToGroup]
    // so the JSON `null` literal is preserved (the shared Json drops nulls).
)

@Serializable
data class CreateCollectionGroupRequest(
    val name: String,
    val slug: String? = null,
    @SerialName("default_sort_mode") val defaultSortMode: String? = null,
)

@Serializable
data class UpdateCollectionGroupRequest(
    val name: String? = null,
    val slug: String? = null,
    @SerialName("default_sort_mode") val defaultSortMode: String? = null,
)

@Serializable
data class ReorderCollectionsRequest(
    @SerialName("ordered_ids") val orderedIds: List<String>,
    @SerialName("group_id") val groupId: String? = null,
)

@Serializable
data class ReorderCollectionGroupsRequest(
    @SerialName("ordered_ids") val orderedIds: List<String>,
)

@Serializable
data class SyncProgressItem(
    @SerialName("media_item_id") val mediaItemId: String,
    val position: Double,
    val duration: Double,
    @SerialName("force_overwrite") val forceOverwrite: Boolean = false
)

@Serializable
data class UserLibrary(
    val id: Int,
    val name: String,
    val type: String,
    @SerialName("sort_order") val sortOrder: Int = 0,
    @SerialName("poster_url") val posterUrl: String? = null,
    /** Box sets exist for this library (search, box set pages, movie rows); false on servers without box sets. */
    @SerialName("box_sets_enabled") val boxSetsEnabled: Boolean = false,
    /** What a library of type `books` holds, `audiobook` and `ebook`; empty on other libraries. */
    @SerialName("book_formats") val bookFormats: List<String> = emptyList(),
)

@Serializable
data class CollectionsResponse(
    @SerialName("items") val collections: List<Collection>,
    val groups: List<CollectionGroup> = emptyList(),
)
