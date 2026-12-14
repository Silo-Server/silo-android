package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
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
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.HomeSectionEdit
import org.siloserver.silo.repository.ProfileHomeLayout
import org.siloserver.silo.repository.ProfileHomeLayoutRepository
import org.siloserver.silo.repository.sameHomeLayout

data class HomeSectionsEditorState(
    val isLoading: Boolean = true,
    /** The profile's Home rows in display order, hidden rows included. */
    val rows: List<ProfileSectionSetting> = emptyList(),
    val loadError: UiText? = null,
    /** The last change that could not be saved; unless a later change carries it, the rows are back as the server has them. */
    val saveError: UiText? = null,
)

/**
 * State holder for the phone and TV Home Sections editors. The rows come
 * from the acting profile's server layout, and every change is saved there
 * at once, so the order and visibility follow the profile to every device
 * and show in the admin's Home sections card. Saves run one at a time, in
 * the order they were made, carrying forward only unconfirmed choices.
 */
class HomeSectionsEditorViewModel(private val repository: ProfileHomeLayoutRepository) : ViewModel() {
    private val _state = MutableStateFlow(HomeSectionsEditorState())
    val state: StateFlow<HomeSectionsEditorState> = _state.asStateFlow()

    /** The profile the rows were read for; every save is pinned to it. */
    private var layout: ProfileHomeLayout? = null

    /** The rows as the server last confirmed them: read, or saved. A failed save goes back to these unless a later change carries it. */
    private var confirmed: List<ProfileSectionSetting> = emptyList()

    /** Held by each save, and by each read so it never runs beside a save and shows the layout before it. Shared by every editor instance. */
    private val saves get() = repository.editorLock
    // Accessed under the shared lock. A queued edit carries an earlier
    // failure, but must never replay a choice that already landed.
    private var pending = HomeSectionEdit()
    private var loadJob: Job? = null

    /** Counts edits and reloads, so a failed save can tell whether something later owns the rows on screen. */
    private var rowsGeneration = 0L

    /**
     * (Re)reads the profile's rows; the editors call it each time they open.
     * Until the read lands the editor shows its loading state and takes no
     * edits, so neither another profile's old rows nor an edit made before
     * the read can be saved over the layout it returns.
     */
    fun load() {
        loadJob?.cancel()
        layout = null
        rowsGeneration++
        _state.update { it.copy(isLoading = true, rows = emptyList(), loadError = null, saveError = null) }
        loadJob = viewModelScope.launch {
            saves.withLock {
                pending = HomeSectionEdit()
                when (val result = repository.load()) {
                    is ApiResult.Success -> {
                        layout = result.data
                        confirmed = result.data.rows
                        _state.update { it.copy(isLoading = false, rows = result.data.rows, loadError = null, saveError = null) }
                    }
                    else -> _state.update {
                        it.copy(
                            isLoading = false,
                            rows = emptyList(),
                            loadError = result.errorText(SharedString.HomeEditorLoadFailed),
                        )
                    }
                }
            }
        }
    }

    /** Moves row [id] by [offset] places (−1 earlier, +1 later) and saves. */
    fun move(id: String, offset: Int) {
        val rows = _state.value.rows.toMutableList()
        val from = rows.indexOfFirst { it.id == id }
        val to = from + offset
        if (from < 0 || to !in rows.indices) return
        rows.add(to, rows.removeAt(from))
        commit(rows, HomeSectionEdit(order = rows.map { it.id }))
    }

    /** A save may have returned a different profile order while the drag list was frozen. */
    fun setOrder(startOrder: List<String>, ids: List<String>) {
        val current = _state.value.rows
        val currentOrder = current.map { it.id }
        if (ids == startOrder || ids == currentOrder) return
        val byId = current.associateBy { it.id }
        if (startOrder != currentOrder || ids.size != current.size || ids.toSet() != byId.keys) {
            _state.update { it.copy(saveError = UiText.Key(SharedString.HomeEditorSaveFailed)) }
            return
        }
        commit(ids.map(byId::getValue), HomeSectionEdit(order = ids))
    }

    fun setHidden(id: String, hidden: Boolean) {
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
        viewModelScope.launch {
            // Leaving Settings clears this ViewModel; a change the user
            // already sees saved must still reach the server.
            withContext(NonCancellable) {
                saves.withLock {
                    val baseline = if (pending.order != null) layout.copy(rows = confirmed) else layout
                    pending = pending.followedBy(change)
                    val (result, putAttempted) = repository.save(baseline, pending)
                    if (result is ApiResult.Success) {
                        pending = HomeSectionEdit()
                        confirmed = result.data
                        if (edit == rowsGeneration) _state.update { it.copy(rows = confirmed) }
                        return@withLock
                    }
                    // The reply can be lost after the server stored the
                    // change, so read back what it has instead of assuming
                    // the old rows.
                    val serverRows = repository.readBack(layout.owner, previous = confirmed)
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
                        state.copy(
                            rows = if (latest) confirmed else state.rows,
                            saveError = when {
                                landed || state.isLoading -> state.saveError
                                !latest && !discarded -> state.saveError
                                else -> result.errorText(SharedString.HomeEditorSaveFailed)
                            },
                        )
                    }
                }
            }
        }
    }
}
