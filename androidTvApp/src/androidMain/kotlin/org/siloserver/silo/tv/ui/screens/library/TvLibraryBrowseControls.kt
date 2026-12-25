package org.siloserver.silo.tv.ui.screens.library

import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.ui.platform.LocalLayoutDirection
import org.siloserver.silo.common.i18n.uppercaseForUi
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.localizedResources
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.material3.OutlinedTextField
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.network.ApiResult
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.siloserver.silo.model.catalog.CatalogFiltersResponse
import org.siloserver.silo.tv.ui.components.tvOutlinedTextFieldColors
import org.siloserver.silo.tv.ui.components.tvShowImeOnSelect
import org.siloserver.silo.tv.ui.components.tvSkylinePanelChrome
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.tv.ui.theme.fromLayoutStart
import org.siloserver.silo.tv.ui.theme.inLayout

/**
 * Sort + Filter controls for the library Browse grid, 1:1 with tvOS
 * `TVBrowseControlRow` / `TVBrowseSortPanel` / `TVBrowseFilterPanel`
 * (`TVBrowseFilterUI.swift`): capsule pills above the grid; the sort panel
 * lists the media type's sort keys (re-picking the active key flips
 * direction); the filter panel is a two-level facet list → value list with
 * multi-select, match all/any, and reset.
 */

/** tvOS `continuumSecondaryText` (#99EDEDED). */
private val BrowseSecondaryText = Color(0x99EDEDED)

// ============================================================================
// Control row
// ============================================================================

@Composable
fun TvBrowseControlRow(
    sortLabel: String,
    sortDirection: String,
    filterCount: Int,
    onSort: () -> Unit,
    onFilter: () -> Unit,
    onClearFilters: () -> Unit = {},
    modifier: Modifier = Modifier,
    /**
     * Lets a caller point its page-entry focus claim at the Sort pill when the
     * grid below has no card to give it to (an empty or fully-filtered list).
     */
    sortPillFocusRequester: FocusRequester? = null,
    /** Starts a shuffle of what the grid browses; null where nothing can shuffle. */
    onShuffle: (() -> Unit)? = null,
) {
    // Clearing removes the Clear pill from composition; focus must hop to the
    // Filter pill first or it would snap away to the nearest surviving scope.
    val filterPillFocusRequester = remember { FocusRequester() }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BrowseControlPill(
            onClick = onSort,
            modifier = if (sortPillFocusRequester != null) {
                Modifier.focusRequester(sortPillFocusRequester)
            } else {
                Modifier
            },
        ) { foreground ->
            Icon(
                imageVector = Icons.Filled.SwapVert,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(CommonR.string.library_sortPill, sortLabel),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, lineHeight = 18.sp),
                color = foreground,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Text(
                text = sortDirection,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, lineHeight = 18.sp),
                color = if (foreground == Color.Black) {
                    Color.Black.copy(alpha = 0.55f)
                } else {
                    BrowseSecondaryText
                },
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }

        BrowseControlPill(
            onClick = onFilter,
            active = filterCount > 0,
            modifier = Modifier.focusRequester(filterPillFocusRequester),
        ) { foreground ->
            Icon(
                imageVector = Icons.Filled.FilterList,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(CommonR.string.library_filterPill),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, lineHeight = 18.sp),
                color = foreground,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            if (filterCount > 0) {
                Box(
                    modifier = Modifier
                        .background(Color.Black.copy(alpha = 0.25f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = LocaleFormat.integer(filterCount, currentNumberLocale()),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                        color = foreground,
                    )
                }
            }
        }

        if (filterCount > 0) {
            BrowseControlPill(
                onClick = {
                    // Clearing filters removes this pill from composition, so
                    // focus is moved off it first. A click handler has no
                    // suspend point, so the claim is single-shot and reported.
                    filterPillFocusRequester.claimFocusOrReport(
                        target = "library_filter_pill",
                        action = "clear_filters",
                    )
                    onClearFilters()
                },
            ) { foreground ->
                Icon(
                    imageVector = Icons.Outlined.Cancel,
                    contentDescription = null,
                    tint = foreground,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(CommonR.string.library_clearFilters),
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, lineHeight = 18.sp),
                    color = foreground,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }

        if (onShuffle != null) TvShufflePill(onClick = onShuffle)
    }
}

/** A Shuffle action drawn like the browse control pills beside it. */
@Composable
fun TvShufflePill(onClick: () -> Unit, modifier: Modifier = Modifier) {
    BrowseControlPill(onClick = onClick, modifier = modifier) { foreground ->
        Icon(
            imageVector = Icons.Filled.Shuffle,
            contentDescription = null,
            tint = foreground,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = stringResource(CommonR.string.library_shufflePill),
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, lineHeight = 18.sp),
            color = foreground,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun BrowseControlPill(
    onClick: () -> Unit,
    active: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable (foreground: Color) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    val container = when {
        isFocused -> Color.White.copy(alpha = 0.94f)
        active -> Color.White.copy(alpha = 0.22f)
        else -> Color.White.copy(alpha = 0.08f)
    }
    val foreground = if (isFocused) Color.Black else Color.White

    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(999.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = container,
            contentColor = foreground,
            focusedContainerColor = Color.White.copy(alpha = 0.94f),
            focusedContentColor = Color.Black,
            pressedContainerColor = Color.White.copy(alpha = 0.94f),
            pressedContentColor = Color.Black,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f)),
                shape = RoundedCornerShape(999.dp),
            ),
            focusedBorder = Border(
                border = BorderStroke(0.dp, Color.Transparent),
                shape = RoundedCornerShape(999.dp),
            ),
        ),
        modifier = modifier,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        ) {
            content(foreground)
        }
    }
}

