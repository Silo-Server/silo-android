package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.model.personal.Collection
import org.siloserver.silo.model.personal.UpdateCollectionRequest
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.api.CollectionEditor
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PinnableCollection
import org.siloserver.silo.repository.ProfileHomeLayoutRepository
import org.siloserver.silo.repository.SectionRepository

/** The collection whose placement a page controls. */
data class CollectionPlacementArgs(
    val collection: PinnableCollection,
    /** The library the collection was opened from. */
    val libraryId: Int? = null,
    /** Phones offer sharing; TV only consumes collections. */
    val offersSharing: Boolean = false,
)

/** A page that can show the collection: Home when [libraryId] is null. */
data class CollectionPlace(
    val libraryId: Int?,
    val name: String = "",
    /** Null until the page's layout is read, and when it can't be. */
    val shown: Boolean? = null,
    val isUpdating: Boolean = false,
) {
    val canChange: Boolean get() = shown != null && !isUpdating
}

data class CollectionPlacementUiState(
    val home: CollectionPlace = CollectionPlace(libraryId = null),
    /** The library pages that can show it; read when the menu first opens. */
    val libraries: List<CollectionPlace> = emptyList(),
    val isLoading: Boolean = false,
    /** Some page, or the sharing state, couldn't be read; Retry reads them again. */
    val loadFailed: Boolean = false,
    /** Whether every profile on the login sees it. Null when this profile can't change that. */
    val shared: Boolean? = null,
    val isUpdatingShared: Boolean = false,
    /** The last change that didn't work. */
    val error: UiText? = null,
)

/**
 * Where a collection shows: Home and library pages, and, for its creator on a
 * phone, whether the household sees it. Home is read with the page. The library
 * pages, one read each, wait until the menu is opened.
 */
