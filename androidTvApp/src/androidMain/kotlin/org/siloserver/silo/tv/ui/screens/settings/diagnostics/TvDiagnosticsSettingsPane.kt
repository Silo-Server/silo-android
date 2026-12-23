package org.siloserver.silo.tv.ui.screens.settings.diagnostics

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.diagnostics.DiagnosticsAvailabilityUi
import org.siloserver.silo.common.diagnostics.DiagnosticsConsentMode
import org.siloserver.silo.common.diagnostics.DiagnosticsDestinationKind
import org.siloserver.silo.common.diagnostics.DiagnosticsUiState
import org.siloserver.silo.common.diagnostics.TimedCaptureStatus
import org.siloserver.silo.common.network.clientVersionLabel
import org.siloserver.silo.common.ui.settings.SettingsAcknowledgements
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.rememberOpenSourceLicenseBlocks
import org.siloserver.silo.tv.BuildConfig
import org.siloserver.silo.tv.ui.components.TvDialogDefaults
import org.siloserver.silo.tv.ui.components.tvDialogSurface
import org.siloserver.silo.tv.ui.focus.TvControlState
import org.siloserver.silo.tv.ui.focus.TvFrameRelocationMaxAttempts
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.tvControlSemantics
import org.siloserver.silo.tv.ui.screens.auth.QrCodePanel
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType
import org.siloserver.silo.tv.ui.screens.settings.PickerOption
import org.siloserver.silo.tv.ui.screens.settings.SettingsActionRow
import org.siloserver.silo.tv.ui.screens.settings.SettingsFooterText
import org.siloserver.silo.tv.ui.screens.settings.SettingsGroup
import org.siloserver.silo.tv.ui.screens.settings.SettingsInfoRow
import org.siloserver.silo.tv.ui.screens.settings.SettingsToggleRow
import org.siloserver.silo.tv.ui.screens.settings.SettingsValueRow
import org.siloserver.silo.tv.ui.screens.settings.TvSettingsConfirmDialog
import org.siloserver.silo.tv.ui.screens.settings.TvSettingsPickerSheet
import org.siloserver.silo.tv.ui.screens.settings.TvSettingsStatusBanner
import org.siloserver.silo.tv.ui.theme.Spacing

/**
 * Merged **Support & About** pane for Android TV: combines Diagnostics (when
 * the active profile is eligible) with About (`Version`, `Acknowledgements`,
 * `Privacy policy`, `Source code`).
 *
 * Removes the old `"Feature State"` card (showing a concise inline status
 * banner only when unavailable/disabled/offline), hides empty Pending Reports
 * and Sent History sections, and renders destination-specific privacy
 * disclosures (`diagnostics_disclosure_hosted` vs `diagnostics_disclosure_selfHosted`).
 */
