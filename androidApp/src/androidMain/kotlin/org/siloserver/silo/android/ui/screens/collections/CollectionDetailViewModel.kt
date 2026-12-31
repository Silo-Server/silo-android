package org.siloserver.silo.android.ui.screens.collections

import org.siloserver.silo.common.collections.mayHaveApplied
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.detailedErrorText
import org.siloserver.silo.common.i18n.uiText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.personal.Collection
import org.siloserver.silo.model.personal.UpdateCollectionRequest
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
    /** The active profile made this collection, so it can rename or delete it. */
    val canManage: Boolean = false,
    val dialog: CollectionDialog? = null,
    val draftName: String = "",
    /** The collection's current version is loaded, so the open dialog can write. */
    val editorReady: Boolean = false,
    val isSaving: Boolean = false,
    val dialogError: UiText? = null,
    val deleted: Boolean = false,
)

enum class CollectionDialog { Rename, Delete }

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
    private var dialogJob: kotlinx.coroutines.Job? = null
    private var editor: CollectionEditor<Collection>? = null
    private var draftEdited = false

    /** Goes up when the dialog reads or saves the name, which a list asked for earlier must not undo. */
    private var nameReads = 0
    private var collectionId: String = ""
    val libraryId: Int? = savedStateHandle.get<String>("libraryId")?.toIntOrNull()
    private val collectionSource: String? = savedStateHandle.get<String>("source")
    private val mediaScope = savedStateHandle.get<String>("mediaScope")?.takeIf { it in setOf("movie", "series") }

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
            _uiState.update { it.copy(isLoading = true, isLoadingMore = false, error = null, loadMoreError = null, canManage = false) }

            loadMetadata()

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

    /** The name and ownership, from the list. Non-fatal: the items can still show without them. */
    private suspend fun loadMetadata() {
        val readsBefore = nameReads
        val result = collectionRepository.listCollections()
        if (result !is ApiResult.Success) return
        val collection = result.data.collections.find { it.id == collectionId }
        val canManage = collection != null && collectionRepository.isOwn(collection)
        _uiState.update {
            // The Rename dialog may have read or changed the name since this list was asked for.
            if (nameReads != readsBefore) return@update it.copy(canManage = canManage)
            it.copy(
                collection = collection,
                title = collection?.name,
                canManage = canManage,
            )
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
            loadMetadata()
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

    fun openDialog(dialog: CollectionDialog) {
        val state = _uiState.value
        if (!state.canManage || state.dialog != null) return
        draftEdited = false
        _uiState.update { it.copy(dialog = dialog, draftName = it.title.orEmpty()) }
        loadEditor()
    }

    fun closeDialog() {
        // A write already sent must report its result here.
        if (_uiState.value.isSaving) return
        dialogJob?.cancel()
        editor = null
        _uiState.update { it.copy(dialog = null, editorReady = false, dialogError = null) }
    }

    fun setDraftName(name: String) {
        draftEdited = true
        _uiState.update { it.copy(draftName = name) }
    }

    /** Reads the version a write must match. Keeps the typed name when retried after a conflict. */
    fun loadEditor() {
        if (_uiState.value.dialog == null || _uiState.value.isSaving) return
        dialogJob?.cancel()
        editor = null
        _uiState.update { it.copy(editorReady = false, dialogError = null) }
        dialogJob = viewModelScope.launch {
            val result = collectionRepository.getCollection(collectionId)
            when {
                result is ApiResult.Success -> {
                    editor = result.data
                    // It may have been renamed elsewhere. An untouched draft follows, so saving
                    // it can't put the old name back; a typed one stays.
                    val name = result.data.value.name
                    nameReads++
                    _uiState.update {
                        it.copy(title = name, draftName = if (draftEdited) it.draftName else name, editorReady = true)
                    }
                }
                result.isGone() -> finishDelete()
                else -> _uiState.update { it.copy(dialogError = result.errorText(CommonR.string.collections_error_load)) }
            }
        }
    }

    fun rename() {
        val current = editor ?: return
        val name = _uiState.value.draftName.trim()
        if (name.isEmpty() || _uiState.value.isSaving) return
        if (name == current.value.name) {
            finishRename(current.value)
            return
        }
        write(CommonR.string.catalog_error_unknown) {
            collectionRepository.updateCollection(collectionId, UpdateCollectionRequest(name = name), current)
                .also { if (it is ApiResult.Success) finishRename(it.data) }
        }
    }

    fun deleteCollection() {
        val current = editor ?: return
        if (_uiState.value.isSaving) return
        write(CommonR.string.collections_error_delete) {
            collectionRepository.deleteCollection(collectionId, current)
                .also { if (it is ApiResult.Success) finishDelete() }
        }
    }

    private fun write(fallback: Int, send: suspend () -> ApiResult<*>) {
        _uiState.update { it.copy(isSaving = true, dialogError = null) }
        dialogJob = viewModelScope.launch {
            val result = send()
            if (result.isGone()) finishDelete()
            if (_uiState.value.dialog == null) return@launch
            val changed = result is ApiResult.Error && result.code == 412
            val reload = changed || result.mayHaveApplied()
            if (reload) editor = null
            val error = if (changed) uiText(CommonR.string.error_precondition_failed) else result.errorText(fallback)
            _uiState.update { it.copy(isSaving = false, editorReady = !reload, dialogError = error) }
        }
    }

    private fun finishRename(collection: Collection) {
        editor = null
        nameReads++
        _uiState.update {
            it.copy(
                collection = collection,
                title = collection.name,
                dialog = null,
                editorReady = false,
                isSaving = false,
                dialogError = null,
            )
        }
    }

    private fun finishDelete() {
        editor = null
        _uiState.update {
            it.copy(dialog = null, editorReady = false, isSaving = false, dialogError = null, canManage = false, deleted = true)
        }
    }
}

/** The server's own answer. A proxy's bare 404 during a restart doesn't mean the collection is gone. */
private fun ApiResult<*>.isGone() = this is ApiResult.Error && code == 404 && error == "not_found"
