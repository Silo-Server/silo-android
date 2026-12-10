package org.siloserver.silo.tv.ui.screens.library

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.common.plus.CatalogSelection
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.tv.ui.components.TvMediaCardActions
import org.siloserver.silo.tv.ui.components.TvMenuExtra

/*
 * Silo+ on TV: picking several titles in a library grid to mark them watched
 * or unwatched, as in Plex and Emby. Hold OK on a card › Select several
 * starts it; OK then picks and unpicks, holding OK opens the actions for what
 * is picked, and Back stops picking.
 */

/** What a card's menu offers: Select several, or while picking, the actions on what is picked. */
@Composable
internal fun rememberTvSelectionActions(
    selection: CatalogSelection,
    item: BrowseItem,
    cardActions: TvMediaCardActions,
    loaded: () -> List<BrowseItem>,
): TvMediaCardActions {
    val coordinator: MediaActionsCoordinator = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    if (!selection.active) {
        return cardActions.copy(extras = cardActions.extras + TvMenuExtra("Select several", Icons.Default.Checklist) { selection.start(item) })
    }
    val n = selection.picked.size
    val all = loaded()
    val everything = all.isNotEmpty() && all.all { it.contentId in selection.picked }
    val extras = buildList {
        if (n > 0) {
            add(TvMenuExtra("Mark $n as watched", Icons.Default.Check) { mark(scope, context, coordinator, selection, true) })
            add(TvMenuExtra("Mark $n as unwatched", Icons.Default.VisibilityOff) { mark(scope, context, coordinator, selection, false) })
        }
        add(TvMenuExtra(if (everything) "Select none" else "Select all", Icons.Default.SelectAll) { selection.toggleAll(all) })
        add(TvMenuExtra("Stop selecting", Icons.Default.Close) { selection.end() })
    }
    return TvMediaCardActions(extras = extras)
}

private fun mark(
    scope: CoroutineScope,
    context: android.content.Context,
    coordinator: MediaActionsCoordinator,
    selection: CatalogSelection,
    watched: Boolean,
) {
    scope.launch {
        val msg = selection.mark(coordinator, watched) ?: return@launch
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }
}

/** The tick over a card while picking. */
@Composable
internal fun TvSelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .padding(10.dp)
            .size(28.dp)
            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.5f), CircleShape)
            .border(2.dp, Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(18.dp))
    }
}

/** The banner while picking: how many, and how to act. Back stops picking. */
@Composable
internal fun TvSelectionBanner(selection: CatalogSelection, modifier: Modifier = Modifier) {
    BackHandler(enabled = selection.active) { selection.end() }
    if (!selection.active) return
    Box(
        modifier = modifier
            .padding(24.dp)
            .background(Color(0xE6202020), RoundedCornerShape(16.dp))
            .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(16.dp))
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        Text(
            text = selection.countLabel + "  ·  OK picks  ·  Hold OK for actions  ·  Back stops",
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleSmall,
        )
    }
}
