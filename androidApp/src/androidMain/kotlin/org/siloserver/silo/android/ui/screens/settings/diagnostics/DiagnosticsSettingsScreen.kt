package org.siloserver.silo.android.ui.screens.settings.diagnostics

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.screens.settings.SettingsDestructiveRow
import org.siloserver.silo.android.ui.screens.settings.SettingsIndexedDropdownRow
import org.siloserver.silo.android.ui.screens.settings.SettingsNavigationRow
import org.siloserver.silo.android.ui.screens.settings.SettingsPageScaffold
import org.siloserver.silo.android.ui.screens.settings.SettingsRow
import org.siloserver.silo.android.ui.screens.settings.SettingsSection
import org.siloserver.silo.android.ui.screens.settings.SettingsSegmentedRow
import org.siloserver.silo.android.ui.screens.settings.SettingsStatusBanner
import org.siloserver.silo.android.ui.screens.settings.SettingsSwitchRow
import org.siloserver.silo.android.ui.theme.SiloForeground
import org.siloserver.silo.android.ui.theme.SiloSecondaryText
import org.siloserver.silo.android.ui.theme.SiloSettingsBackground
import org.siloserver.silo.android.ui.theme.SiloWarning
import org.siloserver.silo.android.ui.theme.Spacing
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.diagnostics.DiagnosticsAvailabilityUi
import org.siloserver.silo.common.diagnostics.DiagnosticsConsentMode
import org.siloserver.silo.common.diagnostics.DiagnosticsDestinationKind
import org.siloserver.silo.common.diagnostics.DiagnosticsUiState
import org.siloserver.silo.common.diagnostics.TimedCaptureStatus
import org.siloserver.silo.common.diagnostics.diagnosticsAvailabilityTitle
import org.siloserver.silo.common.diagnostics.diagnosticsConsentTitle
import org.siloserver.silo.common.diagnostics.diagnosticsReportStateLabel
import org.siloserver.silo.common.diagnostics.diagnosticsReportTypeTitle
import org.siloserver.silo.common.diagnostics.diagnosticsSizeLabel
import org.siloserver.silo.model.diagnostics.DiagnosticsReportType

@Composable
fun DiagnosticsSettingsScreen(
    onBackClick: () -> Unit,
    onReportSelected: (String) -> Unit,
    viewModel: DiagnosticsViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsState()
    if (!state.profileEligible) {
        DiagnosticsUnavailableScreen(onBackClick)
        return
    }
    var confirmAlways by remember { mutableStateOf(false) }
    SettingsPageScaffold(
        title = stringResource(CommonR.string.settings_diagnostics),
        onBackClick = onBackClick,
    ) {
        diagnosticsSettingsSections(
            state = state,
            onConsentChanged = viewModel::setConsent,
            onRequestConfirmAlways = { confirmAlways = true },
            onDestinationChanged = viewModel::setDestination,
            onDebugLoggingChanged = viewModel::setDebugLogging,
            onSendNow = { viewModel.captureNow(onReportSelected) },
            onStartCapture = viewModel::startTimedCapture,
            onStopCapture = { viewModel.stopTimedCapture(onReportSelected) },
            onCancelCapture = viewModel::cancelTimedCapture,
            onReportSelected = onReportSelected,
        )
    }
    if (confirmAlways && !state.isChild && state.allowsAutomaticUpload) {
        DiagnosticsConfirmAlwaysDialog(
            onConfirm = {
                confirmAlways = false
                viewModel.setConsent(DiagnosticsConsentMode.ALWAYS)
            },
            onDismiss = { confirmAlways = false },
        )
    }
}

/**
 * Reusable Diagnostics sections embedded inside `Support & About` (both Phone
 * and Tablet 2-pane).
 *
 * - Omits the old "Feature State" card; shows a concise inline status banner
 *   ONLY when degraded (offline / disabled / storage unavailable / ineligible).
 * - Uses destination-specific privacy disclosure (`diagnostics_disclosure_hosted`
 *   with `{days}` vs `diagnostics_disclosure_selfHosted`).
 * - Hides empty Pending Reports and Sent History sections.
 */
