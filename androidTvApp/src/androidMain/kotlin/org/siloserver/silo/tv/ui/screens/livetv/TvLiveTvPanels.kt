package org.siloserver.silo.tv.ui.screens.livetv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.MarkedTitle
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.ProgramCredits
import org.siloserver.silo.common.livetv.ProgramStarRating
import org.siloserver.silo.common.livetv.overview
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.livetv.TvLineup
import org.siloserver.silo.model.livetv.TvCollection
import org.siloserver.silo.tv.ui.components.ignoreOpeningSelectPress
import org.siloserver.silo.tv.ui.theme.DarkSurface
import org.siloserver.silo.tv.ui.theme.DarkSurfaceElevated
import org.siloserver.silo.tv.ui.theme.FocusedContainer
import org.siloserver.silo.tv.ui.theme.FocusedContent
import org.siloserver.silo.tv.ui.theme.SiloOnSurface
import org.siloserver.silo.tv.ui.theme.SiloSecondaryText
import org.siloserver.silo.tv.ui.theme.SubtleSurface
import org.siloserver.silo.viewmodel.GuideSelection

/** A panel on the trailing side of the screen, over a scrim; Back closes it. */
@Composable
internal fun TvSidePanel(title: String, onDismiss: () -> Unit, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BackHandler(onBack = onDismiss)
        Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f))) {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(420.dp)
                    .fillMaxHeight()
                    .background(DarkSurface)
                    .semantics { paneTitle = title }
                    .ignoreOpeningSelectPress()
                    .padding(horizontal = 28.dp, vertical = 32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                content()
            }
        }
    }
}

/** The trigger and menu share a Box so the popup follows the tab or time button. */
@Composable
internal fun TvGuideMenu(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    DropdownMenu(
        expanded = true,
        onDismissRequest = onDismiss,
        offset = DpOffset(0.dp, 5.dp),
        containerColor = DarkSurface,
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier.width(248.dp).padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            content = content,
        )
    }
}

/** A full-width row a remote can stop on. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvPanelRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    detail: String? = null,
    trailing: String? = null,
    selected: Boolean = false,
) {
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) SubtleSurface else DarkSurfaceElevated,
            contentColor = SiloOnSurface,
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detail != null) Text(detail, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (trailing != null) Text(trailing, fontSize = 14.sp)
            if (selected) Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}

/**
 * The text of a panel, above its buttons. Text too long for the room is faded where it goes on, and can be
 * entered from the buttons: Up and Down then scroll it, and Down leads back from its end.
 */
@Composable
private fun TvPanelText(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val step = with(LocalDensity.current) { 96.dp.toPx() }
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { event ->
                val by = when (event.key) {
                    Key.DirectionDown -> step
                    Key.DirectionUp -> -step
                    else -> return@onPreviewKeyEvent false
                }
                val goesOn = if (by > 0) scroll.canScrollForward else scroll.canScrollBackward
                if (goesOn && event.type == KeyEventType.KeyDown) scope.launch { scroll.animateScrollBy(by) }
                goesOn
            }
            .focusable(enabled = scroll.maxValue in 1 until Int.MAX_VALUE)
            .drawBehind {
                // Into the panel's own margin, so the text keeps its place.
                val margin = 10.dp.toPx()
                if (focused) drawRoundRect(
                    SubtleSurface, Offset(-margin, -margin), Size(size.width + 2 * margin, size.height + 2 * margin), CornerRadius(margin),
                )
            }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val edge = 28.dp.toPx()
                if (scroll.canScrollForward) drawRect(
                    Brush.verticalGradient(listOf(Color.Black, Color.Transparent), size.height - edge, size.height),
                    topLeft = Offset(0f, size.height - edge), blendMode = BlendMode.DstIn,
                )
                if (scroll.canScrollBackward) drawRect(
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black), 0f, edge),
                    size = Size(size.width, edge), blendMode = BlendMode.DstIn,
                )
            }
            .verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/**
 * A program's details on a TV: what it is and when, from the guide and from
 * the catalog item its slot plays, with Watch, the channel's favorite toggle
 * and the way to the same title in the library.
 */
