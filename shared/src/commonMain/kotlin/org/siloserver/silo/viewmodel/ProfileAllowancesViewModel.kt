package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.model.profile.AllowanceKind
import org.siloserver.silo.model.profile.AllowedCollection
import org.siloserver.silo.model.profile.AllowedTitle
import org.siloserver.silo.model.profile.TitleStanding
import org.siloserver.silo.model.profile.needsProfileReload
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.ProfileRepository

/** Whether Edit Profile offers Allowed titles. */
enum class AllowancesEntry {
    /** The profile has no limit, or the server keeps no allowances. */
    Hidden,
    Available,

    /** Silo couldn't ask the server. */
    Failed,

    /** Asking again; the failure and its focused button stay on screen. */
    Retrying,
}

data class ProfileAllowancesUiState(
    val entry: AllowancesEntry = AllowancesEntry.Hidden,
    /** The page is on screen, in place of the profile's form. */
    val isOpen: Boolean = false,
    val query: String = "",
    /** Titles [query] found, or null before a search has finished. */
    val matches: List<AllowedTitle>? = null,
    val isSearching: Boolean = false,
    val searchError: UiText? = null,
    /** Null until there is one to show. Complete only while [error] is null. */
    val titles: List<AllowedTitle>? = null,
    val hasMoreTitles: Boolean = false,
    /**
     * Ids in [titles] whose own allowance was removed here, or may have been.
     * They stay until the server says what still lets the profile watch them.
     */
    val removed: Set<String> = emptySet(),
    /** Ids allowed here. They stay in [titles] when the server lists them on a page not read yet. */
    val added: Set<String> = emptySet(),
    /** The [removed] ones an allowed collection still lets the profile watch. */
    val throughCollection: Set<String> = emptySet(),
    val personalCollections: List<AllowedCollection> = emptyList(),
    val serverCollections: List<AllowedCollection> = emptyList(),
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    /** Why the lists may be incomplete or out of date. Only reading them clears it. */
    val error: UiText? = null,
    /** Why the last change didn't go through. */
    val saveError: UiText? = null,
) {
    val isBusy: Boolean get() = isLoading || isSaving

    /** The list has been read, and nothing is on it. */
    val hasNoTitles: Boolean get() = titles?.isEmpty() == true && !hasMoreTitles && error == null

    /** Whether [title] has an allowance of its own. */
    fun isAllowed(title: AllowedTitle): Boolean = isAllowed(AllowanceKind.Title, title.id)

    internal fun isAllowed(kind: AllowanceKind, id: String): Boolean = when (kind) {
        AllowanceKind.Title -> id !in removed && titles.orEmpty().any { it.id == id }
        AllowanceKind.PersonalCollection -> personalCollections.any { it.id == id }
        AllowanceKind.ServerCollection -> serverCollections.any { it.id == id }
    }
}

/**
 * The titles and collections one limited profile may watch above its limit.
 * Shared by phone and TV. As in the web editor, each change saves at once
 * against the limits already on the server, so leaving the profile form doesn't
 * undo it.
 *
 * Everything here is what the household manager may see, not the profile in use
 * on the device. It goes away with the management session.
 */
