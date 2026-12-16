package org.siloserver.silo.android.ui.screens.auth

import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.activity.compose.BackHandler
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.NavBackStackEntry
import org.siloserver.silo.common.sync.SyncEntry
import org.siloserver.silo.common.sync.hasTransferredKey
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.marquee.MarqueeButton
import org.siloserver.silo.android.ui.components.marquee.MarqueeButtonKind
import org.siloserver.silo.android.ui.components.marquee.MarqueeErrorHaptic
import org.siloserver.silo.android.ui.components.marquee.MarqueeErrorText
import org.siloserver.silo.android.ui.components.marquee.MarqueeHeadline
import org.siloserver.silo.android.ui.components.marquee.MarqueeMetrics
import org.siloserver.silo.android.ui.components.marquee.MarqueeSeparator
import org.siloserver.silo.android.ui.components.marquee.MarqueeStage
import org.siloserver.silo.android.ui.components.marquee.MarqueeTextField
import org.siloserver.silo.android.ui.components.marquee.MarqueeWordmark
import org.siloserver.silo.android.ui.components.marquee.marqueePressHaptic
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.network.ServerSetupScheme
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.discovery.DiscoveredServer
import org.siloserver.silo.common.discovery.LanServerDiscovery
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.common.ui.marquee.MarqueeScene
import org.siloserver.silo.common.ui.marquee.MarqueeScrimStyle
import org.siloserver.silo.common.ui.marquee.MarqueeServerMark
import org.siloserver.silo.common.ui.marquee.ServerBranding
import org.siloserver.silo.common.ui.marquee.ServerBrandingCache
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ServerRegistry

/**
 * First screen when no server is configured: the address field over the
 * brand light, recent servers below it, and protocol and port under
 * "Advanced options" (silo-apple `ServerSetupView`).
 *
 * After validating the server:
 * - If the server needs setup, navigates to [onNavigateToSetup].
 * - A saved server this device is still signed in to goes to [onNavigateToProfiles].
 * - Otherwise navigates to [onNavigateToLogin], indicating whether signup is enabled.
 */
