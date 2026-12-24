package org.siloserver.silo.android.ui.screens.downloads

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.SeriesMonitorActivity.Phase
import org.siloserver.silo.model.download.SeriesMonitorMode
import org.siloserver.silo.model.download.SeriesMonitorStatus
import org.siloserver.silo.model.download.labelFor
import org.siloserver.silo.model.download.nextMonitoredEpisode

/** The limits offered, in bytes; 0 is none. */
private val STORAGE_LIMITS = listOf(0L, 10L, 25L, 50L, 100L).map { it * BYTES_PER_GB }

/** One monitor view model for each series on a screen: the banner and the sheet share it. */
@Composable
internal fun seriesMonitorViewModel(seriesId: String): SeriesMonitorViewModel =
    koinViewModel(key = "series-monitor-$seriesId") { parametersOf(seriesId) }

/** [SeriesMonitorPanel] as a sheet of its own. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SeriesMonitorSheet(seriesId: String, seriesTitle: String, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = seriesTitle,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            SeriesMonitorPanel(seriesId, seriesTitle, onDone = onDismiss)
        }
    }
}

/**
 * What to keep downloaded for a series, with Start Monitoring, or Save and Stop
 * Monitoring for one already monitored. It draws no container, so a sheet with
 * other download choices can hold it as a tab.
 */
@Composable
fun SeriesMonitorPanel(
    seriesId: String,
    seriesTitle: String,
    onDone: () -> Unit,
    viewModel: SeriesMonitorViewModel = seriesMonitorViewModel(seriesId),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val form by viewModel.form.collectAsState()
    val saving by viewModel.saving.collectAsState()
    val error by viewModel.error.collectAsState()
    val latestSeason by viewModel.latestSeason.collectAsState()
    val resources = LocalResources.current
    val monitor = state.monitored?.monitor
    var confirmStop by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(viewModel) { viewModel.open() }

    Text(
        text = stringResource(R.string.downloads_seriesSheet_monitorHintDevice),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
    PanelCard(Modifier.selectableGroup()) {
        state.modes.forEachIndexed { index, mode ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            RuleRow(
                title = stringResource(mode.title),
                detail = when (mode) {
                    SeriesMonitorMode.All -> stringResource(R.string.downloads_seriesSheet_ruleAll)
                    SeriesMonitorMode.Future -> stringResource(R.string.downloads_seriesSheet_ruleFuture)
                    SeriesMonitorMode.LatestSeason -> latestSeason
                        ?.let { stringResource(R.string.downloads_seriesSheet_ruleLatestFrom, LocaleFormat.integer(it)) }
                        ?: stringResource(R.string.downloads_seriesSheet_ruleLatest)
                    SeriesMonitorMode.SpecificSeasons -> resources.monitorSeasons(monitor?.seasonNumbers.orEmpty())
                },
                selected = form.mode == mode,
                onClick = { viewModel.edit { it.copy(mode = mode) } },
            )
        }
    }
    PanelCard {
        ChoiceRow(
            label = stringResource(R.string.settings_downloads_quality),
            // Without a choice the server's monitors download originals.
            value = state.capability.labelFor(if (state.qualities.isEmpty()) DownloadQuality.Original else form.quality),
            choices = state.qualities.map { quality -> state.capability.labelFor(quality) to { viewModel.edit { it.copy(quality = quality) } } },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            modifier = Modifier.fillMaxWidth()
                .toggleable(form.deleteWatched, role = Role.Switch) { on -> viewModel.edit { it.copy(deleteWatched = on) } }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.downloads_settings_deleteWatched), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Switch(checked = form.deleteWatched, onCheckedChange = null)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ChoiceRow(
            label = stringResource(R.string.downloads_seriesSheet_storageLimit),
            value = resources.monitorLimit(form.maxStorageBytes),
            // A limit another client set stays in the list, so an edit here keeps it.
            choices = (STORAGE_LIMITS + form.maxStorageBytes + listOfNotNull(monitor?.maxStorageBytes)).distinct().sorted()
                .map { bytes -> resources.monitorLimit(bytes) to { viewModel.edit { it.copy(maxStorageBytes = bytes) } } },
        )
    }
    Text(
        text = monitorSummary(state, form, latestSeason),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
    )
    error?.let {
        Text(
            text = stringResource(R.string.downloads_seriesSheet_saveFailed) + "\n" + it.text(),
            style = MaterialTheme.typography.bodyMedium,
            color = SiloAccent.Red,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Button(
        onClick = { viewModel.save(seriesTitle, onDone) },
        enabled = !saving && state.canMonitor && form.mode in state.modes,
        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
    ) {
        if (saving) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        } else {
            Text(stringResource(if (monitor?.active == true) R.string.common_save else R.string.downloads_seriesSheet_startMonitoring))
        }
    }
    if (monitor != null) {
        TextButton(onClick = { confirmStop = true }, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.downloads_seriesSheet_stopMonitoring), color = SiloAccent.Red)
        }
    }
    if (confirmStop) {
        SiloConfirmDialog(
            title = stringResourceWithNames(R.string.downloads_seriesSheet_stopTitle, seriesTitle),
            body = stringResource(R.string.downloads_seriesSheet_stopMessageDevice),
            confirmLabel = stringResource(R.string.downloads_seriesSheet_stop),
            dismissLabel = stringResource(R.string.downloads_manager_keep),
            onConfirm = { confirmStop = false; viewModel.stop(onDone) },
            onDismiss = { confirmStop = false },
        )
    }
}

