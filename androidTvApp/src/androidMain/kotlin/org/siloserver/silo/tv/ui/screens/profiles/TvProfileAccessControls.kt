package org.siloserver.silo.tv.ui.screens.profiles

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Glow
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.profile.ADVISORY_AGE_OPTIONS
import org.siloserver.silo.model.profile.AdvisoryAgeSupport
import org.siloserver.silo.model.profile.AssignableLibraries
import org.siloserver.silo.model.profile.ProfileAccessLimits
import org.siloserver.silo.model.profile.advisoryAgeLabel
import org.siloserver.silo.model.profile.contentRatingOptions
import org.siloserver.silo.model.profile.playbackQualityOptions
import org.siloserver.silo.model.profile.ratingCeilingCaption
import org.siloserver.silo.tv.ui.components.TvDialogOption
import org.siloserver.silo.tv.ui.components.TvHeroActionPill
import org.siloserver.silo.tv.ui.components.TvOptionDialog
import org.siloserver.silo.tv.ui.components.TvPillVariant
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.shell.TvLibraryTabType
import org.siloserver.silo.tv.ui.util.visibleOnTv
import org.siloserver.silo.viewmodel.AllowancesEntry

/**
 * D-pad links through the profile limits, which sit between the Child switch
 * and the submit pill. [restrict] is the selected "All libraries / Choose
 * libraries" option. [rows] holds one requester per library row, or one for
 * Try Again after a failed load.
 */
internal class TvProfileAccessFocus(
    val child: FocusRequester,
    val submit: FocusRequester,
    val rating: FocusRequester,
    val age: FocusRequester,
    val requireAge: FocusRequester,
    val quality: FocusRequester,
    val allowances: FocusRequester,
    val restrict: FocusRequester,
    val rows: List<FocusRequester>,
    val showsAge: Boolean,
    val showsRequireAge: Boolean,
    showsAllowances: Boolean,
) {
    val beforeSubmit: FocusRequester get() = rows.lastOrNull() ?: restrict

    /** What is on screen from the Child switch to the libraries, top to bottom. */
    private val column = listOfNotNull(
        child,
        rating,
        age.takeIf { showsAge },
        requireAge.takeIf { showsRequireAge },
        quality,
        allowances.takeIf { showsAllowances },
        restrict,
    )

    fun above(limit: FocusRequester): FocusRequester = column[column.indexOf(limit) - 1]

    fun below(limit: FocusRequester): FocusRequester = column[column.indexOf(limit) + 1]
}

/** Links a limit's row to the ones on screen above and below it. */
private fun Modifier.limitFocus(focus: TvProfileAccessFocus, limit: FocusRequester): Modifier =
    focusRequester(limit).focusProperties {
        up = focus.above(limit)
        down = focus.below(limit)
    }

/** Libraries the TV offers: book libraries stay off TV (AGENTS.md). */
private fun AssignableLibraries.shownOnTv(): List<UserLibrary> =
    (this as? AssignableLibraries.Loaded)?.libraries?.visibleOnTv().orEmpty()

@Composable
internal fun rememberTvProfileAccessFocus(
    access: ProfileAccessLimits,
    advisoryAgeSupport: AdvisoryAgeSupport,
    allowances: AllowancesEntry,
    libraries: AssignableLibraries,
    childFocusRequester: FocusRequester,
    submitFocusRequester: FocusRequester,
): TvProfileAccessFocus {
    val rating = remember { FocusRequester() }
    val age = remember { FocusRequester() }
    val requireAge = remember { FocusRequester() }
    val quality = remember { FocusRequester() }
    val allowancesRow = remember { FocusRequester() }
    val restrict = remember { FocusRequester() }
    val rowCount = when {
        !access.libraryRestrictionsEnabled -> 0
        libraries is AssignableLibraries.Failed -> 1
        else -> libraries.shownOnTv().size
    }
    val rows = remember(rowCount) { List(rowCount) { FocusRequester() } }
    return TvProfileAccessFocus(
        child = childFocusRequester,
        submit = submitFocusRequester,
        rating = rating,
        age = age,
        requireAge = requireAge,
        quality = quality,
        allowances = allowancesRow,
        restrict = restrict,
        rows = rows,
        showsAge = advisoryAgeSupport != AdvisoryAgeSupport.None,
        showsRequireAge = access.maxAdvisoryAge != null && advisoryAgeSupport == AdvisoryAgeSupport.LimitAndRequire,
        showsAllowances = allowances != AllowancesEntry.Hidden,
    )
}

