package org.siloserver.silo.tv.ui.screens.watchparty

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.i18n.isRightToLeftText
import org.siloserver.silo.common.watchparty.watchPartyEpisodeLine
import org.siloserver.silo.common.watchparty.watchPartyMemberSummary
import org.siloserver.silo.common.watchparty.watchPartyRuntimeText
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.model.watchtogether.ItemMemberState
import org.siloserver.silo.model.watchtogether.RoomMember
import org.siloserver.silo.tv.ui.components.bidiIsolated
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.tvModalFocusBoundary
import org.siloserver.silo.tv.ui.screens.detail.TvDetailEpisodeRail
import org.siloserver.silo.tv.ui.screens.detail.TvDetailHorizontalInset
import org.siloserver.silo.tv.ui.screens.detail.TvSeriesModePicker
import org.siloserver.silo.tv.ui.screens.detail.tvSeriesEpisodeRailHeight
import org.siloserver.silo.tv.ui.theme.SiloOnSurface
import org.siloserver.silo.tv.ui.theme.SiloSecondaryText
import org.siloserver.silo.viewmodel.WatchPartyEpisodePicker

/** The part of the page that takes focus when nothing on it has it. */
private enum class EpisodePageFocus { Loading, Episodes, Reload }

/**
 * A series' seasons and episodes inside the party picker, after tvOS's
 * `WatchPartyEpisodePicker`: the focused episode's line, what each member has
 * seen of it and its description, over the season tabs and the episode rail.
 *
 * It opens on the viewer's episode, as the series page opens on Play. Once the
 * viewer goes to the season tabs, focus stays there while a season loads.
 */
