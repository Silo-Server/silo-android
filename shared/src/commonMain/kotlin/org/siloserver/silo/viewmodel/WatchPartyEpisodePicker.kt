package org.siloserver.silo.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.EpisodesResponse
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.SeasonsResponse
import org.siloserver.silo.model.catalog.initialSeasonForDisplay
import org.siloserver.silo.model.catalog.sortedForDisplay
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.model.watchtogether.ItemMemberState
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.getOrNull

/** A series the party picker browses, from what its card already carries. */
data class WatchPartySeries(
    val contentId: String,
    val title: String,
    /** The series' `episode_labels`; "air_date" (sports) names episodes by date. */
    val episodeLabels: String? = null,
    val overview: String? = null,
    val posterUrl: String? = null,
    val posterThumbhash: String? = null,
    val backdropUrl: String? = null,
    val backdropThumbhash: String? = null,
    /** The episode the viewer came from, which the list opens on. */
    val fromSeason: Int? = null,
    val fromEpisodeId: String? = null,
) {
    /** [episode] as the party is sent it, in English: "S1:E2", and "S1·E4–E5" for a combined one, as Apple sends it. */
    fun partyItem(episode: EpisodeListItem): WatchPartyItem {
        val end = EpisodeRange.end(episode)
        return WatchPartyItem(
            contentId = episode.contentId,
            contentType = "episode",
            title = episode.title?.takeIf { it.isNotBlank() } ?: "Episode ${episode.episodeNumber}",
            subtitle = "$title · " + EpisodeLabel.englishText(
                episode.seasonNumber, episode.episodeNumber, episodeLabels, episode.airDate,
                if (end == null) EpisodeCodeStyle.Colon else EpisodeCodeStyle.Dotted, end,
            ),
            posterUrl = posterUrl,
            spoilers = spoilers(episode),
        )
    }

    /** The poster is the series'; the backdrop is [episode]'s still when it has one. */
    fun spoilers(episode: EpisodeListItem) = WatchPartySpoilers(
        unwatchedEpisode = EpisodeSpoilers.isUnwatched(episode.userData),
        posterIsEpisodeStill = false,
        backdropIsEpisodeStill = if (episode.stillUrl.isNullOrBlank()) false else episode.stillIsEpisodeStill,
    )
}

/**
 * The series this card belongs to, or is. An episode's card may carry its own
 * still, which the series page and its other episodes must not show, so only
 * artwork the server says is the series' own is kept.
 */
fun SectionItem.toPartySeries(): WatchPartySeries {
    val episode = type == "episode"
    val seriesPoster = !episode || posterIsEpisodeStill == false
    val seriesBackdrop = !episode || backdropIsEpisodeStill == false
    return WatchPartySeries(
        contentId = if (episode) seriesId.orEmpty() else contentId,
        title = if (episode) seriesTitle?.takeIf { it.isNotBlank() } ?: title else title,
        episodeLabels = episodeLabels,
        overview = overview.takeUnless { episode },
        posterUrl = posterUrl.takeIf { seriesPoster },
        posterThumbhash = posterThumbhash.takeIf { seriesPoster },
        backdropUrl = backdropUrl.takeIf { seriesBackdrop },
        backdropThumbhash = backdropThumbhash.takeIf { seriesBackdrop },
        fromSeason = seasonNumber.takeIf { episode },
        fromEpisodeId = contentId.takeIf { episode },
    )
}

/**
 * The season and episode list inside the party picker. It opens on the episode
 * the viewer came from, else on where they left off, and shows what each
 * member has seen. One season is read at a time: choosing another cancels the
 * one before it, so a slow answer never fills the wrong season.
 */
class WatchPartyEpisodePicker(
    val series: WatchPartySeries,
    private val scope: CoroutineScope,
    /** False once the room was replaced; nothing is published after that. */
    private val isCurrent: () -> Boolean,
    private val readSeasons: suspend () -> ApiResult<SeasonsResponse>,
    private val readEpisodes: suspend (season: Int) -> ApiResult<EpisodesResponse>,
    /** What each member has seen of these episodes, or null when the server can't say. */
    private val readHistory: suspend (contentIds: List<String>) -> List<ItemMemberState>?,
) {
    data class State(
        val seasons: List<Season> = emptyList(),
        val season: Int? = null,
        val episodes: List<EpisodeListItem> = emptyList(),
        /** The row the list opens on. */
        val resumeId: String? = null,
        val loading: Boolean = true,
        val failed: Boolean = false,
        val history: Map<String, ItemMemberState> = emptyMap(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var read: Job? = null

    init {
        load()
    }

    /** Reads the seasons, then the open one. A retry keeps the season the viewer chose. */
    fun load() = start {
        _state.update { it.copy(loading = true, failed = false) }
        val seasons = readSeasons().getOrNull()?.seasons
        publish {
            if (seasons == null) return@publish it.copy(loading = false, failed = true)
            it.copy(
                seasons = seasons.sortedForDisplay(),
                season = seasons.initialSeasonForDisplay(it.season ?: series.fromSeason)?.seasonNumber,
                loading = seasons.isNotEmpty(),
            )
        }
        if (!seasons.isNullOrEmpty()) state.value.season?.let { loadSeason(it) }
    }

    fun selectSeason(season: Int) {
        if (season != state.value.season) start { loadSeason(season) }
    }

    /** Stops reading, once the page is gone. */
    fun close() {
        read?.cancel()
    }

    private suspend fun loadSeason(season: Int) {
        _state.update {
            it.copy(season = season, episodes = emptyList(), resumeId = null, loading = true, failed = false, history = emptyMap())
        }
        val episodes = readEpisodes(season).getOrNull()?.episodes?.sortedBy { it.episodeNumber }
        // An episode folded into another's video has no row of its own; that video's row stands in.
        val fromId = episodes?.let { EpisodeRange.rowIdFor(it, series.fromEpisodeId) }
        val resumeId = (episodes?.firstOrNull { it.contentId == fromId } ?: episodes?.partyResumeEpisode())?.contentId
        publish { it.copy(episodes = episodes.orEmpty(), resumeId = resumeId, loading = false, failed = episodes == null) }
        if (episodes.isNullOrEmpty()) return
        // The open row first: a long season can hold more episodes than one read answers for.
        val history = readHistory((listOfNotNull(resumeId) + episodes.map { it.contentId }).distinct()) ?: return
        publish { it.copy(history = history.associateBy(ItemMemberState::contentId)) }
    }

    private fun start(block: suspend () -> Unit) {
        read?.cancel()
        read = scope.launch { block() }
    }

    private suspend fun publish(change: (State) -> State) {
        currentCoroutineContext().ensureActive()
        if (isCurrent()) _state.update(change)
    }
}

/** Where this profile goes on in a season: what it is watching, else its first unwatched episode, else the first. */
internal fun List<EpisodeListItem>.partyResumeEpisode(): EpisodeListItem? =
    firstOrNull { it.userData?.isInProgress == true }
        ?: firstOrNull { it.userData?.played != true }
        ?: firstOrNull()