internal fun LazyListScope.diagnosticsSettingsSections(
    state: DiagnosticsUiState,
    onConsentChanged: (DiagnosticsConsentMode) -> Unit,
    onRequestConfirmAlways: () -> Unit,
    onDestinationChanged: (DiagnosticsDestinationKind) -> Unit,
    onDebugLoggingChanged: (Boolean) -> Unit,
    onSendNow: () -> Unit,
    onStartCapture: () -> Unit,
    onStopCapture: () -> Unit,
    onCancelCapture: () -> Unit,
    onReportSelected: (String) -> Unit,
) {
    if (!state.profileEligible) return
    val model = diagnosticsPhoneScreenModel(state)
    val hosted = state.destinationKind == DiagnosticsDestinationKind.HOSTED
    val effectiveConsent = if (
        state.consent == DiagnosticsConsentMode.ALWAYS && !state.allowsAutomaticUpload
    ) {
        DiagnosticsConsentMode.ASK
    } else {
        state.consent
    }
    val consentOptions = DiagnosticsConsentMode.entries
        .filter { it != DiagnosticsConsentMode.ALWAYS || state.allowsAutomaticUpload }
    val captureActive = state.timedCapture.status == TimedCaptureStatus.ACTIVE

    // Concise inline status banner ONLY when degraded (never when AVAILABLE).
    if (state.availability != DiagnosticsAvailabilityUi.AVAILABLE) {
        item(key = "diag-status-banner") {
            SettingsStatusBanner(
                title = stringResource(diagnosticsAvailabilityTitle(state.availability)),
                detail = availabilityDetail(state)?.let { stringResource(it) },
            )
        }
    }

    if (!state.isChild) {
        item(key = "diag-capture") {
            val destinationLabels = DiagnosticsDestinationKind.entries.associateWith { destinationLabel(it) }
            val disclosure = if (hosted) {
                pluralStringResource(
                    CommonR.plurals.diagnostics_disclosure_hosted,
                    state.retentionDays,
                    state.retentionDays,
                )
            } else {
                stringResource(CommonR.string.diagnostics_disclosure_selfHosted)
            }
            SettingsSection(
                title = stringResource(CommonR.string.settings_diagnostics),
                footer = disclosure,
            ) {
                SettingsIndexedDropdownRow(
                    label = stringResource(CommonR.string.diagnostics_row_sendReportsTo),
                    value = destinationLabels.getValue(state.destinationKind),
                    options = destinationLabels.values.toList(),
                    selectedIndex = DiagnosticsDestinationKind.entries.indexOf(state.destinationKind),
                    onIndexSelected = { onDestinationChanged(DiagnosticsDestinationKind.entries[it]) },
                    showDivider = false,
                )
                SettingsSegmentedRow(
                    label = stringResource(CommonR.string.diagnostics_row_crashReports),
                    options = consentOptions.map { stringResource(diagnosticsConsentTitle(it)) },
                    selectedIndex = consentOptions.indexOf(effectiveConsent).coerceAtLeast(0),
                    onIndexSelected = { index ->
                        val mode = consentOptions[index]
                        if (consentActionModel(state.consent, mode).requiresConfirmation) {
                            onRequestConfirmAlways()
                        } else {
                            onConsentChanged(mode)
                        }
                    },
                )
                SettingsSwitchRow(
                    label = stringResource(CommonR.string.diagnostics_row_debugLogging),
                    checked = state.debugLogging,
                    enabled = state.consent != DiagnosticsConsentMode.NEVER,
                    onCheckedChange = onDebugLoggingChanged,
                )
            }
        }
    }

    // Hide Pending Reports completely when empty.
    if (state.pending.isNotEmpty()) {
        item(key = "diag-pending") {
            SettingsSection(title = stringResource(CommonR.string.diagnostics_section_pending, state.pending.size)) {
                state.pending.forEachIndexed { index, report ->
                    SettingsNavigationRow(
                        label = report.type.displayName(),
                        description = "${report.capturedAt} · ${diagnosticsSizeLabel(report.evidenceBytes)}",
                        onClick = { onReportSelected(report.id) },
                        showChevron = true,
                    )
                }
            }
        }
    }

    item(key = "diag-send") {
        if (state.isChild) {
            SettingsSection(title = null) {
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.settings_diagnostics_send),
                    onClick = onSendNow,
                    enabled = model.canCapture,
                    showChevron = false,
                )
            }
        } else {
            SettingsSection(
                title = null,
                footer = stringResource(
                    when {
                        captureActive -> CommonR.string.diagnostics_send_captureRunningFooter
                        !state.debugLogging -> CommonR.string.diagnostics_send_debugOffFooter
                        else -> CommonR.string.diagnostics_send_oneTimeFooter
                    },
                ),
                footerColor = if (!captureActive && !state.debugLogging) SiloWarning else SiloSecondaryText,
            ) {
                if (captureActive) {
                    SettingsNavigationRow(
                        label = stringResource(CommonR.string.diagnostics_capture_stopReview),
                        onClick = onStopCapture,
                        showChevron = false,
                    )
                    SettingsDestructiveRow(
                        label = stringResource(CommonR.string.diagnostics_capture_cancel),
                        onClick = onCancelCapture,
                    )
                } else {
                    SettingsNavigationRow(
                        label = stringResource(CommonR.string.settings_diagnostics_send),
                        onClick = onSendNow,
                        enabled = model.canCapture,
                        showChevron = false,
                    )
                    SettingsNavigationRow(
                        label = stringResource(CommonR.string.diagnostics_capture_start),
                        onClick = onStartCapture,
                        enabled = model.canCapture,
                        showChevron = false,
                    )
                }
            }
        }
    }

    // Hide Sent History completely when empty.
    if (!state.isChild && state.sentHistory.isNotEmpty()) {
        item(key = "diag-sent") {
            val clipboard = LocalClipboardManager.current
            SettingsSection(
                title = stringResource(CommonR.string.diagnostics_section_sentHistory),
                footer = stringResource(CommonR.string.diagnostics_sentHistory_footer),
            ) {
                state.sentHistory.forEachIndexed { idx, sent ->
                    SettingsRow(
                        label = sent.shortId,
                        description = "${diagnosticsReportStateLabel(sent.state)} · " +
                            formatDiagnosticDate(sent.sentAtEpochMs),
                        showDivider = idx > 0,
                    ) {
                        IconButton(
                            onClick = { clipboard.setText(AnnotatedString(sent.shortId)) },
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ContentCopy,
                                contentDescription = stringResource(CommonR.string.diagnostics_copyReferenceId),
                                tint = SiloSecondaryText,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DiagnosticsConfirmAlwaysDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    SiloConfirmDialog(
        title = stringResource(CommonR.string.diagnostics_alwaysSend_title),
        body = stringResource(CommonR.string.diagnostics_alwaysSend_settingsBody),
        confirmLabel = stringResource(CommonR.string.diagnostics_alwaysSend_action),
        destructive = false,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

@Composable
private fun destinationLabel(destination: DiagnosticsDestinationKind): String = stringResource(
    when (destination) {
        DiagnosticsDestinationKind.HOSTED -> CommonR.string.diagnostics_destination_hosted
        DiagnosticsDestinationKind.SELF_HOSTED -> CommonR.string.diagnostics_destination_myServer
    },
)

private fun availabilityDetail(state: DiagnosticsUiState): Int? = when (state.availability) {
    DiagnosticsAvailabilityUi.AVAILABLE -> null
    DiagnosticsAvailabilityUi.DISABLED -> CommonR.string.diagnostics_availability_disabledDetail
    DiagnosticsAvailabilityUi.STORAGE_UNAVAILABLE -> CommonR.string.diagnostics_availability_storageUnavailableDetail
    DiagnosticsAvailabilityUi.OFFLINE -> CommonR.string.diagnostics_availability_offlineDetail
    DiagnosticsAvailabilityUi.INELIGIBLE -> CommonR.string.diagnostics_availability_ineligibleDetail
}

@Composable
private fun DiagnosticsUnavailableScreen(onBackClick: () -> Unit) {
    Scaffold(
        topBar = {
            SiloTopBar(
                title = stringResource(CommonR.string.settings_diagnostics),
                onBackClick = onBackClick,
                containerColor = SiloSettingsBackground,
                centerTitle = true,
            )
        },
        containerColor = SiloSettingsBackground,
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(Spacing.xxl)) {
            Text(
                stringResource(CommonR.string.diagnostics_unavailableForProfile),
                style = MaterialTheme.typography.titleMedium,
                color = SiloForeground,
            )
        }
    }
}

@Composable
internal fun DiagnosticsReportType.displayName(): String = stringResource(diagnosticsReportTypeTitle(this))

internal fun formatDiagnosticDate(epochMs: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))
