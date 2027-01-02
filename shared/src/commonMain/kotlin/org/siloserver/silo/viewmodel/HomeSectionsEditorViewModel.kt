package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.model.section.NewRow
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.repository.port.HomeCachePort
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.HomeSectionEdit
import org.siloserver.silo.repository.ProfileHomeLayout
import org.siloserver.silo.repository.ProfileHomeLayoutRepository
import org.siloserver.silo.repository.ids
import org.siloserver.silo.repository.sameHomeLayout

/** An on/off choice for the profile's Home. Without one, the server's default applies; an administrator can turn New Releases First on there. */
enum class HomeSwitch(internal val key: String, internal val sinceRevision: Int) {
    NewReleasesFirst(SettingKeys.UI_NEXT_UP_NEW_RELEASES_FIRST, 18),
    HideWatchedItems(SettingKeys.HOME_HIDE_WATCHED_ITEMS, 12),
}

data class HomeSectionsEditorState(
    val isLoading: Boolean = true,
    /** The profile's rows in display order, hidden rows included. */
    val rows: List<ProfileSectionSetting> = emptyList(),
    val loadError: UiText? = null,
    val pendingSaves: Int = 0,
    /** The page takes no edits until the reset is answered. */
    val isResetting: Boolean = false,
    val separateNextUp: Boolean? = null,
    /** The switches this server offers the profile, with their values; empty on a library page. */
    val switches: Map<HomeSwitch, Boolean> = emptyMap(),
    val previews: Map<String, ResolvedSection> = emptyMap(),
    val excludedIds: Set<String> = emptySet(),
    /** The last change that could not be saved; unless a later change carries it, the rows are back as the server has them. */
    val saveError: UiText? = null,
)

