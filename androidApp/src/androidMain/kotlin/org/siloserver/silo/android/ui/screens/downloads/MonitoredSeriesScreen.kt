package org.siloserver.silo.android.ui.screens.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.LoadingIndicator
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.common.R
import org.siloserver.silo.common.downloads.MonitoredSeries
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.model.download.SeriesMonitorStatus

/** Every series this device keeps downloaded: what each one downloads and what it does next. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MonitoredSeriesScreen(
    onBackClick: () -> Unit,
    onSeriesClick: (String) -> Unit,
    viewModel: MonitoredSeriesViewModel = koinViewModel(),
    settings: PlayerSettingsStore = koinInject(),
) {
    val series = viewModel.shown(viewModel.state.collectAsStateWithLifecycle().value)
    val refreshing by viewModel.refreshing.collectAsState()
    val wifiOnly by settings.downloadsWifiOnlyFlow.collectAsState(initial = true)
    // The series and its title. The title is kept because a series leaves the list while its stop is being sent.
    var editing by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
    Scaffold(
        topBar = { SiloTopBar(stringResource(R.string.downloads_monitored_title), onBackClick) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        PullToRefreshBox(refreshing, viewModel::refresh, Modifier.fillMaxSize().padding(padding)) {
            when {
                series == null -> LoadingIndicator()
                series.isEmpty() -> MonitoredEmptyState()
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
                    items(series, key = { it.monitor.id }) { row ->
                        MonitoredSeriesRow(row, onClick = { editing = row.monitor.seriesId to row.monitor.seriesTitle.orEmpty() }, onGoToSeries = { onSeriesClick(row.monitor.seriesId) })
                    }
                    item(key = "footer") {
                        Text(
                            text = stringResource(if (wifiOnly) R.string.downloads_monitorList_footerWifi else R.string.downloads_monitorList_footer),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
    editing?.let { (seriesId, title) ->
        SeriesMonitorSheet(seriesId, title.ifBlank { stringResource(R.string.downloads_entry_seriesFallback) }, onDismiss = { editing = null })
    }
}

@Composable
private fun MonitoredEmptyState() {
    // Scrollable, so pull to refresh works on an empty list too.
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        item {
            Column(
                Modifier.fillParentMaxHeight(0.7f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Default.Sensors, contentDescription = null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.downloads_monitorList_emptyTitle), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                Text(
                    stringResource(R.string.downloads_monitorList_emptyBodyDevice),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun MonitoredSeriesRow(row: MonitoredSeries, onClick: () -> Unit, onGoToSeries: () -> Unit) {
    val resources = LocalResources.current
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = { menu = true })
                .alpha(if (row.status == SeriesMonitorStatus.Paused) 0.6f else 1f)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.width(48.dp).aspectRatio(2f / 3f).clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (row.posterUrl == null) Icon(Icons.Default.Sensors, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                else SpoilerImage(url = row.posterUrl, thumbhash = row.posterThumbhash, hidden = false, contentDescription = null, modifier = Modifier.fillMaxSize())
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    row.monitor.seriesTitle ?: stringResource(R.string.downloads_entry_seriesFallback),
                    style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(resources.monitorRule(row.monitor), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val color = if (row.status is SeriesMonitorStatus.OutOfSpace) SiloAccent.Red else MaterialTheme.colorScheme.onSurface
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(row.status.icon, contentDescription = null, Modifier.size(16.dp), tint = color)
                    Text(resources.monitorStatusLine(row.status), style = MaterialTheme.typography.bodyMedium, color = color)
                }
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SiloDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            SiloDropdownMenuItem(text = { Text(stringResource(R.string.downloads_monitorList_goToSeries)) }, onClick = { menu = false; onGoToSeries() })
            SiloDropdownMenuItem(text = { Text(stringResource(R.string.downloads_monitorList_options)) }, onClick = { menu = false; onClick() })
        }
    }
}

/** The Downloads tab's way into the Monitored list. */
@Composable
internal fun MonitoredEntryRow(series: List<MonitoredSeries>, onClick: () -> Unit) {
    val nextDay = series.mapNotNull { (it.status as? SeriesMonitorStatus.Next)?.episode?.airsAtMs }.minOrNull()?.let { monitorDay(it) }
    val count = series.size
    val countText = LocaleFormat.integer(count)
    val subtitle = when {
        count == 0 -> stringResource(R.string.downloads_monitorList_entryEmpty)
        nextDay == null -> pluralStringResource(R.plurals.downloads_monitorList_entryCount, count, count, countText)
        nextDay is MonitorDay.On -> pluralStringResource(R.plurals.downloads_monitorList_entryCountNext, count, count, countText, nextDay.date)
        nextDay == MonitorDay.Tomorrow -> pluralStringResource(R.plurals.downloads_monitorList_entryCountNextTomorrow, count, count, countText)
        else -> pluralStringResource(R.plurals.downloads_monitorList_entryCountNextToday, count, count, countText)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f))
            .clickable(role = Role.Button, onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Default.Sensors, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.downloads_monitored_title), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