private val SeriesMonitorMode.title: Int
    @StringRes get() = when (this) {
        SeriesMonitorMode.All -> R.string.downloads_monitor_mode_all
        SeriesMonitorMode.Future -> R.string.downloads_monitor_mode_future
        SeriesMonitorMode.LatestSeason -> R.string.downloads_monitor_mode_lastSeason
        SeriesMonitorMode.SpecificSeasons -> R.string.downloads_seriesSheet_custom
    }

/** What happens next with the choices as they are, saved or not. */
@Composable
private fun monitorSummary(state: SeriesMonitorUiState, form: SeriesMonitorForm, latestSeason: Int?): String {
    val quality = if (state.qualities.isEmpty()) DownloadQuality.Original else form.quality
    val sentence = if (quality == DownloadQuality.Original) stringResource(R.string.downloads_seriesSheet_monitorOriginal)
        else stringResource(R.string.downloads_seriesSheet_monitorQuality, quality.label)
    val monitored = state.monitored ?: return sentence
    val next = remember(monitored, form.mode, latestSeason) {
        nextMonitoredEpisode(
            form.mode, latestSeason, monitored.monitor.seasonNumbers, monitored.upcoming, monitored.knownEpisodeIds, System.currentTimeMillis(),
        )
    } ?: return sentence
    return LocalResources.current.monitorHeadline(SeriesMonitorStatus.Next(next)) + ". " + sentence
}

@Composable
private fun PanelCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)),
    ) { content() }
}

@Composable
private fun RuleRow(title: String, detail: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A labelled value that opens its choices, or only shows it when there is nothing to choose. */
@Composable
private fun ChoiceRow(label: String, value: String, choices: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    val canChoose = choices.size > 1
    Box {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(enabled = canChoose, role = Role.DropdownList) { open = true }
                .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (canChoose) Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SiloDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { (choice, choose) ->
                SiloDropdownMenuItem(text = { Text(choice) }, onClick = { open = false; choose() })
            }
        }
    }
}

/** The series page's answer to "am I getting the next episode?", shown while the series is monitored. */
@Composable
fun SeriesMonitorBanner(seriesId: String, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val state by seriesMonitorViewModel(seriesId).uiState.collectAsStateWithLifecycle()
    val monitored = state.monitored ?: return
    val resources = LocalResources.current
    val headline = resources.monitorHeadline(monitored.status)
    val rule = resources.monitorRule(monitored.monitor)
    val label = stringResource(R.string.downloads_monitorList_bannerAccessibility, headline, rule)
    val hint = stringResource(R.string.downloads_monitorList_bannerHint)
    Row(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .clickable(onClickLabel = hint, role = Role.Button, onClick = onOpen)
            .semantics { contentDescription = label }
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(monitored.status.icon, contentDescription = null)
        // The row's own label says both lines.
        Column(Modifier.weight(1f).clearAndSetSemantics {}) {
            Text(headline, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(rule, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal val SeriesMonitorStatus.icon: ImageVector
    get() = when (this) {
        SeriesMonitorStatus.Paused -> Icons.Default.Pause
        is SeriesMonitorStatus.OutOfSpace -> Icons.Default.WarningAmber
        is SeriesMonitorStatus.Downloading -> Icons.Outlined.FileDownload
        is SeriesMonitorStatus.Waiting -> when (phase) {
            Phase.WaitingForWifi -> Icons.Default.Wifi
            Phase.WaitingForConnection -> Icons.Default.WifiOff
            else -> Icons.Default.HourglassEmpty
        }
        is SeriesMonitorStatus.Next -> Icons.Default.Schedule
        SeriesMonitorStatus.UpToDate -> Icons.Default.Check
        SeriesMonitorStatus.Monitoring -> Icons.Default.Sensors
    }