@Composable
internal fun TvProgramDetailPanel(
    selection: GuideSelection,
    next: String?,
    format: LiveTvFormat,
    nowMs: Long,
    onDismiss: () -> Unit,
    onWatch: () -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenInLibrary: (contentId: String) -> Unit,
) {
    val program = selection.cell.program
    val onNow = selection.cell.startMs <= nowMs && nowMs < selection.cell.endMs
    val watchFocus = remember { TvFocusClaim() }
    LaunchedEffect(Unit) { watchFocus.claim() }
    TvSidePanel(title = stringResource(CommonR.string.tv_menu_details), onDismiss = onDismiss) {
        TvPanelText(Modifier.weight(1f, fill = false)) {
            val backdrop = selection.item?.backdropUrl?.takeIf { it.isNotBlank() }
                ?: selection.cell.summary?.backdropUrl?.takeIf { it.isNotBlank() } ?: program?.imageUrl
            // Artwork that cannot be loaded leaves no empty frame behind.
            var backdropFailed by remember(backdrop) { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (backdrop != null && !backdropFailed) {
                    ThumbhashImage(
                        url = backdrop,
                        thumbhash = selection.item?.backdropThumbhash ?: selection.cell.summary?.backdropThumbhash,
                        contentDescription = null,
                        onError = { backdropFailed = true },
                        modifier = Modifier.width(144.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)),
                    )
                }
                LiveTvChannelTile(selection.channel, size = 30.dp)
                Text(LiveTvFormat.channelName(selection.channel), fontSize = 14.sp, color = SiloSecondaryText,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            MarkedTitle(program?.mark(onNow), color = SiloOnSurface, size = 13) { modifier ->
                Text(
                    format.cellTitle(selection.cell),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = SiloOnSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = modifier.semantics { heading() },
                )
            }
            program?.let(format::episodeLine)?.let { Text(it, fontSize = 14.sp, color = SiloSecondaryText) }
            if (program != null || selection.cell.shortPrograms > 0) {
                Text(
                    listOfNotNull(
                        stringResource(CommonR.string.tv_guide_onNow).takeIf { onNow },
                        format.day(selection.cell.startMs).takeIf { !format.sameDay(selection.cell.startMs, nowMs) },
                        format.programRange(selection.cell),
                        format.zoneName().takeIf { format.showsZoneLine },
                        stringResource(CommonR.string.tv_detail_repeat).takeIf { program?.isRepeat == true },
                    ).joinToString(" · "),
                    fontSize = 14.sp,
                    color = SiloSecondaryText,
                )
                val facts = format.detailFacts(selection).joinToString(" · ")
                if (facts.isNotEmpty()) Text(facts, fontSize = 14.sp, color = SiloSecondaryText, lineHeight = 19.sp)
                program?.starRating?.takeIf { it.isNotBlank() }?.let { ProgramStarRating(it, SiloSecondaryText, size = 14) }
            }
            if (next != null) Text(stringResource(CommonR.string.tv_player_next, next),
                fontSize = 14.sp, color = SiloOnSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (selection.channel.cannotPlay) Text(stringResource(CommonR.string.tv_live_unplayable),
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = SiloOnSurface)
            when {
                selection.itemLoading -> CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                selection.cell.shortPrograms > 0 -> Unit
                program == null -> Text(
                    stringResource(when {
                        selection.cell.noListing -> CommonR.string.tv_detail_noListingsBody
                        onNow && selection.channel.mode != "live" -> CommonR.string.tv_player_nothingPlaying_body
                        else -> CommonR.string.tv_detail_nothingScheduledBody
                    }),
                    fontSize = 14.sp,
                    color = SiloSecondaryText,
                )
                selection.itemFailed -> Text(stringResource(CommonR.string.tv_detail_loadFailed), fontSize = 14.sp, color = SiloSecondaryText)
                else -> selection.overview?.let { Text(it, fontSize = 14.sp, color = SiloOnSurface, lineHeight = 19.sp) }
            }
            ProgramCredits(program?.credits.orEmpty(), color = SiloOnSurface, quiet = SiloSecondaryText, size = 14)
        }
        Spacer(Modifier.height(8.dp))
        TvPanelRow(
            // An earlier or later program cannot be watched itself: the row
            // opens what the channel shows now.
            title = stringResource(CommonR.string.tv_menu_watch),
            icon = if (program == null) Icons.Rounded.LiveTv else Icons.Rounded.PlayArrow,
            onClick = onWatch,
            modifier = watchFocus.modifier,
        )
        val favorite = selection.channel.favorite
        TvPanelRow(
            title = stringResource(if (favorite) CommonR.string.tv_menu_removeFavorite else CommonR.string.tv_menu_addFavorite),
            icon = if (favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
            onClick = onToggleFavorite,
        )
        selection.libraryId?.let { contentId ->
            TvPanelRow(
                title = stringResource(CommonR.string.tv_detail_openInLibrary),
                icon = Icons.Rounded.VideoLibrary,
                onClick = { onOpenInLibrary(contentId) },
            )
        }
    }
}

/** Every collection the profile is offered, also the ones it hid; Select hides one or shows it again. */
@Composable
internal fun TvCollectionsPanel(
    lineup: TvLineup,
    onSetHidden: (TvCollection, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { TvFocusClaim() }
    LaunchedEffect(lineup.allCollections.isEmpty()) { if (lineup.allCollections.isNotEmpty()) firstFocus.claim() }
    TvSidePanel(title = stringResource(CommonR.string.tv_collections_title), onDismiss = onDismiss) {
        Text(
            stringResource(CommonR.string.tv_collections_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = SiloOnSurface,
            modifier = Modifier.semantics { heading() },
        )
        Text(stringResource(CommonR.string.tv_collections_description), fontSize = 14.sp, color = SiloSecondaryText, lineHeight = 18.sp)
        when {
            lineup.failed -> Text(stringResource(CommonR.string.tv_collections_loadFailed), color = SiloOnSurface)
            lineup.allCollections.isEmpty() -> Text(stringResource(CommonR.string.tv_collections_empty), color = SiloSecondaryText)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
                items(lineup.allCollections, key = { it.id }) { collection ->
                    val state = stringResource(if (collection.hidden) CommonR.string.tv_collections_hidden else CommonR.string.tv_collections_shown)
                    TvPanelRow(
                        title = collection.name,
                        detail = pluralStringResource(
                            CommonR.plurals.tv_collections_channelCount,
                            collection.channelCount,
                            collection.channelCount,
                        ),
                        trailing = state,
                        onClick = { onSetHidden(collection, !collection.hidden) },
                        modifier = Modifier
                            .then(if (collection.id == lineup.allCollections.first().id) firstFocus.modifier else Modifier)
                            .semantics { stateDescription = state },
                    )
                }
            }
        }
    }
}

/** Shown after a collection was hidden: Undo takes focus, and Back or a short wait dismisses it. */
@Composable
internal fun TvHiddenCollectionNotice(
    name: String,
    onUndo: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val undoFocus = remember { TvFocusClaim() }
    LaunchedEffect(Unit) {
        undoFocus.claim()
        delay(8_000)
        onDismiss()
    }
    BackHandler(onBack = onDismiss)
    Row(
        modifier = modifier
            .background(DarkSurfaceElevated, RoundedCornerShape(12.dp))
            .padding(start = 18.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(stringResource(CommonR.string.tv_collections_hiddenNotice, name), color = SiloOnSurface, fontSize = 14.sp)
        Box(modifier = Modifier.width(150.dp)) {
            TvPanelRow(
                title = stringResource(CommonR.string.tv_collections_undo),
                icon = Icons.AutoMirrored.Rounded.Undo,
                onClick = onUndo,
                modifier = undoFocus.modifier,
            )
        }
    }
}