private val PanelShape = RoundedCornerShape(16.dp)

/**
 * A profile's limits on TV, in one panel under the Child switch: the rating
 * ceiling, the advisory age, the playback quality, then which libraries the
 * profile sees. Shown for every profile, as on the phone and the web; Child only
 * fills in kid-safe defaults.
 */
@Composable
internal fun TvProfileAccessControls(
    access: ProfileAccessLimits,
    advisoryAgeSupport: AdvisoryAgeSupport,
    allowances: AllowancesEntry,
    libraries: AssignableLibraries,
    focus: TvProfileAccessFocus,
    callbacks: TvProfileFormCallbacks,
) {
    // Try Again disappears once a retry succeeds; hand its focus to the list.
    // Removing the focused button also reports a focus loss, so only a loss
    // while the failure is still on screen (the user moved away) cancels it.
    var retryHandoff by remember { mutableStateOf(false) }
    val currentLibraries by rememberUpdatedState(libraries)
    val loaded = libraries is AssignableLibraries.Loaded
    LaunchedEffect(loaded) {
        if (loaded && retryHandoff) {
            retryHandoff = false
            (focus.rows.firstOrNull() ?: focus.restrict)
                .claimFocusOrReport(target = "profile_libraries", action = "retry_loaded")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White.copy(alpha = 0.04f), PanelShape)
            .border(1.dp, Color.White.copy(alpha = 0.10f), PanelShape)
            .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
        val ratings = contentRatingOptions(access.maxContentRating)
        TvProfileChoiceRow(
            title = stringResource(CommonR.string.newProfile_rating),
            options = ratings,
            selected = ratings.first { it.value == access.maxContentRating },
            optionLabel = { it.label.text() },
            onSelected = { callbacks.onContentRatingSelected(it.value) },
            modifier = Modifier.limitFocus(focus, focus.rating),
        )
        TvPanelHint(ratingCeilingCaption(access.maxContentRating).text(), Modifier.padding(top = 10.dp))

        if (focus.showsAge) {
            TvProfileChoiceRow(
                title = stringResource(CommonR.string.profiles_edit_age),
                options = ADVISORY_AGE_OPTIONS,
                selected = access.maxAdvisoryAge,
                optionLabel = { advisoryAgeLabel(it).text() },
                onSelected = callbacks.onMaxAdvisoryAgeSelected,
                modifier = Modifier.padding(top = 14.dp).limitFocus(focus, focus.age),
            )
        }
        if (focus.showsRequireAge) {
            TvSwitchRow(
                title = stringResource(CommonR.string.profiles_edit_requireAge),
                isOn = access.requireAdvisoryAge,
                onToggle = { callbacks.onRequireAdvisoryAgeToggled(!access.requireAdvisoryAge) },
                modifier = Modifier.padding(top = 6.dp).limitFocus(focus, focus.requireAge),
            )
        }

        val qualities = playbackQualityOptions(access.maxPlaybackQuality)
        TvProfileChoiceRow(
            title = stringResource(CommonR.string.profiles_edit_quality),
            options = qualities,
            selected = qualities.first { it.value == access.maxPlaybackQuality },
            optionLabel = { it.label.text() },
            onSelected = { callbacks.onMaxPlaybackQualitySelected(it.value) },
            modifier = Modifier.padding(top = 14.dp).limitFocus(focus, focus.quality),
        )

        if (allowances != AllowancesEntry.Hidden) {
            if (allowances != AllowancesEntry.Available) {
                TvPanelHint(stringResource(CommonR.string.profiles_edit_allowancesError), Modifier.padding(top = 14.dp))
            }
            // One row in every state, so it keeps its focus when a retry succeeds.
            TvProfileRow(
                title = stringResource(
                    when (allowances) {
                        AllowancesEntry.Failed -> CommonR.string.profiles_access_retry
                        AllowancesEntry.Retrying -> CommonR.string.profiles_access_retrying
                        else -> CommonR.string.web_profiles_allowedTitles_heading
                    },
                ),
                onClick = if (allowances == AllowancesEntry.Available) callbacks.onOpenAllowances else callbacks.onCheckAllowances,
                modifier = Modifier.padding(top = 14.dp).limitFocus(focus, focus.allowances),
            )
        }

        Box(
            modifier = Modifier
                .padding(vertical = 18.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(Color.White.copy(alpha = 0.10f)),
        )

        TvPanelLabel(stringResource(CommonR.string.profiles_access_libraries))
        TvLibraryModeSwitch(
            restricted = access.libraryRestrictionsEnabled,
            focus = focus,
            onRestrictedChange = callbacks.onLibraryRestrictionsToggled,
        )

        if (!access.libraryRestrictionsEnabled) return@Column
        when (libraries) {
            AssignableLibraries.Loading -> TvPanelHint(stringResource(CommonR.string.newProfile_librariesLoading), Modifier.padding(top = 14.dp))

            is AssignableLibraries.Failed -> Row(
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) { TvPanelHint(libraries.text.text()) }
                // Stays mounted and enabled while retrying, so focus doesn't jump.
                TvHeroActionPill(
                    label = stringResource(if (libraries.retrying) CommonR.string.profiles_access_retrying else CommonR.string.profiles_access_retry),
                    icon = Icons.Filled.Refresh,
                    variant = TvPillVariant.Hollow,
                    heightOverride = 32.dp,
                    horizontalPaddingOverride = 14.dp,
                    labelStyle = MaterialTheme.typography.labelSmall,
                    focusRequester = focus.rows.first(),
                    upFocusRequester = focus.restrict,
                    downFocusRequester = focus.submit,
                    modifier = Modifier.onFocusChanged { state ->
                        if (state.isFocused) {
                            retryHandoff = true
                        } else if (currentLibraries is AssignableLibraries.Failed) {
                            retryHandoff = false
                        }
                    },
                    onClick = { if (!libraries.retrying) callbacks.onRetryLibraries() },
                )
            }

            is AssignableLibraries.Loaded -> {
                val shown = libraries.shownOnTv()
                if (shown.isEmpty()) {
                    TvPanelHint(stringResource(CommonR.string.newProfile_librariesEmpty), Modifier.padding(top = 14.dp))
                } else {
                    Column(
                        modifier = Modifier.padding(top = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        shown.forEachIndexed { index, library ->
                            val allowed = library.id in access.allowedLibraryIds
                            TvLibraryCheckRow(
                                library = library,
                                allowed = allowed,
                                onToggle = { callbacks.onLibraryToggled(library.id, !allowed) },
                                modifier = Modifier
                                    .focusRequester(focus.rows[index])
                                    .focusProperties {
                                        up = if (index == 0) focus.restrict else focus.rows[index - 1]
                                        down = focus.rows.getOrNull(index + 1) ?: focus.submit
                                    },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A limit with its current choice. Selecting it opens the choices over the form. */
@Composable
private fun <T> TvProfileChoiceRow(
    title: String,
    options: List<T>,
    selected: T,
    optionLabel: @Composable (T) -> String,
    onSelected: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    var choosing by remember { mutableStateOf(false) }
    TvProfileRow(title = title, value = optionLabel(selected), onClick = { choosing = true }, modifier = modifier)
    if (choosing) {
        TvOptionDialog(
            title = title,
            options = options.mapIndexed { index, option ->
                TvDialogOption(
                    key = index.toString(),
                    title = optionLabel(option),
                    selected = option == selected,
                    onClick = {
                        choosing = false
                        onSelected(option)
                    },
                )
            },
            onDismiss = { choosing = false },
        )
    }
}

/** A row that leads somewhere, with its current [value] when it has one. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvProfileRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
) {
    val shape = RoundedCornerShape(12.dp)
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.06f),
            contentColor = Color.White,
            focusedContainerColor = Color.White.copy(alpha = 0.14f),
            focusedContentColor = Color.White,
            pressedContainerColor = Color.White.copy(alpha = 0.18f),
            pressedContentColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
        border = ClickableSurfaceDefaults.border(
            border = Border(border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)), shape = shape),
            focusedBorder = Border(border = BorderStroke(2.dp, Color.White.copy(alpha = 0.9f)), shape = shape),
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = title,
                fontSize = 18.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            if (value != null) {
                Text(
                    text = value,
                    fontSize = 18.sp,
                    lineHeight = 22.sp,
                    color = Color.White.copy(alpha = 0.72f),
                    maxLines = 1,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.55f),
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

/** Every library, or only the ones picked below: the allowlist on/off. */
@Composable
private fun TvLibraryModeSwitch(
    restricted: Boolean,
    focus: TvProfileAccessFocus,
    onRestrictedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        listOf(
            false to stringResource(CommonR.string.profiles_access_allLibraries),
            true to stringResource(CommonR.string.profiles_access_chooseLibraries),
        ).forEachIndexed { index, (option, label) ->
            val selected = option == restricted
            TvSegment(
                label = label,
                selected = selected,
                shape = ladderShape(index, 1),
                onClick = { onRestrictedChange(option) },
                modifier = Modifier
                    .weight(1f)
                    .then(if (selected) Modifier.focusRequester(focus.restrict) else Modifier)
                    .focusProperties {
                        up = focus.above(focus.restrict)
                        down = focus.rows.firstOrNull() ?: focus.submit
                    },
            )
        }
    }
}

/** Rounded outer ends, tight inner joins, so the steps read as one scale. */
private fun ladderShape(index: Int, lastIndex: Int): Shape {
    val outer = 14.dp
    val inner = 5.dp
    return RoundedCornerShape(
        topStart = if (index == 0) outer else inner,
        bottomStart = if (index == 0) outer else inner,
        topEnd = if (index == lastIndex) outer else inner,
        bottomEnd = if (index == lastIndex) outer else inner,
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvSegment(
    label: String,
    selected: Boolean,
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = if (selected) Color.White else Color.White.copy(alpha = 0.03f)
    val content = if (selected) Color.Black else Color.White.copy(alpha = 0.62f)
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = container,
            contentColor = content,
            focusedContainerColor = if (selected) Color.White else Color.White.copy(alpha = 0.26f),
            focusedContentColor = if (selected) Color.Black else Color.White,
            pressedContainerColor = Color.White,
            pressedContentColor = Color.Black,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(
                    1.dp,
                    if (selected) Color.Transparent else Color.White.copy(alpha = 0.16f),
                ),
                shape = shape,
            ),
            focusedBorder = Border(
                border = BorderStroke(2.dp, Color.White.copy(alpha = 0.9f)),
                shape = shape,
            ),
        ),
        // A selected step is already white, so focus also lifts it with a glow.
        glow = ClickableSurfaceDefaults.glow(
            focusedGlow = Glow(elevationColor = Color.White.copy(alpha = 0.45f), elevation = 14.dp),
        ),
        modifier = modifier.height(48.dp),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = label,
                fontSize = 18.sp,
                lineHeight = 22.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvLibraryCheckRow(
    library: UserLibrary,
    allowed: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val tint = if (allowed || isFocused) Color.White else Color.White.copy(alpha = 0.62f)
    Surface(
        onClick = onToggle,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = Color.White,
            focusedContainerColor = Color.White.copy(alpha = 0.10f),
            focusedContentColor = Color.White,
            pressedContainerColor = Color.White.copy(alpha = 0.14f),
            pressedContentColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
        border = ClickableSurfaceDefaults.border(
            border = Border(border = BorderStroke(1.dp, Color.Transparent), shape = shape),
            focusedBorder = Border(border = BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)), shape = shape),
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(
                imageVector = TvLibraryTabType.entries.firstOrNull { it.matches(library) }?.icon
                    ?: Icons.Filled.VideoLibrary,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = library.name,
                fontSize = 20.sp,
                lineHeight = 25.sp,
                fontWeight = FontWeight.Medium,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (allowed) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                contentDescription = stringResource(if (allowed) CommonR.string.profiles_access_allowed else CommonR.string.profiles_access_notAllowed),
                tint = if (allowed) Color.White else Color.White.copy(alpha = 0.35f),
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

@Composable
private fun TvPanelLabel(text: String) {
    Text(
        text = text,
        fontSize = 18.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Medium,
        color = Color.White.copy(alpha = 0.88f),
        modifier = Modifier.padding(bottom = 12.dp),
    )
}

@Composable
private fun TvPanelHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontSize = 16.sp,
        lineHeight = 20.sp,
        color = Color.White.copy(alpha = 0.55f),
        modifier = modifier,
    )
}