class ProfileAllowancesViewModel(
    private val profileRepository: ProfileRepository,
    private val profileId: String,
) : ViewModel() {
    private val _uiState = MutableStateFlow(ProfileAllowancesUiState())
    val uiState: StateFlow<ProfileAllowancesUiState> = _uiState.asStateFlow()

    private val session = profileRepository.householdManagement

    /** The management session this page belongs to; it asks and changes nothing in another. */
    private val openedIn = session.generation

    /** Runs every request, so closing the page or losing the session can stop them all. */
    private val requests = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext.job))
    private var includesServerCollections = false

    /** Where the next page starts, or null to start over. Any change makes the server refuse the old one. */
    private var nextCursor: String? = null
    private var searchJob: Job? = null

    init {
        viewModelScope.launch {
            session.isActive.collect { active -> if (!active) reset(ProfileAllowancesUiState()) }
        }
    }

    private fun reset(state: ProfileAllowancesUiState) {
        requests.coroutineContext.cancelChildren()
        nextCursor = null
        _uiState.value = state
    }

    /** Runs one call, and goes no further when it was stopped meanwhile. */
    private suspend fun <T> ask(call: suspend ProfileRepository.() -> ApiResult<T>): ApiResult<T> =
        profileRepository.call().also { currentCoroutineContext().ensureActive() }

    /** Asks whether the server keeps allowances. Call it for a profile that can have them. */
    fun checkSupport() {
        // Without a manager there is nobody to ask as, and trying again wouldn't help.
        if (!session.isActive.value || _uiState.value.entry == AllowancesEntry.Retrying) return
        _uiState.update {
            it.copy(entry = if (it.entry == AllowancesEntry.Failed) AllowancesEntry.Retrying else it.entry)
        }
        requests.launch {
            val result = ask { titleAllowanceCapability(openedIn) }
            val entry = when {
                // A server from before allowances has nothing at this address.
                result is ApiResult.Error && result.code == 404 -> AllowancesEntry.Hidden
                result !is ApiResult.Success -> AllowancesEntry.Failed
                result.data.available -> AllowancesEntry.Available
                else -> AllowancesEntry.Hidden
            }
            includesServerCollections = (result as? ApiResult.Success)?.data?.serverCollections == true
            _uiState.update { it.copy(entry = entry) }
        }
    }

    /** Opens the page fresh, with no search, and reads the lists. */
    fun open() {
        if (_uiState.value.entry != AllowancesEntry.Available) return
        reset(ProfileAllowancesUiState(AllowancesEntry.Available, isOpen = true))
        load()
    }

    /** Goes back to the form, except while a change is being saved. */
    fun close() {
        if (_uiState.value.isSaving) return
        reset(ProfileAllowancesUiState(_uiState.value.entry))
    }

    fun load() {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(isLoading = true, error = null, saveError = null) }
        requests.launch { refresh() }
    }

    fun loadMoreTitles() {
        val state = _uiState.value
        if (state.isBusy || !state.hasMoreTitles) return
        _uiState.update { it.copy(isLoading = true) }
        requests.launch {
            val wanted = state.titles.orEmpty().size + 1
            val cursor = nextCursor
            if (cursor == null) {
                refresh(wanted)
            } else {
                val error = readTitles(wanted, cursor)
                if (error != null) nextCursor = null
                _uiState.update { it.copy(isLoading = false, error = error ?: it.error) }
            }
        }
    }

    /** Reads everything again, down to at least as many titles as are showing. */
    private suspend fun refresh(titleCount: Int = _uiState.value.titles.orEmpty().size) {
        val removedError = readRemoved()
        val listError = readTitles(titleCount) ?: readCollections()
        _uiState.update { it.copy(isLoading = false, error = removedError ?: listError) }
    }

    /** Asks what still lets the profile watch the titles removed here. A failure for one doesn't stop the others. */
    private suspend fun readRemoved(): UiText? {
        var error: UiText? = null
        for (id in _uiState.value.removed) {
            val result = ask { titleStanding(profileId, id, openedIn) }
            val standing = when {
                result is ApiResult.Success -> result.data
                // Out of the manager's sight, so there is nothing left to show or change.
                result is ApiResult.Error && result.code == 404 -> TitleStanding.NotAllowed
                else -> {
                    error = result.errorText(SharedString.AllowedTitlesFailed)
                    continue
                }
            }
            _uiState.update { it.settled(id, standing) }
        }
        return error
    }

    private fun ProfileAllowancesUiState.settled(id: String, standing: TitleStanding): ProfileAllowancesUiState = when (standing) {
        TitleStanding.AllowedByCollection -> copy(throughCollection = throughCollection + id)
        TitleStanding.Allowed -> copy(removed = removed - id, throughCollection = throughCollection - id)
        TitleStanding.NotAllowed -> copy(
            titles = titles?.filterNot { it.id == id },
            removed = removed - id,
            throughCollection = throughCollection - id,
        )
    }

    /**
     * Reads pages until there are [atLeast] titles, from [cursor] on or from the
     * top. The list changes once, at the end, so a failure leaves the old one.
     */
    private suspend fun readTitles(atLeast: Int, cursor: String? = null): UiText? {
        val before = _uiState.value.titles.orEmpty()
        var titles = if (cursor == null) emptyList() else before
        var next = cursor
        do {
            val page = ask { allowedTitles(profileId, next, openedIn) }
            if (page !is ApiResult.Success) return page.errorText(SharedString.AllowedTitlesFailed)
            // A title allowed meanwhile can come back on a later page.
            titles = (titles + page.data.titles).distinctBy(AllowedTitle::id)
            next = page.data.nextCursor
        } while (next != null && titles.size < atLeast)
        nextCursor = next
        _uiState.update {
            // Read to its end, the list has every title that is still allowed.
            val unlisted = if (next == null) it.removed else it.removed + it.added
            it.copy(titles = titles.keeping(unlisted, before), hasMoreTitles = next != null)
        }
        return null
    }

    /** The pages read may leave out [unlisted] titles. The ones still showing stay where they were in [before]. */
    private fun List<AllowedTitle>.keeping(unlisted: Set<String>, before: List<AllowedTitle>): List<AllowedTitle> {
        val kept = toMutableList()
        before.forEachIndexed { index, title ->
            if (title.id in unlisted && kept.none { it.id == title.id }) kept.add(index.coerceAtMost(kept.size), title)
        }
        return kept
    }

    private suspend fun readCollections(): UiText? {
        val personal = ask { allowedCollections(profileId, AllowanceKind.PersonalCollection, openedIn) }
        if (personal !is ApiResult.Success) return personal.errorText(SharedString.AllowedCollectionsFailed)
        _uiState.update { it.copy(personalCollections = personal.data) }
        if (!includesServerCollections) return null
        val server = ask { allowedCollections(profileId, AllowanceKind.ServerCollection, openedIn) }
        if (server !is ApiResult.Success) return server.errorText(SharedString.AllowedCollectionsFailed)
        _uiState.update { it.copy(serverCollections = server.data) }
        return null
    }

    fun onQueryChanged(query: String) {
        searchJob?.cancel()
        val term = query.trim()
        _uiState.update {
            it.copy(query = query, matches = null, isSearching = term.isNotEmpty(), searchError = null)
        }
        if (term.isEmpty()) return
        searchJob = requests.launch {
            delay(SEARCH_DELAY_MS)
            val result = ask { searchTitlesToAllow(term, openedIn) }
            _uiState.update {
                when (result) {
                    is ApiResult.Success -> it.copy(isSearching = false, matches = result.data)
                    else -> it.copy(isSearching = false, searchError = result.errorText(SharedString.AllowedTitlesSearchFailed))
                }
            }
        }
    }

    fun allow(title: AllowedTitle) {
        if (_uiState.value.isAllowed(title)) return
        change(AllowanceKind.Title, title.id, allow = true) {
            copy(
                titles = listOf(title) + titles.orEmpty().filterNot { it.id == title.id },
                added = added + title.id,
                removed = removed - title.id,
                throughCollection = throughCollection - title.id,
            )
        }
    }

    fun removeTitle(id: String) = change(AllowanceKind.Title, id, allow = false) { copy(removed = removed + id) }

    fun removeCollection(kind: AllowanceKind, id: String) = change(kind, id, allow = false) {
        if (kind == AllowanceKind.ServerCollection) {
            copy(serverCollections = serverCollections.filterNot { it.id == id })
        } else {
            copy(personalCollections = personalCollections.filterNot { it.id == id })
        }
    }

    private fun change(
        kind: AllowanceKind,
        id: String,
        allow: Boolean,
        applied: ProfileAllowancesUiState.() -> ProfileAllowancesUiState,
    ) {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(isSaving = true, saveError = null) }
        requests.launch {
            val result = ask { setAllowance(profileId, kind, id, allow, openedIn) }
            val made = result is ApiResult.Success
            // A refusal changed nothing. Without a clear answer the change may still have been made.
            val unclear = result.needsProfileReload()
            // A title that may be gone is asked about like one that is.
            val mayBeGone = unclear && kind == AllowanceKind.Title && !allow
            _uiState.update {
                val next = if (made || mayBeGone) it.applied() else it
                next.copy(
                    isSaving = false,
                    isLoading = made || unclear,
                    saveError = if (made) null else result.errorText(kind.changeFailed),
                )
            }
            if (!made && !unclear) return@launch
            nextCursor = null
            refresh()
            // Once everything is read again, it shows whether the change was made after all.
            _uiState.update {
                if (it.error == null && it.isAllowed(kind, id) == allow) it.copy(saveError = null) else it
            }
        }
    }

    private val AllowanceKind.changeFailed: SharedString
        get() = if (this == AllowanceKind.Title) SharedString.AllowTitleFailed else SharedString.AllowCollectionFailed

    private companion object {
        const val SEARCH_DELAY_MS = 250L
    }
}
