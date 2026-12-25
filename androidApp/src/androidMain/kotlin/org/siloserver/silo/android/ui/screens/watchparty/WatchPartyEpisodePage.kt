package org.siloserver.silo.android.ui.screens.watchparty

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.metadata.LocalManagement
import org.siloserver.silo.android.ui.screens.detail.SeasonChips
import org.siloserver.silo.android.ui.theme.SiloOnSurface
import org.siloserver.silo.android.ui.theme.SiloPageBackground
import org.siloserver.silo.android.ui.theme.SiloSecondaryText
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.common.watchparty.watchPartyMemberSummary
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.model.watchtogether.ItemMemberState
import org.siloserver.silo.model.watchtogether.RoomMember
import org.siloserver.silo.viewmodel.WatchPartyEpisodePicker

/**
 * A series' seasons and episodes inside the party picker, after Apple's
 * `WatchPartyEpisodePicker`: season chips, then a row per episode with its
 * still, description and what each member has seen of it.
 */
@Composable
internal fun WatchPartyEpisodePage(
    picker: WatchPartyEpisodePicker,
    roomMembers: List<RoomMember>,
    onPick: (EpisodeListItem) -> Unit,
    onBack: () -> Unit,
) {
    val state by picker.state.collectAsState()
    val series = picker.series
    val listState = rememberLazyListState()
    // Open each season on the viewer's episode once; Back from a confirmation keeps the place.
    var shownResume by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state.resumeId) {
        val id = state.resumeId ?: return@LaunchedEffect
        if (id == shownResume) return@LaunchedEffect
        shownResume = id
        // One row above it stays in view, so the list reads as scrolled.
        listState.scrollToItem((state.episodes.indexOfFirst { it.contentId == id } - 1).coerceAtLeast(0))
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(SiloPageBackground)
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
        Text(
            series.title,
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            color = SiloOnSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        state.season?.let { season ->
            // Choosing for the party is no place to edit a season.
            CompositionLocalProvider(LocalManagement provides null) {
                SeasonChips(
                    seasons = state.seasons,
                    selectedSeasonNumber = season,
                    onSeasonSelected = picker::selectSeason,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
        }
        when {
            state.episodes.isNotEmpty() -> LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(top = 4.dp, bottom = 32.dp),
                modifier = Modifier.fillMaxSize().navigationBarsPadding(),
            ) {
                items(state.episodes, key = { it.contentId }) { episode ->
                    EpisodeRow(episode, series.episodeLabels, state.history[episode.contentId], roomMembers) { onPick(episode) }
                }
            }
            state.loading -> PickerProgress()
            else -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 60.dp, start = 32.dp, end = 32.dp),
            ) {
                Text(
                    stringResource(if (state.failed) CommonR.string.detail_error_loadEpisodes else CommonR.string.watchParty_episodes_noneTitle),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = SiloOnSurface,
                )
                if (!state.failed) {
                    Text(
                        stringResource(CommonR.string.watchParty_episodes_noneBody),
                        fontSize = WatchPartyMetrics.BODY.sp,
                        color = SiloSecondaryText,
                    )
                }
                WatchPartyButton(
                    text = stringResource(CommonR.string.common_tryAgain),
                    kind = WatchPartyButtonKind.Secondary,
                    onClick = { picker.load() },
                )
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    episode: EpisodeListItem,
    episodeLabels: String?,
    history: ItemMemberState?,
    roomMembers: List<RoomMember>,
    onClick: () -> Unit,
) {
    val spoilers = LocalEpisodeSpoilerPrefs.current
    val unwatched = EpisodeSpoilers.isUnwatched(episode.userData)
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SpoilerImage(
                url = episode.stillUrl,
                thumbhash = episode.stillThumbhash,
                hidden = spoilers.hidesImage(unwatched, episode.stillIsEpisodeStill),
                contentDescription = null,
                defaultArtwork = DefaultArtworkKind.Tv,
                modifier = Modifier.size(width = 136.dp, height = 76.5.dp).clip(RoundedCornerShape(8.dp)),
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f)) {
                Text(
                    episodeRowTitle(episode, episodeLabels),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = SiloOnSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                episodeRowMetadata(episode, episodeLabels)?.let {
                    Text(it, fontSize = WatchPartyMetrics.CAPTION.sp, color = SiloSecondaryText)
                }
                episode.overview?.takeIf { it.isNotBlank() && !spoilers.hidesOverview(unwatched) }?.let {
                    Text(
                        it,
                        fontSize = WatchPartyMetrics.CAPTION.sp,
                        color = SiloSecondaryText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        history?.let {
            Text(
                watchPartyMemberSummary(roomMembers, it),
                fontSize = WatchPartyMetrics.CAPTION.sp,
                color = SiloSecondaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** "2. Pilot". A date-labeled series (sports) shows the title alone: its numbers are made up. */
@Composable
private fun episodeRowTitle(episode: EpisodeListItem, episodeLabels: String?): String {
    val title = episode.title?.takeIf { it.isNotBlank() }
    EpisodeLabel.airDate(episodeLabels, episode.airDate)?.let { date -> return title ?: date.text() }
    val number = LocaleFormat.integer(episode.episodeNumber)
    return stringResourceWithNames(
        CommonR.string.watchParty_episodes_numbered,
        number,
        title ?: stringResource(CommonR.string.detail_episode, number),
    )
}

/** The runtime, after the air date of a date-labeled series or the range of a multi-episode video. */
@Composable
private fun episodeRowMetadata(episode: EpisodeListItem, episodeLabels: String?): String? = listOfNotNull(
    EpisodeLabel.airDate(episodeLabels, episode.airDate)?.text()
        ?: EpisodeLabel.code(episode, EpisodeCodeStyle.Dotted).takeIf { EpisodeRange.isMultiEpisode(episode) }?.text(),
    EpisodeRange.countOrNull(episode)?.let { EpisodeRange.countText(it).text() },
    watchPartyRuntime(episode.runtime),
).joinToString(" · ").ifEmpty { null }
