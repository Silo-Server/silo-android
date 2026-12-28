package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SubdirectoryArrowRight
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import org.siloserver.silo.android.ui.components.LabelValueLine
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.theme.SettingsDimens
import org.siloserver.silo.android.ui.theme.SettingsTextStyles
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.android.ui.theme.SiloDestructive
import org.siloserver.silo.android.ui.theme.SiloOnSurface
import org.siloserver.silo.android.ui.theme.SiloSwitchOn
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.ui.settings.TheatreGlassColors

internal val SettingsGroupShape = RoundedCornerShape(22.dp)
private val IconDiameter = 38.dp

private const val IndicatorAlpha = 0.55f

/**
 * Draws the grouped-list hairline along this element's top edge, inset from
 * the leading edge to where the row's label starts (past the icon tile on an
 * overview row) and from the trailing edge by the row padding.
 */
private fun Modifier.settingsRowDivider(
    show: Boolean,
    color: Color = TheatreGlassColors.Divider,
    startInset: Dp = SettingsDimens.dividerStartInset,
): Modifier =
    if (!show) {
        this
    } else {
        drawBehind {
            val start = startInset.toPx()
            val end = SettingsDimens.dividerEndInset.toPx()
            drawRect(
                color = color,
                topLeft = Offset(if (layoutDirection == LayoutDirection.Rtl) end else start, 0f),
                size = Size(size.width - start - end, SettingsDimens.separatorThickness.toPx()),
            )
        }
    }

/**
 * A settings group: a title-case header above the grouped rows and an
 * optional footer below them, as in the Apple apps' inset-grouped lists.
 */
@Composable
fun SettingsSection(
    title: String?,
    modifier: Modifier = Modifier,
    footer: String? = null,
    footerColor: Color = TheatreGlassColors.SecondaryText,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (!title.isNullOrBlank()) {
            SettingsSectionHeader(title)
        }
        SettingsSectionCard(content = content)
        if (!footer.isNullOrBlank()) {
            SettingsSectionFooter(footer, color = footerColor)
        }
    }
}

/**
 * Single-layer Theatre Glass group surface: `rgba(255,255,255,0.045)` fill,
 * subtle `1.dp` border (`0.068f`), and a crisp `1.dp` top specular hairline
 * (`0.09f`) with zero nested double-boxing.
 */
@Composable
fun SettingsSectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(SettingsGroupShape)
            .background(TheatreGlassColors.Glass)
            .border(BorderStroke(1.dp, TheatreGlassColors.GlassBorder), SettingsGroupShape)
            .drawWithContent {
                drawContent()
                drawRect(
                    color = TheatreGlassColors.TopSpecular,
                    topLeft = Offset(0f, 0f),
                    size = Size(size.width, 1.dp.toPx()),
                )
            },
        content = content,
    )
}

/** Keep the localized casing and expose section boundaries to screen readers. */
@Composable
fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = SettingsTextStyles.sectionHeader,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
        modifier = Modifier
            .semantics { heading() }
            .padding(horizontal = SettingsDimens.headerStartInset)
            .padding(bottom = SettingsDimens.headerBottomGap),
    )
}

/** Section footer: the explanation that would otherwise ride on each row. */
@Composable
fun SettingsSectionFooter(text: String, color: Color = TheatreGlassColors.SecondaryText) {
    Text(
        text = text,
        style = SettingsTextStyles.rowDescription,
        color = color,
        modifier = Modifier.padding(
            start = SettingsDimens.headerStartInset,
            end = SettingsDimens.headerStartInset,
            top = SettingsDimens.footerTopGap,
        ),
    )
}

/** Translucent tinted icon tile behind an overview/rail row's glyph. */
@Composable
internal fun SettingsIconTile(
    icon: ImageVector,
    tint: Color = TheatreGlassColors.PrimaryText,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(IconDiameter)
            .clip(CircleShape)
            .background(tint.copy(alpha = if (enabled) 0.14f else 0.06f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) tint else tint.copy(alpha = SettingsDimens.disabledAlpha),
            modifier = Modifier.size(21.dp),
        )
    }
}