@Composable
fun ServerSetupScreen(
    onNavigateToSetup: () -> Unit,
    onNavigateToLogin: (signupEnabled: Boolean) -> Unit,
    onNavigateToProfiles: () -> Unit,
    /** An address to start from, such as the server an app link named. */
    prefillUrl: String? = null,
    viewModel: ServerSetupViewModel = koinViewModel(),
    serverRegistry: ServerRegistry = koinInject(),
    brandingCache: ServerBrandingCache = koinInject(),
    discovery: LanServerDiscovery = koinInject(),
) {
    val sync = koinInject<org.siloserver.silo.common.sync.PhoneSync>()
    val state by viewModel.uiState.collectAsState()
    val entries by serverRegistry.entries.collectAsState()
    val syncState by sync.state.collectAsState()
    var manual by rememberSaveable(prefillUrl) { mutableStateOf(!prefillUrl.isNullOrBlank()) }
    val accounts by serverRegistry.accounts.collectAsState()
    val resuming = syncState.enabled || syncState.accounts.isNotEmpty()
    val showWelcome = entries.isEmpty() || (resuming && accounts.isEmpty())
    val handle = (LocalViewModelStoreOwner.current as? NavBackStackEntry)?.savedStateHandle
    LaunchedEffect(handle) {
        if (handle == null) return@LaunchedEffect
        handle.getStateFlow("syncConnectServer", false).collect { connect ->
            if (connect) {
                manual = true
                handle["syncConnectServer"] = false
            }
        }
    }
    val landing = !manual && showWelcome
    var transferred by remember(resuming) { mutableStateOf(false) }
    val panel by sync.panelRequest.collectAsState()
    LaunchedEffect(landing, panel, resuming) {
        if (landing && !resuming && panel == null) transferred = sync.hasTransferredKey()
    }
    val canReturnToWelcome = manual && prefillUrl.isNullOrBlank() && showWelcome
    BackHandler(enabled = canReturnToWelcome && !state.isLoading) {
        manual = false
    }
    // Browse only while the screen is on: it stops in the background.
    if (!landing) LifecycleStartEffect(discovery) {
        discovery.start()
        onStopOrDispose { discovery.stop() }
    }
    val found by discovery.servers.collectAsState()
    val recents = remember(entries) { entries.sortedByDescending { it.lastUsedAtEpochMs }.take(3) }
    var fieldFocused by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { MarqueeScene.showGeneric() }
    LaunchedEffect(prefillUrl) {
        prefillUrl?.takeIf { it.isNotBlank() }?.let(viewModel::prefill)
    }

    // React to navigation events produced by the ViewModel.
    LaunchedEffect(state.navigateTo) {
        when (val dest = state.navigateTo) {
            is ServerSetupDestination.Setup -> {
                viewModel.onNavigationConsumed()
                onNavigateToSetup()
            }

            is ServerSetupDestination.Login -> {
                viewModel.onNavigationConsumed()
                onNavigateToLogin(dest.signupEnabled)
            }

            ServerSetupDestination.Profiles -> {
                viewModel.onNavigationConsumed()
                onNavigateToProfiles()
            }

            null -> Unit
        }
    }
    MarqueeErrorHaptic(state.error)
    MarqueeErrorHaptic(state.discoveryError)

    var showAdvanced by rememberSaveable { mutableStateOf(false) }

    state.pendingCleartextUrl?.let { origin ->
        SiloConfirmDialog(
            title = stringResource(CommonR.string.setup_cleartext_title),
            body = stringResourceWithNames(CommonR.string.setup_cleartext_body, ServerBranding.hostLabel(origin)),
            confirmLabel = stringResource(CommonR.string.setup_cleartext_connect),
            destructive = false,
            confirmEnabled = !state.isLoading,
            onConfirm = viewModel::confirmCleartextConnection,
            onDismiss = viewModel::cancelCleartextConnection,
        )
    }

    MarqueeStage(
        scrim = MarqueeScrimStyle.Bottom,
        frostStart = 0.30f,
        topBar = { MarqueeWordmark() },
    ) {
        if (landing) {
            MarqueeHeadline(
                title = stringResource(if (transferred) CommonR.string.siloSync_welcomeBack else CommonR.string.siloSync_welcomeTitle),
                lead = stringResource(if (transferred) CommonR.string.siloSync_transferredHelp else CommonR.string.siloSync_welcomeBody),
            )
            if (transferred) {
                MarqueeButton(
                    text = stringResource(CommonR.string.sync_continueScreenLock),
                    onClick = { sync.showPanel(SyncEntry.Transferred) },
                    modifier = Modifier.padding(top = 22.dp),
                )
            }
            if (resuming) {
                MarqueeButton(
                    text = stringResource(CommonR.string.siloSync_restoreAccounts),
                    onClick = { sync.showPanel(SyncEntry.Restore) },
                    modifier = Modifier.padding(top = 22.dp),
                )
            }
            MarqueeButton(
                text = stringResource(CommonR.string.sync_connectServer),
                kind = if (resuming || transferred) MarqueeButtonKind.Glass else MarqueeButtonKind.Primary,
                onClick = { manual = true },
                modifier = Modifier.padding(top = if (resuming || transferred) 12.dp else 22.dp),
            )
            if (resuming) {
                androidx.compose.material3.TextButton(
                    onClick = { sync.showPanel(if (syncState.enabled) SyncEntry.Settings else SyncEntry.More) },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) { Text(stringResource(CommonR.string.sync_moreSignInOptions), color = MarqueeColors.Ink) }
            } else {
                MarqueeButton(
                    text = stringResource(CommonR.string.siloSync_signIn),
                    icon = Icons.Outlined.Key,
                    kind = MarqueeButtonKind.Glass,
                    onClick = { sync.showPanel(SyncEntry.Restore) },
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
            return@MarqueeStage
        }
        MarqueeHeadline(title = stringResource(CommonR.string.setup_connectHeadline), lead = stringResource(CommonR.string.setup_body))
        if (resuming && showWelcome) {
            MarqueeButton(
                text = stringResource(CommonR.string.siloSync_restoreAccounts),
                onClick = { sync.showPanel(SyncEntry.Restore) },
                modifier = Modifier.padding(top = 16.dp),
            )
        }
        androidx.compose.material3.TextButton(
            onClick = { sync.showPanel(SyncEntry.Join) },
            enabled = !state.isLoading,
        ) { Text(stringResource(CommonR.string.sync_scan), color = MarqueeColors.Ink) }
        MarqueeTextField(
            value = state.serverUrl,
            onValueChange = viewModel::onServerUrlChanged,
            icon = Icons.Outlined.Language,
            placeholder = stringResource(CommonR.string.setup_placeholder),
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Go,
            onImeAction = viewModel::onConnectClick,
            showsClearButton = true,
            isError = state.error != null,
            modifier = Modifier
                .padding(top = 20.dp)
                .onFocusChanged { fieldFocused = it.hasFocus },
        )

        state.error?.let { error ->
            MarqueeErrorText(error.text(), Modifier.padding(top = 10.dp, start = 4.dp))
        }
        if (state.usesCleartext && state.error == null) {
            Text(
                stringResource(CommonR.string.setup_cleartext_warning),
                color = MarqueeColors.Warning,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 10.dp, start = 4.dp),
            )
        }

        AdvancedOptions(
            expanded = showAdvanced,
            onToggle = { showAdvanced = !showAdvanced },
            enabled = !state.isLoading,
            scheme = state.selectedScheme,
            onSchemeSelected = viewModel::onSchemeSelected,
            port = state.port,
            onPortChanged = viewModel::onPortChanged,
            modifier = Modifier.padding(top = 12.dp),
        )

        // Found servers and recents are for picking before typing; while the
        // address field has the keyboard, the field and Continue need the room.
        // The found list renders nothing until something is confirmed, so a
        // network without servers (or without multicast) looks unchanged.
        if (!fieldFocused) {
            if (found.isNotEmpty()) {
                Text(
                    stringResource(CommonR.string.setup_foundNearby),
                    color = MarqueeColors.InkSecondary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 22.dp, start = 2.dp, bottom = 10.dp),
                )
                FoundServers(
                    servers = found.take(4),
                    connectingUrl = state.connectingServerUrl.takeIf { state.isLoading },
                    enabled = !state.isLoading,
                    onPick = viewModel::connectTo,
                )
            }
            state.discoveryError?.let { error ->
                MarqueeErrorText(error.text(), Modifier.padding(top = 10.dp, start = 4.dp))
            }
        }

        if (recents.isNotEmpty() && !fieldFocused) {
            Text(
                stringResource(CommonR.string.setup_recent),
                color = MarqueeColors.InkSecondary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 22.dp, start = 2.dp, bottom = 10.dp),
            )
            RecentServers(
                servers = recents,
                brandingCache = brandingCache,
                enabled = !state.isLoading,
                onPick = { server ->
                    viewModel.useRecent(server.url)
                    viewModel.onConnectClick()
                },
            )
        }

        MarqueeButton(
            text = stringResource(if (state.isLoading) CommonR.string.setup_connecting else CommonR.string.setup_continue),
            onClick = viewModel::onConnectClick,
            isLoading = state.isLoading,
            enabled = !state.isLoading,
            modifier = Modifier.padding(top = 22.dp),
        )
        androidx.compose.material3.TextButton(
            onClick = { if (canReturnToWelcome) manual = false else sync.showPanel() },
            enabled = !state.isLoading,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        ) {
            Text(stringResource(if (canReturnToWelcome) CommonR.string.common_back else CommonR.string.sync_title), color = MarqueeColors.Ink)
        }
    }
}

