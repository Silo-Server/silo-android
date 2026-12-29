package org.siloserver.silo.android.ui.screens.collections

import org.siloserver.silo.catalog.LIBRARY_MEDIA_SCOPES
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.detailedErrorText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.personal.Collection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.isExpiredCursor
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.network.map
import org.siloserver.silo.network.api.CollectionContinuation
import org.siloserver.silo.network.api.CollectionEditor
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.repository.SectionRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR

data class CollectionDetailUiState(
    val collection: Collection? = null,
    /** The collection's name; null until it loads, when the screen shows a generic title. */
    val title: String? = null,
    val items: List<BrowseItem> = emptyList(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isRefreshing: Boolean = false,
    val error: UiText? = null,
    /** A later page failed; the titles stay and paging can be retried. */
    val loadMoreError: UiText? = null,
    val hasMore: Boolean = false,
    val total: Int = 0,
    val showDeleteConfirm: Boolean = false,
    val isDeleting: Boolean = false,
    val deleted: Boolean = false,
    val canManage: Boolean = true,
)

class CollectionDetailViewModel(
    private val collectionRepository: CollectionRepository,
    private val sectionRepository: SectionRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CollectionDetailUiState())
    val uiState: StateFlow<CollectionDetailUiState> = _uiState.asStateFlow()

    private var pagingJob: kotlinx.coroutines.Job? = null
    private var libraryContinuation: CatalogContinuationV2? = null
    private var continuation: CollectionContinuation? = null
    private var deleteEditor: CollectionEditor<Collection>? = null
    private var collectionId: String = ""
    val libraryId: Int? = savedStateHandle.get<String>("libraryId")?.toIntOrNull()
    private val collectionSource: String? = savedStateHandle.get<String>("source")
    private val mediaScope = savedStateHandle.get<String>("mediaScope")?.takeIf { it in LIBRARY_MEDIA_SCOPES }

    /**
     * The library to limit the titles to. A collection shows all of its titles
     * wherever it is opened from; only a mixed library's Movies or Series view
     * stays within that library, as on Android TV and iPhone.
     */
    private val itemsLibraryId: Int? = libraryId.takeIf { mediaScope != null }
    private val isLibraryUserCollection: Boolean
        get() = libraryId != null && collectionSource == "user_collection"

    /** Whether this is somebody's own collection rather than one of the server's. */
    val isUserCollection: Boolean get() = libraryId == null || isLibraryUserCollection

    /**
     * The shuffle scope this collection is: a library's server collection or a
     * user collection. Null in a Movies- or Series-scoped view: a shuffle
     * request carries no media type or library, so it would draw from both.
     */
    val shuffleScopeKind: org.siloserver.silo.model.shuffle.ShuffleScopeKind?
        get() = if (mediaScope != null) {
            null
        } else if (isUserCollection) {
            org.siloserver.silo.model.shuffle.ShuffleScopeKind.USER_COLLECTION
        } else {
            org.siloserver.silo.model.shuffle.ShuffleScopeKind.LIBRARY_COLLECTION
        }

    private val pageSize = 40

    fun initialize(id: String) {
        if (collectionId == id) return
        collectionId = id
        loadCollectionDetails()
    }

    private fun loadCollectionDetails() {
        if (libraryId != null) {
            loadLibraryCollectionDetails(libraryId)
            return
        }

        pagingJob?.cancel()
        pagingJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, isLoadingMore = false, error = null, loadMoreError = null, canManage = true) }

            // Load collection metadata from the list
            when (val collectionsResult = collectionRepository.listCollections()) {
                is ApiResult.Success -> {
                    val collection = collectionsResult.data.collections.find { it.id == collectionId }
                    _uiState.update {
                        it.copy(
                            collection = collection,
                            title = collection?.name,
                        )
                    }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    // Non-fatal: we can still show items
                }
            }

            // Load items
            when (val result = collectionRepository.getItems(collectionId, limit = pageSize).map { continuation = it.continuation; it.catalog }) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            items = result.data.items,
                            total = result.data.total,
                            hasMore = result.data.hasMore,
                            isLoading = false,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(isLoading = false, error = result.errorText(CommonR.string.collections_error_loadItems))
                    }
                }
                is ApiResult.NetworkError -> {
                    _uiState.update {
                        it.copy(isLoading = false, error = UiText.Res(CommonR.string.catalog_error_networkPleaseCheck))
                    }
                }
            }
        }
    }

    private fun loadLibraryCollectionDetails(libraryId: Int) {
        pagingJob?.cancel()
        pagingJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isLoadingMore = false,
                    error = null,
                    loadMoreError = null,
                    canManage = false,
                )
            }

            when (val collectionsResult = sectionRepository.getLibraryCollections(libraryId)) {
                is ApiResult.Success -> {
                    val collection = collectionsResult.data.find { it.id == collectionId }
                    _uiState.update {
                        it.copy(
                            title = collection?.name,
                            total = collection?.itemCount ?: it.total,
                        )
                    }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    // Non-fatal: item load can still succeed.
                }
            }

            val itemsResult = if (isLibraryUserCollection && mediaScope == null) {
                collectionRepository.getItems(collectionId, limit = pageSize).map {
                    continuation = it.continuation
                    it.catalog
                }
            } else {
                sectionRepository.getLibraryCollectionItems(
                    collectionId,
                    limit = pageSize,
                    mediaType = mediaScope,
                    libraryId = itemsLibraryId,
                    source = if (isLibraryUserCollection) "user_collection" else "library_collection",
                ).map {
                    libraryContinuation = it.continuation
                    it
                }
            }
            when (val result = itemsResult) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            items = result.data.items,
                            total = result.data.total,
                            hasMore = result.data.hasMore,
                            isLoading = false,
                            error = null,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = result.errorText(CommonR.string.collections_error_loadCollectionItems),
                        )
                    }
                }
                is ApiResult.NetworkError -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = result.detailedErrorText(),
                        )
                    }
                }
            }
        }
    }

    fun loadMore() {
        val current = _uiState.value
        if (current.isLoading || current.isRefreshing || current.isLoadingMore || !current.hasMore || current.error != null) return
        if (continuation == null && libraryContinuation == null) return loadCollectionDetails()

        pagingJob?.cancel()
        pagingJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingMore = true, loadMoreError = null) }
            // Library paging is migrated separately; personal collections use opaque cursors.
            val result = if (libraryId != null && (!isLibraryUserCollection || mediaScope != null)) {
                sectionRepository.getLibraryCollectionItems(
                    collectionId,
                    continuation = libraryContinuation,
                    limit = pageSize,
                    mediaType = mediaScope,
                    libraryId = itemsLibraryId,
                    source = if (isLibraryUserCollection) "user_collection" else "library_collection",
                ).map { libraryContinuation = it.continuation; it }
            } else {
                collectionRepository.getItems(
                    collectionId,
                    continuation = continuation,
                    limit = pageSize,
                ).map { continuation = it.continuation; it.catalog }
            }
            when (result) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            items = it.items + result.data.items,
                            total = result.data.total,
                            hasMore = result.data.hasMore,
                            isLoadingMore = false,
                        )
                    }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    if (result.isExpiredCursor) {
                        continuation = null
                        libraryContinuation = null
                    }
                    _uiState.update { it.copy(isLoadingMore = false, loadMoreError = result.errorText(CommonR.string.collections_error_loadMore)) }
                }
            }
        }
    }

    fun onMembershipChanged(id: String) {
        if (id != collectionId || (libraryId != null && !isLibraryUserCollection)) return
        refresh()
    }

    fun refresh() {
        // A missing title means the last read of the collection itself failed.
        if (libraryId != null || _uiState.value.title == null) {
            loadCollectionDetails()
            return
        }
        pagingJob?.cancel()
        pagingJob = viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true, isLoadingMore = false, loadMoreError = null) }
            when (val result = collectionRepository.getItems(collectionId, limit = pageSize).map { continuation = it.continuation; it.catalog }) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            items = result.data.items,
                            total = result.data.total,
                            hasMore = result.data.hasMore,
                            isRefreshing = false,
                            error = null,
                        )
                    }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    _uiState.update { it.copy(isRefreshing = false, error = result.errorText(CommonR.string.collections_error_reload)) }
                }
            }
        }
    }

    fun removeItem(itemId: String) {
        if (libraryId != null) return
        viewModelScope.launch {
            val result = collectionRepository.removeItem(collectionId, itemId)
            if (result !is ApiResult.Success) {
                _uiState.update { it.copy(error = result.errorText(CommonR.string.collections_error_removeItem)) }
                return@launch
            }
            _uiState.update { state ->
                state.copy(
                    items = state.items.filter { it.contentId != itemId },
                    total = (state.total - 1).coerceAtLeast(0),
                )
            }
        }
    }

    fun showDeleteConfirm() {
        if (libraryId != null) return
        viewModelScope.launch {
            when (val result = collectionRepository.getCollection(collectionId)) {
                is ApiResult.Success -> {
                    deleteEditor = result.data
                    _uiState.update { it.copy(showDeleteConfirm = true, error = null) }
                }
                else -> _uiState.update { it.copy(error = result.errorText(CommonR.string.collections_error_load)) }
            }
        }
    }

    fun hideDeleteConfirm() {
        _uiState.update { it.copy(showDeleteConfirm = false) }
    }

    fun deleteCollection() {
        if (libraryId != null) return
        val editor = deleteEditor ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isDeleting = true) }
            when (val result = collectionRepository.deleteCollection(collectionId, editor)) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(isDeleting = false, deleted = true, showDeleteConfirm = false) }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    _uiState.update { it.copy(isDeleting = false, error = result.errorText(CommonR.string.collections_error_delete)) }
                }
            }
        }
    }
}