@Composable
internal fun TvDiagnosticsSettingsPane(
    state: DiagnosticsUiState,
    serverName: String,
    firstFocusRequester: FocusRequester,
    onSetDestination: (DiagnosticsDestinationKind) -> Unit,
    onSetConsent: (DiagnosticsConsentMode) -> Unit,
    onSetDebugLogging: (Boolean) -> Unit,
    onCaptureNow: () -> Unit,
    onStartTimedCapture: () -> Unit,
    onStopTimedCapture: () -> Unit,
    onCancelTimedCapture: () -> Unit,
    onReportSelected: (String) -> Unit,
) {
    DisposableEffect(Unit) {
        TvDiagnosticsSurfacePresence.enter()
        onDispose { TvDiagnosticsSurfacePresence.leave() }
    }

    var activePicker by remember { mutableStateOf<TvDiagnosticsPicker?>(null) }
    var confirmAlways by remember { mutableStateOf(false) }
    var qrModal by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showAcknowledgements by remember { mutableStateOf(false) }

    val model = tvDiagnosticsScreenModel(state)
    val effectiveConsent = tvDiagnosticsEffectiveConsent(state.consent, state.allowsAutomaticUpload)
    val debugLoggingApplies = state.consent != DiagnosticsConsentMode.NEVER
    val capturing = state.timedCapture.status == TimedCaptureStatus.ACTIVE
    val now = remember(state.pending) { System.currentTimeMillis() }

    val disclosureText = if (state.destinationKind == DiagnosticsDestinationKind.HOSTED) {
        pluralStringResource(
            CommonR.plurals.diagnostics_disclosure_hosted,
            state.retentionDays,
            state.retentionDays,
        )
    } else {
        stringResource(CommonR.string.diagnostics_disclosure_selfHosted)
    }

    var viewportPx by remember { mutableIntStateOf(0) }
    val pendingOwnsFirstFocus = state.profileEligible && tvDiagnosticsPendingOwnsFirstFocus(state.pending.size)
    val captureOwnsFirstFocus = state.profileEligible && !pendingOwnsFirstFocus
    val aboutOwnsFirstFocus = !state.profileEligible

    val privacyPolicyTitle = stringResource(CommonR.string.settings_about_privacyPolicy)
    val sourceCodeTitle = stringResource(CommonR.string.settings_about_sourceCode)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { viewportPx = it.height },
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = Spacing.xxxl),
    ) {
        if (state.profileEligible) {
            if (state.availability != DiagnosticsAvailabilityUi.AVAILABLE) {
                item {
                    val destName = tvDiagnosticsDestinationName(state.destinationKind, serverName)
                    val statusTitle = stringResource(tvDiagnosticsStatusTitle(state.availability))
                    TvSettingsStatusBanner(
                        text = "$statusTitle · $destName",
                        isWarning = state.availability != DiagnosticsAvailabilityUi.OFFLINE,
                    )
                }
            }

            if (state.pending.isNotEmpty()) {
                item {
                    SettingsGroup(title = tvDiagnosticsPendingHeader(state.pending.size)) {
                        state.pending.forEachIndexed { index, report ->
                            SettingsValueRow(
                                label = stringResource(tvDiagnosticsReportTypeTitle(report.type)),
                                value = tvFormatShortDateTime(report.capturedAtEpochMs) +
                                    " · " + tvDiagnosticsExpiryLabel(report.expiresAtEpochMs, now),
                                onClick = { onReportSelected(report.id) },
                                focusRequester = if (index == 0) firstFocusRequester else null,
                                modifier = if (index == 0) {
                                    Modifier.tvRevealsListContext(viewportPx, abovePx = viewportPx)
                                } else {
                                    Modifier
                                },
                            )
                        }
                    }
                }
            }

            if (state.isChild) {
                item {
                    SettingsGroup(title = stringResource(CommonR.string.diagnostics_section_manualReport)) {
                        SettingsActionRow(
                            label = stringResource(CommonR.string.settings_diagnostics_send),
                            onClick = onCaptureNow,
                            enabled = model.canCapture,
                            caption = disclosureText,
                            focusRequester = if (captureOwnsFirstFocus) firstFocusRequester else null,
                            modifier = Modifier.dimWhenDisabled(model.canCapture),
                        )
                    }
                }
            } else {
                item {
                    SettingsGroup(title = stringResource(CommonR.string.diagnostics_section_capture)) {
                        SettingsValueRow(
                            label = stringResource(CommonR.string.diagnostics_row_sendReportsTo),
                            value = stringResource(tvDiagnosticsDestinationTitle(state.destinationKind)),
                            onClick = { activePicker = TvDiagnosticsPicker.Destination },
                            caption = disclosureText,
                            focusRequester = if (captureOwnsFirstFocus) firstFocusRequester else null,
                            modifier = if (captureOwnsFirstFocus) {
                                Modifier.tvRevealsListContext(viewportPx, abovePx = viewportPx)
                            } else {
                                Modifier
                            },
                        )
                        SettingsToggleRow(
                            label = stringResource(CommonR.string.diagnostics_row_debugLogging),
                            checked = state.debugLogging,
                            onCheckedChange = onSetDebugLogging,
                            enabled = debugLoggingApplies,
                            caption = disclosureText,
                            modifier = Modifier
                                .tvControlSemantics(TvControlState.structural(debugLoggingApplies))
                                .dimWhenDisabled(debugLoggingApplies),
                        )
                        SettingsValueRow(
                            label = stringResource(CommonR.string.diagnostics_row_crashReports),
                            value = stringResource(tvDiagnosticsConsentTitle(effectiveConsent)),
                            onClick = { activePicker = TvDiagnosticsPicker.Consent },
                            caption = disclosureText,
                        )
                        SettingsFooterText(text = disclosureText)
                    }
                }
                item {
                    SettingsGroup(title = stringResource(CommonR.string.diagnostics_section_manualReport)) {
                        SettingsActionRow(
                            label = stringResource(CommonR.string.settings_diagnostics_send),
                            onClick = onCaptureNow,
                            enabled = model.canCapture && !capturing,
                            caption = if (!state.debugLogging) {
                                stringResource(CommonR.string.diagnostics_send_debugOffFooterTv)
                            } else {
                                disclosureText
                            },
                            modifier = Modifier.dimWhenDisabled(model.canCapture && !capturing),
                        )
                    }
                }
                item {
                    SettingsGroup(title = stringResource(CommonR.string.diagnostics_section_timedCapture)) {
                        if (capturing) {
                            SettingsActionRow(
                                label = stringResource(CommonR.string.diagnostics_capture_stopReview),
                                onClick = onStopTimedCapture,
                                caption = stringResource(CommonR.string.diagnostics_capture_runningFooterTv),
                            )
                            SettingsActionRow(
                                label = stringResource(CommonR.string.diagnostics_capture_cancel),
                                onClick = onCancelTimedCapture,
                                destructive = true,
                                caption = stringResource(CommonR.string.diagnostics_capture_runningFooterTv),
                            )
                        } else {
                            SettingsActionRow(
                                label = stringResource(CommonR.string.diagnostics_capture_start),
                                onClick = onStartTimedCapture,
                                enabled = model.canCapture,
                                caption = stringResource(CommonR.string.diagnostics_capture_startFooterTv),
                                modifier = Modifier.dimWhenDisabled(model.canCapture),
                            )
                        }
                    }
                }
                if (state.sentHistory.isNotEmpty()) {
                    item {
                        SettingsGroup(title = stringResource(CommonR.string.diagnostics_section_sentHistory)) {
                            state.sentHistory.take(TvDiagnosticsSentHistoryLimit).forEach { sent ->
                                SettingsInfoRow(
                                    label = sent.shortId,
                                    value = tvFormatShortDateTime(sent.sentAtEpochMs),
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_about_title)) {
                SettingsInfoRow(
                    label = stringResource(CommonR.string.settings_about_version),
                    value = clientVersionLabel(BuildConfig.VERSION_NAME, BuildConfig.BUILD_NUMBER),
                )
                SettingsActionRow(
                    label = stringResource(CommonR.string.settings_about_acknowledgements),
                    onClick = { showAcknowledgements = true },
                    caption = stringResource(CommonR.string.settings_about_acknowledgementsLabel),
                    focusRequester = if (aboutOwnsFirstFocus) firstFocusRequester else null,
                )
                SettingsActionRow(
                    label = privacyPolicyTitle,
                    onClick = { qrModal = privacyPolicyTitle to SettingsAcknowledgements.PRIVACY_POLICY_URL },
                    caption = SettingsAcknowledgements.PRIVACY_POLICY_URL,
                )
                SettingsActionRow(
                    label = sourceCodeTitle,
                    onClick = { qrModal = sourceCodeTitle to SettingsAcknowledgements.SOURCE_CODE_URL },
                    caption = SettingsAcknowledgements.SOURCE_CODE_URL,
                    modifier = Modifier.tvRevealsListContext(viewportPx, belowPx = viewportPx),
                )
            }
        }
    }

    if (state.profileEligible && !state.isChild) {
        when (activePicker) {
            TvDiagnosticsPicker.Destination -> TvSettingsPickerSheet(
                title = stringResource(CommonR.string.diagnostics_row_sendReportsTo),
                options = TvDiagnosticsDestinations.map {
                    PickerOption(it.name, stringResource(tvDiagnosticsDestinationTitle(it)))
                },
                selectedId = state.destinationKind.name,
                onSelect = { id ->
                    activePicker = null
                    TvDiagnosticsDestinations.firstOrNull { it.name == id }?.let(onSetDestination)
                },
                onDismiss = { activePicker = null },
            )
            TvDiagnosticsPicker.Consent -> TvSettingsPickerSheet(
                title = stringResource(CommonR.string.diagnostics_row_crashReports),
                options = tvDiagnosticsConsentOptions(state.allowsAutomaticUpload).map {
                    PickerOption(it.name, stringResource(tvDiagnosticsConsentTitle(it)))
                },
                selectedId = effectiveConsent.name,
                onSelect = { id ->
                    activePicker = null
                    val requested = DiagnosticsConsentMode.entries.firstOrNull { it.name == id }
                        ?: return@TvSettingsPickerSheet
                    if (tvDiagnosticsConsentAction(state.consent, requested).requiresConfirmation) {
                        confirmAlways = true
                    } else {
                        onSetConsent(requested)
                    }
                },
                onDismiss = { activePicker = null },
            )
            null -> Unit
        }

        if (confirmAlways && state.allowsAutomaticUpload) {
            TvSettingsConfirmDialog(
                title = stringResource(CommonR.string.diagnostics_alwaysSend_title),
                message = stringResource(CommonR.string.diagnostics_alwaysSend_tvBody),
                confirmLabel = stringResource(CommonR.string.diagnostics_alwaysSend_action),
                destructive = false,
                onConfirm = {
                    confirmAlways = false
                    onSetConsent(DiagnosticsConsentMode.ALWAYS)
                },
                onDismiss = { confirmAlways = false },
            )
        }
    }

    qrModal?.let { (title, url) ->
        TvUrlQrDialog(
            title = title,
            url = url,
            onDismiss = { qrModal = null },
        )
    }

    if (showAcknowledgements) {
        TvAcknowledgementsDialog(onDismiss = { showAcknowledgements = false })
    }
}

/**
 * Displays a scannable QR code + plain URL for web links on TV (Privacy policy,
 * Source code), since Android TV boxes rarely have a comfortable browser.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvUrlQrDialog(
    title: String,
    url: String,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val closeFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        repeat(TvFrameRelocationMaxAttempts) {
            withFrameNanos { }
            if (closeFocus.claimFocusOrReport(target = "url_qr_dialog", action = "open")) {
                return@LaunchedEffect
            }
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            modifier = Modifier.fillMaxSize().background(TvDialogDefaults.Scrim),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .width(400.dp)
                    .tvDialogSurface()
                    .padding(horizontal = 28.dp, vertical = 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(text = title, style = TvPlayerType.DialogTitle)
                Text(
                    text = stringResource(
                        if (url == SettingsAcknowledgements.SOURCE_CODE_URL) CommonR.string.settings_about_sourceCodeScan
                        else CommonR.string.diagnostics_privacyPolicy_scan,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                QrCodePanel(content = url, size = 160.dp)
                Text(
                    text = url,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                SettingsActionRow(
                    label = stringResource(CommonR.string.common_done),
                    onClick = onDismiss,
                    focusRequester = closeFocus,
                )
            }
        }
    }
}

@Composable
internal fun TvPrivacyPolicyDialog(onDismiss: () -> Unit) {
    TvUrlQrDialog(
        title = stringResource(CommonR.string.diagnostics_privacyPolicy_title),
        url = PRIVACY_POLICY_URL,
        onDismiss = onDismiss,
    )
}

/**
 * TV modal with the third-party service credits, then the open-source licenses,
 * as one document the remote scrolls through (Phone and Tablet split them in two).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvAcknowledgementsDialog(onDismiss: () -> Unit) {
    BackHandler(onBack = onDismiss)
    val closeFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        repeat(TvFrameRelocationMaxAttempts) {
            withFrameNanos { }
            if (closeFocus.claimFocusOrReport(target = "acknowledgements_dialog", action = "open")) {
                return@LaunchedEffect
            }
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // The remote moves from block to block, so a whole block has to fit in
        // the dialog, also with larger text. A dialog has the device's text
        // size, not SiloTvTheme's, so this is read inside it.
        val fontScale = LocalDensity.current.fontScale
        val licenseBlocks = rememberOpenSourceLicenseBlocks(
            linesPerBlock = (14 / fontScale).toInt(),
            columns = (80 / fontScale).toInt(),
        )
        Box(
            modifier = Modifier.fillMaxSize().background(TvDialogDefaults.Scrim),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    // Fits the 80-character lines most license texts use.
                    .width(740.dp)
                    .heightIn(max = 460.dp)
                    .tvDialogSurface()
                    .padding(horizontal = 24.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(CommonR.string.settings_about_acknowledgements),
                    style = TvPlayerType.DialogTitle,
                )
                LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                    item {
                        Text(
                            text = stringResource(CommonR.string.settings_about_servicesHeader).uppercase(),
                            modifier = Modifier.padding(bottom = 10.dp),
                            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.sp),
                            color = TheatreGlassColors.SecondaryText,
                        )
                    }
                    items(SettingsAcknowledgements.serviceCredits, key = { it.name }) { credit ->
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp).focusable(),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = credit.name,
                                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                            )
                            Text(
                                text = stringResource(credit.descriptionRes),
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                                color = TheatreGlassColors.SecondaryText,
                            )
                            credit.extraNotice?.let { notice ->
                                Text(
                                    text = notice,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                                    color = TheatreGlassColors.TertiaryText,
                                )
                            }
                        }
                    }
                    item {
                        Text(
                            text = stringResource(CommonR.string.settings_about_trademarkNotice),
                            modifier = Modifier.padding(bottom = 10.dp).focusable(),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                            color = TheatreGlassColors.TertiaryText,
                        )
                    }
                    item {
                        Column(
                            modifier = Modifier.padding(bottom = 10.dp).focusable(),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(CommonR.string.settings_about_openSourceHeader).uppercase(),
                                style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.sp),
                                color = TheatreGlassColors.SecondaryText,
                            )
                            Text(
                                text = stringResource(CommonR.string.settings_about_openSourceFooter),
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                                color = TheatreGlassColors.SecondaryText,
                            )
                            Text(
                                text = SettingsAcknowledgements.SOURCE_CODE_URL,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp),
                                color = Color.White.copy(alpha = 0.8f),
                            )
                        }
                    }
                    items(licenseBlocks.size) { index ->
                        val block = licenseBlocks[index]
                        Text(
                            text = block.text,
                            modifier = Modifier
                                .padding(top = if (block.startsLicense) 14.dp else 0.dp)
                                .focusable(),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 14.sp,
                                lineHeight = 18.sp,
                                // Full first and last lines, so the blocks read as one text.
                                lineHeightStyle = LineHeightStyle(
                                    LineHeightStyle.Alignment.Center,
                                    LineHeightStyle.Trim.None,
                                ),
                                textDirection = TextDirection.Ltr,
                            ),
                            color = Color.White,
                        )
                    }
                }
                SettingsActionRow(
                    label = stringResource(CommonR.string.common_done),
                    onClick = onDismiss,
                    focusRequester = closeFocus,
                    // The row stops at 560 dp by itself, short of this dialog.
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private enum class TvDiagnosticsPicker { Destination, Consent }

private fun Modifier.dimWhenDisabled(enabled: Boolean): Modifier =
    if (enabled) this else alpha(0.45f)

// ---------------------------------------------------------------------------
// Bringing read-only context into view with the row that owns it
// ---------------------------------------------------------------------------

@Composable
private fun Modifier.tvRevealsListContext(
    viewportPx: Int,
    abovePx: Int = 0,
    belowPx: Int = 0,
): Modifier {
    if (viewportPx <= 0 || (abovePx <= 0 && belowPx <= 0)) return this

    val requester = remember { BringIntoViewRequester() }
    var nodeSize by remember { mutableStateOf(IntSize.Zero) }
    var hasFocus by remember { mutableStateOf(false) }
    val reveal = if (hasFocus) {
        tvListContextReveal(
            nodeHeightPx = nodeSize.height,
            viewportPx = viewportPx,
            abovePx = abovePx,
            belowPx = belowPx,
        )
    } else {
        null
    }

    LaunchedEffect(reveal, nodeSize.width) {
        val target = reveal ?: return@LaunchedEffect
        withFrameNanos { }
        runCatching {
            requester.bringIntoView(
                Rect(
                    left = 0f,
                    top = target.topPx,
                    right = nodeSize.width.toFloat(),
                    bottom = target.bottomPx,
                ),
            )
        }
    }

    return this
        .bringIntoViewRequester(requester)
        .onSizeChanged { nodeSize = it }
        .onFocusEvent { hasFocus = it.hasFocus }
}

/** Vertical extent a focused row asks for, in its own local coordinates. */
internal data class TvListContextReveal(val topPx: Float, val bottomPx: Float)

internal fun tvListContextReveal(
    nodeHeightPx: Int,
    viewportPx: Int,
    abovePx: Int,
    belowPx: Int,
): TvListContextReveal? {
    if (nodeHeightPx <= 0 || viewportPx <= 0) return null
    val room = (viewportPx - nodeHeightPx).coerceAtLeast(0)
    val above = abovePx.coerceIn(0, room)
    val below = belowPx.coerceIn(0, room - above)
    if (above == 0 && below == 0) return null
    return TvListContextReveal(
        topPx = 0f - above,
        bottomPx = (nodeHeightPx + below).toFloat(),
    )
}

internal fun tvDiagnosticsPendingOwnsFirstFocus(pendingCount: Int): Boolean = pendingCount > 0

internal object TvDiagnosticsSurfacePresence {
    private var count by mutableIntStateOf(0)

    val isVisible: Boolean get() = count > 0

    fun enter() {
        count += 1
    }

    fun leave() {
        count = (count - 1).coerceAtLeast(0)
    }
}
