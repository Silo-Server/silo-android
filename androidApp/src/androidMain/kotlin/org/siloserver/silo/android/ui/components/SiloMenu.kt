package org.siloserver.silo.android.ui.components

import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.DropdownMenu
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
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import org.siloserver.silo.android.ui.theme.MenuDimens
import org.siloserver.silo.android.ui.theme.SettingsTextStyles
import org.siloserver.silo.android.ui.theme.SiloAccent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.text.font.FontWeight
import org.siloserver.silo.android.ui.theme.SiloForeground

internal object SiloMenuColors {
    val Icon = SiloForeground.copy(alpha = 0.82f)
    val Detail = SiloForeground.copy(alpha = 0.72f)
    val Separator = Color.White.copy(alpha = 0.1f)
    val Selected = SiloAccent.Blue.copy(alpha = 0.12f)
}

@Composable
internal fun MenuActionIcon(icon: ImageVector, tint: Color) {
    Box(
        Modifier.size(34.dp).background(tint.copy(alpha = 0.12f), RoundedCornerShape(11.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = tint)
    }
}

/**
 * A [DropdownMenu] wearing the Silo menu surface. Takes the same parameters as
 * the Material menu it wraps, so any stock menu can switch to it by name.
 */
@Composable
fun SiloDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    scrollState: ScrollState = rememberScrollState(),
    properties: PopupProperties = PopupProperties(focusable = true),
    content: @Composable ColumnScope.() -> Unit,
) {
    val press = if (expanded) rememberMenuPress() else null
    if (press != null && offset == DpOffset.Zero) {
        TouchActionMenu(
            press = press,
            onDismissRequest = onDismissRequest,
            modifier = modifier.widthIn(min = MenuDimens.minWidth),
            scrollState = scrollState,
            properties = properties,
            content = content,
        )
        return
    }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.widthIn(min = MenuDimens.minWidth),
        offset = offset,
        scrollState = scrollState,
        properties = properties,
        shape = RoundedCornerShape(MenuDimens.cornerRadius),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 0.dp,
        shadowElevation = 12.dp,
        border = BorderStroke(MenuDimens.borderThickness, MaterialTheme.colorScheme.outlineVariant),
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
 * One row of a [SiloDropdownMenu]: an optional leading [icon], the label, an
 * optional [detail] line, and a check when [checked].
 *
 * @param showDivider Draws a hairline above this row, to separate groups.
 */
@Composable
fun SiloMenuItem(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    detail: String? = null,
    checked: Boolean = false,
    destructive: Boolean = false,
    labelColor: Color = if (destructive) SiloAccent.Red else SiloForeground,
    showDivider: Boolean = false,
    iconTint: Color = if (destructive) SiloAccent.Red else SiloAccent.Blue,
) {
    if (showDivider) SiloMenuDivider()
    SiloDropdownMenuItem(
        text = {
            Column {
                Text(
                    text = label,
                    color = labelColor,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!detail.isNullOrBlank()) {
                    Text(
                        text = detail,
                        color = SiloMenuColors.Detail,
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .then(if (checked) Modifier.background(SiloMenuColors.Selected) else Modifier),
        leadingIcon = icon?.let { vector ->
            { MenuActionIcon(vector, iconTint) }
        },
        trailingIcon = if (checked) {
            { Icon(Icons.Rounded.Check, contentDescription = stringResource(CommonR.string.menu_item_selected), tint = SiloAccent.Blue, modifier = Modifier.size(20.dp)) }
        } else {
            null
        },
        destructive = destructive,
    )
}

/** Hairline between groups of menu rows. */
@Composable
fun SiloMenuDivider() {
    Box(
        modifier = Modifier
            .padding(horizontal = MenuDimens.rowHorizontalPadding, vertical = 4.dp)
            .fillMaxWidth()
            .height(1.dp)
            .background(SiloMenuColors.Separator),
    )
}

/**
 * Who and where, above a menu's actions: an avatar or mark, a name, and a
 * detail line such as the server it belongs to.
 */
@Composable
fun SiloMenuHeader(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = MenuDimens.rowHorizontalPadding, end = MenuDimens.rowHorizontalPadding, top = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Box(Modifier.size(12.dp))
        }
        Column(modifier = Modifier.weight(1f, fill = false)) {
            Text(
                text = title,
                style = SettingsTextStyles.menuLabel.copy(fontSize = 15.sp),
                color = SiloForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    color = SiloMenuColors.Detail,
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
