package org.siloserver.silo.android.ui.screens.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R
import org.siloserver.silo.common.downloads.MonitoredSeries
import org.siloserver.silo.common.downloads.MonitoredSeriesState
import org.siloserver.silo.common.downloads.SeriesMonitorOverview
import org.siloserver.silo.common.downloads.SeriesMonitors
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.download.DownloadCapability
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.SeriesMonitor
import org.siloserver.silo.model.download.SeriesMonitorMode
import org.siloserver.silo.model.download.SeriesMonitorOptions
import org.siloserver.silo.model.download.effectiveDefault
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository

/** The Monitor sheet's choices. */
data class SeriesMonitorForm(
    val mode: SeriesMonitorMode = SeriesMonitorMode.Future,
    val quality: DownloadQuality = DownloadQuality.Original,
    val deleteWatched: Boolean = false,
    val maxStorageBytes: Long = 0,
)

data class SeriesMonitorUiState(
    val monitored: MonitoredSeries? = null,
    /** Whether this profile may start or change monitors; an existing one can always be stopped. */
    val canMonitor: Boolean = false,
    /** The rules to offer, with an existing monitor's own even when the server no longer lists it. */
    val modes: List<SeriesMonitorMode> = emptyList(),
    /** Empty when the server's monitors download originals only. */
    val qualities: List<DownloadQuality> = emptyList(),
    val capability: DownloadCapability? = null,
) {
    /** A server that offers only rules this app can't set has nothing to start. */
    val offersMonitor: Boolean get() = monitored != null || canMonitor && modes.isNotEmpty()
}

/** One series' monitor: its banner on the series page, and the sheet that starts, edits and stops it. */
class SeriesMonitorViewModel(
    private val seriesId: String,
    private val monitors: SeriesMonitors,
    private val overview: SeriesMonitorOverview,
    private val downloads: DownloadsRepository,
    private val catalog: CatalogRepository,
    private val settings: PlayerSettingsStore,
) : ViewModel() {
    val uiState: StateFlow<SeriesMonitorUiState> =
        combine(overview.state.map { state -> overview.shown(state)?.firstOrNull { it.monitor.seriesId == seriesId } }, downloads.capability) { monitored, capability ->
            val current = monitored?.let { SeriesMonitorMode.fromWire(it.monitor.mode) }
            val canMonitor = capability?.canMonitorSeries == true
            SeriesMonitorUiState(
                monitored = monitored,
                canMonitor = canMonitor,
                modes = SeriesMonitorMode.entries.filter {
                    it == current || it != SeriesMonitorMode.SpecificSeasons && it.wire in capability?.monitoringModes.orEmpty()
                },
                qualities = if (capability?.monitorQuality != true) emptyList() else {
                    val offered = capability.allowedQualities()
                    val kept = monitored?.monitor?.quality?.let(DownloadQuality::fromWire)
                    if (kept == null || kept in offered) offered else offered + kept
                },
                capability = capability,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SeriesMonitorUiState())

    private val _form = MutableStateFlow(SeriesMonitorForm())
    val form: StateFlow<SeriesMonitorForm> = _form.asStateFlow()

    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving.asStateFlow()

    private val _error = MutableStateFlow<UiText?>(null)
    val error: StateFlow<UiText?> = _error.asStateFlow()

    /** The newest regular season, which "Last Season" starts from; null until it is known. */
    private val _latestSeason = MutableStateFlow<Int?>(null)
    val latestSeason: StateFlow<Int?> = _latestSeason.asStateFlow()

    init {
        viewModelScope.launch {
            // The banner needs the air dates; without a monitor nothing on the page does.
            if (monitors.monitors.first().any { it.seriesId == seriesId }) overview.refresh()
        }
    }

    /** Fills the sheet from the existing monitor, or from this profile's defaults. */
    fun open() {
        _error.value = null
        viewModelScope.launch {
            val monitor = monitors.monitors.first().firstOrNull { it.seriesId == seriesId }
            _form.value = monitor?.toForm() ?: SeriesMonitorForm(
                quality = downloads.capability.value.effectiveDefault(DownloadQuality.fromWire(settings.defaultDownloadQualityFlow.first())),
                deleteWatched = settings.deleteWatchedForNewMonitorsFlow.first(),
            )
            downloads.refreshCapability()
            // The server may not offer Future Episodes.
            val modes = uiState.value.modes
            if (monitor == null && modes.isNotEmpty() && _form.value.mode !in modes) _form.update { it.copy(mode = modes.first()) }
            _latestSeason.value = monitor?.targetSeason
                ?: (catalog.getSeasons(seriesId) as? ApiResult.Success)?.data?.seasons?.maxOfOrNull { it.seasonNumber }?.takeIf { it > 0 }
            overview.refresh()
        }
    }

    fun edit(change: (SeriesMonitorForm) -> SeriesMonitorForm) = _form.update(change)

    fun save(seriesTitle: String, onSaved: () -> Unit) = run(onSaved) {
        val form = _form.value
        monitors.save(
            seriesId, seriesTitle,
            SeriesMonitorOptions(
                mode = form.mode.wire, deleteWatched = form.deleteWatched, maxStorageBytes = form.maxStorageBytes,
                quality = form.quality.wire.takeIf { uiState.value.qualities.isNotEmpty() },
            ),
        )
    }

    fun stop(onStopped: () -> Unit) = run(onStopped) {
        uiState.value.monitored?.let { monitors.stop(it.monitor) }
        ApiResult.Success(Unit)
    }

    private fun run(onDone: () -> Unit, action: suspend () -> ApiResult<Unit>) {
        if (!_saving.compareAndSet(expect = false, update = true)) return
        _error.value = null
        viewModelScope.launch {
            try {
                when (val result = action()) {
                    is ApiResult.Success -> onDone()
                    is ApiResult.Error -> _error.value = when {
                        result.code == 404 -> UiText.Res(R.string.downloads_error_monitorRemoved)
                        result.code == 409 || result.code == 412 -> UiText.Res(R.string.downloads_error_monitorChanged)
                        result.error == "identity_changed" -> UiText.Res(R.string.downloads_error_profileChangedMonitoring)
                        else -> result.errorText(R.string.downloads_error_monitoringUncertain)
                    }
                    is ApiResult.NetworkError -> _error.value = UiText.Res(R.string.downloads_error_monitoringUncertain)
                }
            } finally {
                _saving.value = false
            }
        }
    }

    private fun SeriesMonitor.toForm() = SeriesMonitorForm(
        mode = SeriesMonitorMode.fromWire(mode) ?: SeriesMonitorMode.Future,
        quality = DownloadQuality.fromWire(quality),
        deleteWatched = deleteWatched,
        maxStorageBytes = maxStorageBytes,
    )
}

/** The Monitored list, and the Downloads tab's row that opens it. */
class MonitoredSeriesViewModel(
    private val monitors: SeriesMonitors,
    private val overview: SeriesMonitorOverview,
) : ViewModel() {
    val state: StateFlow<MonitoredSeriesState?> = overview.state

    /** The active profile's series in [state]; null until they have been read. */
    fun shown(state: MonitoredSeriesState?): List<MonitoredSeries>? = overview.shown(state)

    val canMonitor: StateFlow<Boolean> = monitors.canMonitor.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    init {
        viewModelScope.launch { overview.refresh() }
    }

    fun refresh() {
        if (!_refreshing.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                monitors.sync()
                overview.refresh(force = true)
            } finally {
                _refreshing.value = false
            }
        }
    }
}
