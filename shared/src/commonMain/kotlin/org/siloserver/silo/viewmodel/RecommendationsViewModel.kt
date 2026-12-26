package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.book.withoutProgress
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.model.catalog.NotInterested
import org.siloserver.silo.model.recommendation.DiscoverRow
import org.siloserver.silo.model.recommendation.TasteProfile
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.MembershipActions
import org.siloserver.silo.repository.RecommendationRepository
import org.siloserver.silo.repository.port.MembershipPort
import org.siloserver.silo.repository.withMembership
import org.siloserver.silo.model.book.markedBook
import org.siloserver.silo.model.book.stateId
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText

data class RecommendationsUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val sections: List<ResolvedSection> = emptyList(),
    val tasteProfile: TasteProfile? = null,
    val error: UiText? = null,
    val membershipRead: RecommendationMembershipRead? = null,
    /** The rows were dropped because they belong to an earlier sign-in, profile or server; only a new read brings rows back. */
    val rowsOutdated: Boolean = false,
)

/** Only confirmations newer than the rows override the profile's server response. */
data class RecommendationMembershipRead(
    val generation: Long,
    val witnesses: Set<MembershipActions.Intent>,
) {
    fun project(
        sections: List<ResolvedSection>,
        actions: Map<MembershipActions.Key, MembershipActions.Action>,
        currentGeneration: Long,
        discover: Boolean,
    ): List<ResolvedSection> {
        if (generation != currentGeneration) return emptyList()
        val changes = actions.values
            .mapNotNull { action -> action.baseline?.takeIf { it.generation == generation && it !in witnesses } }
            .groupBy { it.key.itemId }
        return sections.mapNotNull { section ->
            // Discover recommends every row. Libraries use Home's section types.
            val hide = discover || section.sectionType.lowercase() in NotInterested.hidingSectionTypes
            val cards = section.items.mapNotNull { item ->
                val changed = changes[item.stateId].orEmpty()
                val marked = changed.find { it.key.kind == MembershipPort.Kind.NOT_INTERESTED }?.present
                    ?: item.userState?.notInterested
                when {
                    hide && marked == true -> null
                    changed.isEmpty() -> item
                    else -> item.copy(
                        userState = changed.fold(item.userState ?: MediaItemUserState()) { state, change ->
                            state.withMembership(change.key.kind, change.present)
                        },
                    )
                }
            }
            section.withRemainingCards(cards)
        }
    }
}