@Composable
internal fun TvWatchPartyEpisodePage(
    picker: WatchPartyEpisodePicker,
    mode: TvPartyPickMode,
    members: List<RoomMember>,
    /** Another page is open over this one and owns focus. */
    covered: Boolean,
    onPick: (EpisodeListItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val state by picker.state.collectAsState()
    val series = picker.series
    var focusedId by remember { mutableStateOf<String?>(null) }
    val shown = state.episodes.firstOrNull { it.contentId == focusedId }
        ?: state.episodes.firstOrNull { it.contentId == state.resumeId }
    val mainFocus = remember { FocusRequester() }
    var mainHasFocus by remember { mutableStateOf(false) }
    var seasonsHaveFocus by remember { mutableStateOf(false) }
    val owner = when {
        state.episodes.isNotEmpty() -> EpisodePageFocus.Episodes
        state.loading -> EpisodePageFocus.Loading
        else -> EpisodePageFocus.Reload
    }
    // Read while composing: when the spinner under focus goes away, focus falls
    // to the season tabs before the effect runs, as if the viewer had gone there.
    val hadFocus = remember(owner, state.season) { mainHasFocus }
    // Without season tabs that focus falls straight to Reload, which can't show
    // it in its first frame. It takes focus from the second one.
    var reloadShown by remember(owner) { mutableStateOf(false) }
    LaunchedEffect(owner) {
        withFrameNanos { }
        reloadShown = true
    }
    LaunchedEffect(owner, state.season, covered) {
        if (covered || (seasonsHaveFocus && !hadFocus)) return@LaunchedEffect
        requestFocusUntilObserved(
            maxAttempts = 60,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = mainFocus::requestFocus,
            isFocused = { mainHasFocus },
        )
    }

    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(
            focusable = true,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            clippingEnabled = false,
        ),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            TvPartyBackdrop(
                url = series.backdropUrl ?: series.posterUrl,
                thumbhash = if (series.backdropUrl != null) series.backdropThumbhash else series.posterThumbhash,
                isPoster = series.backdropUrl == null,
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.28f))
                    .padding(top = 28.dp, bottom = 22.dp)
                    .tvModalFocusBoundary()
                    // Without this the season and episode rows inherit the exit guard and Up and Down stop working.
                    .focusGroup(),
            ) {
                TvPartyEyebrow(
                    stringResource(
                        if (mode == TvPartyPickMode.Suggest) {
                            CommonR.string.watchParty_eyebrow_suggestEpisode
                        } else {
                            CommonR.string.watchParty_eyebrow_chooseEpisode
                        },
                    ),
                    modifier = Modifier.padding(horizontal = TvDetailHorizontalInset),
                )
                Spacer(modifier = Modifier.weight(1f))
                EpisodeHero(picker, shown, state.history[shown?.contentId], members)
                TvSeriesModePicker(
                    seasons = state.seasons,
                    selectedSeason = state.season,
                    onSeasonSelected = { picker.selectSeason(it.seasonNumber) },
                    horizontalContentPadding = TvDetailHorizontalInset,
                    modifier = Modifier.padding(top = 12.dp).onFocusChanged { seasonsHaveFocus = it.hasFocus },
                )
                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .height(tvSeriesEpisodeRailHeight())
                        .onFocusChanged { mainHasFocus = it.hasFocus },
                ) {
                    when (owner) {
                        // The rail remembers its place, which belongs to one season.
                        EpisodePageFocus.Episodes -> key(state.season) {
                            TvDetailEpisodeRail(
                                episodes = state.episodes,
                                onEpisodeSelected = onPick,
                                currentContentId = state.resumeId,
                                onEpisodeFocused = { focusedId = it.contentId },
                                usesSeriesGeometry = true,
                                episodeLabels = series.episodeLabels,
                                modifier = Modifier.focusRequester(mainFocus),
                            )
                        }
                        EpisodePageFocus.Loading -> {
                            val loading = stringResource(CommonR.string.watchParty_episodes_loading)
                            // Holds focus, so Back works before anything has loaded.
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .focusRequester(mainFocus)
                                    .focusable()
                                    .semantics { contentDescription = loading },
                            ) {
                                CircularProgressIndicator(color = SiloSecondaryText, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
                            }
                        }
                        EpisodePageFocus.Reload -> Column(
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(horizontal = TvDetailHorizontalInset),
                        ) {
                            Text(
                                text = stringResource(
                                    if (state.failed) CommonR.string.detail_error_loadEpisodes else CommonR.string.watchParty_episodes_empty,
                                ),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = SiloOnSurface,
                            )
                            TvPartyButton(
                                label = stringResource(CommonR.string.watchParty_episodes_reload),
                                kind = TvPartyButtonKind.Secondary,
                                onClick = { picker.load() },
                                modifier = Modifier
                                    .focusRequester(mainFocus)
                                    .focusProperties { canFocus = reloadShown },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The series, and the episode in focus. Its height never changes, so the rail below stays put. */
@Composable
private fun EpisodeHero(
    picker: WatchPartyEpisodePicker,
    episode: EpisodeListItem?,
    history: ItemMemberState?,
    members: List<RoomMember>,
) {
    val series = picker.series
    val spoilers = LocalEpisodeSpoilerPrefs.current
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(horizontal = TvDetailHorizontalInset).widthIn(max = 560.dp),
    ) {
        Text(
            text = series.title,
            fontSize = 34.sp,
            lineHeight = 38.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.5).sp,
            color = SiloOnSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = episode?.let { episodeLine(it, series.episodeLabels) }.orEmpty(),
            fontSize = TvPartyMetrics.body,
            fontWeight = FontWeight.Medium,
            color = SiloSecondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = history?.let { watchPartyMemberSummary(members, it) }.orEmpty(),
            fontSize = TvPartyMetrics.caption,
            fontWeight = FontWeight.Medium,
            color = SiloOnSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // A hidden description stays blank: the series' own text would look like the episode's.
        val overview = when {
            episode == null -> series.overview
            spoilers.hidesOverview(EpisodeSpoilers.isUnwatched(episode.userData)) -> null
            else -> episode.overview?.takeIf { it.isNotBlank() } ?: series.overview
        }
        Text(
            text = overview.orEmpty(),
            fontSize = TvPartyMetrics.body,
            lineHeight = 20.sp,
            color = SiloSecondaryText,
            minLines = 3,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** "S1 · E2 · Pilot · 48m". */
@Composable
private fun episodeLine(episode: EpisodeListItem, episodeLabels: String?): String {
    val rtl = isRightToLeftText()
    return listOfNotNull(
        watchPartyEpisodeLine(episode.seasonNumber, episode.episodeNumber, episodeLabels, episode.airDate, EpisodeRange.end(episode)),
        episode.title?.takeIf { it.isNotBlank() }?.let { bidiIsolated(it, rtl) },
        episode.runtime.takeIf { it > 0 }?.let { watchPartyRuntimeText(it) },
    ).joinToString(" · ")
}
