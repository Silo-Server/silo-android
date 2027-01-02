package org.siloserver.silo.android.ui.screens.watchparty

import org.siloserver.silo.android.ui.components.MediaCardActions
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.siloserver.silo.common.watchparty.watchPartyTime
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import org.siloserver.silo.common.i18n.text
import androidx.annotation.StringRes
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.BackdropCard
import org.siloserver.silo.android.ui.components.MediaCard
import org.siloserver.silo.android.ui.navigation.LocalHeroSourceHandoff
import org.siloserver.silo.android.ui.navigation.LocalSharedTransitionScope
import org.siloserver.silo.android.ui.theme.SiloOnSurface
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.android.ui.theme.SiloPageBackground
import org.siloserver.silo.android.ui.theme.SiloSecondaryText
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.sectionTitle
import org.siloserver.silo.common.watchparty.watchPartyDisplayName
import org.siloserver.silo.common.watchparty.watchPartyEpisodeLine
import org.siloserver.silo.common.watchparty.watchPartyHistoryLabel
import org.siloserver.silo.common.watchparty.watchPartyNameList
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.watchtogether.ItemMemberState
import org.siloserver.silo.model.watchtogether.PickerEntry
import org.siloserver.silo.model.watchtogether.PickerNextUp
import org.siloserver.silo.model.watchtogether.RoomMember
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.viewmodel.WatchPartyEpisodePicker
import org.siloserver.silo.viewmodel.WatchPartyHomeShelves
import org.siloserver.silo.viewmodel.WatchPartyItem
import org.siloserver.silo.viewmodel.WatchPartySeries
import org.siloserver.silo.viewmodel.toPartySeries
import org.siloserver.silo.viewmodel.WatchPartySpoilers
import org.siloserver.silo.viewmodel.WatchPartyPickerViewModel
import org.siloserver.silo.viewmodel.loadHomeShelves
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeRange

/** What choosing a title in the picker does. */
internal enum class WatchPartyPickMode(
    @StringRes val title: Int,
    @StringRes val eyebrow: Int,
    @StringRes val confirmLabel: Int,
) {
    /** Host Picks host: stage it as the next title. */
    Stage(
        CommonR.string.watchParty_picker_select,
        CommonR.string.watchParty_picker_watchTogether,
        CommonR.string.watchParty_confirm_choose,
    ),

    /** Host Picks host while the party plays: everyone switches to it now. */
    Replace(
        CommonR.string.watchParty_picker_select,
        CommonR.string.watchParty_picker_watchTogether,
        CommonR.string.watchParty_confirm_playForEveryone,
    ),

    /** Everyone else, and vote rooms: suggest it. */
    Suggest(
        CommonR.string.watchParty_picker_suggest,
        CommonR.string.watchParty_picker_suggestToParty,
        CommonR.string.watchParty_confirm_addSuggestion,
    ),
}

/**
 * The room picker, after Apple's `WatchPartyMediaPicker`: full screen, search
 * on top, then Home-style shelves (the group's rows, this profile's resume
 * row, Home's discovery rows, and the newest movies and series). Choosing a
 * title opens a confirmation page with who in the room has seen it. A
 * series offers the resolved episode, and all its episodes one tap away on a
 * page of their own ([WatchPartyEpisodePage]).
 */
