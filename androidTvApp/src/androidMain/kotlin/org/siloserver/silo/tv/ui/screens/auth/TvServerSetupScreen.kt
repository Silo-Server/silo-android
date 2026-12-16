package org.siloserver.silo.tv.ui.screens.auth

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.tv.material3.Text
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.discovery.DiscoveredServer
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.discovery.LanServerDiscovery
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.pairing.PairingCommittedAccount
import org.siloserver.silo.common.pairing.PairingAdvertisement
import org.siloserver.silo.common.pairing.PairingReceiver
import org.siloserver.silo.common.pairing.PairingReceiverStatus
import org.siloserver.silo.common.pairing.TvPairingAdvertiser
import org.siloserver.silo.common.pairing.TvDeviceName
import org.siloserver.silo.common.sync.TvSync
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.common.ui.marquee.MarqueeScene
import org.siloserver.silo.common.ui.marquee.ServerBranding
import org.siloserver.silo.common.ui.marquee.SignInHandoff
import org.siloserver.silo.tv.ui.components.TvHideStockImeOnDispose
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeBody
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButton
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButtonKind
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeErrorText
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeField
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeHeadline
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeScreen
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeStatusChip
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeCard
import org.siloserver.silo.tv.ui.components.rememberTvImeAwareFormScrollState
import org.siloserver.silo.tv.ui.components.tvImeAwareFieldContext
import org.siloserver.silo.common.network.ServerSetupScheme
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvFocusLog
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved

/** QR and nearby discovery share the receiver. Manual setup stays one press away. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvServerSetupScreen(
    onContinueToLogin: (signupEnabled: Boolean) -> Unit,
    onNeedsSetup: () -> Unit,
    /**
     * A phone's session ended after signing in [accounts] (the saved accounts,
     * in the order they signed in). Opens the only one's picker, or Change
     * Account on the first when there are several.
     */
    onPairedAccounts: (accounts: List<PairingCommittedAccount>) -> Unit,
    /** A saved server this TV is still signed in to: straight to its profiles. */
    onSignedIn: () -> Unit,
    viewModel: TvServerSetupViewModel = koinViewModel(),
    discovery: LanServerDiscovery = koinInject(),
) {
    val state by viewModel.uiState.collectAsState()
    // Discover while the QR is visible so the remote path opens with nearby servers.
    LifecycleStartEffect(discovery) {
        discovery.start()
        onStopOrDispose { discovery.stop() }
    }
    val found by discovery.servers.collectAsState()
    LaunchedEffect(Unit) { MarqueeScene.showGeneric() }

    LaunchedEffect(state.navigateTo) {
        when (val dest = state.navigateTo) {
            is TvServerSetupDestination.Setup -> {
                viewModel.onNavigationConsumed()
                onNeedsSetup()
            }
            is TvServerSetupDestination.Login -> {
                viewModel.onNavigationConsumed()
                onContinueToLogin(dest.signupEnabled)
            }
            TvServerSetupDestination.Profiles -> {
                viewModel.onNavigationConsumed()
                onSignedIn()
            }
            null -> Unit
        }
    }

    state.pendingCleartextUrl?.let { origin ->
        AlertDialog(
            onDismissRequest = viewModel::cancelCleartextConnection,
            title = { androidx.compose.material3.Text(stringResource(CommonR.string.setup_cleartext_title)) },
            text = {
                androidx.compose.material3.Text(
                    stringResourceWithNames(CommonR.string.setup_cleartext_body, ServerBranding.hostLabel(origin)),
                )
            },
            confirmButton = {
                TvMarqueeButton(
                    text = stringResource(CommonR.string.setup_cleartext_connect),
                    onClick = viewModel::confirmCleartextConnection,
                    enabled = !state.isLoading,
                )
            },
            dismissButton = {
                TvMarqueeButton(
                    text = stringResource(CommonR.string.common_cancel),
                    onClick = viewModel::cancelCleartextConnection,
                    kind = TvMarqueeButtonKind.Plain,
                )
            },
            containerColor = Color(0xFF1C1C1E),
            titleContentColor = MarqueeColors.Ink,
            textContentColor = MarqueeColors.InkSecondary,
        )
    }

    TvSetupPairing(onPairedAccounts = onPairedAccounts) { leaveAddress ->
        AddressEntry(
            state = state,
            found = found,
            onPickFound = viewModel::connectTo,
            onServerUrlChanged = viewModel::onServerUrlChanged,
            onSchemeSelected = viewModel::onSchemeSelected,
            onPortChanged = viewModel::onPortChanged,
            onToggleAdvancedOptions = viewModel::onToggleAdvancedOptions,
            onConnect = viewModel::onConnectClick,
            // Leaving mid-probe would let a late connect pull the app on.
            onBack = { if (!state.isLoading) leaveAddress() },
        )
    }
}