@Composable
private fun AdvancedOptions(
    expanded: Boolean,
    onToggle: () -> Unit,
    enabled: Boolean,
    scheme: ServerSetupScheme,
    onSchemeSelected: (ServerSetupScheme) -> Unit,
    port: String,
    onPortChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().animateContentSize()) {
        val chevron by animateFloatAsState(if (expanded) 180f else 0f, label = "advancedChevron")
        val interaction = remember { MutableInteractionSource() }
        val toggleState = stringResource(if (expanded) CommonR.string.setup_advanced_expanded else CommonR.string.setup_advanced_collapsed)
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = enabled, role = Role.Button, interactionSource = interaction, indication = null, onClick = onToggle)
                .marqueePressHaptic(interaction)
                .semantics { stateDescription = toggleState }
                .padding(start = 4.dp, end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Settings, contentDescription = null, tint = MarqueeColors.InkSecondary, modifier = Modifier.size(16.dp))
            Text(stringResource(CommonR.string.setup_advanced_show), color = MarqueeColors.InkSecondary, fontSize = 14.sp)
            Icon(
                Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = MarqueeColors.InkSecondary,
                modifier = Modifier.size(16.dp).rotate(chevron),
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val shape = RoundedCornerShape(MarqueeMetrics.FieldCorner)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(Color.White.copy(alpha = 0.07f))
                        .border(1.dp, Color.White.copy(alpha = 0.12f), shape),
                ) {
                    Row(
                        Modifier.fillMaxWidth().height(MarqueeMetrics.FieldHeight).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(CommonR.string.setup_protocol_field), color = MarqueeColors.Ink, fontSize = MarqueeMetrics.FieldFont, modifier = Modifier.weight(1f))
                        SegmentedPicker(
                            options = ServerSetupScheme.entries,
                            selected = scheme,
                            label = { schemeLabel(it) },
                            onSelect = onSchemeSelected,
                        )
                    }
                    MarqueeSeparator()
                    Row(
                        Modifier.fillMaxWidth().height(MarqueeMetrics.FieldHeight).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val portLabel = stringResource(CommonR.string.setup_port_field)
                        Text(portLabel, color = MarqueeColors.Ink, fontSize = MarqueeMetrics.FieldFont, modifier = Modifier.weight(1f))
                        Box(Modifier.width(120.dp), contentAlignment = Alignment.CenterEnd) {
                            if (port.isEmpty()) {
                                Text(stringResource(CommonR.string.setup_port_auto), color = MarqueeColors.InkTertiary, fontSize = MarqueeMetrics.FieldFont)
                            }
                            BasicTextField(
                                value = port,
                                onValueChange = onPortChanged,
                                singleLine = true,
                                textStyle = TextStyle(color = MarqueeColors.Ink, fontSize = MarqueeMetrics.FieldFont, textAlign = TextAlign.End),
                                cursorBrush = SolidColor(Color(0xFF0A84FF)),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                                modifier = Modifier.fillMaxWidth().semantics { contentDescription = portLabel },
                            )
                        }
                    }
                }
                Text(
                    stringResource(CommonR.string.setup_advanced_hint),
                    color = MarqueeColors.InkTertiary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
    }
}

