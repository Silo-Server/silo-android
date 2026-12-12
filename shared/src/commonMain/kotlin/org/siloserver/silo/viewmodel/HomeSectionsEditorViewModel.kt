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
import org.siloserver.silo.repository.ProfileHomeLayout
import org.siloserver.silo.repository.ProfileHomeLayoutRepository
import org.siloserver.silo.repository.sameLayoutAs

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
 * the order they were made, each carrying the whole list.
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
        commit(rows)
    }

    /** Saves the rows in the order of [ids], for a drag that ended; unknown ids are ignored. */
    fun setOrder(ids: List<String>) {
        val current = _state.value.rows
        val byId = current.associateBy { it.id }
        val ordered = ids.distinct().mapNotNull(byId::get)
        commit(ordered + current.filterNot { row -> ordered.any { it.id == row.id } })
    }

    fun setHidden(id: String, hidden: Boolean) {
        commit(_state.value.rows.map { if (it.id == id) it.copy(hidden = hidden) else it })
    }

    fun dismissSaveError() {
        _state.update { it.copy(saveError = null) }
    }

    private fun commit(next: List<ProfileSectionSetting>) {
        val layout = layout ?: return
        if (next == _state.value.rows) return
        _state.update { it.copy(rows = next, saveError = null) }
        val edit = ++rowsGeneration
        viewModelScope.launch {
            // Leaving Settings clears this ViewModel; a change the user
            // already sees saved must still reach the server.
            withContext(NonCancellable) {
                saves.withLock {
                    val result = repository.save(layout, next, baseline = confirmed)
                    if (result is ApiResult.Success) {
                        confirmed = next
                        _state.update { it.copy(saveError = null) }
                        return@withLock
                    }
                    // The reply can be lost after the server stored the
                    // change, so read back what it has instead of assuming
                    // the old rows.
                    val serverRows = repository.readBack(layout.owner, previous = confirmed)
                    if (serverRows != null) confirmed = serverRows
                    val landed = serverRows?.sameLayoutAs(next) == true
                    // A later change or reload carries this one and reports
                    // its own outcome; only the latest change goes back to
                    // what the server has and says it failed.
                    val latest = edit == rowsGeneration
                    _state.update { state ->
                        state.copy(
                            rows = if (latest) confirmed else state.rows,
                            saveError = when {
                                !latest -> state.saveError
                                landed -> null
                                else -> result.errorText(SharedString.HomeEditorSaveFailed)
                            },
                        )
                    }
                }
            }
        }
    }
}
