package org.siloserver.silo.tv.ui.screens.detail

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.tv.material3.Icon
import org.siloserver.silo.common.episodegaps.SeasonPickerModel
import org.siloserver.silo.common.episodegaps.iconTint
import org.siloserver.silo.common.episodegaps.foldRun
import org.siloserver.silo.common.episodegaps.selectableSeason
import org.siloserver.silo.common.episodegaps.holds
import org.siloserver.silo.common.episodegaps.icon
import org.siloserver.silo.common.episodegaps.seasonPickerAccessibilityLabel
import org.siloserver.silo.common.episodegaps.seasonPickerDate
import org.siloserver.silo.common.episodegaps.seasonPickerOutline
import org.siloserver.silo.common.episodegaps.seasonRunText
import org.siloserver.silo.model.catalog.SeasonPickerEntry
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.localizedResources
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.isSpecialsForDisplay
import org.siloserver.silo.tv.ui.theme.TvControlCorner
import android.content.res.Resources
import org.siloserver.silo.common.R as CommonR

/**
 * Horizontal scroll of season chips. Mirrors `TVSeasonChipRow` on tvOS:
 * selected reads as a filled white pill, focused fades in a translucent fill,
 * idle is outline only. Auto-centers the selected chip when it changes.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvSeasonPicker(
    seasons: List<Season>,
    selectedSeason: Int?,
    onSeasonSelected: (Season) -> Unit,
    modifier: Modifier = Modifier,
    horizontalContentPadding: Dp = 0.dp,
    onDirectionUp: (() -> Boolean)? = null,
) {
    if (seasons.isEmpty()) return
    val listState = rememberLazyListState()
    val selectedFocusRequester = remember { FocusRequester() }
    val selectedIndex = remember(selectedSeason, seasons) {
        seasons.indexOfFirst { it.seasonNumber == selectedSeason }.takeIf { it >= 0 }
    }
    // Center the selected chip (Apple uses scrollTo(anchor: .center), not a
    // start-aligned scroll). Bring it into view, then nudge by the delta
    // between the item center and the viewport center.
    LaunchedEffect(selectedIndex) {
        val idx = selectedIndex ?: return@LaunchedEffect
        listState.scrollToItem(idx)
        val info = listState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == idx } ?: return@LaunchedEffect
        val viewportCenter = (info.viewportStartOffset + info.viewportEndOffset) / 2f
        val itemCenter = item.offset + item.size / 2f
        listState.animateScrollBy(itemCenter - viewportCenter)
    }
    LazyRow(
        modifier = modifier
            .focusProperties {
                selectedIndex?.let {
                    enter = { selectedFocusRequester }
                }
            }
            .then(
                if (onDirectionUp != null) {
                    Modifier.onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp) {
                            onDirectionUp()
                        } else {
                            false
                        }
                    }
                } else {
                    Modifier
                },
            )
            .focusGroup(),
        state = listState,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        // Horizontal inset lives inside the scroll viewport (contentPadding),
        // not on the row, so the leftmost chip's focus scale isn't clipped
        // at the row's left edge.
        contentPadding = PaddingValues(horizontal = horizontalContentPadding, vertical = 6.dp),
    ) {
        items(
            seasons,
            key = { "season-${it.seasonNumber}-${it.contentId}" },
            contentType = { "season-chip" },
        ) { season ->
            TvSeasonChip(
                season = season,
                isSelected = season.seasonNumber == selectedSeason,
                onClick = { onSeasonSelected(season) },
                modifier = if (season.seasonNumber == selectedSeason) {
                    Modifier.focusRequester(selectedFocusRequester)
                } else {
                    Modifier
                },
            )
        }
    }
}

/**
 * Season row of the combined Series page, matching tvOS: seasons only. The
 * selected season stays highlighted while the hero shows the series overview,
 * since the rail below still lists its episodes; More > Show Series Info
 * returns the hero to the series. These are true capsules with a fixed
 * footprint and no focus scale, so lateral movement never shifts its neighbours.
 *
 * With a [picker] the row also lists the seasons the library has none of. A
 * missing or upcoming season is selected by focus like any other; a run of
 * missing seasons unfolds, and its Fold entries fold it back, only on Select,
 * and focus stays on the run's place in the row.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvSeriesModePicker(
    seasons: List<Season>,
    selectedSeason: Int?,
    onSeasonSelected: (Season) -> Unit,
    modifier: Modifier = Modifier,
    horizontalContentPadding: Dp = 0.dp,
    onDirectionUp: (() -> Boolean)? = null,
    picker: SeasonPickerModel? = null,
    /** Moves focus to an entry from outside the row: a rail marker standing for it was selected. */
    focusRequest: TvSeasonPickerFocus? = null,
) {
    val entries = picker?.entries ?: remember(seasons) { seasons.map { SeasonPickerEntry.Library(it) } }
    val listState = rememberLazyListState()
    val focusRequesters = remember { mutableMapOf<String, FocusRequester>() }
    val selectedIndex = remember(selectedSeason, entries) {
        entries.indexOfFirst { it.holds(selectedSeason) }.takeIf { it >= 0 }
    }
    // A run folding or unfolding replaces the focused entry: focus moves to
    // the entry that now holds the run's key (the run, or its first Fold).
    // Folding from a long run's end Fold can leave that entry off-screen and
    // not composed, so the row scrolls to it first.
    var pendingFocusKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingFocusKey, entries) {
        val key = pendingFocusKey ?: return@LaunchedEffect
        repeat(8) {
            withFrameNanos { }
            val requester = focusRequesters[key]
            if (requester == null) {
                entries.indexOfFirst { it.key == key }.takeIf { it >= 0 }?.let { listState.scrollToItem(it) }
            } else if (requester.requestFocus()) {
                pendingFocusKey = null
                return@LaunchedEffect
            }
        }
        pendingFocusKey = null
    }
    LaunchedEffect(focusRequest) {
        focusRequest?.let { pendingFocusKey = it.key }
    }

    // Keyed on the selected season and the seasons listed, not the entries,
    // so unfolding or folding a run doesn't re-centre the row, even when the
    // run holds the selection. The fold action owns focus and position.
    LaunchedEffect(selectedSeason, seasons.size, picker?.unavailableCount) {
        if (pendingFocusKey != null) return@LaunchedEffect
        val idx = selectedIndex ?: return@LaunchedEffect
        listState.scrollToItem(idx)
        val info = listState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == idx }
            ?: return@LaunchedEffect
        val viewportCenter = (info.viewportStartOffset + info.viewportEndOffset) / 2f
        val itemCenter = item.offset + item.size / 2f
        listState.animateScrollBy(itemCenter - viewportCenter)
    }

    LazyRow(
        modifier = modifier
            // Focus enters on the selected season's tab; while seasons load
            // or none is selected, keep the default entry. Focus sent to an
            // entry from outside the row (a rail marker) goes where it was sent.
            .focusProperties {
                if (pendingFocusKey == null) selectedIndex?.let { index ->
                    focusRequesters[entries[index].key]?.let { requester -> enter = { requester } }
                }
            }
            .then(
                if (onDirectionUp != null) {
                    Modifier.onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp) {
                            onDirectionUp()
                        } else {
                            false
                        }
                    }
                } else {
                    Modifier
                },
            )
            .focusGroup(),
        state = listState,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(horizontal = horizontalContentPadding, vertical = 2.dp),
    ) {
        items(
            entries,
            key = { "series-season-${it.key}" },
            contentType = { "series-mode" },
        ) { entry ->
            val selected = entry.holds(selectedSeason)
            val season = entry.selectableSeason
            val title = season?.let { tvSeasonPickerLabel(localizedResources(), it) } ?: seasonRunText(entry).orEmpty()
            val accessibilityLabel = seasonPickerAccessibilityLabel(entry, title)
            val requester = remember(entry.key) { FocusRequester() }
            DisposableEffect(entry.key, requester) {
                focusRequesters[entry.key] = requester
                onDispose { if (focusRequesters[entry.key] === requester) focusRequesters.remove(entry.key) }
            }
            TvModeTab(
                isSelected = selected,
                onActivated = {
                    val run = entry.foldRun
                    if (run != null) {
                        // Focus stays on the run's place in the row.
                        pendingFocusKey = run.key
                        picker?.toggleRun(run)
                    } else {
                        season?.let(onSeasonSelected)
                    }
                },
                // Moving across a run or a Fold entry must not unfold or fold it.
                selectsOnFocus = season != null,
                entry = entry,
                modifier = Modifier
                    .focusRequester(requester)
                    .then(
                        if (accessibilityLabel != null) {
                            Modifier.semantics { contentDescription = accessibilityLabel }
                        } else {
                            Modifier
                        },
                    ),
            ) { labelColor, focused ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = if (accessibilityLabel != null) Modifier.clearAndSetSemantics {} else Modifier,
                ) {
                    entry.icon?.let { icon ->
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = entry.iconTint(onLight = focused),
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = labelColor,
                        maxLines = 1,
                    )
                    // An upcoming season names its premiere date.
                    seasonPickerDate(entry)?.let { date ->
                        Text(
                            text = date,
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                            color = labelColor.copy(alpha = 0.65f),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/** A request to focus the season picker entry keyed [key]; a new [revision] repeats it. */
data class TvSeasonPickerFocus(val key: String, val revision: Int)

/**
 * The Series mode tab's pill: white when focused, a soft fill when selected.
 * With [selectsOnFocus] moving focus onto it activates it, as tvOS does for
 * seasons; otherwise only Select does.
 */
@Composable
internal fun TvModeTab(
    isSelected: Boolean,
    onActivated: () -> Unit,
    modifier: Modifier = Modifier,
    selectsOnFocus: Boolean = true,
    /** The picker entry this tab stands for; a season the library has none of, or a run of them, gets its amber or dashed outline. */
    entry: SeasonPickerEntry? = null,
    content: @Composable (labelColor: Color, isFocused: Boolean) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val fill by animateColorAsState(
        targetValue = when {
            isFocused -> Color.White
            isSelected -> Color.White.copy(alpha = 0.20f)
            else -> Color.White.copy(alpha = 0.05f)
        },
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
        label = "seriesModeFill",
    )
    val labelColor by animateColorAsState(
        targetValue = if (isFocused) Color.Black else Color.White,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
        label = "seriesModeLabel",
    )
    val ownOutline = entry != null && entry !is SeasonPickerEntry.Library
    val borderWidth = when {
        isFocused -> 0.75.dp
        isSelected -> 1.dp
        else -> 0.75.dp
    }
    val borderColor = if (isFocused) {
        Color.Black.copy(alpha = 0.12f)
    } else {
        Color.White.copy(alpha = if (isSelected) 0.70f else 0.30f)
    }

    Box(
        modifier = modifier
            .graphicsLayer {
                val pressScale = if (isPressed) 0.98f else 1f
                scaleX = pressScale
                scaleY = pressScale
            }
            .shadow(
                elevation = if (isFocused) 6.dp else 0.dp,
                shape = CircleShape,
                clip = false,
                ambientColor = Color.White.copy(alpha = if (isFocused) 0.08f else 0f),
                spotColor = Color.White.copy(alpha = if (isFocused) 0.08f else 0f),
            )
            .height(26.dp)
            // Same outward white focus outline as Play and the selector
            // controls, without changing this row's stable measurements.
            .seriesModeFocusRing(visible = isFocused)
            .background(fill, CircleShape)
            // A season the library has none of draws only its own outline:
            // a 0.dp border would still paint a hairline under the dashes.
            .then(if (ownOutline) Modifier else Modifier.border(borderWidth, borderColor, CircleShape))
            .then(if (entry != null) Modifier.seasonPickerOutline(entry, cornerRadius = { it.height / 2 }, onLight = isFocused) else Modifier)
            // tvOS treats each season as a focus-driven mode: moving
            // laterally updates the page immediately, without an extra Select.
            // The ViewModel ignores the already-selected season and generation-
            // guards quick successive loads while the existing selectedIndex
            // effect keeps the newly focused tab centered.
            .onFocusChanged { focusState ->
                if (selectsOnFocus && focusState.isFocused && !isSelected) onActivated()
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onActivated,
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        content(labelColor, isFocused)
    }
}

private fun Modifier.seriesModeFocusRing(visible: Boolean): Modifier = drawWithContent {
    drawContent()
    if (!visible) return@drawWithContent
    val inset = 1.5.dp.toPx()
    val stroke = 1.25.dp.toPx()
    drawRoundRect(
        color = Color.White.copy(alpha = 0.98f),
        topLeft = Offset(-inset, -inset),
        size = Size(size.width + inset * 2f, size.height + inset * 2f),
        cornerRadius = CornerRadius((size.height + inset * 2f) / 2f),
        style = Stroke(width = stroke),
    )
}

/**
 * Squared season chip — mirrors `TVSeasonChip` on tvOS. Owns its own focus
 * visuals (no Surface halo). 22sp label; idle transparent + white@0.25 1.5dp
 * outline; focus white@0.18 fill + scale 1.04; selected white fill / black label.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvSeasonChip(
    season: Season,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    var isFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(TvControlCorner)

    val fill by animateColorAsState(
        targetValue = when {
            isSelected -> Color.White
            isFocused -> Color.White.copy(alpha = 0.18f)
            else -> Color.Transparent
        },
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 380f),
        label = "chipFill",
    )
    val labelColor by animateColorAsState(
        targetValue = if (isSelected) Color.Black else Color.White,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 380f),
        label = "chipLabel",
    )
    val borderWidth = if (!isSelected && !isFocused) 1.5.dp else 0.dp
    val borderColor = if (!isSelected && !isFocused) Color.White.copy(alpha = 0.25f) else Color.Transparent
    val scale by animateFloatAsState(
        // Apple: focused 1.04, pressed base * 0.97.
        targetValue = (if (isFocused) 1.04f else 1f) * (if (isPressed) 0.97f else 1f),
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 380f),
        label = "chipScale",
    )

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .background(fill, shape)
            .border(borderWidth, borderColor, shape)
            .onFocusChanged { isFocused = it.isFocused }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 13.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = tvSeasonPickerLabel(localizedResources(), season),
            style = MaterialTheme.typography.titleLarge.copy(
                fontSize = 16.sp,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = labelColor,
        )
    }
}

internal fun tvSeasonPickerLabel(resources: Resources, season: Season): String {
    if (season.isSpecialsForDisplay()) return resources.getString(CommonR.string.detail_specials)
    return season.title?.takeIf { it.isNotBlank() }
        ?: resources.getString(CommonR.string.detail_season, LocaleFormat.integer(season.seasonNumber))
}