@Composable
internal fun WatchPartyPicker(
    mode: WatchPartyPickMode,
    roomMembers: List<RoomMember>,
    memberState: suspend (String) -> ItemMemberState?,
    onPick: (WatchPartyItem) -> Unit,
    onDismiss: () -> Unit,
    viewModel: WatchPartyPickerViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsState()
    DisposableEffect(viewModel) {
        viewModel.loadRows()
        onDispose { viewModel.closePicker() }
    }
    val membership = state.membership ?: return
    // Drop remembered choices, focus and in-flight lookups when the room is replaced.
    key(membership) {
        WatchPartyPickerContent(mode, roomMembers, memberState, onPick, onDismiss, viewModel, state, membership)
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun WatchPartyPickerContent(
    mode: WatchPartyPickMode,
    roomMembers: List<RoomMember>,
    memberState: suspend (String) -> ItemMemberState?,
    onPick: (WatchPartyItem) -> Unit,
    onDismiss: () -> Unit,
    viewModel: WatchPartyPickerViewModel,
    state: WatchPartyPickerViewModel.PickerState,
    membership: Long,
) {
    val sections: SectionRepository = koinInject()
    val catalog: CatalogRepository = koinInject()
    val shelves by produceState(WatchPartyHomeShelves()) { value = viewModel.loadHomeShelves(membership, sections, catalog) }
    /** The pages over the shelves, the open one last. */
    var pages by remember { mutableStateOf(emptyList<PickerPage>()) }

    val scope = rememberCoroutineScope()
    var pendingSeries by remember { mutableStateOf<Job?>(null) }
    var fromShelf by remember { mutableStateOf<String?>(null) }
    val positions = rememberSaveableStateHolder()

    fun browse(series: WatchPartySeries) {
        if (viewModel.ownsMembership(membership)) pages += PickerPage.Episodes(viewModel.episodes(series, membership, scope))
    }

    fun open(item: SectionItem, shelf: String?) {
        pendingSeries?.cancel()
        fromShelf = shelf
        when (item.type) {
            "episode" -> pages += PickerPage.Confirm(WatchPartyChoice.episode(item))
            "series" -> pendingSeries = scope.launch {
                val nextUp = viewModel.suggestedEpisode(item.contentId)
                ensureActive()
                if (!viewModel.ownsMembership(membership)) return@launch
                if (nextUp != null) pages += PickerPage.Confirm(WatchPartyChoice.nextUp(item, nextUp)) else browse(item.toPartySeries())
            }
            else -> pages += PickerPage.Confirm(WatchPartyChoice.title(item))
        }
    }

    fun back() {
        // Opening the same series again starts over.
        (pages.lastOrNull() as? PickerPage.Episodes)?.let {
            it.picker.close()
            positions.removeState(it.key)
        }
        pages = pages.dropLast(1)
    }

    fun pick(item: WatchPartyItem) {
        if (!viewModel.ownsMembership(membership)) return
        onPick(item)
        onDismiss()
    }

    Dialog(
        // Back returns to the page before.
        onDismissRequest = { if (pages.isNotEmpty()) back() else onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // Cards here have no detail hero to morph into.
        CompositionLocalProvider(LocalSharedTransitionScope provides null, LocalHeroSourceHandoff provides null) {
            when (val page = pages.lastOrNull()) {
                null -> positions.SaveableStateProvider("shelves") {
                    PickerShelvesPage(
                        mode = mode,
                        state = state,
                        shelves = shelves,
                        roomMembers = roomMembers,
                        onQuery = {
                            pendingSeries?.cancel()
                            if (viewModel.ownsMembership(membership)) viewModel.onQuery(it)
                        },
                        onOpen = ::open,
                        onHide = { id, personal -> viewModel.hide(membership, id, personal) },
                        onUndo = { viewModel.undoHide(membership) },
                        onClose = onDismiss,
                    )
                }
                is PickerPage.Episodes -> positions.SaveableStateProvider(page.key) {
                    WatchPartyEpisodePage(
                        picker = page.picker,
                        roomMembers = roomMembers,
                        onPick = { episode ->
                            val series = page.picker.series
                            // A lobby pick only stages the episode, so it needs no second
                            // look. A suggestion, or a pick everyone switches to, does.
                            if (mode == WatchPartyPickMode.Stage) {
                                pick(series.partyItem(episode))
                            } else {
                                pages += PickerPage.Confirm(WatchPartyChoice.episode(series, episode))
                            }
                        },
                        onBack = ::back,
                    )
                }
                is PickerPage.Confirm -> PickerChoicePage(
                    mode = mode,
                    choice = page.choice,
                    roomMembers = roomMembers,
                    memberState = memberState,
                    onConfirm = { pick(page.choice.lobbyItem) },
                    onSeeAllEpisodes = page.choice.series?.let { { browse(it) } },
                    onHide = if (state.canHide && pages.size == 1 && (fromShelf == "resume" || fromShelf == "together")) {
                        {
                            viewModel.hide(membership, page.choice.sourceContentId, fromShelf == "resume")
                            pages = emptyList()
                        }
                    } else null,
                    onBack = ::back,
                )
            }
        }
    }
}

/** A page over the picker's shelves. */
private sealed interface PickerPage {
    data class Confirm(val choice: WatchPartyChoice) : PickerPage

    /** Holds the list itself, so Back from a confirmation finds the same season and place. */
    class Episodes(val picker: WatchPartyEpisodePicker) : PickerPage {
        val key = "episodes-${picker.series.contentId}"
    }
}

// MARK: Data

/**
 * A title on the confirmation page, and how the lobby should show it once
 * chosen. The page's subtitle and facts are kept as parts and worded where
 * they are shown; [lobbyItem] is sent to the server and stays English.
 */
private data class WatchPartyChoice(
    /** Hide addresses the shelf card even when playback targets its next episode. */
    val sourceContentId: String,
    val title: String,
    /** "S1 · E2" when both are known, or the air date for a date-labeled series. */
    val season: Int?,
    val episode: Int?,
    /** The series' `episode_labels`; "air_date" (sports) shows [airDate] in place of the numbers. */
    val episodeLabels: String? = null,
    val airDate: String? = null,
    /** The last episode of a multi-episode video: "S1·E4–E5". */
    val episodeEnd: Int? = null,
    /** Shown after the episode code. */
    val episodeTitle: String?,
    val posterUrl: String?,
    val posterThumbhash: String?,
    val backdropUrl: String?,
    val backdropThumbhash: String?,
    val overview: String?,
    val year: String? = null,
    val runtimeMinutes: Int? = null,
    /** Rating and genre, after the runtime. */
    val otherFacts: List<String> = emptyList(),
    /** The series to browse from here. Null for a movie, and for an episode picked from its series' own list. */
    val series: WatchPartySeries? = null,
    val lobbyItem: WatchPartyItem,
    val spoilers: WatchPartySpoilers = lobbyItem.spoilers,
) {
    companion object {
        fun title(item: SectionItem) = WatchPartyChoice(
            sourceContentId = item.contentId,
            title = item.title,
            season = null,
            episode = null,
            episodeTitle = null,
            posterUrl = item.posterUrl,
            posterThumbhash = item.posterThumbhash,
            backdropUrl = item.backdropUrl,
            backdropThumbhash = item.backdropThumbhash,
            overview = item.overview,
            year = item.year.takeIf { it > 0 }?.toString(),
            runtimeMinutes = item.runtime,
            otherFacts = listOfNotNull(
                item.contentRating?.takeIf { it.isNotBlank() },
                item.genres.firstOrNull(),
            ),
            lobbyItem = WatchPartyItem(
                contentId = item.contentId,
                contentType = item.type,
                title = item.title,
                subtitle = item.year.takeIf { it > 0 }?.toString(),
                posterUrl = item.posterUrl,
                spoilers = WatchPartySpoilers.of(item),
            ),
        )

        /** A resume-row episode: series title on top, the episode underneath. */
        fun episode(item: SectionItem): WatchPartyChoice {
            val series = item.seriesTitle?.takeIf { it.isNotBlank() }
            val season = item.seasonNumber
            val number = item.episodeNumber
            return WatchPartyChoice(
                sourceContentId = item.contentId,
                title = series ?: item.title,
                season = season,
                episode = number,
                episodeLabels = item.episodeLabels,
                airDate = item.airDate,
                episodeTitle = item.title.takeIf { series != null },
                posterUrl = item.posterUrl,
                posterThumbhash = item.posterThumbhash,
                backdropUrl = item.backdropUrl,
                backdropThumbhash = item.backdropThumbhash,
                overview = item.overview,
                runtimeMinutes = item.runtime,
                series = item.toPartySeries().takeIf { it.contentId.isNotBlank() },
                lobbyItem = WatchPartyItem(
                    contentId = item.contentId,
                    contentType = "episode",
                    title = item.title,
                    // Sent to the server as the suggestion's subtitle: stays English.
                    subtitle = if (series != null && season != null && number != null) {
                        "$series · " + EpisodeLabel.englishText(season, number, item.episodeLabels, item.airDate, EpisodeCodeStyle.Colon)
                    } else {
                        series
                    },
                    posterUrl = item.posterUrl,
                    spoilers = WatchPartySpoilers.of(item),
                ),
            )
        }

        /** An episode picked from [series]' own list. */
        fun episode(series: WatchPartySeries, episode: EpisodeListItem): WatchPartyChoice {
            val still = episode.stillUrl?.takeIf { it.isNotBlank() }
            return WatchPartyChoice(
                sourceContentId = episode.contentId,
                title = series.title,
                season = episode.seasonNumber,
                episode = episode.episodeNumber,
                episodeLabels = series.episodeLabels,
                airDate = episode.airDate,
                episodeEnd = EpisodeRange.end(episode),
                episodeTitle = episode.title?.takeIf { it.isNotBlank() },
                posterUrl = series.posterUrl,
                posterThumbhash = series.posterThumbhash,
                backdropUrl = still ?: series.backdropUrl,
                backdropThumbhash = if (still != null) episode.stillThumbhash else series.backdropThumbhash,
                overview = episode.overview,
                runtimeMinutes = episode.runtime,
                lobbyItem = series.partyItem(episode),
            )
        }

        /** A series whose group next-up episode the server named. */
        fun nextUp(series: SectionItem, next: PickerNextUp): WatchPartyChoice {
            // Sent to the server as the suggestion's title and subtitle: stays English.
            val episodeTitle = next.title.ifBlank { "Episode ${next.episodeNumber}" }
            return WatchPartyChoice(
                sourceContentId = series.contentId,
                title = series.title,
                season = next.seasonNumber,
                episode = next.episodeNumber,
                episodeTitle = next.title.takeIf { it.isNotBlank() },
                posterUrl = series.posterUrl,
                posterThumbhash = series.posterThumbhash,
                backdropUrl = series.backdropUrl,
                backdropThumbhash = series.backdropThumbhash,
                overview = null,
                series = series.toPartySeries().copy(fromSeason = next.seasonNumber, fromEpisodeId = next.contentId),
                lobbyItem = WatchPartyItem(
                    contentId = next.contentId,
                    contentType = "episode",
                    title = episodeTitle,
                    subtitle = "${series.title} · S${next.seasonNumber}:E${next.episodeNumber}",
                    posterUrl = series.posterUrl,
                    // Series artwork; the episode's own watch state isn't known here.
                    spoilers = WatchPartySpoilers(unwatchedEpisode = true, posterIsEpisodeStill = false, backdropIsEpisodeStill = false),
                ),
            )
        }
    }
}

private fun BrowseItem.toSectionItem() = SectionItem(
    contentId = contentId,
    type = type,
    title = title,
    seriesId = seriesId,
    seriesTitle = seriesTitle,
    seasonNumber = seasonNumber,
    episodeNumber = episodeNumber,
    episodeLabels = episodeLabels,
    airDate = airDate,
    durationSeconds = durationSeconds,
    year = year,
    genres = genres,
    contentRating = contentRating,
    runtime = runtime,
    overview = overview,
    posterUrl = posterUrl,
    posterThumbhash = posterThumbhash,
    backdropUrl = backdropUrl,
    backdropThumbhash = backdropThumbhash,
    posterIsEpisodeStill = posterIsEpisodeStill,
    backdropIsEpisodeStill = backdropIsEpisodeStill,
    positionSeconds = positionSeconds,
    userState = userState,
    overlaySummary = overlaySummary,
)

private data class PickerShelf(
    val id: String,
    val title: String,
    val items: List<SectionItem>,
    val stills: Boolean = false,
    val captions: Map<String, String> = emptyMap(),
    val progress: Map<String, Float> = emptyMap(),
)

@Composable
private fun memberNames(entry: PickerEntry): String? {
    if (entry.members.isEmpty()) return null
    return watchPartyNameList(entry.members.map { watchPartyDisplayName(it.displayName) })
}

// MARK: Shelves page

@Composable
private fun PickerShelvesPage(
    mode: WatchPartyPickMode,
    state: WatchPartyPickerViewModel.PickerState,
    shelves: WatchPartyHomeShelves,
    roomMembers: List<RoomMember>,
    onQuery: (String) -> Unit,
    onOpen: (SectionItem, String?) -> Unit,
    onHide: (String, Boolean) -> Unit,
    onUndo: () -> Unit,
    onClose: () -> Unit,
) {
    val rows = state.rows
    val togetherTitle = stringResource(CommonR.string.watchParty_picker_continueTogether)
    val together = state.together
    val togetherCaptions = together.mapNotNull { entry ->
        val caption = entry.resumePositionSeconds?.let { stringResource(CommonR.string.watchParty_next_resume, watchPartyTime(it)) }
            ?: entry.nextUp?.let {
            stringResource(CommonR.string.watchParty_picker_nextEpisode, LocaleFormat.codeNumber(it.seasonNumber), LocaleFormat.codeNumber(it.episodeNumber))
        } ?: memberNames(entry)
        caption?.let { entry.item.contentId to it }
    }.toMap()
    val watchlistCaptions = rows?.watchlistUnion.orEmpty()
        .mapNotNull { entry -> memberNames(entry)?.let { entry.item.contentId to it } }
        .toMap()
    val resumeTitle = stringResource(CommonR.string.home_section_continueWatching)
    val watchlistTitle = stringResource(CommonR.string.watchParty_picker_watchlists)
    val moviesTitle = stringResource(CommonR.string.watchParty_picker_recentMovies)
    val seriesTitle = stringResource(CommonR.string.watchParty_picker_recentSeries)
    val discoveryTitles = shelves.discovery.map { sectionTitle(it) }
    val list = buildList {
        together.takeIf { it.isNotEmpty() }?.let { entries ->
            add(
                PickerShelf(
                    id = "together",
                    title = togetherTitle,
                    items = entries.map { it.item.toSectionItem().copy(positionSeconds = it.resumePositionSeconds) },
                    stills = rows?.sharedHistory != null,
                    captions = togetherCaptions,
                    progress = entries.mapNotNull { entry ->
                        val position = entry.members.mapNotNull { it.positionSeconds }.maxOrNull()
                        val duration = entry.members.mapNotNull { it.durationSeconds }.maxOrNull()
                        if (position != null && duration != null && duration > 0) {
                            entry.item.contentId to (position / duration).toFloat().coerceIn(0f, 1f)
                        } else {
                            null
                        }
                    }.toMap(),
                ),
            )
        }
        val resume = shelves.resume.filter { state.personalVisible(it.contentId, it.positionSeconds) }
        if (resume.isNotEmpty()) add(PickerShelf("resume", resumeTitle, resume, stills = true))
        rows?.watchlistUnion?.takeIf { it.isNotEmpty() }?.let { entries ->
            add(
                PickerShelf(
                    id = "watchlist",
                    title = watchlistTitle,
                    items = entries.map { it.item.toSectionItem() },
                    captions = watchlistCaptions,
                ),
            )
        }
        shelves.discovery.forEachIndexed { index, section -> add(PickerShelf("home-$index", discoveryTitles[index], section.items)) }
        if (shelves.recentMovies.isNotEmpty()) add(PickerShelf("movies", moviesTitle, shelves.recentMovies.map { it.toSectionItem() }))
        if (shelves.recentSeries.isNotEmpty()) add(PickerShelf("series", seriesTitle, shelves.recentSeries.map { it.toSectionItem() }))
    }
    val searching = state.query.isNotBlank()

    Column(
        Modifier
            .fillMaxSize()
            .background(SiloPageBackground)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
    ) {
        Box(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp)) {
            WatchPartyCircleButton(
                icon = Icons.Filled.Close,
                contentDescription = stringResource(CommonR.string.watchParty_picker_close),
                onClick = onClose,
                size = 44.dp,
                modifier = Modifier.align(Alignment.CenterStart),
            )
        }
        Text(
            stringResource(mode.title),
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            color = SiloOnSurface,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        PickerSearchField(
            query = state.query,
            onQuery = onQuery,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        )
        state.error?.let {
            WatchPartyBanner(it.text(), tone = WatchPartyBannerTone.Warning, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        if (state.undo != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(CommonR.string.watchParty_next_hidden), color = SiloOnSurface, modifier = Modifier.weight(1f))
                WatchPartyButton(
                    text = stringResource(CommonR.string.watchParty_next_undo),
                    kind = WatchPartyButtonKind.Secondary,
                    enabled = state.canHide,
                    onClick = onUndo,
                )
            }
        }
        when {
            searching -> PickerSearchResults(state) { onOpen(it, null) }
            list.isEmpty() && (shelves.loading || state.rowsLoading) -> PickerProgress()
            list.isEmpty() -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 80.dp, start = 32.dp, end = 32.dp),
            ) {
                Text(
                    stringResource(CommonR.string.watchParty_picker_emptyTitle),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = SiloOnSurface,
                )
                Text(
                    stringResource(CommonR.string.watchParty_picker_emptyBody),
                    fontSize = WatchPartyMetrics.BODY.sp,
                    color = SiloSecondaryText,
                )
            }
            else -> LazyColumn(
                verticalArrangement = Arrangement.spacedBy(24.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 32.dp),
                modifier = Modifier.fillMaxSize().navigationBarsPadding(),
            ) {
                items(list, key = { it.id }) { shelf ->
                    PickerShelfRow(
                        shelf, { onOpen(it, shelf.id) },
                        if (state.canHide && shelf.stills) { id -> onHide(id, shelf.id == "resume") } else null,
                    )
                }
            }
        }
    }
}

@Composable
private fun PickerSearchField(query: String, onQuery: (String) -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(12.dp)
    val style = TextStyle(fontSize = 16.sp, color = SiloOnSurface)
    BasicTextField(
        value = query,
        onValueChange = onQuery,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(SiloOnSurface),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(shape)
            .background(WatchPartyColors.chromeFill)
            .border(1.dp, WatchPartyColors.chromeBorder, shape),
        decorationBox = { inner ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp, end = 4.dp)) {
                Icon(Icons.Filled.Search, contentDescription = null, tint = SiloSecondaryText, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text(
                            stringResource(CommonR.string.watchParty_picker_searchHint),
                            style = style.copy(color = SiloSecondaryText),
                            maxLines = 1,
                        )
                    }
                    inner()
                }
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQuery("") }, modifier = Modifier.size(36.dp)) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = stringResource(CommonR.string.watchParty_picker_clearSearch),
                            tint = SiloSecondaryText,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun PickerShelfRow(shelf: PickerShelf, onOpen: (SectionItem) -> Unit, onHide: ((String) -> Unit)?) {
    val spoilerPrefs = LocalEpisodeSpoilerPrefs.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Home's row heading: 20sp, with the resume row's play glyph.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            if (shelf.stills) {
                Icon(Icons.Filled.PlayCircle, contentDescription = null, tint = SiloOnSurface, modifier = Modifier.size(20.dp))
            }
            Text(shelf.title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = SiloOnSurface)
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(shelf.items.distinctBy { it.contentId }, key = { it.contentId }) { item ->
                if (shelf.stills) {
                    val position = item.positionSeconds
                    val duration = item.durationSeconds
                    BackdropCard(
                        title = item.title,
                        backdropUrl = item.backdropUrl ?: item.posterUrl,
                        backdropThumbhash = item.backdropThumbhash ?: item.posterThumbhash,
                        seriesTitle = item.seriesTitle,
                        seasonNumber = item.seasonNumber,
                        episodeNumber = item.episodeNumber,
                        episodeLabels = item.episodeLabels,
                        airDate = item.airDate,
                        progress = if (position != null && duration != null && duration > 0) {
                            (position / duration).toFloat().coerceIn(0f, 1f)
                        } else {
                            null
                        },
                        userState = item.userState,
                        onClick = { onOpen(item) },
                        actions = MediaCardActions(
                            onRemoveFromHome = onHide?.let { hide -> { hide(item.contentId) } },
                            removeFromHomeLabel = stringResource(CommonR.string.watchParty_next_hide),
                        ),
                        hideArtwork = WatchPartySpoilers.of(item).hidesBackdrop(spoilerPrefs, item.backdropUrl),
                    )
                } else {
                    MediaCard(
                        title = item.title,
                        posterUrl = item.posterUrl,
                        posterThumbhash = item.posterThumbhash,
                        year = item.year,
                        subtitle = shelf.captions[item.contentId],
                        type = item.type,
                        userState = item.userState,
                        progress = shelf.progress[item.contentId],
                        onClick = { onOpen(item) },
                        hideArtwork = WatchPartySpoilers.of(item).hidesPoster(spoilerPrefs),
                    )
                }
            }
        }
    }
}