/** Setup and the Sync sheet share one QR listener and nearby advertiser. */
@Composable
internal fun TvSetupPairing(
    onPairedAccounts: (List<PairingCommittedAccount>) -> Unit,
    onCancel: (() -> Unit)? = null,
    pairingReceiver: PairingReceiver = koinInject(),
    pairingAdvertiser: TvPairingAdvertiser = koinInject(),
    sync: TvSync = koinInject(),
    addressEntry: (@Composable (onBack: () -> Unit) -> Unit)? = null,
) {
    val liveStatus by pairingReceiver.status.collectAsState()
    val isActivePairing = liveStatus.isActivePairing
    var enteringAddress by rememberSaveable { mutableStateOf(false) }

    val connected by sync.qrConnected.collectAsState()
    val code by sync.code.collectAsState()
    val unavailable by sync.codeUnavailable.collectAsState()
    var attempt by remember { mutableStateOf(0) }
    val retry = { attempt += 1 }
    var pairingFinished by remember { mutableStateOf(false) }
    val finishPairing: (List<PairingCommittedAccount>) -> Unit = { accounts ->
        if (!pairingFinished) {
            pairingFinished = true
            SignInHandoff.skipsSingleProfilePicker = true
            onPairedAccounts(accounts)
        }
    }
    // A nearby phone must not displace a viewer entering an address.
    if (!enteringAddress && !pairingFinished) {
        LifecycleStartEffect(pairingAdvertiser) {
            val token = pairingAdvertiser.start(PairingAdvertisement.Setup)
            onStopOrDispose { pairingAdvertiser.stop(token) }
        }
        AdvertiseSyncCode(PairingAdvertisement.Setup, onPaired = finishPairing, sync = sync, retry = attempt)
        BackHandler(enabled = isActivePairing || connected) {
            if (isActivePairing) pairingReceiver.cancelActiveSession() else (onCancel ?: retry)()
        }
    }
    LaunchedEffect(liveStatus) {
        (liveStatus as? PairingReceiverStatus.Completed)?.let { finishPairing(it.accounts) }
    }
    if (pairingFinished || liveStatus is PairingReceiverStatus.Completed) return

    Box(Modifier.fillMaxSize().imePadding()) {
        AnimatedContent(
            targetState = when {
                isActivePairing -> SetupPage.Pairing
                enteringAddress -> SetupPage.Address
                else -> SetupPage.Phone
            },
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "tvServerSetupPage",
        ) { page ->
            when (page) {
                SetupPage.Pairing -> ActivePairingPanel(
                    status = liveStatus,
                    onCancel = pairingReceiver::cancelActiveSession,
                    onAllow = pairingReceiver::allowPendingServer,
                    onDeny = pairingReceiver::denyPendingServer,
                    onUseAlternate = pairingReceiver::useAlternateAddress,
                    onRetryAddress = pairingReceiver::retryPushedAddress,
                )
                SetupPage.Phone -> TvSyncSetupWelcome(
                    code = code,
                    connected = connected,
                    unavailable = unavailable,
                    mode = if (onCancel == null) TvSyncSetupMode.Setup else TvSyncSetupMode.Pairing,
                    onAction = onCancel ?: { if (!connected && !pairingFinished) enteringAddress = true },
                    retry = retry,
                )
                SetupPage.Address -> addressEntry?.invoke { enteringAddress = false }
            }
        }
    }
}

private enum class SetupPage { Phone, Address, Pairing }

/** This TV's name, as the person named it in Android TV settings. */
@Composable
private fun rememberTvName(): String {
    val context = LocalContext.current
    return remember(context) { TvDeviceName.current(context) }
}

/**
 * Lands focus on [requester] for D-pad users once the page is up, and keeps
 * asking for a moment: a request made while the previous page is still
 * fading out can be dropped.
 */
@Composable
internal fun ClaimInitialFocus(requester: FocusRequester, isFocused: () -> Boolean, tag: String) {
    val inputMode = LocalInputModeManager.current.inputMode
    LaunchedEffect(inputMode) {
        // Pointer users click what they want, and in touch mode the claim
        // could not land anyway.
        if (inputMode == InputMode.Touch) return@LaunchedEffect
        val result = requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = requester::requestFocus,
            isFocused = isFocused,
        )
        TvFocusLog.d { "$tag: claim result=$result" }
    }
}

internal enum class TvSyncSetupMode { Setup, Pairing, Renewal }