/** The protocol picker's label for [scheme]. */
@Composable
private fun schemeLabel(scheme: ServerSetupScheme): String = stringResource(
    when (scheme) {
        ServerSetupScheme.Auto -> CommonR.string.setup_scheme_auto
        ServerSetupScheme.Https -> CommonR.string.setup_scheme_https
        ServerSetupScheme.Http -> CommonR.string.setup_scheme_http
    },
)

/** A small iOS-style segmented control. */
@Composable
private fun <T> SegmentedPicker(options: List<T>, selected: T, label: @Composable (T) -> String, onSelect: (T) -> Unit) {
    Row(
        Modifier
            .width(190.dp)
            .height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(Color.White.copy(alpha = 0.10f))
            .padding(2.dp),
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            Box(
                Modifier
                    .weight(1f)
                    .height(28.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (isSelected) Color.White.copy(alpha = 0.28f) else Color.Transparent)
                    .clickable(role = Role.RadioButton) { onSelect(option) },
                contentAlignment = Alignment.Center,
            ) {
                // Steps down from 13sp when a translated label is wider than its
                // segment ("Automático"), instead of being cut.
                BasicText(
                    label(option),
                    style = LocalTextStyle.current.merge(
                        TextStyle(
                            color = MarqueeColors.Ink,
                            fontSize = 13.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                    ),
                    maxLines = 1,
                    autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 13.sp, stepSize = 0.5.sp),
                )
            }
        }
    }
}

@Composable
private fun RecentServers(
    servers: List<ServerEntry>,
    brandingCache: ServerBrandingCache,
    enabled: Boolean,
    onPick: (ServerEntry) -> Unit,
) {
    ServerPickerList {
        servers.forEachIndexed { index, server ->
            if (index > 0) MarqueeSeparator()
            ServerPickerRow(
                name = server.displayName,
                markName = server.fetchedName,
                markUrl = brandingCache.branding(server.url)?.markUrl,
                detail = ServerBranding.hostLabel(server.url),
                enabled = enabled,
                onClick = { onPick(server) },
            )
        }
    }
}

/** Servers [LanServerDiscovery] found, in the Recent list's rows. */
@Composable
private fun FoundServers(
    servers: List<DiscoveredServer>,
    connectingUrl: String?,
    enabled: Boolean,
    onPick: (DiscoveredServer) -> Unit,
) {
    ServerPickerList {
        servers.forEachIndexed { index, server ->
            if (index > 0) MarqueeSeparator()
            ServerPickerRow(
                name = server.name,
                markName = server.name,
                markUrl = null,
                detail = server.detail,
                enabled = enabled,
                isConnecting = server.url == connectingUrl,
                onClick = { onPick(server) },
            )
        }
    }
}

/** The rounded card of server rows used by Recent and the found servers. */
@Composable
private fun ServerPickerList(content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color.White.copy(alpha = 0.07f))
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape),
    ) {
        content()
    }
}

/** One server in a [ServerPickerList]: its mark, name and address. */
@Composable
private fun ServerPickerRow(
    name: String,
    markName: String?,
    markUrl: String?,
    detail: String,
    enabled: Boolean,
    onClick: () -> Unit,
    isConnecting: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val connecting = stringResource(CommonR.string.setup_connectingState)
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, interactionSource = interaction, indication = null, onClick = onClick)
            .marqueePressHaptic(interaction)
            .semantics {
                contentDescription = "$name, $detail"
                if (isConnecting) stateDescription = connecting
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MarqueeServerMark(name = markName, imageUrl = markUrl, size = 40.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                name,
                color = MarqueeColors.Ink,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(detail, color = MarqueeColors.InkTertiary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (isConnecting) {
            CircularProgressIndicator(color = MarqueeColors.Ink, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
        } else {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MarqueeColors.InkTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