/** Quiet "Custom" indicator pill on playback rows holding a device override. */
@Composable
fun SettingsCustomBadge(modifier: Modifier = Modifier) {
    Text(
        text = stringResource(CommonR.string.settings_playback_customBadge),
        style = SettingsTextStyles.badge,
        color = TheatreGlassColors.SecondaryText,
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(TheatreGlassColors.CustomBadgeBackground)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

/** Disclosure chevron. */
@Composable
fun SettingsRowChevron(enabled: Boolean = true) {
    Icon(
        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = IndicatorAlpha * if (enabled) 1f else SettingsDimens.disabledAlpha),
        modifier = Modifier.size(SettingsDimens.chevronSize),
    )
}

/**
 * The one settings row.
 *
 * Every other row type in this package is this one with a different trailing
 * slot: an optional icon tile, the label, the current [value] trailing on the
 * label's line, then the control. A hairline sits above every row but the
 * group's first.
 *
 * @param description A second line under the label. The Apple lists put this
 *   in the group footer instead; it remains for rows whose explanation is
 *   per-item (a diagnostics report's date and size).
 * @param showDivider Draws the hairline above the row. The group hides it on
 *   whichever row is first, so only a row that must never have one sets it
 *   false.
 */
@Composable
fun SettingsRow(
    label: String,
    modifier: Modifier = Modifier,
    description: String? = null,
    value: String? = null,
    icon: ImageVector? = null,
    labelColor: Color = MaterialTheme.colorScheme.onSurface,
    enabled: Boolean = true,
    overridden: Boolean = false,
    onClick: (() -> Unit)? = null,
    showDivider: Boolean = true,
    iconTint: Color = SiloAccent.Blue,
    nested: Boolean = false,
    textAction: Boolean = false,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val secondary = TheatreGlassColors.SecondaryText
    val contentAlpha = if (enabled) 1f else SettingsDimens.disabledAlpha
    val largeText = LocalDensity.current.fontScale > 1.3f
    val stackAction = largeText && textAction
    val showIcon = icon != null && !largeText
    val dividerStart = if (showIcon) {
        SettingsDimens.rowHorizontalPadding + IconDiameter + SettingsDimens.iconTileGap
    } else {
        SettingsDimens.dividerStartInset
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (icon != null) 64.dp else SettingsDimens.rowMinHeight)
            .settingsRowDivider(showDivider, TheatreGlassColors.Divider, dividerStart)
            .then(
                if (onClick != null) {
                    Modifier.clickable(enabled = enabled, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(
                horizontal = SettingsDimens.rowHorizontalPadding,
                vertical = SettingsDimens.rowVerticalPadding,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (nested && !largeText) {
            Icon(
                Icons.Filled.SubdirectoryArrowRight, contentDescription = null,
                tint = TheatreGlassColors.SecondaryText,
                modifier = Modifier.size(18.dp).scale(
                    scaleX = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f,
                    scaleY = 1f,
                ),
            )
            Spacer(Modifier.width(8.dp))
        }
        if (showIcon && icon != null) {
            SettingsIconTile(icon, iconTint, enabled)
            Spacer(modifier = Modifier.width(SettingsDimens.iconTileGap))
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(SettingsDimens.rowLabelGap),
        ) {
            val labelText: @Composable () -> Unit = {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = label,
                        style = SettingsTextStyles.rowLabel,
                        fontWeight = FontWeight.Medium,
                        color = labelColor.copy(alpha = labelColor.alpha * contentAlpha),
                    )
                    if (overridden) SettingsCustomBadge()
                }
            }
            // Give larger type the full line for both the label and its value.
            if (value != null && !largeText) {
                LabelValueLine(
                    label = labelText,
                    value = { SettingsRowValue(value = value, enabled = enabled) },
                    gap = SettingsDimens.rowLabelValueGap,
                    valueMaxWidth = SettingsDimens.rowValueMaxWidth,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                labelText()
                if (value != null) {
                    SettingsRowValue(value = value, enabled = enabled, stacked = true)
                }
            }
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = SettingsTextStyles.rowDescription,
                    color = secondary.copy(alpha = secondary.alpha * contentAlpha),
                )
            }
            if (stackAction) Row(content = trailing)
        }
        if (!stackAction) trailing()
    }
}

/** A row that navigates somewhere, optionally showing the current value. */
@Composable
fun SettingsNavigationRow(
    label: String,
    modifier: Modifier = Modifier,
    description: String? = null,
    value: String? = null,
    icon: ImageVector? = null,
    onClick: (() -> Unit)? = null,
    showChevron: Boolean = onClick != null,
    enabled: Boolean = true,
    labelColor: Color = MaterialTheme.colorScheme.onSurface,
    iconTint: Color = SiloAccent.Blue,
    showDivider: Boolean = true,
) {
    SettingsRow(
        label = label,
        modifier = modifier,
        description = description,
        value = value,
        icon = icon,
        iconTint = iconTint,
        labelColor = labelColor,
        enabled = enabled,
        showDivider = showDivider,
        onClick = onClick,
    ) {
        if (showChevron) {
            Spacer(modifier = Modifier.width(SettingsDimens.rowTrailingGap))
            SettingsRowChevron(enabled = enabled)
        }
    }
}

/**
 * Destructive row: the label in [SiloDestructive] and no chevron, like the
 * Apple apps' "Reset Playback Overrides".
 */
@Composable
fun SettingsDestructiveRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    value: String? = null,
    enabled: Boolean = true,
) {
    SettingsNavigationRow(
        label = label,
        modifier = modifier,
        description = description,
        value = value,
        onClick = onClick,
        showChevron = false,
        enabled = enabled,
        labelColor = SiloDestructive,
    )
}

