package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionPhase
import org.siloserver.silo.network.apiv2.NotInterestedV2Api
import org.siloserver.silo.network.isExpiredCursor
import org.siloserver.silo.repository.MembershipActions
import org.siloserver.silo.repository.port.MembershipPort

data class NotInterestedListUiState(
    val items: List<BrowseItem> = emptyList(),
    /** The first page is loading. */
    val isLoading: Boolean = true,
    /** The first page failed; nothing is shown. */
    val loadFailed: Boolean = false,
    val isLoadingMore: Boolean = false,
    val loadMoreFailed: Boolean = false,
    val hasMore: Boolean = false,
    /** Titles the last page added that weren't already listed; null after a first page. */
    internal val lastPageAdded: Set<String>? = null,
    /** The last page added no title that is still shown. */
    internal val lastPageAddedNone: Boolean = false,
    /** Titles whose Show in Recommendations is on its way to the server. */
    val restoring: Set<String> = emptySet(),
    /** Titles whose Show in Recommendations finished without the server confirming it. */
    val restoreFailed: Set<String> = emptySet(),
    internal val readWitnesses: Map<String, Set<MembershipActions.Intent>> = emptyMap(),
) {
    /** Loaded, and nothing is marked. */
    val isEmpty: Boolean get() = !isLoading && !loadFailed && items.isEmpty() && !hasMore
}

/**
 * Settings → Not Interested: the profile's marked titles, newest mark first,
 * a cursor page at a time, each with Show in Recommendations to clear its
 * mark. A cleared title leaves the list once the server confirms it.
 */
class NotInterestedListViewModel(
    private val api: NotInterestedV2Api,
    private val memberships: MembershipActions,
    private val identity: IdentityTransitionBarrier,
    private val pageSize: Int = 50,
) : ViewModel() {
    private val state = MutableStateFlow(NotInterestedListUiState())

    val uiState: StateFlow<NotInterestedListUiState> = combine(state, memberships.actions) { state, actions ->
        val own = actions.values.filter {
            it.intent.key.kind == MembershipPort.Kind.NOT_INTERESTED && memberships.current(it.intent)
        }
        val cleared = own.filter { action ->
            val baseline = action.baseline
            baseline != null && !baseline.present && baseline !in state.readWitnesses[action.intent.key.itemId].orEmpty()
        }.map { it.intent.key.itemId }.toSet()
        val clearing = own.filter { !it.intent.present && !it.confirmed }
        state.copy(
            items = state.items.filterNot { it.contentId in cleared },
            // A clear that lands while a page is read can hide everything it added.
            lastPageAddedNone = state.lastPageAdded?.all { it in cleared } ?: false,
            restoring = clearing.filter { it.busy || it.completion == null }.map { it.intent.key.itemId }.toSet(),
            restoreFailed = clearing.filter { !it.busy && it.completion != null }.map { it.intent.key.itemId }.toSet(),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, NotInterestedListUiState())

    private var owner: AuthScopeSnapshot? = null
    /** The identity generation the listed rows were read under. */
    private var rowsIdentity: Long? = null
    private var cursor: String? = null
    /** The viewer's marks already confirmed when the first page was read. */
    private var listedMarks: Set<MembershipActions.Intent> = emptySet()
    private var generation = 0

    init {
        load(reset = true)
        viewModelScope.launch {
            // Another profile's titles must not stay listed, or be put back
            // for the new one. Clear them as the change starts (which also
            // drops any page in flight) and read once the new identity is in.
            identity.transitions.collect { transition ->
                when (transition.phase) {
                    IdentityTransitionPhase.WILL_CHANGE -> {
                        generation++
                        state.value = NotInterestedListUiState()
                    }
                    IdentityTransitionPhase.DID_CHANGE -> load(reset = true)
                }
            }
        }
        viewModelScope.launch {
            // Neither app asks for the next page without a row to reach: TV
            // when a row near the end takes focus, phone when its footer's
            // count changes. Keep reading while nothing new is shown, as
            // when every listed title was put back or a page brought none.
            uiState.collect {
                if (it.hasMore && !it.loadMoreFailed && (it.items.isEmpty() || it.lastPageAddedNone)) loadMore()
            }
        }
    }

    fun retry() = load(reset = true)

    /** Reads the list again when it is shown again; the first showing already reads it. */
    fun reloadIfSettled() {
        if (!state.value.isLoading) load(reset = true)
    }

    /** Reads the list again if a title was marked since, as from a title page opened here. */
    fun reloadIfMarked() {
        if (!listedMarks.containsAll(confirmedMarks())) reloadIfSettled()
    }

    // The writes themselves, not their baselines: a title page renews a
    // baseline each time it reads the mark, which changes nothing here.
    private fun confirmedMarks(): Set<MembershipActions.Intent> = memberships.actions.value.values
        .filter { it.confirmed && it.intent.present && it.intent.key.kind == MembershipPort.Kind.NOT_INTERESTED }
        .map { it.intent }.toSet()

    fun loadMore() {
        val current = state.value
        if (current.isLoading || current.isLoadingMore || current.loadFailed || !current.hasMore) return
        load(reset = cursor == null)
    }

    /**
     * Show in Recommendations: clears the title's mark through the membership
     * outbox. A row can still be on screen, and tapped, after a profile switch
     * has begun; its clear would then go out as the new profile. So it acts
     * only while the listed rows belong to the current identity.
     */
    fun restore(itemId: String) {
        if (rowsIdentity != identity.generation.value || state.value.items.none { it.contentId == itemId }) return
        val intent = memberships.begin(itemId, MembershipPort.Kind.NOT_INTERESTED, false)
        viewModelScope.launch { memberships.perform(intent) }
    }

    private fun load(reset: Boolean) {
        val requestGeneration = if (reset) ++generation else generation
        val after = if (reset) null else cursor
        state.update {
            if (reset) it.copy(isLoading = true, loadFailed = false, loadMoreFailed = false)
            else it.copy(isLoadingMore = true, loadMoreFailed = false)
        }
        viewModelScope.launch {
            val pageIdentity = identity.generation.value
            val pageOwner = if (reset) api.capture() else owner
            val witnesses = memberships.readWitnesses()
            val marks = confirmedMarks()
            val result = if (pageOwner == null) null else api.list(pageOwner, after, pageSize)
            if (requestGeneration != generation) return@launch
            if (result is ApiResult.Success) {
                owner = pageOwner
                if (reset) {
                    rowsIdentity = pageIdentity
                    listedMarks = marks
                }
                cursor = result.data.nextCursor
                state.update { current ->
                    val known = if (reset) emptyList() else current.items
                    val added = result.data.items.filter { item -> known.none { it.contentId == item.contentId } }
                    current.copy(
                        items = known + added,
                        readWitnesses = (if (reset) emptyMap() else current.readWitnesses) +
                            added.associate { it.contentId to witnesses },
                        // A cursor that doesn't move would read the same page forever.
                        hasMore = result.data.nextCursor != null && result.data.nextCursor != after,
                        lastPageAdded = if (reset) null else added.map { it.contentId }.toSet(),
                        isLoading = false,
                        isLoadingMore = false,
                        loadFailed = false,
                        loadMoreFailed = false,
                    )
                }
            } else {
                // Retry starts over: the server won't take this cursor again.
                if (result?.isExpiredCursor == true) cursor = null
                state.update {
                    if (reset) it.copy(isLoading = false, loadFailed = true, items = emptyList(), hasMore = false)
                    else it.copy(isLoadingMore = false, loadMoreFailed = true)
                }
            }
        }
    }
}
