package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.common.R as CommonR

/** What played before the viewer picked another title from a row, and where it was left. */
data class TvTitleReturn(
    val contentId: String,
    val itemType: String?,
    val fileId: Int?,
    val libraryId: Int?,
    val position: Double,
    val title: String,
    val seriesId: String? = null,
    val seriesTitle: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeLabels: String? = null,
    val airDate: String? = null,
)

/**
 * The way back from a title picked by mistake. It outlives the player: a pick
 * can open a new one in its place. It must not outlive the viewer, nor a pick
 * that never played: opening that title another day is no mistake.
 */
class TvTitleReturns(
    /** The server and profile watching. */
    private val owner: () -> String? = { null },
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /** [left] is offered while [playing] plays, if that starts by [startsBy]. */
    data class Offer(val left: TvTitleReturn, val playing: String, val owner: String?, val startsBy: Long)

    private val _offer = MutableStateFlow<Offer?>(null)
    val offer: StateFlow<Offer?> = _offer.asStateFlow()
    private var started: Offer? = null

    fun whilePlaying(contentId: String): TvTitleReturn? = _offer.value?.takeIf { standsFor(it, contentId) }?.left

    /** Whether [offer] belongs to [contentId], which is playing now. */
    fun standsFor(offer: Offer, contentId: String): Boolean {
        if (offer.playing != contentId || offer.owner != owner()) return false
        if (started != offer && now() <= offer.startsBy) started = offer
        return started == offer
    }

    /** The viewer picks [next] over [current]. A second wrong pick still leads back to the first title. */
    fun picked(current: TvTitleReturn, next: String) {
        val left = whilePlaying(current.contentId) ?: current
        _offer.value = Offer(left, next, owner(), now() + TITLE_START_MS).takeIf { left.contentId != next }
    }

    fun clear(offer: Offer) {
        _offer.compareAndSet(offer, null)
    }
}

/**
 * Takes the offer back once it has stood for its time, counted from the first
 * picture. It never goes while the controls are up, from under the viewer's hand.
 */
@Composable
internal fun TvTitleReturnTimer(returns: TvTitleReturns, offer: TvTitleReturns.Offer?, started: Boolean, controlsShow: Boolean) {
    val isStarted by rememberUpdatedState(started)
    val isShown by rememberUpdatedState(controlsShow)
    LaunchedEffect(offer) {
        if (offer == null) return@LaunchedEffect
        var rest = TITLE_RETURN_MS
        while (rest > 0 || isShown) {
            delay(TITLE_RETURN_STEP_MS)
            if (isStarted) rest -= TITLE_RETURN_STEP_MS
        }
        returns.clear(offer)
    }
    // Another title plays, or the player closed.
    DisposableEffect(offer) { onDispose { offer?.let(returns::clear) } }
}

/** "E1", "S1 E8" from another season, or the name of another series or film. */
@Composable
internal fun tvTitleReturnName(left: TvTitleReturn, playing: TvPlayerViewModel.UiState): String {
    if (left.seriesId != null && left.seriesId == playing.seriesId) {
        tvEpisodeMark(left.seasonNumber, left.episodeNumber, playing.seasonNumber, left.episodeLabels, left.airDate)?.let { return it }
    }
    val name = left.seriesTitle?.takeIf { it.isNotBlank() } ?: left.title
    // The button stands in a row with five others.
    return if (name.length > TITLE_RETURN_LENGTH) name.take(TITLE_RETURN_LENGTH - 1).trim() + "…" else name
}

/**
 * "E3", "S2 E1" when that is not the season playing, "S1·E4–E5" for a video of several episodes, or the date for
 * a series named by date. Null for a film.
 */
@Composable
internal fun tvEpisodeMark(season: Int?, episode: Int?, playingSeason: Int?, labels: String?, airDate: String?, end: Int? = null): String? {
    if (season == null || episode == null || episode <= 0) return null
    EpisodeLabel.airDate(labels, airDate)?.let { return it.text() }
    if (end != null && end > episode) return EpisodeLabel.code(season, episode, EpisodeCodeStyle.Dotted, end).text()
    return if (season == playingSeason) {
        stringResource(CommonR.string.calendar_episodeShort, episode.toString())
    } else {
        stringResource(CommonR.string.home_seasonEpisode, season.toString(), episode.toString())
    }
}

private const val TITLE_RETURN_MS = 30_000L

/** Longer than a slow server takes to start a title. */
private const val TITLE_START_MS = 60_000L
private const val TITLE_RETURN_STEP_MS = 500L
private const val TITLE_RETURN_LENGTH = 18