/**
 * A full-width centred button row, the Apple apps' "Sign Out" group.
 */
@Composable
fun SettingsButtonRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    labelColor: Color = SiloDestructive,
    enabled: Boolean = true,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SettingsDimens.rowMinHeight)
            .settingsRowDivider(show = false, color = TheatreGlassColors.Divider)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = SettingsDimens.rowHorizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = labelColor.copy(alpha = if (enabled) 1f else SettingsDimens.disabledAlpha),
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SettingsRowValue(value: String, enabled: Boolean, stacked: Boolean = false) {
    val secondary = TheatreGlassColors.SecondaryText
    Text(
        text = value,
        style = SettingsTextStyles.rowValue,
        color = if (enabled) secondary else secondary.copy(alpha = secondary.alpha * SettingsDimens.disabledAlpha),
        textAlign = if (stacked) TextAlign.Start else TextAlign.End,
    )
}

/**
 * Settings row with a switch. The whole row toggles, not just the thumb.
 */
@Composable
fun SettingsSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    overridden: Boolean = false,
    showDivider: Boolean = true,
    nested: Boolean = false,
) {
    SettingsRow(
        label = label,
        nested = nested,
        labelColor = MaterialTheme.colorScheme.onSurface,
        description = description,
        icon = icon,
        enabled = enabled,
        overridden = overridden,
        showDivider = showDivider,
        modifier = modifier.toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        ),
    ) {
        Spacer(modifier = Modifier.width(SettingsDimens.rowTrailingGap))
        Switch(
            checked = checked,
            // The row owns the gesture; the switch is the indicator.
            onCheckedChange = null,
            enabled = enabled,
            // An empty thumb slot keeps the thumb full size in both states,
            // the way Apple's switch thumb never shrinks.
            thumbContent = {},
            colors = settingsSwitchColors(),
        )
    }
}