// ============================================================================
// Sort panel
// ============================================================================

/** The rating sources the server shows; a sort panel lists a rating sort only while its source is shown. */
@Composable
fun rememberShownRatingSources(): Set<String> {
    val store: org.siloserver.silo.model.feature.RatingSourcesStore = org.koin.compose.koinInject()
    return store.shown.collectAsState().value
}

@Composable
fun TvBrowseSortPanel(
    options: List<TvLibrarySortOption>,
    currentSort: String,
    order: String,
    onSelect: (TvLibrarySortOption) -> Unit,
    onClose: () -> Unit,
) {
    val currentFocusRequester = remember { FocusRequester() }
    var sortPanelHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(50)
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = currentFocusRequester::requestFocus,
            isFocused = { sortPanelHasFocus },
        )
    }

    BrowsePanelScrim(onClose = onClose) {
        // A series library lists up to 17 sorts, more than a TV screen holds: the
        // panel stops short of the screen edges and scrolls with focus.
        Column(
            modifier = Modifier
                .padding(vertical = 48.dp)
                .onFocusChanged { sortPanelHasFocus = it.hasFocus }
                .width(260.dp)
                .tvSkylinePanelChrome()
                .verticalScroll(rememberScrollState())
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            BrowsePanelMonoHeader(
                text = stringResource(CommonR.string.library_sortBy).uppercaseForUi(),
                modifier = Modifier.padding(start = 10.dp, top = 4.dp, bottom = 6.dp),
            )
            options.forEach { option ->
                // Keyed: the RT sorts can arrive while the panel is open, and a
                // positional row would keep focus while becoming another sort.
                key(option.wireValue) {
                    val isCurrent = option.wireValue == currentSort
                    BrowsePanelRow(
                        onClick = { onSelect(option) },
                        focusRequester = currentFocusRequester.takeIf {
                            isCurrent || (options.none { o -> o.wireValue == currentSort } && option == options.first())
                        },
                    ) { foreground ->
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            tint = if (isCurrent) foreground else Color.Transparent,
                            modifier = Modifier.size(15.dp),
                        )
                        // The name gives up width first, so the active row's
                        // direction and arrow always fit.
                        Text(
                            text = option.label,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
                            color = foreground,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        // Source-order entries have no asc/desc to show or flip.
                        if (isCurrent && option.hasDirection) {
                            Text(
                                text = option.directionLabel(order),
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                                color = if (foreground == Color.Black) {
                                    Color.Black.copy(alpha = 0.55f)
                                } else {
                                    BrowseSecondaryText
                                },
                                maxLines = 1,
                            )
                            Icon(
                                imageVector = if (order == "asc") Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
                                contentDescription = null,
                                tint = foreground,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// Filter panel (list → values)
// ============================================================================

/** The library Browse "Preserve sort & filters" value and its change handler. */
data class TvBrowsePreserveToggle(
    val enabled: Boolean,
    val onChange: (Boolean) -> Unit,
)

@Composable
fun TvBrowseFilterPanel(
    libraryType: String,
    facetOptions: CatalogFiltersResponse?,
    initial: TvCatalogFacetSelection,
    onApply: (TvCatalogFacetSelection) -> Unit,
    onClose: () -> Unit,
    /** Shows the "Preserve sort & filters" row; null hides it (non-library grids). */
    preserve: TvBrowsePreserveToggle? = null,
) {
    val layoutDirection = LocalLayoutDirection.current
    var draft by remember { mutableStateOf(initial) }
    // null = top-level facet list; non-null = that facet's value list.
    var openFacet by remember { mutableStateOf<TvCatalogFacet?>(null) }

    val resources = localizedResources()
    val availableFacets = remember(libraryType, facetOptions) {
        TvCatalogFacet.availableFor(libraryType)
            .filter { it.optionPairs(facetOptions, resources).isNotEmpty() }
    }

    val commitAndClose = {
        onApply(draft)
        onClose()
    }
    // Back walks values → filters, then commits and closes (tvOS handleExit).
    val handleBack = {
        if (openFacet != null) openFacet = null else commitAndClose()
    }

    val screenFocusRequester = remember { FocusRequester() }
    var facetPanelHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(openFacet) {
        kotlinx.coroutines.delay(50)
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = screenFocusRequester::requestFocus,
            isFocused = { facetPanelHasFocus },
        )
    }

    // Popup's dismissOnBackPress uses the supported system callback on Android
    // 16. onDismissRequest still runs this two-stage values -> filters -> close
    // handler, while the key handler below remains an Escape/legacy fallback.
    BrowsePanelScrim(onClose = handleBack) {
        Column(
            modifier = Modifier
                .onFocusChanged { facetPanelHasFocus = it.hasFocus }
                .width(360.dp)
                .height(400.dp)
                .tvSkylinePanelChrome()
                .onPreviewKeyEvent { ev ->
                    when {
                        ev.type == KeyEventType.KeyUp && (ev.key == Key.Back || ev.key == Key.Escape) -> {
                            handleBack()
                            true
                        }
                        // Back toward the start of the row from a value list returns to the facet list.
                        ev.type == KeyEventType.KeyDown && ev.key.inLayout(layoutDirection) == Key.DirectionLeft && openFacet != null -> {
                            openFacet = null
                            true
                        }
                        else -> false
                    }
                }
                .padding(16.dp),
        ) {
            // Header
            BrowsePanelMonoHeader(
                text = stringResource(
                    if (openFacet == null) CommonR.string.filters_eyebrowList else CommonR.string.filters_eyebrowValues,
                ).uppercaseForUi(),
            )
            Text(
                text = stringResource(openFacet?.titleRes ?: CommonR.string.filters_title),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 19.sp,
                    lineHeight = 23.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
                    .height(1.dp)
                    .background(Color.White.copy(alpha = 0.12f)),
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                when (val facet = openFacet) {
                    null -> FilterListScreen(
                        availableFacets = availableFacets,
                        facetOptions = facetOptions,
                        draft = draft,
                        firstRowFocusRequester = screenFocusRequester,
                        onOpenFacet = { openFacet = it },
                        onDraftChanged = { draft = it },
                        preserve = preserve,
                        onDone = commitAndClose,
                    )
                    else -> FacetValuesScreen(
                        facet = facet,
                        facetOptions = facetOptions,
                        draft = draft,
                        backRowFocusRequester = screenFocusRequester,
                        onBack = { openFacet = null },
                        onDraftChanged = { draft = it },
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterListScreen(
    availableFacets: List<TvCatalogFacet>,
    facetOptions: CatalogFiltersResponse?,
    draft: TvCatalogFacetSelection,
    firstRowFocusRequester: FocusRequester,
    onOpenFacet: (TvCatalogFacet) -> Unit,
    onDraftChanged: (TvCatalogFacetSelection) -> Unit,
    preserve: TvBrowsePreserveToggle?,
    onDone: () -> Unit,
) {
    if (availableFacets.isEmpty()) {
        Text(
            text = stringResource(CommonR.string.filters_none),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
            color = BrowseSecondaryText,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
    availableFacets.forEachIndexed { index, facet ->
        BrowsePanelRow(
            onClick = { onOpenFacet(facet) },
            focusRequester = firstRowFocusRequester.takeIf { index == 0 },
        ) { foreground ->
            Text(
                text = stringResource(facet.titleRes),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
                color = foreground,
                maxLines = 1,
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = facetSummary(facet, draft, facetOptions),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                color = foreground.copy(alpha = 0.68f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 140.dp),
            )
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = foreground.copy(alpha = 0.55f),
                modifier = Modifier.size(15.dp),
            )
        }
    }

    BrowsePanelMonoHeader(
        text = stringResource(CommonR.string.filters_match).uppercaseForUi(),
        modifier = Modifier.padding(start = 12.dp, top = 14.dp, bottom = 4.dp),
    )
    MatchRow(
        title = stringResource(CommonR.string.filters_matchAll),
        isSelected = draft.matchAll,
        onClick = { onDraftChanged(draft.copy(matchAll = true)) },
    )
    MatchRow(
        title = stringResource(CommonR.string.filters_matchAny),
        isSelected = !draft.matchAll,
        onClick = { onDraftChanged(draft.copy(matchAll = false)) },
    )

    BrowsePanelMonoHeader(
        text = stringResource(CommonR.string.filters_options).uppercaseForUi(),
        modifier = Modifier.padding(start = 12.dp, top = 14.dp, bottom = 4.dp),
    )
    if (preserve != null) {
        // The toggle takes effect at once rather than on Done (tvOS `preserveRow`).
        BrowsePanelRow(
            onClick = { preserve.onChange(!preserve.enabled) },
        ) { foreground ->
            Icon(
                imageVector = if (preserve.enabled) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = stringResource(CommonR.string.filters_preserve),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
                color = foreground,
                maxLines = 1,
            )
        }
    }
    BrowsePanelRow(
        onClick = {
            if (draft.canReset) onDraftChanged(TvCatalogFacetSelection())
        },
        contentAlpha = if (draft.canReset) 1f else 0.45f,
    ) { foreground ->
        Icon(
            imageVector = Icons.Filled.Refresh,
            contentDescription = null,
            tint = foreground,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = stringResource(CommonR.string.filters_reset),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
            color = foreground,
            maxLines = 1,
        )
    }
    BrowsePanelRow(onClick = onDone) { foreground ->
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = null,
            tint = foreground,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = stringResource(CommonR.string.filters_done),
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 14.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = foreground,
            maxLines = 1,
        )
    }
}

@Composable
private fun FacetValuesScreen(
    facet: TvCatalogFacet,
    facetOptions: CatalogFiltersResponse?,
    draft: TvCatalogFacetSelection,
    backRowFocusRequester: FocusRequester,
    onBack: () -> Unit,
    onDraftChanged: (TvCatalogFacetSelection) -> Unit,
) {
    BrowsePanelRow(onClick = onBack, focusRequester = backRowFocusRequester) { foreground ->
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
            contentDescription = null,
            tint = foreground,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = stringResource(CommonR.string.filters_allFilters),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
            color = foreground,
            maxLines = 1,
        )
    }

    if (draft.selectedValues(facet).isNotEmpty()) {
        BrowsePanelRow(onClick = { onDraftChanged(draft.cleared(facet)) }) { foreground ->
            Icon(
                imageVector = Icons.Outlined.Cancel,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = stringResource(CommonR.string.filters_clearFacet, stringResource(facet.titleRes)),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
                color = foreground,
                maxLines = 1,
            )
        }
    }

    val remoteField = when (facet) { TvCatalogFacet.Author -> "author"; TvCatalogFacet.Narrator -> "narrator"; TvCatalogFacet.SeriesName -> "series"; else -> null }
    val scope = facetOptions?.facetScope
    val repository: CatalogRepository = koinInject()
    var query by remember(facet, scope) { mutableStateOf("") }
    var remoteValues by remember(facet, scope) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var note by remember(facet, scope) { mutableStateOf<FacetSearchNote?>(null) }
    LaunchedEffect(query, facet, scope) {
        if (remoteField != null && scope != null) {
            remoteValues = emptyList()
            note = FacetSearchNote.Searching
            delay(250)
            when (val result = repository.searchFacet(scope, remoteField, query.trim())) {
                is ApiResult.Success -> {
                    remoteValues = result.data.matches.map { it to it }
                    note = if (result.data.hasMore) FacetSearchNote.MoreMatches else null
                }
                else -> note = FacetSearchNote.Failed(result.errorText(CommonR.string.filters_searchFailed))
            }
        }
    }
    if (remoteField != null) {
        // tvShowImeOnSelect: a plain text field keeps vertical D-pad for caret
        // moves, so focus could never reach the matches below it.
        OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
            textStyle = androidx.compose.material3.LocalTextStyle.current.copy(textDirection = TextDirection.Content).fromLayoutStart(),
            placeholder = {
                androidx.compose.material3.Text(stringResource(CommonR.string.filters_searchFacet, stringResource(facet.titleRes)))
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, showKeyboardOnFocus = false),
            modifier = Modifier.fillMaxWidth().tvShowImeOnSelect(),
            colors = tvOutlinedTextFieldColors())
        Text(
            note?.text() ?: if (scope == null) {
                stringResource(CommonR.string.filters_limitedList)
            } else {
                stringResource(CommonR.string.filters_searchByPrefix)
            },
        )
    }
    val choices = if (remoteField != null && scope != null) remoteValues else facetOptionPairs(facet, facetOptions)
    choices.forEach { (value, label) ->
        val isSelected = draft.isSelected(facet, value)
        BrowsePanelRow(onClick = { onDraftChanged(draft.toggled(facet, value)) }) { foreground ->
            Icon(
                imageVector = if (isSelected) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
                color = foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MatchRow(
    title: String,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    BrowsePanelRow(onClick = onClick) { foreground ->
        Icon(
            imageVector = if (isSelected) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
            contentDescription = null,
            tint = foreground,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
            color = foreground,
            maxLines = 1,
        )
    }
}

@Composable
private fun facetSummary(
    facet: TvCatalogFacet,
    draft: TvCatalogFacetSelection,
    facetOptions: CatalogFiltersResponse?,
): String {
    val values = draft.selectedValues(facet)
    if (values.isEmpty()) return stringResource(CommonR.string.filters_any)
    if (values.size == 1) {
        val only = values.first()
        return facetOptionPairs(facet, facetOptions).firstOrNull { it.first == only }?.second ?: only
    }
    return pluralStringResource(CommonR.plurals.filters_selected, values.size, values.size)
}

/** [TvCatalogFacet.optionPairs] in the interface language, refreshed when it changes. */
@Composable
private fun facetOptionPairs(facet: TvCatalogFacet, facetOptions: CatalogFiltersResponse?): List<Pair<String, String>> {
    return facet.optionPairs(facetOptions, localizedResources())
}

/** The status line under a facet's search field while server-side search runs. */
private sealed interface FacetSearchNote {
    data object Searching : FacetSearchNote
    data object MoreMatches : FacetSearchNote

    /** The server's message, or the catalog's search-failed or network text. */
    data class Failed(val message: UiText) : FacetSearchNote
}

@Composable
private fun FacetSearchNote.text(): String = when (this) {
    FacetSearchNote.Searching -> stringResource(CommonR.string.filters_searching)
    FacetSearchNote.MoreMatches -> stringResource(CommonR.string.filters_moreMatches)
    is FacetSearchNote.Failed -> message.text()
}

// ============================================================================
// Shared panel scaffolding
// ============================================================================

/**
 * Full-screen dimmed scrim hosting a centered panel, presented as a
 * window-level focusable Popup
 * so focus is contained and the grid underneath stays inert.
 */
@Composable
private fun BrowsePanelScrim(
    onClose: () -> Unit,
    dismissOnBack: Boolean = true,
    content: @Composable () -> Unit,
) {
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onClose,
        properties = PopupProperties(focusable = true, dismissOnBackPress = dismissOnBack),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f)),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

@Composable
private fun BrowsePanelMonoHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = 2.sp,
        color = BrowseSecondaryText,
        modifier = modifier,
    )
}

/**
 * A full-width panel list row: transparent at rest, white rounded fill with
 * black content while focused (tvOS `TVBrowsePanelRowStyle`).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun BrowsePanelRow(
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
    contentAlpha: Float = 1f,
    content: @Composable androidx.compose.foundation.layout.RowScope.(foreground: Color) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val foreground = (if (isFocused) Color.Black else Color.White).copy(
        alpha = if (isFocused) 1f else contentAlpha,
    )

    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = foreground,
            focusedContainerColor = Color.White,
            focusedContentColor = Color.Black,
            pressedContainerColor = Color.White,
            pressedContentColor = Color.Black,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            content(foreground)
        }
    }
}
