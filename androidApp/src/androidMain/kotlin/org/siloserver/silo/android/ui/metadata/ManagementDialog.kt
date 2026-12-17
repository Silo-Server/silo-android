package org.siloserver.silo.android.ui.metadata

import androidx.compose.ui.graphics.Color
import org.siloserver.silo.android.ui.theme.SiloAccent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.components.MediaActionMenu
import org.siloserver.silo.android.ui.components.MediaActionRow
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.components.SiloDialogActionStyle
import org.siloserver.silo.android.ui.components.SiloDialogWindow
import org.siloserver.silo.android.ui.components.rememberMenuPress
import org.siloserver.silo.android.ui.theme.SiloDestructive
import org.siloserver.silo.android.ui.theme.SiloForeground
import org.siloserver.silo.common.i18n.*
import org.siloserver.silo.common.R.string as S

internal val LocalPart = compositionLocalOf<org.siloserver.silo.model.catalog.EpisodeRange.Part?> { null }

@Composable
internal fun ManageRow(target: MetadataTarget?, children: List<MetadataTarget> = emptyList(), dismiss: () -> Unit) {
    val management = LocalManagement.current ?: return
    if (target?.supported != true) return
    val library = target.library ?: LocalLibrary.current
    MediaActionRow(
        text = stringResource(S.curation_manageMenuTitle),
        icon = Icons.Outlined.Tune,
        navigates = true,
        onClick = {
            dismiss()
            management.open(target.copy(library = library, children = children.map { it.copy(library = library) }))
        },
    )
}

@Composable
internal fun ManagementHost(management: Management?) {
    if (management == null) return
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        management.foreground.tryEmit(Unit)
    }
    val notice = management.notice
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(5_000)
            management.notice = null
        }
    }
    val message = notice ?: management.running.values.lastOrNull()
    if (message != null) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.TopCenter) {
            Snackbar(Modifier.widthIn(max = 520.dp)) { Text(message.text()) }
        }
    }
    management.panel?.let { panel -> key(panel) { ManagementDialog(panel) } }
}

@Composable
private fun ManagementDialog(panel: Panel) {
    val target = panel.target
    val menu = panel.action == Action.Menu || panel.action == Action.Refresh
    SiloDialogWindow(
        onDismissRequest = panel::close,
        compact = menu,
        press = if (menu) key(panel.action) { rememberMenuPress() } else null,
    ) {
        val frame = if (menu) Modifier else Modifier.fillMaxSize().safeDrawingPadding().imePadding()
        BoxWithConstraints(frame, contentAlignment = Alignment.Center) {
            val compact = maxWidth < 600.dp
            val colors = MaterialTheme.colorScheme
            Surface(
                modifier = Modifier.widthIn(max = if (menu) 396.dp else 760.dp)
                    .padding(if (menu || compact) 0.dp else 22.dp)
                    .fillMaxWidth().then(if (menu) Modifier else Modifier.fillMaxHeight(if (compact) 1f else .93f)),
                shape = RoundedCornerShape(if (compact && !menu) 0.dp else 28.dp),
                color = if (menu) colors.surfaceContainer else colors.surfaceContainerLow,
                contentColor = colors.onSurface,
                border = if (compact && !menu) null else BorderStroke(1.dp, colors.onSurface.copy(alpha = .08f)),
            ) {
                // Let the menu header scroll with the rows when large type fills a short window.
                val scroll = if (menu) key(panel.action) { Modifier.verticalScroll(rememberScrollState()) } else Modifier
                Column(
                    scroll.padding(horizontal = 18.dp, vertical = if (menu) 18.dp else 12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                stringResource(panel.action.title),
                                style = MaterialTheme.typography.headlineLarge,
                            )
                            Text(
                                target.title,
                                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = panel::close,
                            enabled = !panel.busy,
                            colors = IconButtonDefaults.iconButtonColors(containerColor = colors.surfaceContainerHighest),
                        ) {
                            Icon(Icons.Default.Close, stringResource(S.common_cancel), Modifier.size(20.dp))
                        }
                    }
                    if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    panel.error?.let { Text(it.text(), color = MaterialTheme.colorScheme.error, maxLines = 3) }
                    key(panel.action) {
                        when (panel.action) {
                            Action.Menu -> ActionList(panel)
                            Action.Refresh -> RefreshMenu(panel)
                            Action.Artwork -> ArtworkGrid(panel)
                            Action.Edit -> MetadataEditor(panel)
                            Action.Fix -> FixMatch(panel)
                        }
                    }
                }
            }
        }
    }
    if (panel.discard) Confirm(
        S.curation_discardChangesTitle, stringResource(S.curation_discardChangesMessage), S.curation_discardChangesButton,
        { panel.discard = false }, cancel = S.curation_keepEditingButton,
    ) { panel.management.panel = null }
}

