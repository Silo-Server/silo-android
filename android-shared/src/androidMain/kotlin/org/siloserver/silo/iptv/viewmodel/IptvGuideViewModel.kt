package org.siloserver.silo.iptv.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.siloserver.silo.iptv.IptvAccount
import org.siloserver.silo.iptv.IptvCategory
import org.siloserver.silo.iptv.IptvChannel
import org.siloserver.silo.iptv.IptvChannelPrefs
import org.siloserver.silo.iptv.IptvCustomGroup
import org.siloserver.silo.iptv.IptvGuideTimeline
import org.siloserver.silo.iptv.IptvProgram
import org.siloserver.silo.iptv.IptvReminder
import org.siloserver.silo.iptv.repository.IptvRepository
import org.siloserver.silo.iptv.repository.IptvSearchResult
import org.siloserver.silo.iptv.repository.IptvSyncStatus
import org.siloserver.silo.iptv.store.IptvSettings

enum class IptvGuideMode {
    SIDEBAR,
    GRID,
}

enum class IptvFilterChip(val label: String) {
    ALL("All"),
    FAVORITES("Favourites"),
    CATCH_UP("Catch-up"),
}

data class IptvSidebarCategory(
    val id: String,
    val accountId: String?,
    val name: String,
    val count: Int,
    val isSpecialFavorites: Boolean = false,
    val isSpecialAll: Boolean = false,
    val isCustomGroup: Boolean = false,
    val isLocked: Boolean = false,
)

data class IptvGuideHero(
    val channel: IptvChannel? = null,
    val program: IptvProgram? = null,
    val isFavorite: Boolean = false,
    val hasReminder: Boolean = false,
)

data class IptvGuideUiState(
    val accounts: List<IptvAccount> = emptyList(),
    val settings: IptvSettings = IptvSettings(),
    val syncStatus: IptvSyncStatus = IptvSyncStatus(),
    val requestsLast24h: Int = 0,
    val sidebarCategories: List<IptvSidebarCategory> = emptyList(),
    val allCategories: List<IptvCategory> = emptyList(),
    val customGroups: List<IptvCustomGroup> = emptyList(),
    val selectedCategoryId: String = SPECIAL_ALL_ID,
    val visibleChannels: List<IptvChannel> = emptyList(),
    val programsByChannelKey: Map<String, List<IptvProgram>> = emptyMap(),
    val channelPrefs: Map<String, IptvChannelPrefs> = emptyMap(),
    val reminders: List<IptvReminder> = emptyList(),
    val mode: IptvGuideMode = IptvGuideMode.SIDEBAR,
    val filterChip: IptvFilterChip = IptvFilterChip.ALL,
    val dayOffset: Int = 0,
    val windowStartMs: Long = IptvGuideTimeline.floorToHalfHour(System.currentTimeMillis()) - IptvGuideTimeline.HALF_HOUR_MS,
    val windowEndMs: Long = IptvGuideTimeline.floorToHalfHour(System.currentTimeMillis()) + 7L * 3_600_000L,
    val nowMs: Long = System.currentTimeMillis(),
    val hero: IptvGuideHero = IptvGuideHero(),
    val unlockedCategoryIds: Set<String> = emptySet(),
    val searchQuery: String = "",
    val searchResult: IptvSearchResult = IptvSearchResult(emptyList(), emptyList()),
    val bannerMessage: String? = null,
) {
    val hasAccounts: Boolean get() = accounts.isNotEmpty()
    val selectedCategory: IptvSidebarCategory?
        get() = sidebarCategories.firstOrNull { it.id == selectedCategoryId }

    companion object {
        const val SPECIAL_FAVORITES_ID = "__favorites__"
        const val SPECIAL_ALL_ID = "__all__"
    }
}

/**
 * Shared Live TV Guide & Settings ViewModel for both Android TV and Phone apps.
 *
 * Browsing, category switching, and focus moves read exclusively from the local
 * Room cache (0 provider HTTP requests).
 */
