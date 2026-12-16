package org.siloserver.silo.tv.ui.screens.auth

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.pairing.PairingReceiver
import org.siloserver.silo.common.pairing.PairingReceiverStatus
import org.siloserver.silo.common.pairing.TvPairingAdvertiser
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.common.ui.marquee.MarqueeScene
import org.siloserver.silo.common.ui.marquee.marqueeShake
import org.siloserver.silo.common.ui.marquee.SignInHandoff
import org.siloserver.silo.model.auth.SignInProvider
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeBody
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButton
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButtonKind
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeCard
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeCardSymbol
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeCodeTiles
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeErrorText
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeField
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeHeadline
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeMetrics
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeScreen
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeServerCard
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeStatusChip
import org.siloserver.silo.tv.ui.components.marquee.TvUsePhoneCard
import org.siloserver.silo.tv.ui.components.marquee.rememberTvActiveServer
import org.siloserver.silo.tv.ui.components.rememberTvImeAwareFormScrollState
import org.siloserver.silo.tv.ui.components.tvImeAwareFieldContext
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvFocusLog
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved

/**
 * TV sign-in: every way in is visible at once — scan the QR, type
 * `<host>/activate` and the code, or open Silo on a nearby phone — with the
 * password one click away. One copy deck with Apple TV (server spec "TV
 * device sign-in UX"). The code renews itself while the screen is visible;
 * there is no countdown. When the TV reached the server through a network
 * provider such as Tailscale, "Continue as <owner>" leads and takes focus:
 * one press signs in, and every other way in stays.
 *
 * TOP-anchored so the username/password fields stay above the on-screen IME:
 * on Android TV the soft keyboard eats the lower half of the viewport.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvLoginScreen(
    onLoginSuccess: () -> Unit,
    onCreateAccount: () -> Unit = {},
    onChangeServer: () -> Unit = {},
    signupEnabled: Boolean = false,
    sessionExpired: Boolean = false,
    /** The saved account being signed in again: the password form opens with it filled in. */
    prefillUsername: String? = null,
    viewModel: TvLoginViewModel = koinViewModel(parameters = { parametersOf(sessionExpired) }),
    pairingReceiver: PairingReceiver = koinInject(),
    pairingAdvertiser: TvPairingAdvertiser = koinInject(),
) {
    val state by viewModel.uiState.collectAsState()
    // Track visibility even while the vault checks an expired account.
    // A late ordinary login must wait for the screen to return before polling.
    LifecycleStartEffect(viewModel) {
        viewModel.onStart()
        onStopOrDispose { viewModel.onStop() }
    }
    if (state.pairingRequired != false) {
        if (state.pairingRequired == true) {
            // A renewal can sign in only this saved membership. Keep its
            // receiver restricted even though it shares setup's QR and focus.
            val sync = koinInject<org.siloserver.silo.common.sync.TvSync>()
            val code by sync.code.collectAsState()
            val connected by sync.qrConnected.collectAsState()
            val unavailable by sync.codeUnavailable.collectAsState()
            var attempt by remember { mutableIntStateOf(0) }
            val retry = { attempt += 1 }
            BackHandler(enabled = connected, onBack = retry)
            AdvertiseSyncCode(
                advertisement = org.siloserver.silo.common.pairing.PairingAdvertisement.Setup,
                renewal = requireNotNull(viewModel.expiredAccount),
                sync = sync,
                retry = attempt,
                onPaired = {
                    SignInHandoff.skipsSingleProfilePicker = true
                    onLoginSuccess()
                },
            )
            TvSyncSetupWelcome(
                code = code,
                connected = connected,
                unavailable = unavailable,
                mode = TvSyncSetupMode.Renewal,
                onAction = { viewModel.onChangeServer(onChangeServer) },
                retry = retry,
            )
        }
        return
    }
    val device by viewModel.deviceSignIn.collectAsState()
    val advertisement by viewModel.pairingAdvertisement.collectAsState()
    val pairingStatus by pairingReceiver.status.collectAsState()
    val sync = if (advertisement != null) koinInject<org.siloserver.silo.common.sync.TvSync>() else null
    val pairLink = sync?.code?.collectAsState()?.value
    val qrConnected = sync?.qrConnected?.collectAsState()?.value == true
    var useApp by remember(advertisement) { mutableStateOf(false) }
    val usernameFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val usePasswordFocus = remember { FocusRequester() }
    val changeServerFocus = remember { FocusRequester() }
    val actionFocus = remember { FocusRequester() }
    val signInFocus = remember { FocusRequester() }
    val createAccountFocus = remember { FocusRequester() }
    val backToPhoneFocus = remember { FocusRequester() }
    val formChangeServerFocus = remember { FocusRequester() }
    val networkFocus = remember { FocusRequester() }
    val formScrollState = rememberTvImeAwareFormScrollState()

    // Phone-first IA (mirrors tvOS TVLoginView): the device code leads, and the
    // username/password form is one focus-step away. A server without device
    // sign-in goes straight to the form.
    var showPasswordForm by remember { mutableStateOf(false) }
    // An OIDC-only server (local passwords off, no directory) takes no
    // password from this TV: device sign-in alone.
    val passwordFormVisible = (showPasswordForm || device.passwordOnly) && state.passwordAvailable
    // Password sign-in turned off while the form was open (the options are
    // re-read on return to this screen): the TV falls back to the code, and
    // the form doesn't come back by itself if passwords are turned on again.
    LaunchedEffect(state.passwordAvailable) {
        if (!state.passwordAvailable) showPasswordForm = false
    }
    // Sign in again for a saved account: its username is already known.
    LaunchedEffect(prefillUsername) {
        val username = prefillUsername?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        if (state.username.isBlank()) viewModel.onUsernameChanged(username)
        showPasswordForm = true
    }

    // A signed-out TV advertises st=login with its server's identity so a
    // nearby phone that holds the same server can sign it in (#419). Only
    // while the screen is visible, like polling: nobody can answer the
    // consent prompt of a TV in the background.
    LifecycleStartEffect(advertisement) {
        val token = advertisement?.let(pairingAdvertiser::start)
        onStopOrDispose { token?.let(pairingAdvertiser::stop) }
    }
    val isActivePairing = pairingStatus.isActivePairing

    // The sign-in screen and a nearby phone's session can both finish the
    // same sign-in; route on once.
    var routed by remember { mutableStateOf(false) }
    val routeOnce = {
        if (!routed) {
            routed = true
            // A one-profile household with no PIN goes straight to Home.
            SignInHandoff.skipsSingleProfilePicker = true
            onLoginSuccess()
        }
    }
    if (!passwordFormVisible && !routed) {
        advertisement?.let { AdvertiseSyncCode(it, onPaired = { routeOnce() }) }
    }
    LaunchedEffect(pairingStatus) {
        if (pairingStatus is PairingReceiverStatus.Completed) {
            routeOnce()
        }
    }

    LaunchedEffect(state.loginSuccess) {
        if (state.loginSuccess) {
            // A nearby phone that approved this code still has to hear the
            // result and say done; leaving first closes its session, which it
            // reports as a failure. Bound the wait in case the phone goes quiet.
            val settled = withTimeoutOrNull(NEARBY_RESULT_WAIT_MS) {
                pairingReceiver.status.first {
                    it !is PairingReceiverStatus.AwaitingApproval && it !is PairingReceiverStatus.SignedIn
                }
            }
            // Consumed only now: it is this effect's key, so clearing it
            // before the wait would cancel the wait and the fallback route.
            viewModel.onLoginSuccessConsumed()
            if (settled !is PairingReceiverStatus.Completed) routeOnce()
        }
    }

    // "Use your phone instead" returns to a fresh code, not one that may have
    // gone stale behind the form.
    val backToPhone = {
        showPasswordForm = false
        viewModel.restartDeviceLogin()
    }
    // Back steps out of the password form and the nearby-phone panel instead
    // of leaving the app.
    // A saved account's sign-in again opens on its form; Back leaves it for
    // the screen it came from (Change Account) rather than the code view.
    BackHandler(
        enabled = passwordFormVisible && !device.passwordOnly && !isActivePairing && prefillUsername.isNullOrBlank(),
        onBack = backToPhone,
    )
    BackHandler(enabled = isActivePairing, onBack = pairingReceiver::cancelActiveSession)

    // A server without device sign-in opens on the password form, so
    // "Continue as …" shows there too, above the fields (Apple TV parity).
    // It has its own focus key there, so focus is claimed again when the
    // button moves from the code screen into the form.
    val networkInForm = device.passwordOnly && state.networkProvider != null
    val networkKey = if (passwordFormVisible) "formNetwork" else "network"
    // "Continue as …" is the one-press way in, so it takes focus whenever the
    // server offers it, unless it was refused and the code needs the person:
    // then that recovery action leads again.
    val networkLeads = state.networkProvider != null &&
        (state.networkError == null || !device.status.actionTakesFocus())

    // After "Continue as …", focus moves to the state's action when the code
    // needs the person ("Try again" / "Show a new code"), to "Change server"
    // when only that helps, otherwise to the one local action, "Sign in with a
    // password". "Can't reach" and "Too many requests" keep retrying by
    // themselves, so their "Try again" doesn't take focus (Apple TV parity).
    val focusTarget = when {
        passwordFormVisible -> if (networkInForm && networkLeads) networkKey else "username"
        networkLeads -> networkKey
        device.status.actionTakesFocus() -> "action"
        device.status == TvSignInStatus.UpdateRequired -> "changeServer"
        device.status == TvSignInStatus.Unreachable || device.status == TvSignInStatus.TooManyRequests -> null
        state.passwordAvailable -> "usePassword"
        else -> "changeServer"
    }
    // Which claim target holds focus. Checking "the screen has focus" is not
    // enough: after a state change focus is still on the old button, and the
    // claim must move it to the state's action.
    var focusedKey by remember { mutableStateOf<String?>(null) }
    val trackFocus: (String) -> Modifier = { key ->
        Modifier.onFocusChanged { state ->
            if (state.hasFocus) focusedKey = key else if (focusedKey == key) focusedKey = null
        }
    }
    val inputMode = LocalInputModeManager.current.inputMode
    LaunchedEffect(focusTarget, inputMode, isActivePairing) {
        // Touch/mouse exception: nothing is auto-focused for pointer users
        // (product call 2026-08-14) — a programmatic claim on a text field in
        // touch mode pops the IME, and buttons refuse focus in touch mode.
        if (inputMode == InputMode.Touch || isActivePairing || focusTarget == null) {
            TvFocusLog.d { "login: claim skipped (touch=${inputMode == InputMode.Touch}, pairing=$isActivePairing, target=$focusTarget)" }
            return@LaunchedEffect
        }
        val target = when (focusTarget) {
            "username" -> usernameFocus
            "network", "formNetwork" -> networkFocus
            "action" -> actionFocus
            "changeServer" -> changeServerFocus
            else -> usePasswordFocus
        }
        TvFocusLog.d { "login: claiming $focusTarget (mode=$inputMode)" }
        val result = requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = target::requestFocus,
            isFocused = { focusedKey == focusTarget },
        )
        TvFocusLog.d { "login: claim result=$result" }
    }

    val changeServer = { viewModel.onChangeServer(onLeft = onChangeServer) }
    val serverName = state.serverName ?: state.serverHost.orEmpty()
    val network = state.networkProvider?.let { provider ->
        NetworkSignInAction(
            provider = provider,
            busy = state.networkBusy,
            error = state.networkError?.message(providerName = null, externalName = provider.displayName),
            focusRequester = networkFocus,
            focusTracking = trackFocus(networkKey),
            onClick = viewModel::onNetworkSignInClick,
        )
    }

    val server = rememberTvActiveServer()
    LaunchedEffect(Unit) {
        MarqueeScene.focus = MarqueeScene.Focus.Account
        MarqueeScene.personalTint = null
    }
    val displayName = server?.name ?: serverName
    // No code and no password on this server: "Continue as …" stands alone.
    val networkOnly = device.passwordOnly && !state.passwordAvailable && network != null

    Box(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        if (routed || pairingStatus is PairingReceiverStatus.Completed) return@Box
        if (isActivePairing) {
            ActivePairingPanel(
                status = pairingStatus,
                onCancel = pairingReceiver::cancelActiveSession,
                onAllow = pairingReceiver::allowPendingServer,
                onDeny = pairingReceiver::denyPendingServer,
                onUseAlternate = pairingReceiver::useAlternateAddress,
                onRetryAddress = pairingReceiver::retryPushedAddress,
                signIn = true,
            )
            return@Box
        }

        val notices: @Composable () -> Unit = {
            if (state.sessionExpired && displayName.isNotBlank()) {
                TvMarqueeStatusChip(
                    stringResource(CommonR.string.tvSignIn_sessionExpired, displayName),
                    icon = Icons.Outlined.ErrorOutline,
                    modifier = Modifier.padding(bottom = 15.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            // A password refused because password sign-in is off closes the
            // form, the only place its error shows: say it here instead.
            if (state.passwordTurnedOff) {
                TvMarqueeStatusChip(
                    stringResource(CommonR.string.tvSignIn_error_localLoginDisabled),
                    icon = Icons.Outlined.ErrorOutline,
                    modifier = Modifier.padding(bottom = 15.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            TvMarqueeServerCard(
                name = displayName,
                address = server?.hostLabel ?: state.serverHost.orEmpty(),
                markUrl = server?.branding?.markUrl,
                secure = server?.isSecure ?: false,
            )
        }

        when {
            passwordFormVisible -> PasswordScreen(
                state = state,
                passwordOnly = device.passwordOnly,
                serverName = displayName,
                notices = notices,
                usernameFocus = usernameFocus,
                usernameFocusTracking = trackFocus("username"),
                passwordFocus = passwordFocus,
                signInFocus = signInFocus,
                createAccountFocus = createAccountFocus,
                backToPhoneFocus = backToPhoneFocus,
                changeServerFocus = formChangeServerFocus,
                onUsernameChanged = viewModel::onUsernameChanged,
                onPasswordChanged = viewModel::onPasswordChanged,
                onLoginClick = viewModel::onLoginClick,
                signupEnabled = signupEnabled,
                onCreateAccount = onCreateAccount,
                onBackToPhone = backToPhone,
                onChangeServer = changeServer,
                network = network.takeIf { networkInForm },
            )

            networkOnly -> TvMarqueeScreen(
                copy = {
                    notices()
                    TvMarqueeHeadline(stringResource(CommonR.string.tvSignIn_title, displayName), Modifier.padding(top = 22.dp))
                    network?.let { NetworkSignInButton(it, below = changeServerFocus, modifier = Modifier.padding(top = 20.dp)) }
                    TvMarqueeButton(
                        text = stringResource(CommonR.string.common_changeServer),
                        onClick = changeServer,
                        kind = TvMarqueeButtonKind.Plain,
                        focusRequester = changeServerFocus,
                        modifier = Modifier
                            .padding(top = 15.dp)
                            .then(trackFocus("changeServer"))
                            .focusProperties { network?.let { up = it.focusRequester } },
                    )
                },
                card = {
                    TvMarqueeCard {
                        TvMarqueeCardSymbol(Icons.Outlined.Lan)
                        Text(
                            stringResource(CommonR.string.tvSignIn_network_noCodeTitle),
                            color = MarqueeColors.Ink,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 17.dp),
                        )
                        TvMarqueeBody(
                            network?.provider?.displayName?.let { provider ->
                                stringResourceWithNames(CommonR.string.tvSignIn_network_noCodeBody, displayName, provider)
                            } ?: stringResourceWithNames(CommonR.string.tvSignIn_network_noCodeBodyGeneric, displayName),
                            size = 14.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 7.dp),
                        )
                    }
                },
            )

            else -> TvMarqueeScreen(
                copy = {
                    notices()
                    TvMarqueeHeadline(stringResource(CommonR.string.tvSignIn_title, displayName), Modifier.padding(top = 22.dp))
                    if (network != null) {
                        NetworkSignInButton(
                            action = network,
                            // The copy between holds nothing focusable: name the way down.
                            below = codeActionBelowNetwork(device.status, state.passwordAvailable, actionFocus, usePasswordFocus, changeServerFocus),
                            modifier = Modifier.padding(top = 16.dp),
                        )
                        Text(
                            stringResource(CommonR.string.tvSignIn_network_orPhone),
                            color = MarqueeColors.InkTertiary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(top = 15.dp),
                        )
                    }
                    val activate = device.code?.activateText ?: state.serverActivateText.orEmpty()
                    TvMarqueeBody(
                        // A decline withdraws the code, so there is nothing left to scan.
                        if (qrConnected) {
                            stringResource(CommonR.string.tvPairing_connectedDetailSignin)
                        } else if (useApp && pairLink != null && device.code != null) {
                            stringResource(CommonR.string.sync_tvSetupHelp)
                        } else if (device.status == TvSignInStatus.Denied) {
                            stringResource(CommonR.string.tvSignIn_declinedLead)
                        } else {
                            if (activate.isBlank()) {
                                stringResource(CommonR.string.tvSignIn_leadNoPage)
                            } else {
                                stringResourceWithNames(CommonR.string.tvSignIn_lead, activate)
                            }
                        },
                        modifier = Modifier.padding(top = if (network == null) 13.dp else 6.dp),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 12.dp),
                    ) {
                        Icon(Icons.Outlined.PhoneAndroid, contentDescription = null, tint = MarqueeColors.InkTertiary, modifier = Modifier.size(13.dp))
                        Text(stringResource(CommonR.string.tvSignIn_nearbyHint), color = MarqueeColors.InkTertiary, fontSize = 14.sp)
                    }
                    CodeActions(
                        status = device.status,
                        showPasswordAction = state.passwordAvailable,
                        network = network,
                        actionFocus = actionFocus,
                        actionTracking = trackFocus("action"),
                        usePasswordFocus = usePasswordFocus,
                        usePasswordTracking = trackFocus("usePassword"),
                        changeServerFocus = changeServerFocus,
                        changeServerTracking = trackFocus("changeServer"),
                        onAction = viewModel::restartDeviceLogin,
                        // The form would hide "Signing in…" while "Continue as …"
                        // waits, and its Sign in would do nothing until then.
                        onUsePassword = { if (!state.networkBusy) showPasswordForm = true },
                        onChangeServer = changeServer,
                        modifier = Modifier.padding(top = 24.dp),
                    )
                },
                card = {
                    TvMarqueeCard {
                        if (qrConnected) {
                            Text(stringResource(CommonR.string.tvPairing_chip_connected), color = MarqueeColors.Ink)
                        } else {
                            CodeCard(device, state.serverHost.orEmpty(), pairLink, useApp) { useApp = !useApp }
                        }
                    }
                },
            )
        }
    }
}

/** Where Down from "Continue as …" lands on the code screen: the first local action. */
private fun codeActionBelowNetwork(
    status: TvSignInStatus,
    passwordAvailable: Boolean,
    actionFocus: FocusRequester,
    usePasswordFocus: FocusRequester,
    changeServerFocus: FocusRequester,
): FocusRequester = when {
    status.action() != null -> actionFocus
    passwordAvailable && status != TvSignInStatus.UpdateRequired -> usePasswordFocus
    else -> changeServerFocus
}

/** The "Try again" / "Show a new code" action a status offers, if any. */
private fun TvSignInStatus.action(): Int? = when (this) {
    TvSignInStatus.CouldntFinish,
    TvSignInStatus.Failed,
    TvSignInStatus.Unreachable,
    TvSignInStatus.TooManyRequests,
    -> CommonR.string.common_tryAgain
    TvSignInStatus.Denied,
    TvSignInStatus.Paused,
    -> CommonR.string.tvSignIn_action_newCode
    else -> null
}

/** States that wait for the person, so their action takes focus. */
private fun TvSignInStatus.actionTakesFocus(): Boolean = when (this) {
    TvSignInStatus.CouldntFinish,
    TvSignInStatus.Denied,
    TvSignInStatus.Paused,
    TvSignInStatus.Failed,
    -> true
    else -> false
}

/**
 * "Continue as <owner>" through a network provider, for the code screen and,
 * on a server without device sign-in, the password screen. [error] is why the
 * last press was refused.
 */
private class NetworkSignInAction(
    val provider: SignInProvider,
    val busy: Boolean,
    val error: String?,
    val focusRequester: FocusRequester,
    val focusTracking: Modifier,
    val onClick: () -> Unit,
)

/**
 * The state's action ("Try again" / "Show a new code"), "Sign in with a
 * password" and "Change server" on one row, as on Apple TV, wrapping when all
 * three don't fit so no label is cut off. Controls stay enabled while work
 * runs so focus doesn't drop; the actions ignore repeats.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CodeActions(
    status: TvSignInStatus,
    showPasswordAction: Boolean,
    network: NetworkSignInAction?,
    actionFocus: FocusRequester,
    actionTracking: Modifier,
    usePasswordFocus: FocusRequester,
    usePasswordTracking: Modifier,
    changeServerFocus: FocusRequester,
    changeServerTracking: Modifier,
    onAction: () -> Unit,
    onUsePassword: () -> Unit,
    onChangeServer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val upTo = network?.focusRequester
    // An update requirement hides the password button: no password can help.
    val offersPassword = showPasswordAction && status != TvSignInStatus.UpdateRequired
    // Wrapped onto its own line, Change server leaves Up and Left to the
    // rows above it: the overrides below are for a one-row layout.
    var changeServerWrapped by remember { mutableStateOf(false) }
    FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(11.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        status.action()?.let { label ->
            TvMarqueeButton(
                text = stringResource(label),
                onClick = onAction,
                icon = Icons.Filled.Refresh,
                focusRequester = actionFocus,
                modifier = Modifier
                    .then(actionTracking)
                    .focusProperties { upTo?.let { up = it } },
            )
        }
        if (offersPassword) {
            TvMarqueeButton(
                text = stringResource(CommonR.string.tvSignIn_action_password),
                onClick = onUsePassword,
                kind = TvMarqueeButtonKind.Glass,
                icon = Icons.Outlined.Key,
                focusRequester = usePasswordFocus,
                modifier = Modifier
                    .then(usePasswordTracking)
                    .focusProperties {
                        right = changeServerFocus
                        upTo?.let { up = it }
                    },
            )
        }
        TvMarqueeButton(
            text = stringResource(CommonR.string.common_changeServer),
            onClick = onChangeServer,
            kind = TvMarqueeButtonKind.Plain,
            focusRequester = changeServerFocus,
            modifier = Modifier
                .onPlaced { changeServerWrapped = it.positionInParent().y > 0f }
                .then(changeServerTracking)
                .focusProperties {
                    if (changeServerWrapped) return@focusProperties
                    if (offersPassword) left = usePasswordFocus
                    upTo?.let { up = it }
                },
        )
    }
}

/**
 * "Continue as <owner>" with "via <provider>" under it, or "Continue with
 * <provider>" when the provider named nobody: the screen's primary action
 * when offered, with its refusal under it. It stays focusable while signing
 * in so focus doesn't jump; the view model ignores a second press.
 */
@Composable
private fun NetworkSignInButton(action: NetworkSignInAction, below: FocusRequester, modifier: Modifier = Modifier) {
    val providerName = action.provider.displayName
    val owner = action.provider.networkIdentity?.label
    val title = when {
        action.busy -> stringResource(CommonR.string.tvSignIn_form_submitting)
        owner != null -> stringResource(CommonR.string.tvSignIn_network_continueAs, owner)
        else -> stringResource(CommonR.string.tvSignIn_network_continueWith, providerName)
    }
    val via = owner?.takeIf { !action.busy }?.let { stringResource(CommonR.string.tvSignIn_network_via, providerName) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        TvMarqueeButton(
            onClick = action.onClick,
            isLoading = action.busy,
            focusRequester = action.focusRequester,
            modifier = Modifier
                .height(if (via != null) 52.dp else TvMarqueeMetrics.ButtonHeight)
                .then(action.focusTracking)
                .focusProperties { down = below },
        ) { ink ->
            if (!action.busy) TvProviderMark(action.provider)
            Column {
                Text(title, color = ink, maxLines = 1)
                if (via != null) Text(via, color = ink.copy(alpha = 0.7f), fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        }
        action.error?.let { error ->
            TvMarqueeErrorText(error, Modifier.width(380.dp).semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/** A provider's initial on a warm gradient, beside "Continue as …". */
@Composable
private fun TvProviderMark(provider: SignInProvider) {
    Box(
        Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Brush.linearGradient(listOf(Color(0xFFFD4B2D), Color(0xFFA21D5C)))),
        contentAlignment = Alignment.Center,
    ) {
        Text(provider.displayName.firstOrNull()?.lowercase() ?: "s", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold)
    }
}

/**
 * The card: the QR (dark on white, quiet zone), the code as tiles, the
 * typed-URL form, and a polite live status line. No countdown: codes renew
 * in place.
 */
@Composable
private fun CodeCard(
    device: TvDeviceSignInUi,
    serverHost: String,
    pairLink: String?,
    useApp: Boolean,
    onSwitchCode: () -> Unit,
) {
    val code = device.code
    when {
        code != null -> {
            val qrHost = code.activateText.removeSuffix("/activate")
            val link = pairLink?.takeIf { useApp }
            Box(Modifier.clip(RoundedCornerShape(12.dp)).background(Color.White).padding(10.dp)) {
                QrCodePanel(
                    content = link ?: code.qrContent,
                    size = QrSize,
                    description = if (link != null) stringResource(CommonR.string.sync_tvCode)
                        else stringResource(CommonR.string.tvSignIn_qrDescription, qrHost, code.spokenCode),
                )
            }
            if (link == null) {
                TvMarqueeCodeTiles(code = code.userCode, modifier = Modifier.padding(top = 17.dp))
                Text(
                    code.activateText,
                    color = MarqueeColors.InkSecondary,
                    fontSize = 14.sp,
                    maxLines = 2,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 9.dp),
                )
            }
            if (pairLink != null) {
                TvMarqueeButton(
                    text = stringResource(if (useApp) CommonR.string.tvSignIn_step_scan else CommonR.string.sync_pageOpen),
                    onClick = onSwitchCode,
                    kind = TvMarqueeButtonKind.Plain,
                    compact = true,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        device.status == TvSignInStatus.SignedIn -> TvMarqueeCardSymbol(Icons.Filled.Check, tint = MarqueeColors.Live, size = 70.dp)
        device.status.isProblem() -> TvMarqueeCardSymbol(Icons.Outlined.ErrorOutline, tint = MarqueeColors.Warning)
        else -> Box(
            Modifier
                .size(QrSize + 20.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White),
            contentAlignment = Alignment.Center,
        ) {
            if (device.status == TvSignInStatus.GettingCode) {
                CircularProgressIndicator(color = Color.Black.copy(alpha = 0.5f), strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
            }
        }
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(top = 12.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    ) {
        if (device.status == TvSignInStatus.Waiting || device.status == TvSignInStatus.Opened || device.status == TvSignInStatus.GettingCode) {
            CircularProgressIndicator(color = MarqueeColors.InkSecondary, strokeWidth = 2.dp, modifier = Modifier.size(13.dp))
        }
        Text(
            device.statusText(serverHost),
            color = if (device.status.isProblem()) MarqueeColors.Error else MarqueeColors.InkSecondary,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
        )
    }
}

private fun TvSignInStatus.isProblem(): Boolean = when (this) {
    TvSignInStatus.CouldntFinish,
    TvSignInStatus.Denied,
    TvSignInStatus.Unreachable,
    TvSignInStatus.TooManyRequests,
    TvSignInStatus.Failed,
    TvSignInStatus.UpdateRequired,
    -> true
    else -> false
}

@Composable
private fun TvDeviceSignInUi.statusText(serverHost: String): String = when (status) {
    TvSignInStatus.GettingCode -> stringResource(CommonR.string.tvSignIn_status_gettingCode)
    TvSignInStatus.Waiting -> stringResource(CommonR.string.tvSignIn_status_waiting)
    TvSignInStatus.Opened -> stringResource(CommonR.string.tvSignIn_status_opened)
    TvSignInStatus.NewCode -> stringResource(CommonR.string.tvSignIn_status_newCode)
    TvSignInStatus.Unreachable -> stringResource(CommonR.string.tvSignIn_status_unreachable, serverHost)
    TvSignInStatus.TooManyRequests -> stringResource(CommonR.string.tvSignIn_status_tooMany)
    TvSignInStatus.SignedIn -> accountName?.let { stringResource(CommonR.string.tvSignIn_status_signedInAs, it) }
        ?: stringResource(CommonR.string.tvSignIn_status_signedIn)
    TvSignInStatus.CouldntFinish -> stringResource(CommonR.string.tvSignIn_status_couldntFinish)
    TvSignInStatus.Denied -> stringResource(CommonR.string.tvSignIn_status_denied)
    TvSignInStatus.Paused -> stringResource(CommonR.string.tvSignIn_status_paused)
    TvSignInStatus.Failed -> stringResource(CommonR.string.tvSignIn_status_failed)
    TvSignInStatus.UpdateRequired -> stringResource(CommonR.string.tvSignIn_status_updateRequired)
}

/**
 * [providerName] is the server's browser sign-in provider: an account that
 * signs in with it has no password here, so a refused password points to the
 * phone. [externalName] names the provider the refused attempt went through:
 * the directory (LDAP) the form also reaches, or the network provider behind
 * "Continue as …".
 */
@Composable
private fun TvLoginError.message(providerName: String?, externalName: String?): String {
    val external = externalName ?: stringResource(CommonR.string.tvSignIn_providerFallback)
    return when (this) {
        TvLoginError.UsernameRequired -> stringResource(CommonR.string.tvSignIn_error_usernameRequired)
        TvLoginError.PasswordRequired -> stringResource(CommonR.string.tvSignIn_error_passwordRequired)
        TvLoginError.InvalidCredentials -> if (providerName != null) {
            stringResource(CommonR.string.tvSignIn_error_invalidCredentialsProvider, providerName)
        } else {
            stringResource(CommonR.string.tvSignIn_error_invalidCredentials)
        }
        TvLoginError.EmailInUse -> stringResource(CommonR.string.tvSignIn_error_emailInUse, external)
        TvLoginError.IdentityLinkedElsewhere -> stringResource(CommonR.string.tvSignIn_error_identityLinkedElsewhere, external)
        TvLoginError.RateLimited -> stringResource(CommonR.string.tvSignIn_error_rateLimited)
        TvLoginError.AccountRequired -> stringResource(CommonR.string.tvSignIn_error_accountRequired)
        TvLoginError.AccountDisabled -> stringResource(CommonR.string.tvSignIn_error_accountDisabled)
        TvLoginError.Network -> stringResource(CommonR.string.tvSignIn_error_network)
        TvLoginError.LocalLoginDisabled -> stringResource(CommonR.string.tvSignIn_error_localLoginDisabled)
        TvLoginError.NotPermitted -> stringResource(CommonR.string.tvSignIn_error_notPermitted)
        TvLoginError.PasswordExpired -> stringResource(CommonR.string.tvSignIn_error_passwordExpired)
        TvLoginError.ProviderUnavailable -> stringResource(CommonR.string.tvSignIn_error_providerUnavailable)
        TvLoginError.IdentityChanged -> stringResource(CommonR.string.tvSignIn_error_identityChanged)
        TvLoginError.SaveFailed -> stringResource(CommonR.string.tvSignIn_error_saveFailed)
        TvLoginError.CleanupIncomplete -> stringResource(CommonR.string.tvSignIn_error_cleanupIncomplete)
        TvLoginError.NetworkIdentityRequired -> stringResource(CommonR.string.tvSignIn_error_networkIdentityRequired, external)
        TvLoginError.NetworkNotPermitted -> stringResource(CommonR.string.tvSignIn_error_networkNotPermitted, external)
        TvLoginError.NetworkEmailInUse -> stringResource(CommonR.string.tvSignIn_error_networkEmailInUse, external)
        TvLoginError.NetworkProviderGone -> stringResource(CommonR.string.tvSignIn_error_networkProviderGone, external)
        is TvLoginError.Server -> message?.text() ?: stringResource(CommonR.string.tvSignIn_error_loginFailed)
    }
}

/**
 * Username and password on the left, laid out like Apple TV's password
 * screen; the card beside them says a nearby phone can sign in instead.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PasswordScreen(
    state: TvLoginUiState,
    passwordOnly: Boolean,
    serverName: String,
    notices: @Composable () -> Unit,
    usernameFocus: FocusRequester,
    usernameFocusTracking: Modifier,
    passwordFocus: FocusRequester,
    signInFocus: FocusRequester,
    createAccountFocus: FocusRequester,
    backToPhoneFocus: FocusRequester,
    changeServerFocus: FocusRequester,
    onUsernameChanged: (String) -> Unit,
    onPasswordChanged: (String) -> Unit,
    onLoginClick: () -> Unit,
    signupEnabled: Boolean,
    onCreateAccount: () -> Unit,
    onBackToPhone: () -> Unit,
    onChangeServer: () -> Unit,
    network: NetworkSignInAction? = null,
) {
    // Each rejected password shakes the fields and puts focus back on the
    // password: the fields were disabled while it was checked, so focus left.
    // A missing username puts it on the username instead.
    var failures by remember { mutableIntStateOf(0) }
    var passwordFocused by remember { mutableStateOf(false) }
    var usernameFocused by remember { mutableStateOf(false) }
    var passwordVisible by remember { mutableStateOf(false) }
    LaunchedEffect(state.error) {
        val usernameMissing = state.error == TvLoginError.UsernameRequired
        // Both fields empty reports the missing username, so it moves focus
        // even with no password typed.
        if (state.error != null && (state.password.isNotEmpty() || usernameMissing)) {
            failures++
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = { (if (usernameMissing) usernameFocus else passwordFocus).requestFocus() },
                isFocused = { if (usernameMissing) usernameFocused else passwordFocused },
            )
        }
    }
    TvMarqueeScreen(
        copyScroll = rememberTvImeAwareFormScrollState(),
        copy = {
            Column {
                notices()
                TvMarqueeHeadline(stringResource(CommonR.string.signIn_headline), Modifier.padding(top = 22.dp))
                TvMarqueeBody(
                    if (passwordOnly && network == null) {
                        stringResource(CommonR.string.tvSignIn_passwordOnly)
                    } else {
                        stringResourceWithNames(CommonR.string.signIn_body, serverName)
                    },
                    modifier = Modifier.padding(top = 11.dp),
                )
                val firstSecondary = when {
                    signupEnabled -> createAccountFocus
                    !passwordOnly -> backToPhoneFocus
                    else -> changeServerFocus
                }
                // While either sign-in waits, the fields and Sign in are disabled and
                // can't take focus: "Continue as …" (which keeps focus while it waits)
                // and the secondary actions reach each other directly.
                val aboveSecondary = if (state.signingIn && network != null) network.focusRequester else signInFocus
                if (network != null) {
                    NetworkSignInButton(
                        action = network,
                        below = if (state.signingIn) firstSecondary else usernameFocus,
                        modifier = Modifier.padding(top = 15.dp),
                    )
                }
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .width(380.dp)
                        .padding(top = 20.dp)
                        .marqueeShake(failures),
                ) {
                    Box(Modifier.tvImeAwareFieldContext()) {
                        TvMarqueeField(
                            value = state.username,
                            onValueChange = onUsernameChanged,
                            icon = Icons.Outlined.Person,
                            placeholder = stringResource(CommonR.string.tvSignIn_form_usernamePlaceholder),
                            isError = state.error == TvLoginError.UsernameRequired,
                            enabled = !state.signingIn,
                            focusRequester = usernameFocus,
                            onFocusChange = { usernameFocused = it },
                            modifier = Modifier
                                .semantics { contentType = ContentType.Username }
                                .then(usernameFocusTracking)
                                .focusProperties { if (network != null) up = network.focusRequester },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f).tvImeAwareFieldContext()) {
                            TvMarqueeField(
                                value = state.password,
                                onValueChange = onPasswordChanged,
                                icon = Icons.Outlined.Lock,
                                placeholder = stringResource(CommonR.string.tvSignIn_form_passwordPlaceholder),
                                isSecure = true,
                                revealed = passwordVisible,
                                isError = state.error != null && state.error != TvLoginError.UsernameRequired,
                                imeAction = ImeAction.Done,
                                onImeAction = {
                                    if (canSubmitTvCredentialLogin(state.username, state.password, state.signingIn)) onLoginClick()
                                },
                                enabled = !state.signingIn,
                                focusRequester = passwordFocus,
                                onFocusChange = { passwordFocused = it },
                                modifier = Modifier.semantics { contentType = ContentType.Password },
                            )
                        }
                        val toggleDescription = stringResource(
                            if (passwordVisible) CommonR.string.tvSignIn_form_hidePassword else CommonR.string.tvSignIn_form_showPassword,
                        )
                        TvMarqueeButton(
                            onClick = { passwordVisible = !passwordVisible },
                            kind = TvMarqueeButtonKind.Glass,
                            enabled = !state.signingIn,
                            modifier = Modifier.semantics {
                                contentDescription = toggleDescription
                            },
                        ) { ink ->
                            Icon(
                                if (passwordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = null,
                                tint = ink,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
                state.error?.let { error ->
                    TvMarqueeErrorText(
                        error.message(state.providerName, state.directoryName),
                        Modifier
                            .width(380.dp)
                            .padding(top = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                // An account that signs in with the server's provider has no password
                // here (silo-apple parity). The 401 message says the same, so the hint
                // steps aside while that message shows.
                state.providerName?.takeIf { state.error != TvLoginError.InvalidCredentials }?.let { provider ->
                    TvMarqueeBody(
                        stringResource(CommonR.string.tvSignIn_form_providerHint, provider),
                        size = 14.sp,
                        color = MarqueeColors.InkTertiary,
                        modifier = Modifier.width(380.dp).padding(top = 8.dp),
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                ) {
                    TvMarqueeButton(
                        text = stringResource(if (state.isLoading) CommonR.string.tvSignIn_form_submitting else CommonR.string.tvSignIn_form_submit),
                        onClick = onLoginClick,
                        isLoading = state.isLoading,
                        focusRequester = signInFocus,
                        enabled = !state.signingIn,
                        modifier = Modifier.focusProperties { down = firstSecondary },
                    )
                    if (signupEnabled) {
                        TvMarqueeButton(
                            text = stringResource(CommonR.string.tvSignIn_form_createAccount),
                            onClick = onCreateAccount,
                            kind = TvMarqueeButtonKind.Plain,
                            focusRequester = createAccountFocus,
                            modifier = Modifier.focusProperties { up = aboveSecondary },
                        )
                    }
                    if (!passwordOnly) {
                        // Back to the device code (a fresh one if the old one lapsed).
                        TvMarqueeButton(
                            text = stringResource(CommonR.string.tvSignIn_form_usePhone),
                            onClick = onBackToPhone,
                            kind = TvMarqueeButtonKind.Plain,
                            focusRequester = backToPhoneFocus,
                            modifier = Modifier.focusProperties { up = aboveSecondary },
                        )
                    }
                    TvMarqueeButton(
                        text = stringResource(CommonR.string.common_changeServer),
                        onClick = onChangeServer,
                        kind = TvMarqueeButtonKind.Plain,
                        focusRequester = changeServerFocus,
                        modifier = Modifier.focusProperties { up = aboveSecondary },
                    )
                }
            }
        },
        card = {
            TvUsePhoneCard(
                if (passwordOnly) {
                    stringResource(CommonR.string.tvSignIn_form_phoneCardPasswordOnly)
                } else {
                    stringResource(CommonR.string.tvSignIn_form_phoneCard)
                },
            )
        },
    )
}

/** The QR, at least a third of the 540dp reference surface with its frame. */
private val QrSize: Dp = 170.dp

/** How long a finished sign-in waits for a nearby phone's session to wrap up before routing on. */
private const val NEARBY_RESULT_WAIT_MS = 5_000L
