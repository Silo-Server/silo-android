package org.siloserver.silo.repository

import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.model.personal.Collection
import org.siloserver.silo.model.personal.CollectionGroup
import org.siloserver.silo.model.personal.CollectionsResponse
import org.siloserver.silo.model.personal.CreateCollectionGroupRequest
import org.siloserver.silo.model.personal.CreateCollectionRequest
import org.siloserver.silo.model.personal.ReorderCollectionGroupsRequest
import org.siloserver.silo.model.personal.ReorderCollectionsRequest
import org.siloserver.silo.model.personal.UpdateCollectionGroupRequest
import org.siloserver.silo.model.personal.UpdateCollectionRequest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.map
import org.siloserver.silo.network.apiv2.invalidResponse
import org.siloserver.silo.network.api.CollectionContinuation
import org.siloserver.silo.network.api.CollectionItemsPage
import org.siloserver.silo.network.api.CollectionApi
import org.siloserver.silo.network.api.CollectionEditor
import org.siloserver.silo.network.api.CollectionOrder

class CollectionRepository(
    private val collectionApi: CollectionApi,
) {
    suspend fun capabilities() = collectionApi.capabilities()
    suspend fun getCollection(id: String) = collectionApi.getCollection(id)
    suspend fun getGroup(id: String) = collectionApi.getGroup(id)
    suspend fun getGroupsOrder() = collectionApi.getGroupsOrder()
    suspend fun getCollectionsOrder(groupId: String? = null) = collectionApi.getCollectionsOrder(groupId)
    suspend fun getItemsOrder(id: String) = collectionApi.getItemsOrder(id)

    suspend fun reorderItems(id: String, orderedIds: List<String>, editor: CollectionEditor<CollectionOrder>) =
        collectionApi.reorderItems(id, orderedIds, editor)

    /** Whether the active profile made [row]. Only its creator can change a collection. */
    suspend fun isOwn(row: Collection): Boolean =
        collectionApi.captureProfile()?.let { row.isOwnedBy(it.profileId) } == true

    /** Keep the original profile through list, create and membership writes, including retries. */
    suspend fun picker(contentId: String): Picker? {
        if (contentId.isBlank()) return null
        return collectionApi.captureProfile()?.let { Picker(it, contentId) }
    }

    /** A [Picker] without a title, for making an empty collection for the profile active now. */
    suspend fun newCollection(): Picker? = collectionApi.captureProfile()?.let { Picker(it, contentId = null) }

    inner class Picker internal constructor(private val owner: AuthScopeSnapshot, private val contentId: String?) {
        private fun editable(row: Collection): Boolean {
            return row.id.isNotBlank() && row.collectionType == "manual" && row.isOwnedBy(owner.profileId)
        }

        private var writable = false
        private fun unavailable() = ApiResult.Error(403, "collections_unavailable", "")

        suspend fun load(): ApiResult<List<Collection>> {
            writable = false
            val marked = when (val result = collectionApi.capabilities(owner)) {
                is ApiResult.Success -> {
                    if (!result.data.allowed || result.data.state != "available") return unavailable()
                    result.data.containsItem
                }
                // Servers predating capability discovery still support the plain list.
                is ApiResult.Error -> if (result.code in listOf(404, 405, 501)) false else return result
                is ApiResult.NetworkError -> return result
            }
            return loadRows(marked).also { writable = it is ApiResult.Success }
        }

        private suspend fun loadRows(containsItem: Boolean): ApiResult<List<Collection>> {
            if (contentId == null) return collectionApi.listCollections(owner).map { it.collections.filter(::editable) }
            if (containsItem) {
                val marked = collectionApi.listCollections(owner, containsItem = contentId)
                when (marked) {
                    is ApiResult.Success -> return ApiResult.Success(marked.data.collections.filter(::editable))
                    is ApiResult.Error -> if (marked.code !in listOf(400, 422, 501)) return marked
                    is ApiResult.NetworkError -> return marked
                }
            }
            val members = collectionApi.catalogMembership(owner, contentId)
            return collectionApi.listCollections(owner).map { response ->
                response.collections.filter(::editable).map { it.copy(contains = members?.contains(it.id)) }
            }
        }

        suspend fun create(name: String): ApiResult<Collection> {
            if (!writable) return unavailable()
            val created = collectionApi.createCollection(CreateCollectionRequest(name, "manual"), owner)
            if (created is ApiResult.Success && !editable(created.data)) return invalidResponse()
            return created
        }

        suspend fun setMembership(row: Collection, add: Boolean): ApiResult<Unit> {
            if (!writable) return unavailable()
            if (contentId == null || !editable(row)) return invalidResponse()
            return if (add) collectionApi.addItem(row.id, contentId, owner)
            else collectionApi.removeItem(row.id, contentId, owner)
        }
    }

    /** Lists all collections and their groups for the current user. */
    suspend fun listCollections(): ApiResult<CollectionsResponse> =
        collectionApi.listCollections()

    /** Creates a new collection with the given name and optional type. */
    suspend fun createCollection(
        name: String,
        collectionType: String? = null,
    ): ApiResult<Collection> =
        collectionApi.createCollection(
            CreateCollectionRequest(name = name, collectionType = collectionType),
        )

    /** Updates an existing collection. */
    suspend fun updateCollection(
        id: String,
        request: UpdateCollectionRequest,
        editor: CollectionEditor<Collection>,
    ): ApiResult<Collection> =
        collectionApi.updateCollection(id, request, editor)

    /** Deletes a collection by ID. */
    suspend fun deleteCollection(id: String, editor: CollectionEditor<*>): ApiResult<Unit> =
        collectionApi.deleteCollection(id, editor)

    /** Lists items in a collection with pagination. */
    suspend fun getItems(
        collectionId: String,
        continuation: CollectionContinuation? = null,
        limit: Int = 40,
        libraryId: Int? = null,
    ): ApiResult<CollectionItemsPage> =
        collectionApi.getCollectionItems(collectionId, continuation, limit, libraryId)

    /** Adds an item to a collection. */
    suspend fun addItem(collectionId: String, itemId: String): ApiResult<Unit> =
        collectionApi.addItem(collectionId, itemId)

    /** Removes an item from a collection. */
    suspend fun removeItem(collectionId: String, itemId: String): ApiResult<Unit> =
        collectionApi.removeItem(collectionId, itemId)

    /** Moves a collection into a group (or to Ungrouped when [groupId] is null). */
    suspend fun moveCollectionToGroup(id: String, groupId: String?, editor: CollectionEditor<Collection>): ApiResult<Collection> =
        collectionApi.moveCollectionToGroup(id, groupId, editor)

    // --- Groups ---

    suspend fun createGroup(name: String): ApiResult<CollectionGroup> =
        collectionApi.createGroup(CreateCollectionGroupRequest(name = name))

    suspend fun renameGroup(id: String, name: String, editor: CollectionEditor<CollectionGroup>): ApiResult<CollectionGroup> =
        collectionApi.updateGroup(id, UpdateCollectionGroupRequest(name = name), editor)

    suspend fun deleteGroup(id: String, editor: CollectionEditor<*>): ApiResult<Unit> =
        collectionApi.deleteGroup(id, editor)

    suspend fun reorderGroups(orderedIds: List<String>, editor: CollectionEditor<CollectionOrder>): ApiResult<Unit> =
        collectionApi.reorderGroups(ReorderCollectionGroupsRequest(orderedIds = orderedIds), editor)

    suspend fun reorderCollections(orderedIds: List<String>, editor: CollectionEditor<CollectionOrder>, groupId: String? = null): ApiResult<Unit> =
        collectionApi.reorderCollections(
            ReorderCollectionsRequest(orderedIds = orderedIds, groupId = groupId), editor
        )
}

private fun Collection.isOwnedBy(viewerProfileId: String?): Boolean {
    val creator = creatorProfileId?.takeIf { it.isNotBlank() } ?: profileId
    // Before shared collections, the list only contained the viewer's own rows.
    return creator == viewerProfileId || (creator.isNullOrBlank() && !isShared)
}
