package org.siloserver.silo.android.ui.screens.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.MarkedTitle
import org.siloserver.silo.common.livetv.ProgramCredits
import org.siloserver.silo.common.livetv.ProgramStarRating
import org.siloserver.silo.common.livetv.overview
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.livetv.TvLineup
import org.siloserver.silo.model.livetv.TvCollection
import org.siloserver.silo.viewmodel.GuideSelection
import org.siloserver.silo.viewmodel.GuideUiState
import org.siloserver.silo.livetv.find
import org.siloserver.silo.common.livetv.LiveTvChannelColors
import org.siloserver.silo.common.livetv.LiveTvChannelTile

/**
 * A program's details: what it is and when, from the guide and from the
 * catalog item its slot plays, with Watch, the channel's favorite toggle and
 * the way to the same title in the library.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LiveTvProgramSheet(
    selection: GuideSelection,
    state: GuideUiState,
    format: LiveTvFormat,
    nowMs: Long,
    onDismiss: () -> Unit,
    /** Null in the player, where the program is on already. */
    onWatch: (() -> Unit)?,
    onToggleFavorite: () -> Unit,
    onOpenInLibrary: (contentId: String) -> Unit,
) {
    val title = stringResource(CommonR.string.tv_menu_details)
    val program = selection.cell.program
    val (start, end) = format.programBounds(selection.cell)
    val onNow = nowMs in start until end
    val entry = state.onNow?.find(selection.channel.id)
    val summary = entry?.now?.takeIf { it.program.id == program?.id }?.summary ?: selection.cell.summary
    val next = entry?.next?.takeIf { onNow && it.startMs > nowMs && !selection.cell.noListing && (program == null || it.startMs >= end) }
    val nextCell = state.guide?.find(selection.channel.id)?.cells?.takeUnless { selection.cell.noListing }
        ?.firstOrNull { it.startMs >= end && it.program != null }
    val upcoming = when {
        next != null -> format.upNext(next)
        nextCell != null -> format.time(nextCell.startMs) + "  " + nextCell.program?.title.orEmpty()
        else -> null
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.semantics { paneTitle = title },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                LiveTvChannelTile(selection.channel, 30.dp)
                Text(
                    text = LiveTvFormat.channelName(selection.channel),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val backdrop = selection.item?.backdropUrl?.takeIf { it.isNotBlank() }
                ?: summary?.backdropUrl?.takeIf { it.isNotBlank() }
                ?: program?.imageUrl
            val sideways = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } < 480.dp
            // Artwork that cannot be loaded leaves no empty frame behind.
            var backdropFailed by remember(backdrop) { mutableStateOf(false) }
            if (backdrop != null && !backdropFailed) {
                ThumbhashImage(
                    url = backdrop,
                    thumbhash = selection.item?.backdropThumbhash ?: summary?.backdropThumbhash,
                    contentDescription = null,
                    onError = { backdropFailed = true },
                    // On a phone held sideways a picture as wide as the sheet would leave no room for the title.
                    modifier = Modifier.widthIn(max = if (sideways) 220.dp else Dp.Unspecified).fillMaxWidth()
                        .aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                MarkedTitle(program?.mark(onNow), color = MaterialTheme.colorScheme.onSurface, size = 13) { modifier ->
                    Text(
                        text = format.cellTitle(selection.cell),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = modifier.semantics { heading() },
                    )
                }
                program?.let(format::episodeLine)?.let {
                    Text(it, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (program != null || selection.cell.shortPrograms > 0) {
                    val facts = format.detailFacts(selection.copy(cell = selection.cell.copy(summary = summary)))
                    if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
                    program?.starRating?.takeIf { it.isNotBlank() }?.let {
                        ProgramStarRating(it, MaterialTheme.colorScheme.onSurface, size = 14)
                    }
                    if (onNow) {
                        Text(
                            text = stringResource(CommonR.string.tv_view_onNow),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.surface,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.onSurface)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = listOfNotNull(
                            format.day(start).takeUnless { onNow && format.sameDay(start, nowMs) },
                            format.timeRange(start, end),
                            format.timeLeft(end, nowMs).takeIf { onNow },
                            stringResource(CommonR.string.tv_detail_repeat).takeIf { program?.isRepeat == true },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    GuideZone(format)
                    if (onNow) LinearProgressIndicator(
                        progress = { format.programProgress(selection.cell, nowMs) },
                        color = LiveTvChannelColors.accent(selection.channel),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (selection.channel.cannotPlay) Text(
                stringResource(CommonR.string.tv_live_unplayable),
                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
            )
            when {
                selection.cell.shortPrograms > 0 && !selection.itemLoading -> Unit
                program == null && !selection.itemLoading -> Text(
                    stringResource(when {
                        selection.cell.noListing -> CommonR.string.tv_detail_noListingsBody
                        onNow && selection.channel.mode != "live" -> CommonR.string.tv_player_nothingPlaying_body
                        else -> CommonR.string.tv_detail_nothingScheduledBody
                    }),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                selection.itemLoading -> CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                selection.itemFailed -> Text(
                    stringResource(CommonR.string.tv_detail_loadFailed),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            if (onWatch != null) Button(onClick = onWatch, modifier = Modifier.fillMaxWidth()) {
                if (program != null) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.size(8.dp))
                }
                Text(stringResource(CommonR.string.tv_menu_watch))
            }
            OutlinedButton(onClick = onToggleFavorite, modifier = Modifier.fillMaxWidth()) {
                val favorite = selection.channel.favorite
                Icon(
                    if (favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text(stringResource(if (favorite) CommonR.string.tv_menu_removeFavorite else CommonR.string.tv_menu_addFavorite))
            }
            selection.libraryId?.let { contentId ->
                TextButton(onClick = { onOpenInLibrary(contentId) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(CommonR.string.tv_detail_openInLibrary))
                }
            }
            val overview = selection.overview ?: summary?.overview?.takeIf { it.isNotBlank() }
            if (overview != null) Text(overview, style = MaterialTheme.typography.bodyMedium)
            ProgramCredits(
                program?.credits.orEmpty(),
                color = MaterialTheme.colorScheme.onSurface,
                quiet = MaterialTheme.colorScheme.onSurfaceVariant,
                size = 14,
            )
            upcoming?.let {
                Text(stringResource(CommonR.string.tv_onNow_upNext), style = MaterialTheme.typography.titleSmall)
                Text(it, style = MaterialTheme.typography.bodyMedium)
                if (program == null) GuideZone(format)
            }
        }
    }
}

/**
 * Every collection the profile is offered, also the ones it hid: a switch
 * takes a collection's channels out of the guide or brings them back.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LiveTvCollectionsSheet(
    snackbar: androidx.compose.material3.SnackbarHostState,
    lineup: TvLineup,
    onSetHidden: (TvCollection, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        androidx.compose.material3.SnackbarHost(snackbar)
        Text(
            text = stringResource(CommonR.string.tv_collections_title),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 20.dp).semantics { heading() },
        )
        Text(
            text = stringResource(CommonR.string.tv_collections_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        when {
            lineup.failed -> Text(
                stringResource(CommonR.string.tv_collections_loadFailed),
                modifier = Modifier.padding(20.dp),
            )
            lineup.allCollections.isEmpty() -> Text(
                stringResource(CommonR.string.tv_collections_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(20.dp),
            )
            else -> LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 48.dp)) {
                items(lineup.allCollections, key = { it.id }) { collection ->
                    val state = stringResource(if (collection.hidden) CommonR.string.tv_collections_hidden else CommonR.string.tv_collections_shown)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = !collection.hidden,
                                role = Role.Switch,
                                onValueChange = { shown -> onSetHidden(collection, !shown) },
                            )
                            .semantics { stateDescription = state }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(collection.name, style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = pluralStringResource(
                                    CommonR.plurals.tv_collections_channelCount,
                                    collection.channelCount,
                                    collection.channelCount,
                                ) + if (collection.hidden) " · $state" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Box { Switch(checked = !collection.hidden, onCheckedChange = null) }
                    }
                }
            }
        }
    }
}