@Composable
private fun PickerSearchResults(state: WatchPartyPickerViewModel.PickerState, onOpen: (SectionItem) -> Unit) {
    val spoilerPrefs = LocalEpisodeSpoilerPrefs.current
    when {
        state.results.isNotEmpty() -> LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            modifier = Modifier.fillMaxSize().navigationBarsPadding(),
        ) {
            items(state.results, key = { it.contentId }) { result ->
                val item = result.toSectionItem()
                MediaCard(
                    title = item.title,
                    posterUrl = item.posterUrl,
                    posterThumbhash = item.posterThumbhash,
                    year = item.year,
                    type = item.type,
                    userState = item.userState,
                    onClick = { onOpen(item) },
                    hideArtwork = WatchPartySpoilers.of(item).hidesPoster(spoilerPrefs),
                    modifier = Modifier.fillMaxWidth(),
                    width = androidx.compose.ui.unit.Dp.Unspecified,
                )
            }
        }
        state.searching || state.query.trim().length < 2 -> PickerProgress()
        else -> Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().padding(top = 80.dp),
        ) {
            Text(
                stringResource(CommonR.string.watchParty_picker_noResults),
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = SiloOnSurface,
            )
            Text(
                stringResource(CommonR.string.watchParty_picker_noResultsHint),
                fontSize = WatchPartyMetrics.BODY.sp,
                color = SiloSecondaryText,
            )
        }
    }
}

