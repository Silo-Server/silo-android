package org.siloserver.silo.android.ui.metadata

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.components.SiloDialogActionStyle
import org.siloserver.silo.android.ui.components.SiloDialogColors
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.android.ui.theme.SiloBodyStyle
import org.siloserver.silo.android.ui.theme.SiloDestructive
import org.siloserver.silo.android.ui.theme.SiloForeground
import org.siloserver.silo.android.ui.theme.SiloHeadlineStyle
import org.siloserver.silo.android.ui.theme.SiloSecondaryText
import org.siloserver.silo.android.ui.theme.SiloSurfaceContainerLow
import org.siloserver.silo.common.i18n.*
import org.siloserver.silo.common.R.string as S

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
                    .padding(if (compact && !menu) 0.dp else 22.dp)
                    .fillMaxWidth().then(if (menu) Modifier else Modifier.fillMaxHeight(if (compact) 1f else .93f)),
                shape = RoundedCornerShape(if (compact && !menu) 0.dp else 28.dp),
                color = if (menu) SiloDialogColors.Surface else SiloSurfaceContainerLow,
                contentColor = SiloForeground,
                border = if (compact && !menu) null else BorderStroke(1.dp, SiloDialogColors.Stroke),
            ) {
                Column(
                    Modifier.padding(horizontal = 18.dp, vertical = if (menu) 18.dp else 12.dp),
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
                                fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold,
                            )
                            Text(
                                target.title,
                                style = SiloBodyStyle, color = SiloDialogColors.Body,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = panel::close,
                            enabled = !panel.busy,
                            colors = IconButtonDefaults.iconButtonColors(containerColor = SiloDialogColors.DefaultButton),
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
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ActionGroup {
            if (!item.card) {
                ActionRow(stringResource(Action.Edit.title), Icons.Outlined.Edit, Color(0xFF8CC8FF)) {
                    panel.action = Action.Edit
                }
            }
            if (panel.management.artwork(item)) {
                ActionRow(stringResource(Action.Artwork.title), Icons.Outlined.PhotoLibrary, Color(0xFFCAA7FF)) {
                    panel.action = Action.Artwork
                }
            }
            if (item.matchable) {
                ActionRow(stringResource(Action.Fix.title), Icons.Outlined.Search, Color(0xFF79DFCB)) {
                    panel.action = Action.Fix
                }
            }
            if (!item.card) {
                ActionRow(stringResource(Action.Refresh.title), Icons.Outlined.Refresh, Color(0xFFFFC380)) {
                    panel.action = Action.Refresh
                }
            }
        }
        val children = item.children.filter { it.supported }
        if (children.isNotEmpty()) ActionGroup {
            children.forEach { child ->
                val icon = if (child.type == "season") Icons.Outlined.Layers else Icons.Outlined.Movie
                ActionRow(child.title, icon, SiloForeground) {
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
    Column(Modifier.verticalScroll(rememberScrollState())) {
        if (running != null) Text(running.text())
        else ActionGroup {
            ActionRow(
                stringResource(S.curation_quickRefresh), Icons.Outlined.Bolt, Color(0xFFFFC380),
                enabled = !panel.busy, navigates = false,
            ) {
                scope.launch { panel.refresh("quick") }
            }
            ActionRow(
                stringResource(S.curation_completeRefresh), Icons.Outlined.Sync, Color(0xFF8CC8FF),
                enabled = !panel.busy, navigates = false,
            ) {
                scope.launch { panel.refresh("complete") }
            }
        }
    }
}

@Composable
private fun ActionGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
            .background(SiloDialogColors.DefaultButton),
        content = content,
    )
}

@Composable
private fun ActionRow(
    title: String,
    icon: ImageVector,
    tint: Color,
    enabled: Boolean = true,
    navigates: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.size(36.dp).background(tint.copy(alpha = .13f), RoundedCornerShape(11.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(21.dp), tint = tint)
        }
        Text(title, Modifier.weight(1f), style = SiloHeadlineStyle)
        if (navigates) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = SiloSecondaryText)
    }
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
