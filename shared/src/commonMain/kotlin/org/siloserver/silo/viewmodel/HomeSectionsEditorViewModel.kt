package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.repository.SettingsRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.repository.port.HomeCachePort
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.HomeSectionEdit
import org.siloserver.silo.repository.ProfileHomeLayout
import org.siloserver.silo.repository.ProfileHomeLayoutRepository
import org.siloserver.silo.repository.sameHomeLayout

data class HomeSectionsEditorState(
    val isLoading: Boolean = true,
    /** The profile's rows in display order, hidden rows included. */
    val rows: List<ProfileSectionSetting> = emptyList(),
    val loadError: UiText? = null,
    val pendingSaves: Int = 0,
    val separateNextUp: Boolean? = null,
    val nextUpRewatch: Boolean? = null,
    val previews: Map<String, ResolvedSection> = emptyMap(),
    val excludedIds: Set<String> = emptySet(),
    /** The last change that could not be saved; unless a later change carries it, the rows are back as the server has them. */
    val saveError: UiText? = null,
)

class HomeSectionsEditorViewModel(
    private val repository: ProfileHomeLayoutRepository,
    private val settings: SettingsRepository? = null,
    private val homeCache: HomeCachePort? = null,
    private val onNextUpRewatchChanged: (suspend (AuthScopeSnapshot) -> Unit)? = null,
    private val rowFilter: (suspend () -> ((ProfileSectionSetting) -> Boolean))? = null,
) : ViewModel() {
    /** Each opening gets fresh editors, even when Settings keeps its ViewModel. */
    fun pages(profileId: String?, generation: Long) = SectionEditorPages { libraryId ->
        SectionPageEditor(
            viewModelScope,
            repository,
            settings,
            homeCache,
            onNextUpRewatchChanged,
            rowFilter,
            libraryId = libraryId,
            profileId = profileId,
            generation = generation,
        )
    }

    companion object {
        /** Settings manifest revision that introduced `ui.next_up_rewatch`. */
        const val NEXT_UP_REWATCH_MIN_MANIFEST_REVISION = 39
    }
}

/** Retain each page's pending edits and failures while another page is visible. */
class SectionEditorPages internal constructor(private val create: (Int?) -> SectionPageEditor) {
    private val editors = mutableMapOf<Int?, SectionPageEditor>()

    fun page(libraryId: Int?) = editors.getOrPut(libraryId) { create(libraryId) }

    suspend fun finish(): SectionPageEditor? {
        val pages = editors.values.toList()
        for (page in pages) page.state.first { it.pendingSaves == 0 }
        return pages.firstOrNull { it.state.value.saveError != null }
    }

    fun cancelReads() = editors.values.forEach { it.cancelRead() }
}