class HomeSectionsEditorViewModel(
    private val repository: ProfileHomeLayoutRepository,
    private val settings: SettingsRepository? = null,
    private val homeCache: HomeCachePort? = null,
    private val rowFilter: (suspend () -> ((ProfileSectionSetting) -> Boolean))? = null,
) : ViewModel() {
    /** Each opening gets fresh editors, even when Settings keeps its ViewModel. */
    fun pages(profileId: String?, generation: Long) = SectionEditorPages { libraryId ->
        SectionPageEditor(viewModelScope, repository, settings, homeCache, rowFilter, libraryId = libraryId,
            profileId = profileId, generation = generation)
    }

    private val quickEdits = Mutex()

    /**
     * Makes one [change] to Home's rows from outside the editor and reports what went wrong, if anything.
     * Each change reads the layout after the one before it is saved, so two quick ones both land. It
     * outlives the screen that asked, so leaving Home before the read returns can't drop the change.
     */
    fun quickEdit(
        profileId: String?,
        generation: Long,
        onError: (UiText) -> Unit,
        change: (SectionPageEditor) -> Unit,
    ) {
        viewModelScope.launch {
            val error = quickEdits.withLock {
                val editor = SectionPageEditor(viewModelScope, repository, settings = null, homeCache = null,
                    profileId = profileId, generation = generation)
                editor.load()
                editor.state.first { !it.isLoading }.loadError ?: run {
                    val rows = editor.state.value.rows
                    change(editor)
                    // Another device already made this change, so Home is showing an older layout.
                    if (editor.state.value.rows == rows) repository.homeOutdated()
                    editor.state.first { it.pendingSaves == 0 }.saveError
                }
            }
            error?.let(onError)
        }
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

    /** New rows the server turned down. Changes made to them before its answer have nothing left to change. */
    private val refused = mutableSetOf<String>()
    private var loadJob: Job? = null

    /** Counts edits and reloads, so a failed save can tell whether something later owns the rows on screen. */
    private var rowsGeneration = 0L

    /** The switches as the server last confirmed them, and how often each was changed here. */
    private var confirmedSwitches: Map<HomeSwitch, Boolean> = emptyMap()
    private val switchEdits = mutableMapOf<HomeSwitch, Int>()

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
                        val offered = async { if (libraryId == null) offeredSwitches(result.data.owner) else emptyMap() }
                        val separate = if (libraryId == null) nextUpMode(result.data.owner) else null
                        val switches = offered.await()
                        if (!isActive) return@launch
                        layout = result.data
                        confirmed = result.data.rows
                        confirmedSwitches = switches
                        _state.update {
                            it.withRows(confirmed).copy(
                                isLoading = false, separateNextUp = separate, switches = switches, loadError = null, saveError = null,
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

    /**
     * Adds [row] below the others, or shows its hidden twin again instead of
     * adding a second. Returns the id of the row shown.
     */
    fun addRow(row: NewRow): String {
        val rows = _state.value.rows
        val hidden = row.hiddenTwin(rows.filterNot { it.id in _state.value.excludedIds })
        if (hidden != null) {
            setHidden(hidden.id, false)
            return hidden.id
        }
        val added = ProfileSectionSetting(
            id = repository.newId(),
            sectionType = row.sectionType,
            // Never ends in half of an emoji.
            title = row.title.take(NewRow.MAX_TITLE_LENGTH).trimEnd { it.isHighSurrogate() },
            featured = row.featured,
            itemLimit = row.itemLimit,
            isCustom = true,
            position = (rows.maxOfOrNull { it.position } ?: -1) + 1,
            config = row.config.takeIf { it.isNotEmpty() },
        )
        commit(rows + added, HomeSectionEdit(added = listOf(added)))
        return added.id
    }

    /** Deletes a row the profile added. The server's own rows can only be hidden. */
    fun deleteRow(id: String) {
        val rows = _state.value.rows
        val row = rows.firstOrNull { it.id == id && it.isCustom } ?: return
        commit(rows - row, HomeSectionEdit(removed = listOf(row)))
    }

    /** Deletes the profile's choices for this page once its queued edits are saved. */
    fun resetToServerDefault() {
        val current = layout ?: return
        // An edit made now would build on rows the reset is about to replace.
        layout = null
        _state.update { it.copy(isResetting = true, saveError = null) }
        enqueue {
            val result = repository.reset(current)
            if (result is ApiResult.Success) {
                load(keepRows = true)
                _state.update { it.copy(isResetting = false) }
            } else {
                layout = current
                _state.update { it.copy(isResetting = false, saveError = result.errorText(saveFailed)) }
            }
        }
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
            val baseline = layout.copy(rows = if (pending.order != null) confirmed else layout.rows.filterNot { it.id in refused })
            pending = pending.followedBy(change.without(refused))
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
            // Sending a new row again after a definite no would sink the later edit with it.
            val turnedDown = if (putAttempted && !ambiguous && !landed) pending.added.ids() else emptySet()
            refused += turnedDown
            pending = if (latest || landed || discarded) HomeSectionEdit() else pending.without(turnedDown)
            if (serverRows != null) confirmed = serverRows
            _state.update { state ->
                state.withRows(if (latest) confirmed else state.rows.filterNot { it.id in turnedDown }).copy(
                    saveError = when {
                        landed || state.isLoading -> state.saveError
                        !latest && !discarded && turnedDown.isEmpty() -> state.saveError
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

    /** An older server refuses a read that names a setting it doesn't have. */
    private suspend fun offeredSwitches(owner: AuthScopeSnapshot): Map<HomeSwitch, Boolean> {
        val revision = settings?.contractCapabilities()?.getOrNull()?.manifestRevision ?: return emptyMap()
        return readSwitches(owner, HomeSwitch.entries.filter { it.sinceRevision <= revision })
    }

    /** Leaves out a switch that an administrator's policy fixes or that can't be read. */
    private suspend fun readSwitches(owner: AuthScopeSnapshot, switches: List<HomeSwitch>): Map<HomeSwitch, Boolean> {
        if (switches.isEmpty()) return emptyMap()
        val values = settings?.getEffectiveValues(switches.map { it.key }, authority = owner)?.getOrNull().orEmpty()
        return buildMap {
            for (switch in switches) {
                val resolved = values[switch.key]?.takeUnless { it.constrained } ?: continue
                (resolved.value as? JsonPrimitive)?.booleanOrNull?.let { put(switch, it) }
            }
        }
    }

    /** Shows the change at once. A save that fails puts back what the server has. */
    fun setSwitch(switch: HomeSwitch, on: Boolean) {
        val owner = layout?.owner ?: return
        val settings = settings ?: return
        val shown = _state.value.switches[switch] ?: return
        if (shown == on) return
        val edit = (switchEdits[switch] ?: 0) + 1
        switchEdits[switch] = edit
        _state.update { it.copy(switches = it.switches + (switch to on), saveError = null) }
        enqueue {
            val result = settings.setProfileValue(switch.key, JsonPrimitive(on), owner)
            // The server may have stored the change although its reply was lost.
            val stored = if (result is ApiResult.Success) on else readSwitches(owner, listOf(switch))[switch]
            if (stored != null) confirmedSwitches = confirmedSwitches + (switch to stored)
            if (stored == on) repository.nextUpChanged()
            if (switchEdits[switch] != edit) return@enqueue
            _state.update {
                it.copy(
                    switches = it.switches + (switch to confirmedSwitches.getValue(switch)),
                    saveError = if (stored == on) it.saveError else result.errorText(saveFailed),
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