@Composable
internal fun TvSyncSetupWelcome(
    code: String?,
    connected: Boolean,
    unavailable: Boolean,
    mode: TvSyncSetupMode,
    onAction: () -> Unit,
    retry: () -> Unit,
) {
    val primary = remember { FocusRequester() }
    var primaryFocused by remember { mutableStateOf(false) }
    val setup = mode == TvSyncSetupMode.Setup
    val renewal = mode == TvSyncSetupMode.Renewal
    val actionLabel = when {
        connected -> CommonR.string.common_cancel
        setup -> CommonR.string.sync_useRemote
        renewal -> CommonR.string.common_changeServer
        else -> CommonR.string.common_cancel
    }
    val canRetry = unavailable && !connected
    // Retry can disappear as the relay reconnects. Keep the remote on a live control.
    key(canRetry) { ClaimInitialFocus(primary, { primaryFocused }, "serverSetup.phone") }
    TvMarqueeScreen(
        accessory = { TvMarqueeStatusChip(rememberTvName(), icon = Icons.Outlined.Tv) },
        copy = {
            TvMarqueeHeadline(
                stringResource(if (setup) CommonR.string.setup_phone_headline else CommonR.string.siloSync_showQR),
            )
            TvMarqueeBody(
                stringResource(when {
                    connected && renewal -> CommonR.string.tvPairing_connectedDetailSignin
                    connected -> CommonR.string.tvPairing_connectedDetail
                    renewal -> CommonR.string.sync_pageOpen
                    unavailable -> CommonR.string.sync_tvCodeUnavailable
                    code == null -> CommonR.string.tvSetup_phoneDetail
                    else -> CommonR.string.sync_tvSetupHelp
                }),
                size = 16.sp,
                modifier = Modifier.padding(top = 14.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (!setup && !connected && !unavailable) {
                TvMarqueeStatusChip(
                    text = stringResource(CommonR.string.tvPairing_chip_waiting),
                    showsSpinner = true,
                    modifier = Modifier.padding(top = 14.dp),
                )
            }
            TvMarqueeButton(
                text = stringResource(actionLabel),
                onClick = if (connected && mode != TvSyncSetupMode.Pairing) retry else onAction,
                kind = TvMarqueeButtonKind.Glass,
                icon = if (setup && !connected) Icons.Outlined.Language else null,
                focusRequester = primary,
                modifier = Modifier.padding(top = 26.dp).onFocusChanged { primaryFocused = it.isFocused },
            )
            if (canRetry) {
                TvMarqueeButton(
                    text = stringResource(CommonR.string.common_tryAgain),
                    onClick = retry,
                    kind = TvMarqueeButtonKind.Plain,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        card = { TvSyncCode(code, connected, unavailable, renewal) },
    )
}

@Composable
private fun AddressEntry(
    state: TvServerSetupUiState,
    found: List<DiscoveredServer>,
    onPickFound: (DiscoveredServer) -> Unit,
    onServerUrlChanged: (String) -> Unit,
    onSchemeSelected: (ServerSetupScheme) -> Unit,
    onPortChanged: (String) -> Unit,
    onToggleAdvancedOptions: () -> Unit,
    onConnect: () -> Unit,
    onBack: () -> Unit,
) {
    TvHideStockImeOnDispose()
    BackHandler(onBack = onBack)
    val fieldFocus = remember { FocusRequester() }
    var fieldFocused by remember { mutableStateOf(false) }
    ClaimInitialFocus(fieldFocus, { fieldFocused }, "serverSetup.address")
    // A blank address still answers, with "Please enter a server host."
    val connect = { if (!state.isLoading) onConnect() }
    TvMarqueeScreen(
        copyScroll = rememberTvImeAwareFormScrollState(),
        accessory = { TvMarqueeStatusChip(rememberTvName(), icon = Icons.Outlined.Tv) },
        copy = {
            TvMarqueeHeadline(stringResource(CommonR.string.setup_headline))
            TvMarqueeBody(stringResource(CommonR.string.setup_body), modifier = Modifier.padding(top = 11.dp))
            Box(Modifier.width(380.dp).padding(top = 20.dp).tvImeAwareFieldContext()) {
                TvMarqueeField(
                    value = state.serverUrl,
                    onValueChange = onServerUrlChanged,
                    icon = Icons.Outlined.Language,
                    placeholder = stringResource(CommonR.string.setup_placeholder),
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                    onImeAction = connect,
                    isError = state.error != null,
                    // Fixed while the address is probed, so what's shown is
                    // what's connecting.
                    enabled = !state.isLoading,
                    focusRequester = fieldFocus,
                    onFocusChange = { fieldFocused = it },
                )
            }
            state.error?.let { TvMarqueeErrorText(it.text(), Modifier.width(380.dp).padding(top = 8.dp)) }
            TvMarqueeButton(
                text = stringResource(if (state.showsAdvancedOptions) CommonR.string.setup_advanced_hide else CommonR.string.setup_advanced_show),
                onClick = { if (!state.isLoading) onToggleAdvancedOptions() },
                kind = TvMarqueeButtonKind.Plain,
                compact = true,
                icon = Icons.Outlined.Settings,
                modifier = Modifier.padding(top = 9.dp),
            )
            if (state.showsAdvancedOptions) {
                AdvancedOptions(state, onSchemeSelected, onPortChanged, onSubmit = connect, Modifier.padding(top = 7.dp))
            }
            Text(
                stringResource(
                    if (state.usesCleartext) CommonR.string.setup_cleartext_warning else CommonR.string.tvSignIn_server_httpsNote,
                ),
                color = if (state.usesCleartext) MarqueeColors.Warning else MarqueeColors.InkTertiary,
                fontSize = 14.sp,
                modifier = Modifier.width(380.dp).padding(top = 9.dp),
            )
            Row(Modifier.fillMaxWidth().padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                TvMarqueeButton(
                    text = stringResource(if (state.isLoading) CommonR.string.setup_connecting else CommonR.string.common_connect),
                    onClick = connect,
                    isLoading = state.isLoading,
                )
                TvMarqueeButton(
                    text = stringResource(CommonR.string.common_back),
                    onClick = onBack,
                    kind = TvMarqueeButtonKind.Plain,
                )
            }
        },
        card = {
            TvMarqueeCard {
                if (found.isNotEmpty()) {
                    Text(
                        stringResource(CommonR.string.setup_foundNearby),
                        color = MarqueeColors.Ink,
                        fontSize = 18.sp,
                    )
                    FoundServerRows(found, state, onPickFound, Modifier.padding(top = 12.dp))
                }
                state.discoveryError?.let { TvMarqueeErrorText(it.text(), Modifier.padding(top = 8.dp)) }
                TvMarqueeButton(
                    text = stringResource(CommonR.string.tvSignIn_form_usePhone),
                    onClick = onBack,
                    kind = TvMarqueeButtonKind.Plain,
                    compact = true,
                    modifier = Modifier.padding(top = 12.dp),
                )
                TvSyncSettings()
            }
        },
    )
}

/**
 * Up to two one-press rows for servers found on this network, each showing
 * its name and address. Rows stay enabled while connecting so the focused
 * one keeps focus; the view model ignores repeat presses. Renders nothing
 * until a server is confirmed.
 */
@Composable
private fun FoundServerRows(
    found: List<DiscoveredServer>,
    state: TvServerSetupUiState,
    onPick: (DiscoveredServer) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (found.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(9.dp)) {
        found.take(2).forEach { server ->
            // Keyed by server, so focus stays on the same server when the list re-sorts.
            key(server.serverId) {
                val rowDescription = stringResourceWithNames(CommonR.string.connect_discovery_serverRow, server.name, server.detail)
                TvMarqueeButton(
                    onClick = { onPick(server) },
                    kind = TvMarqueeButtonKind.Glass,
                    isLoading = state.isLoading && state.connectingServerUrl == server.url,
                    modifier = Modifier.semantics { contentDescription = rowDescription },
                ) { ink ->
                    Text(server.name, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        server.detail,
                        color = ink.copy(alpha = 0.62f),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * The protocol to try (Auto, HTTPS, HTTP) and an optional port, as Apple TV's
 * Advanced options. Auto tries HTTPS, then HTTP, then Silo's port 8090.
 */
@Composable
private fun AdvancedOptions(
    state: TvServerSetupUiState,
    onSchemeSelected: (ServerSetupScheme) -> Unit,
    onPortChanged: (String) -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ServerSetupScheme.entries.forEach { scheme ->
            val selected = state.selectedScheme == scheme
            TvMarqueeButton(
                text = scheme.displayLabel(),
                onClick = { if (!state.isLoading) onSchemeSelected(scheme) },
                kind = TvMarqueeButtonKind.Glass,
                compact = true,
                icon = if (selected) Icons.Filled.Check else null,
                modifier = Modifier.semantics { this.selected = selected },
            )
        }
        Box(Modifier.width(130.dp).tvImeAwareFieldContext()) {
            TvMarqueeField(
                value = state.port,
                onValueChange = onPortChanged,
                icon = Icons.Outlined.Tag,
                placeholder = stringResource(CommonR.string.setup_port_placeholder),
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Go,
                onImeAction = onSubmit,
                enabled = !state.isLoading,
            )
        }
    }
}

/** The protocol choice's label; [ServerSetupScheme.label] stays the English name. */
@Composable
private fun ServerSetupScheme.displayLabel(): String = stringResource(
    when (this) {
        ServerSetupScheme.Auto -> CommonR.string.setup_scheme_auto
        ServerSetupScheme.Https -> CommonR.string.setup_scheme_https
        ServerSetupScheme.Http -> CommonR.string.setup_scheme_http
    },
)