class IptvGuideViewModel(
    val repository: IptvRepository,
) : ViewModel() {

    private val _localState = MutableStateFlow(LocalGuideControlState())
    private val _programs = MutableStateFlow<Map<String, List<IptvProgram>>>(emptyMap())
    private val _searchResult = MutableStateFlow(IptvSearchResult(emptyList(), emptyList()))
    private val _hero = MutableStateFlow(IptvGuideHero())
    private val _nowMs = MutableStateFlow(System.currentTimeMillis())
    private val _bannerMessage = MutableStateFlow<String?>(null)

    private var heroDebounceJob: Job? = null
    private var shortEpgDebounceJob: Job? = null
    private var programsLoadJob: Job? = null
    private var searchJob: Job? = null

    private data class LocalGuideControlState(
        val selectedCategoryId: String = IptvGuideUiState.SPECIAL_ALL_ID,
        val mode: IptvGuideMode = IptvGuideMode.SIDEBAR,
        val filterChip: IptvFilterChip = IptvFilterChip.ALL,
        val dayOffset: Int = 0,
        val unlockedCategoryIds: Set<String> = emptySet(),
        val searchQuery: String = "",
    )

    private data class RepoSnapshot(
        val accounts: List<IptvAccount>,
        val categories: List<IptvCategory>,
        val channels: List<IptvChannel>,
        val prefs: Map<String, IptvChannelPrefs>,
        val customGroups: List<IptvCustomGroup>,
        val reminders: List<IptvReminder>,
        val settings: IptvSettings,
        val syncStatus: IptvSyncStatus,
        val requests24h: Int,
    )

    private val repoSnapshot = combine(
        combine(
            repository.accounts,
            repository.categories,
            repository.channels,
            repository.channelPrefs,
            repository.customGroups,
        ) { accs, cats, chs, prefs, custom ->
            Tuple5(accs, cats, chs, prefs, custom)
        },
        combine(
            repository.reminders,
            repository.settingsStore.settings,
            repository.syncStatus,
            repository.observeRequestsLast24h(),
        ) { rems, settings, sync, reqs ->
            Tuple4(rems, settings, sync, reqs)
        },
    ) { first, second ->
        RepoSnapshot(
            accounts = first.a,
            categories = first.b,
            channels = first.c,
            prefs = first.d,
            customGroups = first.e,
            reminders = second.a,
            settings = second.b,
            syncStatus = second.c,
            requests24h = second.d,
        )
    }

    val uiState: StateFlow<IptvGuideUiState> = combine(
        repoSnapshot,
        _localState,
        _programs,
        _hero,
        combine(_nowMs, _searchResult, _bannerMessage) { n, s, b -> Triple(n, s, b) },
    ) { snap, local, progs, hero, extra ->
        val now = extra.first
        val (winStart, winEnd) = IptvGuideTimeline.windowForDay(now, local.dayOffset)

        val lockedCatKeys = snap.categories
            .filter { (it.isLocked || (it.isAdult && snap.settings.lockAdultGroups)) && "${it.accountId}|${it.categoryId}" !in local.unlockedCategoryIds }
            .mapTo(HashSet()) { "${it.accountId}|${it.categoryId}" }
        val hiddenCatKeys = snap.categories
            .filter { it.isHidden }
            .mapTo(HashSet()) { "${it.accountId}|${it.categoryId}" }

        fun isChannelAllowed(ch: IptvChannel): Boolean {
            val pref = snap.prefs["${ch.accountId}|${ch.channelKey}"]
            if (pref?.isHidden == true) return false
            val catKey = "${ch.accountId}|${ch.categoryId}"
            if (catKey in hiddenCatKeys) return false
            if (snap.settings.hideLockedChannelsInGuide && (catKey in lockedCatKeys || (ch.isAdult && snap.settings.lockAdultGroups && catKey !in local.unlockedCategoryIds))) {
                return false
            }
            return true
        }

        val allowedChannels = snap.channels.filter(::isChannelAllowed)
        val favoriteChannels = allowedChannels.filter { snap.prefs["${it.accountId}|${it.channelKey}"]?.isFavorite == true }

        val sidebarCategories = buildList {
            add(
                IptvSidebarCategory(
                    id = IptvGuideUiState.SPECIAL_FAVORITES_ID,
                    accountId = null,
                    name = "Favourites",
                    count = favoriteChannels.size,
                    isSpecialFavorites = true,
                ),
            )
            add(
                IptvSidebarCategory(
                    id = IptvGuideUiState.SPECIAL_ALL_ID,
                    accountId = null,
                    name = "All Channels",
                    count = allowedChannels.size,
                    isSpecialAll = true,
                ),
            )
            for (cg in snap.customGroups) {
                val count = allowedChannels.count { snap.prefs["${it.accountId}|${it.channelKey}"]?.customGroupId == cg.id }
                add(
                    IptvSidebarCategory(
                        id = "custom:${cg.id}",
                        accountId = null,
                        name = cg.name,
                        count = count,
                        isCustomGroup = true,
                    ),
                )
            }
            val countByCatKey = snap.channels.groupingBy { "${it.accountId}|${it.categoryId}" }.eachCount()
            for (cat in snap.categories) {
                if (cat.isHidden) continue
                val key = "${cat.accountId}|${cat.categoryId}"
                val count = countByCatKey[key] ?: 0
                if (count == 0) continue
                val isLocked = (cat.isLocked || (cat.isAdult && snap.settings.lockAdultGroups)) && key !in local.unlockedCategoryIds
                add(
                    IptvSidebarCategory(
                        id = key,
                        accountId = cat.accountId,
                        name = cat.name,
                        count = count,
                        isLocked = isLocked,
                    ),
                )
            }
        }

        val effectiveCatId = if (sidebarCategories.any { it.id == local.selectedCategoryId }) {
            local.selectedCategoryId
        } else {
            IptvGuideUiState.SPECIAL_ALL_ID
        }

        val baseChannels = when {
            effectiveCatId == IptvGuideUiState.SPECIAL_FAVORITES_ID -> favoriteChannels
            effectiveCatId == IptvGuideUiState.SPECIAL_ALL_ID -> allowedChannels
            effectiveCatId.startsWith("custom:") -> {
                val cgId = effectiveCatId.removePrefix("custom:")
                allowedChannels.filter { snap.prefs["${it.accountId}|${it.channelKey}"]?.customGroupId == cgId }
            }
            else -> {
                val locked = effectiveCatId in lockedCatKeys
                if (locked) {
                    emptyList()
                } else {
                    snap.channels.filter { ch ->
                        "${ch.accountId}|${ch.categoryId}" == effectiveCatId &&
                            snap.prefs["${ch.accountId}|${ch.channelKey}"]?.isHidden != true
                    }
                }
            }
        }

        val filteredChannels = when (local.filterChip) {
            IptvFilterChip.ALL -> baseChannels
            IptvFilterChip.FAVORITES -> baseChannels.filter { snap.prefs["${it.accountId}|${it.channelKey}"]?.isFavorite == true }
            IptvFilterChip.CATCH_UP -> baseChannels.filter { it.hasArchive }
        }

        val finalChannels = if (snap.settings.hideChannelsWithoutGuide && progs.isNotEmpty()) {
            filteredChannels.filter { !progs["${it.accountId}|${it.channelKey}"].isNullOrEmpty() }
        } else {
            filteredChannels
        }

        val activeHero = if (hero.channel != null) {
            val ch = hero.channel
            val isFav = snap.prefs["${ch.accountId}|${ch.channelKey}"]?.isFavorite == true
            val hasRem = hero.program?.let { p ->
                snap.reminders.any { it.accountId == ch.accountId && it.channelKey == ch.channelKey && it.startUtcMs == p.startUtcMs }
            } ?: false
            hero.copy(isFavorite = isFav, hasReminder = hasRem)
        } else {
            val firstCh = finalChannels.firstOrNull()
            val firstProg = firstCh?.let { ch ->
                progs["${ch.accountId}|${ch.channelKey}"]?.firstOrNull { it.isLiveAt(now) }
                    ?: progs["${ch.accountId}|${ch.channelKey}"]?.firstOrNull()
            }
            IptvGuideHero(
                channel = firstCh,
                program = firstProg,
                isFavorite = firstCh?.let { snap.prefs["${it.accountId}|${it.channelKey}"]?.isFavorite == true } ?: false,
            )
        }

        IptvGuideUiState(
            accounts = snap.accounts,
            settings = snap.settings,
            syncStatus = snap.syncStatus,
            requestsLast24h = snap.requests24h,
            sidebarCategories = sidebarCategories,
            allCategories = snap.categories,
            customGroups = snap.customGroups,
            selectedCategoryId = effectiveCatId,
            visibleChannels = finalChannels,
            programsByChannelKey = progs,
            channelPrefs = snap.prefs,
            reminders = snap.reminders,
            mode = local.mode,
            filterChip = local.filterChip,
            dayOffset = local.dayOffset,
            windowStartMs = winStart,
            windowEndMs = winEnd,
            nowMs = now,
            hero = activeHero,
            unlockedCategoryIds = local.unlockedCategoryIds,
            searchQuery = local.searchQuery,
            searchResult = extra.second,
            bannerMessage = extra.third,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), IptvGuideUiState())

    init {
        // 30-second clock tick for the red now-line and live progress bars
        viewModelScope.launch {
            while (isActive) {
                delay(30_000L)
                _nowMs.value = System.currentTimeMillis()
            }
        }
        // Polite launch sync (0 HTTP requests when cache is fresh)
        viewModelScope.launch {
            repository.syncIfDue()
        }
        // Keep visible window programmes loaded whenever visible channels or day change
        viewModelScope.launch {
            uiState.collect { st ->
                loadProgramsForWindow(st.visibleChannels, st.windowStartMs, st.windowEndMs)
            }
        }
    }

    private var lastLoadedKey: Triple<Int, Long, Long>? = null

    private fun loadProgramsForWindow(
        channels: List<IptvChannel>,
        windowStartMs: Long,
        windowEndMs: Long,
    ) {
        if (channels.isEmpty()) return
        val slice = channels.take(200)
        val sig = Triple(slice.hashCode(), windowStartMs, windowEndMs)
        if (sig == lastLoadedKey) return
        lastLoadedKey = sig

        programsLoadJob?.cancel()
        programsLoadJob = viewModelScope.launch {
            val loaded = repository.getProgramsForChannels(slice, windowStartMs, windowEndMs)
            _programs.value = loaded
        }
    }

    fun selectCategory(categoryId: String) {
        _localState.update { it.copy(selectedCategoryId = categoryId) }
        _hero.value = IptvGuideHero()
    }

    fun setMode(mode: IptvGuideMode) {
        _localState.update { it.copy(mode = mode) }
    }

    fun cycleFilterChip() {
        _localState.update { cur ->
            val values = IptvFilterChip.entries
            val next = values[(values.indexOf(cur.filterChip) + 1) % values.size]
            cur.copy(filterChip = next)
        }
    }

    fun setFilterChip(chip: IptvFilterChip) {
        _localState.update { it.copy(filterChip = chip) }
    }

    fun shiftDay(delta: Int) {
        _localState.update { cur ->
            val next = (cur.dayOffset + delta).coerceIn(-2, 3)
            cur.copy(dayOffset = next)
        }
    }

    fun jumpToNow() {
        _nowMs.value = System.currentTimeMillis()
        _localState.update { it.copy(dayOffset = 0) }
    }

    fun onHeroFocused(channel: IptvChannel, program: IptvProgram?, immediate: Boolean = false) {
        heroDebounceJob?.cancel()
        if (immediate) {
            _hero.value = IptvGuideHero(channel = channel, program = program)
        } else {
            heroDebounceJob = viewModelScope.launch {
                delay(140L)
                _hero.value = IptvGuideHero(channel = channel, program = program)
            }
        }

        // Single-channel debounced short-EPG fallback if XMLTV has no listings for this channel
        if (program == null) {
            shortEpgDebounceJob?.cancel()
            shortEpgDebounceJob = viewModelScope.launch {
                delay(650L)
                repository.fetchShortEpgFallbackIfNeeded(channel)
                val st = uiState.value
                val refreshed = repository.getProgramsForChannels(listOf(channel), st.windowStartMs, st.windowEndMs)
                if (refreshed.isNotEmpty()) {
                    _programs.update { it + refreshed }
                }
            }
        }
    }

    fun unlockCategoryWithPin(categoryId: String, pin: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = repository.settingsStore.verifyParentalPin(pin)
            if (ok) {
                _localState.update {
                    it.copy(
                        unlockedCategoryIds = it.unlockedCategoryIds + categoryId,
                        selectedCategoryId = categoryId,
                    )
                }
            }
            onResult(ok)
        }
    }

    fun updateSearchQuery(query: String) {
        _localState.update { it.copy(searchQuery = query) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(200L)
            _searchResult.value = repository.searchGuide(query)
        }
    }

    fun toggleFavorite(channel: IptvChannel) {
        viewModelScope.launch {
            repository.toggleFavorite(channel)
        }
    }

    fun toggleReminder(channel: IptvChannel, program: IptvProgram) {
        viewModelScope.launch {
            val added = repository.toggleReminder(channel, program)
            showBanner(if (added) "Reminder set for ${program.title}" else "Reminder removed")
        }
    }

    fun addXtreamAccount(
        name: String,
        serverUrl: String,
        username: String,
        password: String,
        customEpgUrl: String?,
        onDone: (Result<IptvAccount>) -> Unit,
    ) {
        viewModelScope.launch {
            val res = repository.addXtreamAccount(name, serverUrl, username, password, customEpgUrl)
            res.onSuccess { showBanner("Added ${it.name}") }
            onDone(res)
        }
    }

    fun addM3uAccount(
        name: String,
        playlistUrl: String,
        epgUrl: String?,
        onDone: (Result<IptvAccount>) -> Unit,
    ) {
        viewModelScope.launch {
            val res = repository.addM3uAccount(name, playlistUrl, epgUrl)
            res.onSuccess { showBanner("Added ${it.name}") }
            onDone(res)
        }
    }

    fun refreshAccountNow(accountId: String) {
        viewModelScope.launch {
            val res = repository.refreshAccountNow(accountId)
            res.onFailure { showBanner(it.message ?: "Refresh failed") }
                .onSuccess { showBanner("Channels & TV Guide updated") }
        }
    }

    fun refreshEpgNow(accountId: String) {
        viewModelScope.launch {
            val res = repository.refreshEpgOnlyNow(accountId)
            res.onFailure { showBanner(it.message ?: "Guide refresh failed") }
                .onSuccess { showBanner("TV Guide updated") }
        }
    }

    fun removeAccount(accountId: String) {
        viewModelScope.launch {
            repository.removeAccount(accountId)
            showBanner("Account removed")
        }
    }

    fun showBanner(message: String) {
        viewModelScope.launch {
            _bannerMessage.value = message
            delay(3_000L)
            if (_bannerMessage.value == message) _bannerMessage.value = null
        }
    }

    private data class Tuple4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
    private data class Tuple5<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)
}
