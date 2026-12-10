package org.siloserver.silo.android.ui.screens.browse

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.common.plus.CatalogSelection

/** The round tick over a card's artwork while picking. */
@Composable
internal fun SelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .padding(6.dp)
            .size(24.dp)
            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.45f), CircleShape)
            .border(2.dp, Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
        }
    }
}

/** The bar of actions shown while picking, with Back to leave. */
@Composable
internal fun CatalogSelectionBar(
    selection: CatalogSelection,
    loaded: () -> List<BrowseItem>,
    modifier: Modifier = Modifier,
) {
    BackHandler(enabled = selection.active) { selection.end() }
    if (!selection.active) return
    val coordinator: MediaActionsCoordinator = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val count = selection.picked.size
    val canAct = count > 0 && !selection.busy

    fun mark(watched: Boolean) {
        scope.launch {
            val msg = selection.mark(coordinator, watched) ?: return@launch
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    Surface(
        modifier = modifier.padding(horizontal = 12.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = when (count) {
                    0 -> "Pick titles"
                    1 -> "1 selected"
                    else -> "$count selected"
                },
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(end = 6.dp),
            )
            val items = loaded()
            TextButton(onClick = { selection.toggleAll(items) }, enabled = !selection.busy) {
                Text(if (items.isNotEmpty() && items.all { it.contentId in selection.picked }) "Select none" else "Select all")
            }
            TextButton(onClick = { mark(true) }, enabled = canAct) { Text("✓ Watched") }
            TextButton(onClick = { mark(false) }, enabled = canAct) { Text("○ Unwatched") }
            TextButton(onClick = { selection.end() }) { Text("Cancel") }
        }
    }
}
