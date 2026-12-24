package org.siloserver.silo.android.ui.components

import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.theme.MenuDimens
import org.siloserver.silo.android.ui.theme.SettingsTextStyles
import org.siloserver.silo.android.ui.theme.SiloAccent
import androidx.compose.ui.text.font.FontWeight
import org.siloserver.silo.android.ui.theme.SiloForeground

internal object SiloMenuColors {
    val Icon = SiloForeground.copy(alpha = 0.82f)
    val Detail = SiloForeground.copy(alpha = 0.72f)
    val Separator = Color.White.copy(alpha = 0.1f)
}

/** The app's dropdown menu: a [SiloMenuPopup] over the control that shares its parent layout. [onClosed] is as there. */
@Composable
fun SiloDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    onClosed: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val press = if (expanded) rememberMenuPress() else null
    SiloMenuPopup(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.widthIn(min = MenuDimens.minWidth),
        press = press,
        scrollState = scrollState,
        onClosed = onClosed,
        content = content,
    )
}

/**
 * Drop-in replacement for [DropdownMenuItem] with the Silo row: 48dp, the
 * menu label type, muted leading icon, and red when [destructive].
 */
@Composable
fun SiloDropdownMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val labelColor = if (destructive) SiloAccent.Red else SiloForeground
    DropdownMenuItem(
        // No color in the style: the label takes the row's content color, so a
        // disabled row dims with disabledTextColor.
        text = { ProvideTextStyle(SettingsTextStyles.menuLabel) { text() } },
        onClick = onClick,
        modifier = modifier.heightIn(min = MenuDimens.rowMinHeight),
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        enabled = enabled,
        colors = MenuDefaults.itemColors(
            textColor = labelColor,
            leadingIconColor = if (destructive) SiloAccent.Red else SiloMenuColors.Icon,
            trailingIconColor = SiloMenuColors.Detail,
            disabledTextColor = labelColor.copy(alpha = 0.38f),
            disabledLeadingIconColor = SiloMenuColors.Icon.copy(alpha = 0.38f),
            disabledTrailingIconColor = SiloMenuColors.Detail.copy(alpha = 0.38f),
        ),
        contentPadding = PaddingValues(horizontal = MenuDimens.rowHorizontalPadding),
    )
}

/**
 * One row of a [SiloDropdownMenu], laid out as in an iOS menu: a tick, a plain
 * [icon], then the label over an optional [detail] line.
 *
 * @param checked Whether the row is ticked. Null in menus whose rows are
 *   actions rather than choices, which then have no column for ticks.
 * @param showDivider Draws a hairline above this row, to separate groups.
 * @param alignWithChoices Keeps the tick's column, for an action below rows that have ticks.
 * @param iconWidth Room for the icon. Raise it to line the labels up under a header's title.
 */
@Composable
fun SiloMenuItem(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    detail: String? = null,
    checked: Boolean? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
    navigates: Boolean = false,
    showDivider: Boolean = false,
    alignWithChoices: Boolean = checked != null,
    iconWidth: Dp = 24.dp,
) {
    if (showDivider) SiloMenuDivider()
    val color = if (destructive) SiloAccent.Red else SiloForeground
    val role = if (checked == null) Role.Button else Role.RadioButton
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = role, onClick = onClick)
            .semantics { if (checked != null) selected = checked }
            .heightIn(min = MenuDimens.rowMinHeight)
            .alpha(if (enabled) 1f else 0.38f)
            .padding(start = if (alignWithChoices) 14.dp else MenuDimens.rowHorizontalPadding, end = MenuDimens.rowHorizontalPadding)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (alignWithChoices) {
            Box(Modifier.width(30.dp), contentAlignment = Alignment.CenterStart) {
                if (checked == true) Icon(Icons.Rounded.Check, contentDescription = null, Modifier.size(20.dp), tint = color)
            }
        }
        if (icon != null) {
            Box(Modifier.width(iconWidth), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, Modifier.size(24.dp), tint = color)
            }
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(label, style = SettingsTextStyles.menuLabel, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    color = SiloMenuColors.Detail,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (navigates) {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = SiloMenuColors.Detail,
            )
        }
    }
}

/** Hairline between groups of menu rows. */
@Composable
fun SiloMenuDivider() {
    Box(
        modifier = Modifier
            .padding(horizontal = MenuDimens.rowHorizontalPadding, vertical = 4.dp)
            .fillMaxWidth()
            .height(0.75.dp)
            .background(SiloMenuColors.Separator),
    )
}

/**
 * Who and where, above a menu's actions: an avatar or mark, a name, and a
 * detail line such as the server it belongs to. With [onClick] it is a button
 * that changes who that is, marked by up and down chevrons.
 */
@Composable
fun SiloMenuHeader(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = MenuDimens.rowHorizontalPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = SettingsTextStyles.menuLabel,
                fontWeight = FontWeight.SemiBold,
                color = SiloForeground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    color = SiloMenuColors.Detail,
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onClick != null) {
            Icon(Icons.Rounded.UnfoldMore, contentDescription = null, Modifier.size(20.dp), tint = SiloMenuColors.Detail)
        }
    }
}
