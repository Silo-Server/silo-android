package org.siloserver.silo.android.ui.metadata

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R.string as S
import org.siloserver.silo.common.i18n.*
import org.siloserver.silo.network.apiv2.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem

internal val LocalPart = compositionLocalOf<org.siloserver.silo.model.catalog.EpisodeRange.Part?> { null }

@Composable
internal fun ManageRow(target: MetadataTarget?, children: List<MetadataTarget> = emptyList(), dismiss: () -> Unit) {
    val management = LocalManagement.current ?: return
    if (target?.supported != true) return
    val library = target.library ?: LocalLibrary.current
    SiloDropdownMenuItem(
        text = { Text(stringResource(S.curation_manageMenuTitle)) },
        leadingIcon = { Icon(Icons.Default.Build, null) },
        trailingIcon = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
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
    Dialog(onDismissRequest = panel::close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.Center) {
            val compact = maxWidth < 600.dp
            Surface(
                modifier = Modifier.widthIn(max = if (menu) 440.dp else 760.dp)
                    .padding(if (compact && !menu) 0.dp else 16.dp)
                    .fillMaxWidth().then(if (menu) Modifier else Modifier.fillMaxHeight(if (compact) 1f else .93f)),
                shape = RoundedCornerShape(if (compact && !menu) 0.dp else 24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(panel.action.title), style = MaterialTheme.typography.titleLarge)
                            Text(target.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        }
                        IconButton(onClick = panel::close, enabled = !panel.busy) {
                            Icon(Icons.Default.Close, stringResource(S.common_cancel))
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
    Column(Modifier.verticalScroll(rememberScrollState())) {
        val actions = buildList {
            if (!item.card) add(Action.Edit to Icons.Default.Edit)
            if (panel.management.artwork(item)) add(Action.Artwork to Icons.Default.Image)
            if (item.matchable) add(Action.Fix to Icons.Default.Search)
            if (!item.card) add(Action.Refresh to Icons.Default.Refresh)
        }
        actions.forEach { (action, icon) ->
            TextButton(onClick = { panel.action = action }, modifier = Modifier.fillMaxWidth()) {
                Icon(icon, null)
                Spacer(Modifier.width(16.dp))
                Text(stringResource(action.title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            }
        }
        if (item.children.isNotEmpty()) HorizontalDivider()
        item.children.filter { it.supported }.forEach { child ->
            TextButton(onClick = { panel.management.panel = Panel(panel.management, child) }) {
                Text(child.title, Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
            }
        }
    }
}

@Composable
private fun RefreshMenu(panel: Panel) {
    val scope = rememberCoroutineScope()
    val running = panel.management.running[panel.target.id to false]
    Column(Modifier.verticalScroll(rememberScrollState())) {
        if (running != null) Text(running.text())
        else for ((mode, label) in listOf("quick" to S.curation_quickRefresh, "complete" to S.curation_completeRefresh)) {
            TextButton(onClick = { scope.launch { panel.refresh(mode) } }, enabled = !panel.busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(label))
            }
        }
    }
}

@Composable
internal fun Confirm(title: Int, message: String, confirm: Int, dismiss: () -> Unit, cancel: Int = S.common_cancel, apply: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(title)) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = apply) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(cancel)) } },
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
        SiloDropdownMenu(expanded, { expanded = false }) {
            choices.forEach { (key, text) ->
                SiloDropdownMenuItem(text = { Text(text) }, onClick = { expanded = false; select(key) })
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