class RecommendationsViewModel(
    private val recommendationRepository: RecommendationRepository,
    catalogLanguage: org.siloserver.silo.domain.settings.CatalogLanguageRevision? = null,
    /** Backs the card menu. Without it cards show the server's state and can't change it. */
    private val mediaActions: MediaActionsCoordinator? = null,
) : ViewModel() {

    private val memberships = mediaActions?.memberships

    private val _uiState = MutableStateFlow(RecommendationsUiState())

    private val watchedChanges = mediaActions?.let { coordinator ->
        WatchedChanges(
            scope = viewModelScope,
            mediaActions = coordinator,
            // The server also recalculates a series' episode counts.
            onSettled = ::refresh,
            onSaved = { itemId, watched ->
                _uiState.update { it.copy(sections = it.sections.withWatched(listOf(itemId to watched))) }
            },
        )
    }

    // The server rows stay as read while a watched write runs, so dropping a
    // failed change shows the latest read again.
    val uiState: StateFlow<RecommendationsUiState> = mediaActions?.let { coordinator ->
        val membership = coordinator.memberships
        combine(_uiState, checkNotNull(watchedChanges).pending, membership.actions, membership.generation) { state, watched, actions, generation ->
            val read = state.membershipRead ?: return@combine state
            if (read.generation != generation) return@combine state.copy(sections = emptyList(), tasteProfile = null, rowsOutdated = true)
            val pending = watched.filterValues { coordinator.isCurrent(it.intent) }
            state.copy(
                sections = read.project(state.sections, actions, generation, discover = true)
                    .withWatched(pending.map { (itemId, change) -> itemId to change.watched }),
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, _uiState.value)
    } ?: _uiState.asStateFlow()

    private var loadGeneration = 0L
    private var loadJob: kotlinx.coroutines.Job? = null

    init {
        loadRecommendations()
        catalogLanguage?.let { language ->
            // Re-read the localized cards after a metadata-language change.
            viewModelScope.launch { language.revision.drop(1).collect { refresh() } }
        }
    }

    fun loadRecommendations() = startLoad(refreshing = false)
    fun refresh() = startLoad(refreshing = true)

    /** Shows the change on the card at once and drops it if the write fails. */
    fun setWatched(itemId: String, watched: Boolean) {
        watchedChanges?.set(itemId, watched, _uiState.value.sections.markedBook(itemId))
    }

    fun toggleFavorite(itemId: String, favorite: Boolean) =
        setMembership(itemId, MembershipPort.Kind.FAVORITE, favorite)

    fun toggleWatchlist(itemId: String, inWatchlist: Boolean) =
        setMembership(itemId, MembershipPort.Kind.WATCHLIST, inWatchlist)

    private fun setMembership(itemId: String, kind: MembershipPort.Kind, present: Boolean) {
        val membership = memberships ?: return
        val intent = membership.begin(itemId, kind, present)
        viewModelScope.launch { membership.perform(intent) }
    }

    private fun startLoad(refreshing: Boolean) {
        val run = ++loadGeneration
        loadJob?.cancel()
        _uiState.update { it.copy(isLoading = !refreshing, isRefreshing = refreshing, tasteProfile = null, error = null) }
        loadJob = viewModelScope.launch { fetchRecommendations(run) }
    }

    private suspend fun fetchRecommendations(run: Long) = coroutineScope {
        val owner = recommendationRepository.captureDiscoverAuthority()
        if (run != loadGeneration || !currentCoroutineContext().isActive) return@coroutineScope
        if (owner == null) {
            _uiState.update { it.copy(isLoading = false, isRefreshing = false, sections = emptyList(), error = UiText.Key(SharedString.RecommendationsSignedOut)) }
            return@coroutineScope
        }
        val read = memberships?.let { RecommendationMembershipRead(owner.identityGeneration, it.readWitnesses()) }
        if (read != null && _uiState.value.membershipRead?.generation != read.generation) {
            // Never retain another profile's rows if this refresh fails.
            _uiState.update { it.copy(sections = emptyList(), membershipRead = read) }
        }
        val discoverResultDeferred = async { recommendationRepository.getDiscover(owner) }
        val tasteProfileResultDeferred = async {
            recommendationRepository.getTasteProfile(owner)
        }

        val discoverResult = discoverResultDeferred.await()
        val tasteProfile = when (val result = tasteProfileResultDeferred.await()) {
            is ApiResult.Success -> result.data
            else -> null
        }

        val mayPublish = recommendationRepository.isDiscoverAuthorityCurrent(owner)
        if (run != loadGeneration || !currentCoroutineContext().isActive) return@coroutineScope
        if (!mayPublish) {
            _uiState.update { it.copy(isLoading = false, isRefreshing = false, tasteProfile = null, sections = emptyList()) }
            return@coroutineScope
        }
        when (discoverResult) {
            is ApiResult.Success -> {
                val sections = discoverResult.data.rows.toResolvedSections()

                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isRefreshing = false,
                        sections = sections,
                        membershipRead = read,
                        tasteProfile = tasteProfile,
                        error = null,
                    )
                }
            }

            is ApiResult.Error -> {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isRefreshing = false,
                        tasteProfile = tasteProfile,
                        error = discoverResult.errorText(SharedString.RecommendationsLoadFailed),
                    )
                }
            }

            is ApiResult.NetworkError -> {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isRefreshing = false,
                        tasteProfile = tasteProfile,
                        error = UiText.Key(SharedString.NetworkError),
                    )
                }
            }
        }
    }

}

/**
 * [changes] are titles' ids with their new watched state, oldest first. A
 * series' change covers its episodes, so an episode takes the newest of its own
 * and its series'. The resume point is cleared, as the server does.
 */
