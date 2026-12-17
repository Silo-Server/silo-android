package org.siloserver.silo.common.episodegaps

import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import org.siloserver.silo.common.cards.LocalGapSpoilerPrefs
import org.siloserver.silo.common.i18n.text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.siloserver.silo.model.catalog.EpisodeGap
import org.siloserver.silo.model.catalog.EpisodeGaps
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRailEntry
import org.siloserver.silo.model.catalog.GapImage
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.MissingRun
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.UnavailableSeason
import org.siloserver.silo.viewmodel.EpisodeGapsController
import org.siloserver.silo.viewmodel.GapRequestState

/**
 * A season rail's cards with its upcoming and missing episodes placed among
 * the real ones, and what the gap cards need to draw and act.
 */
class EpisodeGapRail(
    val entries: List<EpisodeRailEntry>,
    /** Season number → its poster, for the seasons whose gaps the rail shows. */
    private val seasonPosters: Map<Int, GapImage>,
    private val seriesPoster: GapImage?,
    /** The profile hides unwatched episodes' images, so a gap shows its season or series poster. */
    private val hideStills: Boolean,
    private val requestStates: (Int) -> GapRequestState,
    private val onRequest: (Int) -> Unit,
    /** A follow of the title's request is in flight: Notify me / Notifying wait. */
    val followPending: Boolean = false,
    /**
     * The season whose request is being sent. A season can read Pending with
     * nothing in flight (a failed re-read holds it), so only this spins.
     */
    val requestingSeason: Int? = null,
    private val onToggleFollow: (Int) -> Unit = {},
    /** Unfolds a folded run, or folds an unfolded one. */
    val toggleRun: (MissingRun) -> Unit,
    /** Reads again what an earlier read of the season could not settle, as a new visit does. */
    private val onRevisit: (seasonNumber: Int) -> Unit = {},
) {
    fun art(gap: EpisodeGap): GapImage? =
        EpisodeGaps.artwork(gap.episode, seasonPosters[gap.episode.seasonNumber], seriesPoster, hideStills)
    fun requestState(seasonNumber: Int): GapRequestState = requestStates(seasonNumber)

    /** A skipped-seasons marker's art, tried in turn: its first season's poster, then the series poster. */
    fun markerArt(marker: EpisodeRailEntry.SeasonGap): List<GapImage> =
        EpisodeGaps.markerArtwork(marker.seasons.first(), seriesPoster)

    /** Requests [seasonNumber] when its missing cards offer it. */
    fun request(seasonNumber: Int) = onRequest(seasonNumber)

    /** Follows or stops following someone else's request for [seasonNumber]. */
    fun toggleFollow(seasonNumber: Int) = onToggleFollow(seasonNumber)

    /**
     * What pressing [seasonNumber]'s chip does now: request it, or toggle the
     * follow of someone else's request; null while nothing can be done.
     */
    fun chipAction(seasonNumber: Int): (() -> Unit)? = when (requestState(seasonNumber)) {
        GapRequestState.Requestable -> ({ request(seasonNumber) })
        GapRequestState.NotifyMe, GapRequestState.Notifying -> ({ toggleFollow(seasonNumber) }).takeUnless { followPending }
        else -> null
    }

    /** For a gap gaining focus: its season is read again where an earlier read left it unsettled. */
    fun revisit(entry: EpisodeRailEntry) = onRevisit(entry.seasonNumber)
}

/**
 * The selected season's gap rail for a series page, loading its gaps once per
 * season; null until there is something to add, so the page draws its plain
 * rail. Unfolded runs reset when the season changes.
 *
 * A rail of several seasons' [episodes] (TV's continuous rail) passes them
 * as [railSeasons]: each one's gaps, once read, sit in its own run. Gaps of
 * [prefetch] seasons are read ahead, so a neighbouring season's leading or
 * trailing gaps are in place before focus crosses into it.
 */
@Composable
fun rememberEpisodeGapRail(
    series: ItemDetail,
    season: Season?,
    episodes: List<EpisodeListItem>,
    episodesLoading: Boolean,
    libraryId: Int? = null,
    controller: EpisodeGapsController = rememberEpisodeGapsController(series.contentId, libraryId),
    railSeasons: List<Season> = listOfNotNull(season),
    prefetch: List<Season> = emptyList(),
    /**
     * Unfolded runs (keyed by their first episode) fold back when this
     * changes: the season on a one-season rail, the page's seasons on a
     * continuous one, where the selected season follows focus.
     */
    unfoldResetKey: Any? = season?.contentId,
    /**
     * The series' seasons no library has a file for (TV's continuous rail):
     * where the rail skips missing ones, a marker stands for them. One of
     * [railSeasons] is a library season, never missing, and splits markers
     * where the picker splits its runs.
     */
    missingSeasons: List<UnavailableSeason> = emptyList(),
): EpisodeGapRail? {
    val state by controller.state.collectAsState()
    var unfolded by remember(unfoldResetKey) { mutableStateOf(emptySet<String>()) }
    val today = rememberGapToday()
    // Again on a new day: a season whose episode has just aired may now
    // offer its request.
    LaunchedEffect(season?.contentId, today) {
        season?.let { controller.load(it.contentId) }
        prefetch.forEach { controller.load(it.contentId) }
    }
    // A failed season request says why, as the page's other failures do.
    val context = LocalContext.current
    LaunchedEffect(state.requestError) {
        val error = state.requestError ?: return@LaunchedEffect
        Toast.makeText(context, error.text.text(context), Toast.LENGTH_LONG).show()
        controller.dismissRequestError()
    }
    if (season == null || episodesLoading) return null
    // With no episodes on the rail, only the selected season's gaps stand in
    // for them, never a prefetched neighbour's.
    val unavailable = (if (episodes.isEmpty()) listOf(season) else railSeasons)
        .mapNotNull { shown -> state.unavailable[shown.contentId]?.takeIf { it.isNotEmpty() }?.let { shown.seasonNumber to it } }
        .toMap()
    if (unavailable.isEmpty() && missingSeasons.isEmpty()) return null
    // The library's seasons as the picker has them split markers, even
    // before their episodes reach the rail.
    val librarySeasons = railSeasons.mapTo(HashSet()) { it.seasonNumber }
    val entries = remember(episodes, unavailable, unfolded, today, missingSeasons, librarySeasons) {
        EpisodeGaps.seasonsRail(episodes, unavailable, today, unfolded, missingSeasons, librarySeasons)
    }
    if (entries.none { it !is EpisodeRailEntry.Episode }) return null
    return EpisodeGapRail(
        entries = entries,
        seasonPosters = railSeasons.associate { it.seasonNumber to GapImage(it.posterUrl, it.posterThumbhash) },
        seriesPoster = GapImage(series.posterUrl, series.posterThumbhash),
        hideStills = LocalGapSpoilerPrefs.current.hidesImage(unwatched = true),
        requestStates = state::requestState,
        onRequest = controller::request,
        followPending = state.followPending,
        requestingSeason = state.requestingSeason,
        onToggleFollow = controller::toggleFollow,
        toggleRun = { run ->
            unfolded = if (run.key in unfolded) unfolded - run.key else unfolded + run.key
        },
        onRevisit = { number -> railSeasons.firstOrNull { it.seasonNumber == number }?.let { controller.load(it.contentId) } },
    )
}
