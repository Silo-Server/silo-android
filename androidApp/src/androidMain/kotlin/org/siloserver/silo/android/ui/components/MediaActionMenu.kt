package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

@Composable
internal fun MediaActionMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    SiloDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = Modifier.widthIn(min = 244.dp, max = 320.dp),
        content = content,
    )
}

@Composable
internal fun MediaActionRow(
    text: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    navigates: Boolean = false,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    SiloMenuItem(
        label = text,
        icon = icon,
        modifier = modifier,
        enabled = enabled,
        destructive = destructive,
        navigates = navigates,
        onClick = onClick,
    )
}