/** Theatre Glass switch: `#30D158` green track while on, translucent dark track off, white thumb. */
@Composable
internal fun settingsSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = Color.White,
    checkedTrackColor = SiloSwitchOn,
    checkedBorderColor = Color.Transparent,
    uncheckedThumbColor = Color.White,
    uncheckedTrackColor = TheatreGlassColors.SwitchOff,
    uncheckedBorderColor = Color.White.copy(alpha = 0.54f),
    disabledCheckedThumbColor = Color.White.copy(alpha = SettingsDimens.disabledAlpha),
    disabledCheckedTrackColor = SiloSwitchOn.copy(alpha = SettingsDimens.disabledAlpha),
    disabledCheckedBorderColor = Color.Transparent,
    disabledUncheckedThumbColor = Color.White.copy(alpha = SettingsDimens.disabledAlpha),
    disabledUncheckedTrackColor = TheatreGlassColors.SwitchOff.copy(alpha = SettingsDimens.disabledAlpha),
    disabledUncheckedBorderColor = Color.Transparent,
)

/**
 * One option in a mutually exclusive set, marked with a trailing checkmark
 * the way Apple's selection lists are. Like the switch row, the whole row is
 * the target.
 */
@Composable
fun SettingsChoiceRow(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    enabled: Boolean = true,
) {
    SettingsRow(
        label = label,
        description = description,
        enabled = enabled,
        modifier = modifier.selectable(
            selected = selected,
            enabled = enabled,
            role = Role.RadioButton,
            onClick = onSelect,
        ),
    ) {
        Spacer(modifier = Modifier.width(SettingsDimens.rowTrailingGap))
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (selected) 1f else 0f),
            modifier = Modifier.size(SettingsDimens.chevronSize),
        )
    }
}

/**
 * A row that opens a menu of options: the current value and Apple's up/down
 * menu indicator trailing, and a popup at the trailing edge that checks the
 * current choice.
 */
@Composable
fun SettingsDropdownRow(
    label: String,
    value: String,
    options: List<String>,
    onOptionSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    /**
     * The option the menu checks. Defaults to [value]; differs when the row
     * shows the value in effect but the choice is another option, such as
     * "Use profile setting".
     */
    selectedOption: String = value,
) {
    SettingsIndexedDropdownRow(
        label = label,
        value = value,
        options = options,
        selectedIndex = options.indexOf(selectedOption),
        onIndexSelected = { onOptionSelected(options[it]) },
        modifier = modifier,
        description = description,
        icon = icon,
        enabled = enabled,
    )
}

/**
 * [SettingsDropdownRow] that reports the picked option by its position in
 * [options] and checks [selectedIndex] (none when out of range). Callers map
 * the position back to their value, so translated labels never have to be
 * compared to find one.
 */
