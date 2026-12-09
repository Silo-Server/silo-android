package org.siloserver.silo.common.episodegaps

import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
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
import org.siloserver.silo.viewmodel.EpisodeGapsController
import org.siloserver.silo.viewmodel.GapRequestState

/**
 * A season rail's cards with its upcoming and missing episodes placed among
 * the real ones, and what the gap cards need to draw and act.
 */
class EpisodeGapRail(
    val entries: List<EpisodeRailEntry>,
    private val seasonPoster: GapImage?,
    private val seriesPoster: GapImage?,
    /** The profile hides unwatched episodes' images, so a gap shows its season or series poster. */
    private val hideStills: Boolean,
    private val requestStates: (Int) -> GapRequestState,
    private val onRequest: (Int) -> Unit,
    /** Unfolds a folded run, or folds an unfolded one. */
    val toggleRun: (MissingRun) -> Unit,
    /** Reads again what an earlier read could not settle, as a new visit does; for a gap gaining focus. */
    val revisit: () -> Unit = {},
) {
    fun art(gap: EpisodeGap): GapImage? = EpisodeGaps.artwork(gap.episode, seasonPoster, seriesPoster, hideStills)
    fun requestState(seasonNumber: Int): GapRequestState = requestStates(seasonNumber)

    /** Requests [seasonNumber] when its missing cards offer it. */
    fun request(seasonNumber: Int) = onRequest(seasonNumber)
}

/**
 * The selected season's gap rail for a series page, loading its gaps once per
 * season; null until there is something to add, so the page draws its plain
 * rail. Unfolded runs reset when the season changes.
 */
@Composable
fun rememberEpisodeGapRail(
    series: ItemDetail,
    season: Season?,
    episodes: List<EpisodeListItem>,
    episodesLoading: Boolean,
    libraryId: Int? = null,
    controller: EpisodeGapsController = rememberEpisodeGapsController(series.contentId, libraryId),
): EpisodeGapRail? {
    val state by controller.state.collectAsState()
    var unfolded by remember(season?.contentId) { mutableStateOf(emptySet<String>()) }
    val today = rememberGapToday()
    // Again on a new day: a season whose episode has just aired may now
    // offer its request.
    LaunchedEffect(season?.contentId, today) {
        season?.let { controller.load(it.contentId) }
    }
    // A failed season request says why, as the page's other failures do.
    val context = LocalContext.current
    LaunchedEffect(state.requestError) {
        val error = state.requestError ?: return@LaunchedEffect
        Toast.makeText(context, error.text.text(context), Toast.LENGTH_LONG).show()
        controller.dismissRequestError()
    }
    if (season == null || episodesLoading) return null
    val unavailable = state.unavailable[season.contentId].orEmpty()
    if (unavailable.isEmpty()) return null
    val entries = remember(episodes, unavailable, unfolded, today) {
        EpisodeGaps.rail(episodes, unavailable, today, unfolded)
    }
    if (entries.none { it !is EpisodeRailEntry.Episode }) return null
    return EpisodeGapRail(
        entries = entries,
        seasonPoster = GapImage(season.posterUrl, season.posterThumbhash),
        seriesPoster = GapImage(series.posterUrl, series.posterThumbhash),
        hideStills = LocalEpisodeSpoilerPrefs.current.hidesImage(unwatched = true),
        requestStates = state::requestState,
        onRequest = controller::request,
        toggleRun = { run ->
            unfolded = if (run.key in unfolded) unfolded - run.key else unfolded + run.key
        },
        revisit = { controller.load(season.contentId) },
    )
}