/** The layout, confirmed rows and queued edits always belong to one page. */
class SectionPageEditor internal constructor(
    private val scope: CoroutineScope,
    private val repository: ProfileHomeLayoutRepository,
    private val settings: SettingsRepository?,
    private val homeCache: HomeCachePort?,
    private val onNextUpRewatchChanged: (suspend (AuthScopeSnapshot) -> Unit)? = null,
    private val rowFilter: (suspend () -> ((ProfileSectionSetting) -> Boolean))? = null,
    val libraryId: Int? = null,
    private val profileId: String? = null,
    private val generation: Long? = null,
) {
    private val saveFailed = if (libraryId == null) SharedString.HomeEditorSaveFailed else SharedString.SettingSaveFailed
    private val _state = MutableStateFlow(HomeSectionsEditorState())
    val state: StateFlow<HomeSectionsEditorState> = _state.asStateFlow()

    /** The profile the rows were read for; every save is pinned to it. */
    private var layout: ProfileHomeLayout? = null

    /** The rows as the server last confirmed them: read, or saved. A failed save goes back to these unless a later change carries it. */
    private var confirmed: List<ProfileSectionSetting> = emptyList()

    // Accessed under the shared lock. A queued edit carries an earlier
    // failure, but must never replay a choice that already landed.
    private var pending = HomeSectionEdit()
    private var loadJob: Job? = null

    /** Counts edits and reloads, so a failed save can tell whether something later owns the rows on screen. */
    private var rowsGeneration = 0L

    private var eligible: (ProfileSectionSetting) -> Boolean = { true }

    private fun HomeSectionsEditorState.withRows(rows: List<ProfileSectionSetting>) =
        copy(rows = rows, excludedIds = rows.filterNot(eligible).mapTo(mutableSetOf()) { it.id })

    fun loadIfNeeded() { if (loadJob == null) load() }

    /**
     * (Re)reads the profile's rows; the editors call it each time they open.
     * Until the read lands the editor shows its loading state and takes no
     * edits, so neither another profile's old rows nor an edit made before
     * the read can be saved over the layout it returns.
     */
    fun load(keepRows: Boolean = false) {
        loadJob?.cancel()
        layout = null
        rowsGeneration++
        _state.update {
            if (keepRows) it.copy(isLoading = true, loadError = null)
            else HomeSectionsEditorState(pendingSaves = it.pendingSaves)
        }
        loadJob = scope.launch {
            repository.pageLock(libraryId).withLock {
                pending = HomeSectionEdit()
                val owner = repository.capture()?.takeIf {
                    (generation == null || it.identityGeneration == generation) && (profileId == null || it.profileId == profileId)
                }
                val result = if (owner == null) ApiResult.Error(0, "identity_changed", "") else repository.load(owner, libraryId)
                if (!isActive) return@launch
                when (result) {
                    is ApiResult.Success -> {
                        eligible = rowFilter?.invoke() ?: { true }
                        val separate = if (libraryId == null) nextUpMode(result.data.owner) else null
                        val rewatch = if (libraryId == null) nextUpRewatchSetting(result.data.owner) else null
                        if (!isActive) return@launch
                        layout = result.data
                        confirmed = result.data.rows
                        _state.update {
                            it.withRows(confirmed).copy(
                                isLoading = false,
                                separateNextUp = separate,
                                nextUpRewatch = rewatch,
                                loadError = null,
                                saveError = null,
                            )
                        }
                    }
                    else -> _state.update {
                        it.copy(
                            isLoading = false,
                            rows = emptyList(),
                            loadError = result.errorText(if (libraryId == null) SharedString.HomeEditorLoadFailed else SharedString.RecommendationsLoadFailed),
                        )
                    }
                }
            }
            // Artwork is optional and must never hold up editing.
            val owner = layout?.owner ?: return@launch
            if (homeCache == null) return@launch
            val previews = if (libraryId == null) homeCache.getCachedHomeV2(owner)?.sections
                else repository.libraryPreviews(libraryId, owner)
            if (isActive && owner == repository.capture()) {
                _state.update { it.copy(previews = previews.orEmpty().associateBy { section -> section.id }) }
            }
        }
    }

    internal fun cancelRead() { loadJob?.cancel() }

    /** Moves row [id] by [offset] places (−1 earlier, +1 later) and saves. */
    fun move(id: String, offset: Int) {
        val state = _state.value
        val visible = state.rows.filterNot { it.id in state.excludedIds }.toMutableList()
        val from = visible.indexOfFirst { it.id == id }
        val to = from + offset
        if (from < 0 || to !in visible.indices) return
        visible.add(to, visible.removeAt(from))
        val moved = visible.iterator()
        val rows = state.rows.map { if (it.id in state.excludedIds) it else moved.next() }
        commit(rows, HomeSectionEdit(order = rows.map { it.id }))
    }

    /** A save may have returned a different profile order while the drag list was frozen. */
    fun setOrder(startOrder: List<String>, ids: List<String>) {
        val current = _state.value.rows
        val currentOrder = current.map { it.id }
        if (ids == startOrder || ids == currentOrder) return
        val byId = current.associateBy { it.id }
        if (startOrder != currentOrder || ids.size != current.size || ids.toSet() != byId.keys) {
            _state.update { it.copy(saveError = UiText.Key(saveFailed)) }
            return
        }
        commit(ids.map(byId::getValue), HomeSectionEdit(order = ids))
    }

    fun setHidden(id: String, hidden: Boolean) {
        if (id in _state.value.excludedIds) return
        val rows = _state.value.rows.map { if (it.id == id) it.copy(hidden = hidden) else it }
        commit(rows, HomeSectionEdit(hidden = mapOf(id to hidden)))
    }

    fun dismissSaveError() {
        _state.update { it.copy(saveError = null) }
    }

    private fun commit(next: List<ProfileSectionSetting>, change: HomeSectionEdit) {
        val layout = layout?.copy(rows = _state.value.rows) ?: return
        if (next == _state.value.rows) return
        _state.update { it.copy(rows = next, saveError = null) }
        val edit = ++rowsGeneration
        enqueue {
            val baseline = if (pending.order != null) layout.copy(rows = confirmed) else layout
            pending = pending.followedBy(change)
            val (result, putAttempted) = repository.save(baseline, pending)
            if (result is ApiResult.Success) {
                pending = HomeSectionEdit()
                confirmed = result.data
                if (edit == rowsGeneration) _state.update { it.withRows(confirmed) }
                return@enqueue
            }
            // The reply can be lost after the server stored the
            // change, so read back what it has instead of assuming
            // the old rows.
            val serverRows = repository.readBack(layout, previous = confirmed)
            val conflict = result is ApiResult.Error && result.error == "layout_changed"
            val landed = !conflict && serverRows != null && pending.matches(serverRows)
            // A failed preflight sent nothing. A queued edit can carry
            // those choices through a fresh preflight. Only a failed PUT
            // can have committed despite a lost or ambiguous response.
            val latest = edit == rowsGeneration
            val ambiguous = result is ApiResult.NetworkError ||
                (result is ApiResult.Error && (result.code == 408 || result.code in 500..599))
            val changed = serverRows != null && !serverRows.sameHomeLayout(confirmed)
            val discarded = conflict || changed || (putAttempted && (serverRows == null || ambiguous))
            if (latest || landed || discarded) pending = HomeSectionEdit()
            if (serverRows != null) confirmed = serverRows
            _state.update { state ->
                state.withRows(if (latest) confirmed else state.rows).copy(
                    saveError = when {
                        landed || state.isLoading -> state.saveError
                        !latest && !discarded -> state.saveError
                        else -> result.errorText(saveFailed)
                    },
                )
            }
        }
    }

    private suspend fun nextUpMode(owner: AuthScopeSnapshot): Boolean? {
        val key = SettingKeys.UI_NEXT_UP_MODE
        val resolved = settings?.getEffectiveValues(listOf(key), authority = owner)?.getOrNull()?.get(key) ?: return null
        if (resolved.constrained) return null
        return when ((resolved.value as? JsonPrimitive)?.content) {
            "separate" -> true
            "combined" -> false
            else -> null
        }
    }

    private sealed interface NextUpRewatchRead {
        data class Value(val enabled: Boolean) : NextUpRewatchRead
        data object Constrained : NextUpRewatchRead
        data object Failed : NextUpRewatchRead
    }

    private suspend fun nextUpRewatchSetting(owner: AuthScopeSnapshot): Boolean? {
        val repo = settings ?: return null
        val revision = repo.contractCapabilities(owner).getOrNull()?.manifestRevision ?: return null
        if (revision < HomeSectionsEditorViewModel.NEXT_UP_REWATCH_MIN_MANIFEST_REVISION) return null
        return when (val read = readNextUpRewatch(owner)) {
            is NextUpRewatchRead.Value -> read.enabled
            NextUpRewatchRead.Constrained, NextUpRewatchRead.Failed -> null
        }
    }

    private suspend fun readNextUpRewatch(owner: AuthScopeSnapshot): NextUpRewatchRead {
        val key = SettingKeys.UI_NEXT_UP_REWATCH
        val resolved = settings?.getEffectiveValues(listOf(key), authority = owner)?.getOrNull()?.get(key)
            ?: return NextUpRewatchRead.Failed
        if (resolved.constrained) return NextUpRewatchRead.Constrained
        val enabled = (resolved.value as? JsonPrimitive)?.booleanOrNull ?: return NextUpRewatchRead.Failed
        return NextUpRewatchRead.Value(enabled)
    }

    // Next Up is injected by Home, so it has a mode but no section override.
    fun toggleNextUp() {
        val owner = layout?.owner ?: return
        val settings = settings ?: return
        val current = _state.value
        if (current.pendingSaves != 0) return
        val separate = !(current.separateNextUp ?: return)
        _state.update { it.copy(saveError = null) }
        enqueue {
            val result = settings.setProfileValue(
                SettingKeys.UI_NEXT_UP_MODE, JsonPrimitive(if (separate) "separate" else "combined"), owner,
            )
            val actual = nextUpMode(owner) ?: if (result is ApiResult.Success) separate else current.separateNextUp
            if (actual == separate) repository.nextUpChanged()
            _state.update {
                it.copy(
                    separateNextUp = actual,
                    saveError = if (actual == separate) it.saveError else result.errorText(saveFailed),
                )
            }
        }
    }

    /** Toggles `ui.next_up_rewatch` optimistically, rolling back on failure and refreshing Home + detail targets. */
    fun toggleNextUpRewatch() {
        val owner = layout?.owner ?: return
        val settings = settings ?: return
        val current = _state.value
        if (current.pendingSaves != 0) return
        val previous = current.nextUpRewatch ?: return
        val next = !previous
        _state.update { it.copy(nextUpRewatch = next, saveError = null) }
        enqueue {
            val result = settings.setProfileValue(
                SettingKeys.UI_NEXT_UP_REWATCH, JsonPrimitive(next), owner,
            )
            val actual: Boolean? = when (val read = readNextUpRewatch(owner)) {
                is NextUpRewatchRead.Value -> read.enabled
                NextUpRewatchRead.Constrained -> null
                NextUpRewatchRead.Failed -> if (result is ApiResult.Success) next else previous
            }
            if (actual == next || (actual != previous && result is ApiResult.Success)) {
                repository.nextUpChanged()
                onNextUpRewatchChanged?.invoke(owner)
            }
            _state.update {
                it.copy(
                    nextUpRewatch = actual,
                    saveError = if (actual == next) it.saveError else result.errorText(saveFailed),
                )
            }
        }
    }

    private fun enqueue(save: suspend () -> Unit) {
        _state.update { it.copy(pendingSaves = it.pendingSaves + 1) }
        scope.launch {
            // An owner can still be cleared by a navigation or configuration change.
            withContext(NonCancellable) {
                try {
                    repository.pageLock(libraryId).withLock { save() }
                } finally {
                    _state.update { it.copy(pendingSaves = it.pendingSaves - 1) }
                }
            }
        }
    }
}