@Composable
fun SettingsIndexedDropdownRow(
    label: String,
    value: String,
    options: List<String>,
    selectedIndex: Int,
    onIndexSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    overridden: Boolean = false,
    showDivider: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        SettingsRow(
            label = label,
            description = description,
            value = value,
            icon = icon,
            enabled = enabled,
            overridden = overridden,
            showDivider = showDivider,
            onClick = { expanded = true },
        ) {
            Spacer(modifier = Modifier.width(SettingsDimens.rowTrailingGap))
            Icon(
                imageVector = Icons.Filled.UnfoldMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface.copy(
                    alpha = IndicatorAlpha * if (enabled) 1f else SettingsDimens.disabledAlpha,
                ),
                modifier = Modifier.size(SettingsDimens.menuIndicatorSize),
            )
        }

        // Anchored at the row's trailing edge, beside the value it changes.
        Box(modifier = Modifier.align(Alignment.BottomEnd)) {
            SiloDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                options.forEachIndexed { index, option ->
                    SiloMenuItem(
                        label = option,
                        checked = index == selectedIndex,
                        onClick = {
                            onIndexSelected(index)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

/**
 * A prose block inside a group, for the notices that are explanation rather
 * than setting. Carries a row's hairline.
 */
@Composable
fun SettingsProse(
    body: String,
    modifier: Modifier = Modifier,
    title: String? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .settingsRowDivider(show = true, color = TheatreGlassColors.Divider)
            .padding(
                horizontal = SettingsDimens.proseHorizontalPadding,
                vertical = SettingsDimens.proseVerticalPadding,
            ),
        verticalArrangement = Arrangement.spacedBy(SettingsDimens.rowLabelGap),
    ) {
        if (title != null) {
            Text(
                text = title,
                style = SettingsTextStyles.rowLabel,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Text(
            text = body,
            style = SettingsTextStyles.rowDescription,
            color = TheatreGlassColors.SecondaryText,
        )
    }
}

/**
 * The overview's search capsule (Apple `SettingsSearchField`): a magnifier, a
 * "Search" placeholder, and a clear button once there is text.
 */
@Composable
fun SettingsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = stringResource(CommonR.string.settings_search_placeholder),
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(CircleShape)
            .background(TheatreGlassColors.Glass)
            .border(BorderStroke(1.dp, TheatreGlassColors.GlassBorder), CircleShape)
            .padding(start = SettingsDimens.rowHorizontalPadding, end = if (query.isEmpty()) 16.dp else 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.Search,
            contentDescription = null,
            tint = TheatreGlassColors.SecondaryText,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyLarge,
                    color = TheatreGlassColors.SecondaryText,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Search,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQueryChange("") }) {
                Icon(
                    imageVector = Icons.Filled.Cancel,
                    contentDescription = stringResource(CommonR.string.settings_search_clear),
                    tint = TheatreGlassColors.SecondaryText,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

/**
 * Theatre Glass inline segmented pill selector for 2–5 short choices.
 * Renders the label (+ optional quiet `Custom` badge) above a single-layer
 * translucent pill track so options are 1-tap reachable without a popup menu.
 */
@Composable
fun SettingsSegmentedRow(
    label: String,
    options: List<String>,
    selectedIndex: Int,
    onIndexSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    enabled: Boolean = true,
    overridden: Boolean = false,
    showDivider: Boolean = true,
) {
    val contentAlpha = if (enabled) 1f else SettingsDimens.disabledAlpha
    Column(
        modifier = modifier
            .fillMaxWidth()
            .settingsRowDivider(showDivider)
            .padding(
                horizontal = SettingsDimens.rowHorizontalPadding,
                vertical = SettingsDimens.rowVerticalPadding,
            ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(SettingsDimens.rowLabelGap)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = label,
                    style = SettingsTextStyles.rowLabel,
                    color = SiloOnSurface.copy(alpha = contentAlpha),
                )
                if (overridden) SettingsCustomBadge()
            }
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = SettingsTextStyles.rowDescription,
                    color = TheatreGlassColors.SecondaryText.copy(alpha = TheatreGlassColors.SecondaryText.alpha * contentAlpha),
                )
            }
        }
        SettingsChoices(options, selectedIndex, enabled, onIndexSelected)
    }
}

/** Use full-width rows if the longest translated choice cannot fit its equal share. */
@Composable
internal fun SettingsChoices(
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    onIndexSelected: (Int) -> Unit,
) {
    if (options.isEmpty()) return
    val style = SettingsTextStyles.rowDescription.copy(fontWeight = FontWeight.SemiBold)
    val measurer = rememberTextMeasurer()
    val shape = RoundedCornerShape(10.dp)
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .selectableGroup()
            .background(TheatreGlassColors.PillTrack, shape)
            .border(1.dp, TheatreGlassColors.GlassBorder, shape)
            .padding(3.dp),
    ) {
        val gap = 3.dp
        val horizontalPadding = 8.dp
        val available = (maxWidth - gap * (options.size - 1)) / options.size - horizontalPadding * 2
        val density = LocalDensity.current
        val stacked = available < 32.dp || options.any { text ->
            measurer.measure(text, style, softWrap = false).size.width > with(density) { available.roundToPx() }
        }
        @Composable
        fun choice(index: Int, modifier: Modifier) {
            val selected = index == selectedIndex
            val pill = RoundedCornerShape(8.dp)
            Row(
                modifier.clip(pill)
                    .background(if (selected) TheatreGlassColors.PillSelected else Color.Transparent)
                    .selectable(selected = selected, enabled = enabled, role = Role.RadioButton) { onIndexSelected(index) }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = horizontalPadding, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                val color = if (selected) TheatreGlassColors.PrimaryText else TheatreGlassColors.SecondaryText
                Text(
                    text = options[index],
                    style = style,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (enabled) color else color.copy(alpha = color.alpha * SettingsDimens.disabledAlpha),
                    textAlign = if (stacked) TextAlign.Start else TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                if (stacked && selected) {
                    Icon(Icons.Filled.Check, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
                }
            }
        }
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                options.indices.forEach { choice(it, Modifier.fillMaxWidth()) }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                options.indices.forEach { choice(it, Modifier.weight(1f)) }
            }
        }
    }
}

/**
 * Inline color swatch row for subtitle text, background, and outline colors.
 */
@Composable
fun SettingsColorSwatchRow(
    label: String,
    palette: List<Pair<String, Int>>,
    selectedHex: String,
    onHexSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    showDivider: Boolean = true,
) {
    val contentAlpha = if (enabled) 1f else SettingsDimens.disabledAlpha
    val activeLabel = palette.firstOrNull { it.first.equals("#" + selectedHex.removePrefix("#"), ignoreCase = true) }
        ?.let { stringResource(it.second) }
        ?: selectedHex
    Column(
        modifier = modifier
            .fillMaxWidth()
            .settingsRowDivider(showDivider)
            .padding(
                horizontal = SettingsDimens.rowHorizontalPadding,
                vertical = SettingsDimens.rowVerticalPadding,
            ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = label,
                style = SettingsTextStyles.rowLabel,
                color = SiloOnSurface.copy(alpha = contentAlpha),
            )
            Text(
                text = activeLabel,
                style = SettingsTextStyles.rowValue,
                color = TheatreGlassColors.SecondaryText.copy(alpha = TheatreGlassColors.SecondaryText.alpha * contentAlpha),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            palette.forEach { (hex, nameRes) ->
                val selected = hex.equals("#" + selectedHex.removePrefix("#"), ignoreCase = true)
                val swatchColor = remember(hex) { runCatching { Color(hex.toColorInt()) }.getOrDefault(Color.White) }
                val swatchName = stringResource(nameRes)
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .semantics { contentDescription = swatchName }
                        .selectable(
                            selected = selected,
                            enabled = enabled,
                            role = Role.RadioButton,
                            onClick = { onHexSelected(hex) },
                        )
                        .padding(6.dp)
                        .clip(CircleShape)
                        .border(if (selected) 2.dp else 1.dp, Color.White.copy(alpha = if (selected) 1f else 0.55f), CircleShape)
                        .padding(if (selected) 4.dp else 1.dp)
                        .background(swatchColor.copy(alpha = contentAlpha), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        Icon(Icons.Filled.Check, contentDescription = null, tint = Color.Black,
                            modifier = Modifier.size(18.dp).background(Color.White, CircleShape).padding(2.dp))
                    }
                }
            }
        }
    }
}

/**
 * Lossless inline brightness stepper row (`-` / bar + `%` / `+`) for SDR, HDR,
 * and Dolby Vision subtitle luminance (10%–100%).
 */
@Composable
fun SettingsBrightnessStepperRow(
    label: String,
    percent: Int,
    minPercent: Int = 10,
    maxPercent: Int = 100,
    step: Int = 10,
    enabled: Boolean = true,
    onPercentChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
    showDivider: Boolean = true,
) {
    StepperRow(
        label = label,
        valueText = stringResource(CommonR.string.settings_subtitles_percent, percent),
        enabled = enabled,
        canDecrease = percent > minPercent,
        canIncrease = percent < maxPercent,
        onDecrease = { onPercentChanged(((percent - 1) / step * step).coerceIn(minPercent, maxPercent)) },
        onIncrease = { onPercentChanged(((percent / step + 1) * step).coerceIn(minPercent, maxPercent)) },
        modifier = modifier,
        showDivider = showDivider,
    )
}

/** A number the viewer steps through [range]. */
@Composable
fun SettingsStepperRow(
    label: String,
    value: Int,
    range: IntRange,
    step: Int,
    valueText: String,
    onValueChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    decreaseDescription: String = stringResource(CommonR.string.player_menu_decrease, label),
    increaseDescription: String = stringResource(CommonR.string.player_menu_increase, label),
) {
    StepperRow(
        label = label,
        valueText = valueText,
        enabled = true,
        canDecrease = value > range.first,
        canIncrease = value < range.last,
        onDecrease = { onValueChange((value - step).coerceIn(range)) },
        onIncrease = { onValueChange((value + step).coerceIn(range)) },
        modifier = modifier,
        showDivider = false,
        decreaseDescription = decreaseDescription,
        increaseDescription = increaseDescription,
    )
}

@Composable
private fun StepperRow(
    label: String,
    valueText: String,
    enabled: Boolean,
    canDecrease: Boolean,
    canIncrease: Boolean,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit,
    modifier: Modifier,
    showDivider: Boolean,
    decreaseDescription: String = stringResource(CommonR.string.player_menu_decrease, label),
    increaseDescription: String = stringResource(CommonR.string.player_menu_increase, label),
) {
    val contentAlpha = if (enabled) 1f else SettingsDimens.disabledAlpha
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SettingsDimens.rowMinHeight)
            .settingsRowDivider(showDivider)
            .padding(
                horizontal = SettingsDimens.rowHorizontalPadding,
                vertical = SettingsDimens.rowVerticalPadding,
            ),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label,
            style = SettingsTextStyles.rowLabel,
            color = SiloOnSurface.copy(alpha = contentAlpha),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StepperIconButton(
                description = decreaseDescription,
                icon = Icons.Filled.Remove,
                enabled = enabled && canDecrease,
                onClick = onDecrease,
            )
            Text(
                text = valueText,
                style = SettingsTextStyles.rowValue,
                color = TheatreGlassColors.PrimaryText.copy(alpha = contentAlpha),
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(min = 44.dp),
            )
            StepperIconButton(
                description = increaseDescription,
                icon = Icons.Filled.Add,
                enabled = enabled && canIncrease,
                onClick = onIncrease,
            )
        }
    }
}

@Composable
private fun StepperIconButton(
    description: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(TheatreGlassColors.PillTrack)
            .border(BorderStroke(0.5.dp, TheatreGlassColors.GlassBorder), CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = TheatreGlassColors.PrimaryText.copy(alpha = if (enabled) 0.9f else 0.3f),
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * Concise inline status banner shown inside Diagnostics only when degraded
 * (offline, disabled, storage unavailable, or ineligible).
 */
@Composable
fun SettingsStatusBanner(
    title: String,
    detail: String?,
    modifier: Modifier = Modifier,
    accent: Color = TheatreGlassColors.Warning,
) {
    val shape = RoundedCornerShape(SettingsDimens.groupRadius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(accent.copy(alpha = 0.12f))
            .border(BorderStroke(1.dp, accent.copy(alpha = 0.28f)), shape)
            .padding(horizontal = SettingsDimens.rowHorizontalPadding, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = title,
            style = SettingsTextStyles.rowLabel,
            color = TheatreGlassColors.PrimaryText,
        )
        if (!detail.isNullOrBlank()) {
            Text(
                text = detail,
                style = SettingsTextStyles.rowDescription,
                color = TheatreGlassColors.SecondaryText,
            )
        }
    }
}