class CollectionPlacementViewModel(
    private val args: CollectionPlacementArgs,
    private val layouts: ProfileHomeLayoutRepository,
    private val personal: PersonalDataRepository,
    private val sections: SectionRepository,
    private val collections: CollectionRepository,
) : ViewModel() {
    private val state = MutableStateFlow(CollectionPlacementUiState())
    val uiState: StateFlow<CollectionPlacementUiState> = state.asStateFlow()

    private var owner: AuthScopeSnapshot? = null
    private var editor: CollectionEditor<Collection>? = null
    private var menuOpened = false
    private var menuLoaded = false
    private var loadJob: Job? = null

    /** Finished sharing changes. A read that began before one is older than it. */
    private var sharingChanges = 0

    init {
        load()
    }

    fun onMenuOpened() {
        menuOpened = true
        if (!menuLoaded) retry()
    }

    fun retry() {
        if (!state.value.isLoading) load()
    }

    /**
     * Read what isn't known yet: Home and, once the menu has been opened, what
     * the menu shows. What is known stays, since a change made while these reads
     * are out is newer than their answers.
     */
    private fun load() {
        val includeMenu = menuOpened
        val changesBefore = sharingChanges
        state.update { it.copy(isLoading = true, loadFailed = false, error = null) }
        loadJob = viewModelScope.launch {
            val profile = currentOwner()
            if (profile == null) {
                state.update { it.copy(isLoading = false, loadFailed = true) }
                return@launch
            }
            coroutineScope {
                val home = async { state.value.home.shown ?: showsCollection(profile, null) }
                val libraries = if (includeMenu) async { libraryPlaces(profile) } else null
                val sharing = if (includeMenu && args.offersSharing && args.collection.isUserCollection) async { sharing(profile) } else null
                val shownOnHome = home.await()
                val places = libraries?.await()
                val shared = sharing?.await()?.takeUnless { state.value.isUpdatingShared || sharingChanges != changesBefore }
                if (shared != null) editor = shared.editor
                menuLoaded = includeMenu && shownOnHome != null && places?.all { it.shown != null } == true && shared?.isKnown != false
                state.update { current ->
                    current.copy(
                        home = current.home.copy(shown = current.home.shown ?: shownOnHome),
                        libraries = places?.map { place ->
                            current.libraries.firstOrNull { it.libraryId == place.libraryId && it.shown != null } ?: place
                        } ?: current.libraries,
                        shared = if (shared == null) current.shared else shared.editor?.value?.isShared,
                        isLoading = false,
                        loadFailed = shownOnHome == null || (includeMenu && !menuLoaded),
                    )
                }
            }
            // Opened while only Home was being read.
            if (menuOpened && !includeMenu) load()
        }
    }

    /**
     * The profile this page opened with. A phone casting to a TV replaces the
     * TV's identity for a while, which outdates the scope though the profile is
     * the same afterwards. Another profile never takes over: the old scope then
     * fails every read and save.
     */
    private suspend fun currentOwner(): AuthScopeSnapshot? {
        val now = layouts.captureProfile()
        if (owner?.isSameProfileAs(now) != false) owner = now
        return owner
    }

    private fun AuthScopeSnapshot.isSameProfileAs(other: AuthScopeSnapshot?): Boolean =
        other != null && other.serverId == serverId && other.accountId == accountId && other.profileId == profileId &&
            other.credentialGenerationId == credentialGenerationId

    private suspend fun showsCollection(profile: AuthScopeSnapshot, libraryId: Int?): Boolean? =
        layouts.showsCollection(profile, libraryId, args.collection).getOrNull()

    /** Null when the libraries can't be listed. */
    private suspend fun libraryPlaces(profile: AuthScopeSnapshot): List<CollectionPlace>? = coroutineScope {
        val all = personal.listUserLibraries().getOrNull() ?: return@coroutineScope null
        val offered = if (args.collection.isUserCollection) {
            all.filter { it.type.trim().lowercase() in VideoLibraryTypes }
        } else {
            val holding = serverCollectionLibraries() ?: return@coroutineScope null
            all.filter { it.id in holding }
        }
        val known = state.value.libraries.associate { it.libraryId to it.shown }
        val permits = Semaphore(3)
        offered.sortedWith(compareBy<UserLibrary> { it.id != args.libraryId }.thenBy { it.sortOrder }).map { library ->
            async {
                val shown = known[library.id] ?: permits.withPermit { showsCollection(profile, library.id) }
                CollectionPlace(library.id, library.name, shown)
            }
        }.awaitAll()
    }

    /** A server collection can only be on the page of a library that lists it. */
    private suspend fun serverCollectionLibraries(): Set<Int>? {
        val source = args.libraryId ?: return emptySet()
        val listed = sections.getLibraryCollections(source).getOrNull() ?: return null
        return listed.firstOrNull { it.id == args.collection.id }?.libraryIds.orEmpty().toSet() + source
    }

    /** [editor] is null when this profile can't share the collection. */
    private class Sharing(val editor: CollectionEditor<Collection>?, val isKnown: Boolean = true)

    /** Only a collection's creator can share it, on a server that has sharing. */
    private suspend fun sharing(profile: AuthScopeSnapshot): Sharing {
        val capabilities = collections.capabilities().getOrNull() ?: return Sharing(null, isKnown = false)
        if (!capabilities.allowed || capabilities.state != "available" || !capabilities.loginSharing) return Sharing(null)
        val read = collections.getCollection(args.collection.id).getOrNull() ?: return Sharing(null, isKnown = false)
        return Sharing(read.takeIf { it.value.creatorProfileId == profile.profileId })
    }

    /** Show the collection on [place], or stop showing it. [title] names a new row. */
    fun toggle(place: CollectionPlace, title: String) {
        val current = place(place.libraryId) ?: return
        val shown = current.shown ?: return
        if (current.isUpdating) return
        updatePlace(place.libraryId) { it.copy(shown = !shown, isUpdating = true) }
        state.update { it.copy(error = null) }
        save {
            val profile = currentOwner() ?: return@save
            val outcome = layouts.pinCollection(profile, place.libraryId, args.collection, title, pinned = !shown)
            updatePlace(place.libraryId) { it.copy(shown = outcome.shown, isUpdating = false) }
            if (outcome.shown == null) {
                requireRetry(UiText.Key(SharedString.CollectionChangeUnconfirmed))
            } else if (outcome.failure != null) {
                state.update { it.copy(error = outcome.failure.errorText(SharedString.CollectionPinUpdateFailed)) }
            }
        }
    }

    fun toggleShared() {
        val current = state.value
        val shared = current.shared ?: return
        val edit = editor ?: return
        if (current.isUpdatingShared) return
        // Until the server confirms either way, the household may see it.
        state.update { it.copy(shared = true, isUpdatingShared = true, error = null) }
        save {
            val change = UpdateCollectionRequest(isShared = !shared)
            var result = collections.updateCollection(args.collection.id, change, edit)
            // The collection changed since the menu was read, for example by a rename
            // on this page. That doesn't conflict with sharing, so send it once more.
            if (result is ApiResult.Error && result.code == 412) {
                collections.getCollection(args.collection.id).getOrNull()?.let {
                    result = collections.updateCollection(args.collection.id, change, it)
                }
            }
            // The next change needs the new version, and a lost answer needs checking.
            val fresh = collections.getCollection(args.collection.id).getOrNull()
            editor = fresh
            sharingChanges++
            val now = fresh?.value?.isShared ?: (!shared).takeIf { result is ApiResult.Success }
            val error = when {
                now == !shared -> null
                now == null -> UiText.Key(SharedString.CollectionChangeUnconfirmed)
                else -> result.errorText(SharedString.CollectionPinUpdateFailed)
            }
            state.update { it.copy(shared = now, isUpdatingShared = false, error = error) }
            if (fresh == null) requireRetry(error)
        }
    }

    /** A change the page already shows must land even when the viewer leaves the page. */
    private fun save(change: suspend () -> Unit) {
        viewModelScope.launch { withContext(NonCancellable) { change() } }
    }

    /** What the server has is unknown. Reads still out may be older than the change, so only Retry's count. */
    private fun requireRetry(error: UiText?) {
        loadJob?.cancel()
        menuLoaded = false
        state.update { it.copy(isLoading = false, loadFailed = true, error = error) }
    }

    private fun place(libraryId: Int?): CollectionPlace? =
        if (libraryId == null) state.value.home else state.value.libraries.firstOrNull { it.libraryId == libraryId }

    private fun updatePlace(libraryId: Int?, change: (CollectionPlace) -> CollectionPlace) = state.update { current ->
        if (libraryId == null) {
            current.copy(home = change(current.home))
        } else {
            current.copy(libraries = current.libraries.map { if (it.libraryId == libraryId) change(it) else it })
        }
    }

    private companion object {
        val VideoLibraryTypes = setOf("movie", "movies", "series", "show", "shows", "tv", "mixed")
    }
}