@Composable
private fun ActionList(panel: Panel) {
    val item = panel.target
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ActionGroup {
            if (!item.card) {
                ActionRow(stringResource(Action.Edit.title), Icons.Outlined.Edit, SiloAccent.Blue) {
                    panel.action = Action.Edit
                }
            }
            if (panel.management.artwork(item)) {
                ActionRow(stringResource(Action.Artwork.title), Icons.Outlined.PhotoLibrary, SiloAccent.Violet) {
                    panel.action = Action.Artwork
                }
            }
            if (item.matchable) {
                ActionRow(stringResource(Action.Fix.title), Icons.Outlined.Search, SiloAccent.Mint) {
                    panel.action = Action.Fix
                }
            }
            if (!item.card) {
                ActionRow(stringResource(Action.Refresh.title), Icons.Outlined.Refresh, SiloAccent.Amber) {
                    panel.action = Action.Refresh
                }
            }
        }
        val children = item.children.filter { it.supported }
        if (children.isNotEmpty()) ActionGroup {
            children.forEach { child ->
                val icon = if (child.type == "season") Icons.Outlined.Layers else Icons.Outlined.Movie
                ActionRow(child.title, icon) {
                    panel.management.panel = Panel(panel.management, child)
                }
            }
        }
    }
}

@Composable
private fun RefreshMenu(panel: Panel) {
    val scope = rememberCoroutineScope()
    val running = panel.management.running[panel.target.id to false]
    if (running != null) Text(running.text())
    else ActionGroup {
        ActionRow(
            stringResource(S.curation_quickRefresh), Icons.Outlined.Bolt, SiloAccent.Amber,
            enabled = !panel.busy, navigates = false,
        ) {
            scope.launch { panel.refresh("quick") }
        }
        ActionRow(
            stringResource(S.curation_completeRefresh), Icons.Outlined.Sync, SiloAccent.Blue,
            enabled = !panel.busy, navigates = false,
        ) {
            scope.launch { panel.refresh("complete") }
        }
    }
}

@Composable
private fun ActionGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        content = content,
    )
}

@Composable
private fun ActionRow(
    title: String,
    icon: ImageVector,
    accent: Color? = null,
    enabled: Boolean = true,
    navigates: Boolean = true,
    onClick: () -> Unit,
) {
    MediaActionRow(
        text = title,
        icon = icon,
        accent = accent,
        modifier = Modifier.clip(RoundedCornerShape(5.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .heightIn(min = 60.dp),
        enabled = enabled,
        navigates = navigates,
        onClick = onClick,
    )
}

@Composable
internal fun Confirm(title: Int, message: String, confirm: Int, dismiss: () -> Unit, cancel: Int = S.common_cancel, apply: () -> Unit) {
    val destructive = title == S.curation_discardChangesTitle || title == S.curation_resetAlertTitle
    SiloDialog(
        title = stringResource(title),
        message = message,
        icon = when (title) {
            S.curation_discardChangesTitle -> Icons.Outlined.Delete
            S.curation_resetAlertTitle -> Icons.Outlined.Restore
            else -> Icons.Outlined.Search
        },
        iconTint = if (destructive) SiloDestructive else SiloForeground,
        onDismissRequest = dismiss,
        actions = listOf(
            SiloDialogAction(
                stringResource(confirm), apply,
                if (destructive) SiloDialogActionStyle.Destructive else SiloDialogActionStyle.Primary,
            ),
            SiloDialogAction(stringResource(cancel), dismiss, focusedByDefault = destructive),
        ),
    )
}

@Composable
internal fun Choice(label: Int, value: String, choices: Map<String, String>, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.widthIn(max = 300.dp)) {
            Text(stringResource(label) + " · " + choices[value].orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, false))
            Icon(Icons.Default.ArrowDropDown, null)
        }
        MediaActionMenu(expanded, { expanded = false }) {
            choices.forEach { (key, text) ->
                val current = key == value
                DropdownMenuItem(
                    text = { Text(text, style = MaterialTheme.typography.bodyLarge) },
                    modifier = Modifier.semantics { selected = current },
                    trailingIcon = if (current) {
                        { Icon(Icons.Default.Check, null, Modifier.size(20.dp)) }
                    } else null,
                    onClick = { expanded = false; select(key) },
                )
            }
        }
    }
}

@Composable
internal fun Group(label: Int, initiallyOpen: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    var open by remember { mutableStateOf(initiallyOpen) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().clickable { open = !open }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
        }
        if (open) content()
    }
}