@Composable
internal fun PickerProgress() {
    Box(Modifier.fillMaxWidth().padding(top = 120.dp), contentAlignment = Alignment.TopCenter) {
        CircularProgressIndicator(color = SiloSecondaryText, modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
    }
}

// MARK: Confirmation page

@Composable
private fun PickerChoicePage(
    mode: WatchPartyPickMode,
    choice: WatchPartyChoice,
    roomMembers: List<RoomMember>,
    memberState: suspend (String) -> ItemMemberState?,
    onConfirm: () -> Unit,
    onSeeAllEpisodes: (() -> Unit)?,
    onHide: (() -> Unit)?,
    onBack: () -> Unit,
) {
    val contentId = choice.lobbyItem.contentId
    var loadingHistory by remember(contentId) { mutableStateOf(true) }
    var history by remember(contentId) { mutableStateOf<ItemMemberState?>(null) }
    LaunchedEffect(contentId) {
        history = memberState(contentId)
        loadingHistory = false
    }
    val spoilerPrefs = LocalEpisodeSpoilerPrefs.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Over the landscape player the confirm button has to fit without scrolling.
        val compact = maxHeight < 480.dp
        WatchPartyBackdrop(
            url = choice.backdropUrl ?: choice.posterUrl,
            thumbhash = if (choice.backdropUrl != null) choice.backdropThumbhash else choice.posterThumbhash,
            isPoster = choice.backdropUrl == null,
            hidden = choice.spoilers.hidesBackdrop(spoilerPrefs, choice.backdropUrl),
        )
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        ) {
            Box(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp)) {
                WatchPartyCircleButton(
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(CommonR.string.common_back),
                    onClick = onBack,
                    size = 44.dp,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
            }
            Column(
                verticalArrangement = Arrangement.spacedBy((WatchPartyMetrics.BODY * 1.4f).dp),
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = WatchPartyMetrics.pageInset)
                    // Let the backdrop show above the poster, as in the lobby.
                    .padding(top = if (compact) 4.dp else 150.dp, bottom = WatchPartyMetrics.pageInset),
            ) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(WatchPartyMetrics.BODY.dp)) {
                    WatchPartyHeroPoster(
                        choice.posterUrl,
                        choice.posterThumbhash,
                        if (compact) 72.dp else 120.dp,
                        choice.spoilers.hidesPoster(spoilerPrefs),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                        WatchPartyEyebrow(stringResource(mode.eyebrow))
                        WatchPartyHeroTitle(choice.title, size = WatchPartyMetrics.HERO_TITLE * 0.9f)
                        val code = choice.season?.let { season ->
                            choice.episode?.let { watchPartyEpisodeLine(season, it, choice.episodeLabels, choice.airDate, choice.episodeEnd) }
                        }
                        val subtitle = listOfNotNull(code, choice.episodeTitle).joinToString(" · ").ifBlank { null }
                        val facts = listOfNotNull(subtitle, choice.year?.toIntOrNull()?.let { LocaleFormat.integer(it, currentNumberLocale()) }, watchPartyRuntime(choice.runtimeMinutes)) +
                            choice.otherFacts
                        if (facts.isNotEmpty()) {
                            Text(facts.joinToString(" · "), fontSize = WatchPartyMetrics.BODY.sp, color = SiloSecondaryText)
                        }
                    }
                }
                choice.overview?.takeIf { it.isNotBlank() && !choice.spoilers.hidesOverview(spoilerPrefs) }?.let {
                    Text(it, fontSize = WatchPartyMetrics.BODY.sp, color = SiloSecondaryText, maxLines = 6)
                }
                WatchPartyButton(
                    text = stringResource(mode.confirmLabel),
                    icon = if (mode == WatchPartyPickMode.Suggest) Icons.Filled.Add else Icons.Filled.Check,
                    onClick = onConfirm,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (onSeeAllEpisodes != null) {
                    WatchPartyButton(
                        text = stringResource(CommonR.string.watchParty_confirm_allEpisodes),
                        icon = Icons.AutoMirrored.Filled.List,
                        kind = WatchPartyButtonKind.Secondary,
                        onClick = onSeeAllEpisodes,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (onHide != null) WatchPartyButton(
                    text = stringResource(CommonR.string.watchParty_next_hide),
                    kind = WatchPartyButtonKind.Secondary,
                    onClick = onHide,
                    modifier = Modifier.fillMaxWidth(),
                )
                // Hidden when the server has no member-state read.
                if (loadingHistory || history != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        WatchPartyEyebrow(stringResource(CommonR.string.watchParty_whoSeen_title))
                        if (loadingHistory) {
                            Text(stringResource(CommonR.string.watchParty_whoSeen_checking), fontSize = WatchPartyMetrics.CAPTION.sp, color = SiloSecondaryText)
                        } else {
                            val states = history?.members.orEmpty()
                            roomMembers.forEach { member ->
                                val watch = states.firstOrNull { it.userId == member.userId && it.profileId == member.profileId }
                                Row {
                                    Text(
                                        watchPartyDisplayName(member.displayName),
                                        fontSize = WatchPartyMetrics.BODY.sp,
                                        color = SiloOnSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(watchPartyHistoryLabel(watch), fontSize = WatchPartyMetrics.BODY.sp, color = SiloSecondaryText)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