fun List<ResolvedSection>.withWatched(changes: List<Pair<String, Boolean>>): List<ResolvedSection> {
    if (changes.isEmpty()) return this
    return map { section ->
        section.copy(
            items = section.items.map { item ->
                item.withWatched(changes.lastOrNull { (id, _) -> id == item.contentId || id == item.seriesId }?.second)
            },
        )
    }
}

private fun SectionItem.withWatched(watched: Boolean?): SectionItem =
    if (watched == null) this
    else copy(userState = (userState ?: MediaItemUserState()).withPlayed(watched), positionSeconds = 0.0, book = book?.withoutProgress())

internal fun List<DiscoverRow>.toResolvedSections(): List<ResolvedSection> =
    map(DiscoverRow::toResolvedSection)
        .filter { it.items.isNotEmpty() }
        .distinctBy(ResolvedSection::id)
        .sortedByDescending { it.title.equals("For You", ignoreCase = true) }

/**
 * Modern servers provide a stable section kind, and for the kinds that can
 * repeat (clusters, genres) a key alongside it. The other kinds are singletons
 * and the server sends no key at all, so the kind alone IS their stable
 * identity.
 *
 * Requiring a key would push exactly those rows onto the legacy path below,
 * whose identity includes the row's contents — and "Popular" and "Recently
 * Added" change contents constantly. Their section id would then change on
 * every refresh, which is what the For You detail return matches on.
 *
 * Accepting a *bare* kind is not safe either: two keyless rows sharing a kind
 * encode identically, and [toResolvedSections] resolves duplicates by dropping
 * them, so a row would silently vanish from the feed. So the kind alone is
 * trusted only for kinds this client knows to be singletons — see
 * [SingletonServerSectionKinds]. A repeatable or unrecognised kind arriving
 * without a key falls back to content identity, which is unique by
 * construction.
 *
 * Servers that send no kind at all fall back the same way, because type+label
 * alone is not unique. Length-prefixing every component keeps the encoding
 * unambiguous even when a label contains separators.
 */
private fun DiscoverRow.toResolvedSection(): ResolvedSection = ResolvedSection(
    id = stableSectionId(),
    sectionType = type,
    title = label,
    // Discover rows carry no `featured` flag of their own, but the personalised
    // "for-you-main" row is the one the server ranks highest for this profile,
    // so it is the natural hero. Marking it here lets any client hero-render it
    // through the shared [splitFeatured] path; clients that want a flat feed
    // simply ignore the flag.
    featured = sectionKind?.equals(ForYouMainSectionKind, ignoreCase = true) == true,
    itemLimit = items.size,
    totalCount = items.size,
    items = items,
)

private const val ForYouMainSectionKind = "for-you-main"

/**
 * Section kinds the server emits at most once per discover response, and
 * therefore sends with no key. Mirrors `discoverRowSectionKey` in the server's
 * `internal/api/handlers/recommendations.go`; the repeatable kinds it can
 * return — `cluster` and `genre` — are deliberately absent, because those
 * always carry a key and must never be identified by kind alone.
 */
private val SingletonServerSectionKinds = setOf(
    ForYouMainSectionKind,
    "similar-users",
    "popular",
    "recently-added",
    "top-rated",
)

private fun DiscoverRow.stableSectionId(): String {
    val kind = sectionKind?.takeIf(String::isNotBlank)
    val key = sectionKey?.takeIf(String::isNotBlank)
    if (kind != null && (key != null || kind in SingletonServerSectionKinds)) {
        return "discover:server:${encodeIdentityPart(kind)}${encodeIdentityPart(key.orEmpty())}"
    }

    val itemIdentities = items
        .map { item -> encodeIdentityPart(item.type) + encodeIdentityPart(item.contentId) }
        .sorted()
        .joinToString(separator = "")
    return "discover:legacy:" +
        encodeIdentityPart(type) +
        encodeIdentityPart(label) +
        encodeIdentityPart(itemIdentities)
}

private fun encodeIdentityPart(value: String): String = "${value.length}:$value"
