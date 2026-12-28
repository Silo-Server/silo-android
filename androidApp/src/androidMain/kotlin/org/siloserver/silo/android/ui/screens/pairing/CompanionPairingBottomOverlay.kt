package org.siloserver.silo.android.ui.screens.pairing

import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.network.api.PinRequestSummary
import org.siloserver.silo.model.auth.DeviceCodeFormat
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.android.ui.screens.auth.tvSignInLine
import org.siloserver.silo.common.pairing.CompanionAccountChoice
import org.siloserver.silo.common.pairing.CompanionPairingAccount
import org.siloserver.silo.common.pairing.CompanionPairingApproval
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.pairing.CompanionPairingStatus
import org.siloserver.silo.common.pairing.CompanionPairingTarget
import org.siloserver.silo.common.pairing.CompanionSelectionMode
import org.siloserver.silo.common.pairing.companionSummaryLines

/**
 * App-wide host for the nearby-TV offer (iOS shows its card app-wide too).
 * Shown only where the user is signed in and not in the middle of playback;
 * [enabled] is decided by the navigation host.
 */
@Composable
fun CompanionPairingHost(
    enabled: Boolean,
    viewModel: CompanionPairingViewModel = org.koin.compose.viewmodel.koinViewModel(),
) {
    LaunchedEffect(enabled) { viewModel.setActive(enabled) }
    // An offer for a PIN asks the server again every few seconds: not in the background.
    val offers by viewModel.offers.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsState()
    val approval by viewModel.pendingApproval.collectAsState()
    val accountChoice by viewModel.accountChoice.collectAsState()
    var presented by remember { mutableStateOf<CompanionOffer?>(null) }
    // The sign-in card's account, the one in use on that server to start with.
    var signInAccountId by remember(presented?.target?.dismissalKey) { mutableStateOf(presented?.defaultSignInAccountId) }
    LaunchedEffect(offers, status, enabled) {
        // A route that hides the offer hides it mid-pairing too; the view
        // model cancels that pairing (setActive).
        if (!enabled) {
            presented = null
            return@LaunchedEffect
        }
        if (status !is CompanionPairingStatus.Idle) return@LaunchedEffect
        val current = presented
        presented = if (current == null) {
            offers.firstOrNull()
        } else {
            // Android NSD can resolve the same TV again with a new listener
            // port after its screen restarts. Keep the visible card, but pair
            // with the freshest endpoint.
            offers.firstOrNull { it.target.deviceId == current.target.deviceId } ?: offers.firstOrNull()
        }
    }
    CompanionPairingBottomOverlay(
        target = presented?.target,
        pin = presented?.pin?.summary,
        signInServerName = presented?.signInServer?.displayName,
        signInAccounts = presented?.signInAccounts.orEmpty(),
        signInAccountId = signInAccountId,
        onSignInAccountChosen = { signInAccountId = it },
        status = status,
        approval = approval,
        accountChoice = accountChoice,
        onPair = { presented?.let { viewModel.pair(it, signInAccountId) } },
        onAccountsSelected = viewModel::continueWithAccounts,
        onApprove = viewModel::approveMatchCode,
        onDecline = viewModel::cancelMatchCode,
        onDismiss = {
            // Every close hides this TV's session, or the card would come
            // straight back once the status returns to Idle.
            val offer = presented
            if (offer != null) viewModel.dismiss(offer.target) else viewModel.dismissPairing()
            presented = null
        },
    )
}

/** Bottom-anchored companion setup card matching the iOS presentation. */
@Composable
fun CompanionPairingBottomOverlay(
    target: CompanionPairingTarget?,
    pin: PinRequestSummary? = null,
    signInServerName: String? = null,
    signInAccounts: List<CompanionPairingAccount> = emptyList(),
    signInAccountId: String? = null,
    onSignInAccountChosen: (String?) -> Unit = {},
    status: CompanionPairingStatus,
    approval: CompanionPairingApproval?,
    accountChoice: CompanionAccountChoice?,
    onPair: () -> Unit,
    onAccountsSelected: (Set<String>) -> Unit,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
    onDismiss: () -> Unit,
) {
    var retainedTarget by remember { mutableStateOf(target) }
    var retainedPin by remember { mutableStateOf(pin) }
    LaunchedEffect(target, pin) {
        if (target != null) {
            retainedTarget = target
            retainedPin = pin
        }
    }
    val visible = target != null
    val isIdle = status is CompanionPairingStatus.Idle

    BackHandler(enabled = visible, onBack = onDismiss)

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(220)),
            exit = fadeOut(tween(180)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .pointerInput(isIdle) {
                        detectTapGestures { if (isIdle) onDismiss() }
                    },
            )
        }

        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(
                animationSpec = spring(
                    dampingRatio = 0.85f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                initialOffsetY = { it },
            ) + fadeIn(tween(180)),
            exit = slideOutVertically(
                animationSpec = spring(
                    dampingRatio = 0.9f,
                    stiffness = Spring.StiffnessMedium,
                ),
                targetOffsetY = { it },
            ) + fadeOut(tween(140)),
        ) {
            retainedTarget?.let { rememberedTarget ->
                PairingCard(
                    target = rememberedTarget,
                    pin = retainedPin,
                    signInServerName = signInServerName,
                    signInAccounts = signInAccounts,
                    signInAccountId = signInAccountId,
                    onSignInAccountChosen = onSignInAccountChosen,
                    status = status,
                    approval = approval,
                    accountChoice = accountChoice,
                    onPair = onPair,
                    onAccountsSelected = onAccountsSelected,
                    onApprove = onApprove,
                    onDecline = onDecline,
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun PairingCard(
    target: CompanionPairingTarget,
    pin: PinRequestSummary?,
    signInServerName: String?,
    signInAccounts: List<CompanionPairingAccount>,
    signInAccountId: String?,
    onSignInAccountChosen: (String?) -> Unit,
    status: CompanionPairingStatus,
    approval: CompanionPairingApproval?,
    accountChoice: CompanionAccountChoice?,
    onPair: () -> Unit,
    onAccountsSelected: (Set<String>) -> Unit,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
    onDismiss: () -> Unit,
) {
    val bottomInset = maxOf(
        LocalBottomChromeInset.current,
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
    )

    // A signed-out TV (`st=login`) is being signed in, not set up; the
    // progress and result copy says so.
    val signIn = signInServerName != null
    val paneTitle = stringResource(if (target.isRoku) CommonR.string.companion_paneTitleRoku else CommonR.string.companion_paneTitle)

    Card(
        modifier = Modifier
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
            .padding(
                start = 10.dp,
                top = 8.dp,
                end = 10.dp,
                bottom = bottomInset + 8.dp,
            )
            .widthIn(max = 640.dp)
            .fillMaxWidth()
            .animateContentSize()
            .semantics { this.paneTitle = paneTitle },
        shape = RoundedCornerShape(30.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 24.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp)
                .padding(bottom = 22.dp),
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 18.dp)
                    .width(38.dp)
                    .height(5.dp)
                    .background(
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f),
                        RoundedCornerShape(50),
                    ),
            )

            when {
                approval != null -> MatchConfirmation(
                    approval = approval,
                    onApprove = onApprove,
                    onDecline = onDecline,
                )
                accountChoice != null -> AccountPicker(
                    choice = accountChoice,
                    onContinue = onAccountsSelected,
                    onCancel = onDismiss,
                )
                status is CompanionPairingStatus.Idle && pin != null -> PinStep(pin, onEnter = onPair, onDismiss = onDismiss)
                status is CompanionPairingStatus.Idle -> DiscoveryStep(
                    target = target,
                    signInServerName = signInServerName,
                    signInAccounts = signInAccounts,
                    signInAccountId = signInAccountId,
                    onSignInAccountChosen = onSignInAccountChosen,
                    onPair = onPair,
                    onDismiss = onDismiss,
                )
                status is CompanionPairingStatus.Completed -> TerminalStep(
                    successful = status.failures.isEmpty(),
                    title = when {
                        signIn -> stringResource(CommonR.string.companion_signinDoneTitle, status.targetName)
                        status.failures.isNotEmpty() -> stringResource(CommonR.string.companion_setupPartialTitle, status.targetName)
                        else -> status.serverNames.takeIf { it.isNotEmpty() }
                            ?.let { stringResource(CommonR.string.companion_setupDoneTitle, it.joinToString()) }
                            ?: stringResource(
                                if (target.isRoku) {
                                    CommonR.string.companion_setupDoneTitleGenericRoku
                                } else {
                                    CommonR.string.companion_setupDoneTitleGeneric
                                },
                            )
                    },
                    message = when {
                        signIn -> stringResource(CommonR.string.companion_signinDoneBody, signInServerName.orEmpty())
                        // One target, signed in: today's short line.
                        status.outcomes.size <= 1 -> stringResource(CommonR.string.companion_setupDoneBody, status.targetName)
                        // Each target: "Home — alex, sam", then failures with their reasons.
                        else -> companionSummaryLines(status.outcomes).joinToString("\n")
                    },
                    primaryLabel = stringResource(CommonR.string.common_done),
                    onPrimary = onDismiss,
                )
                status is CompanionPairingStatus.Failed -> TerminalStep(
                    successful = false,
                    title = if (signIn) {
                        stringResource(CommonR.string.companion_signinFailedTitle)
                    } else {
                        stringResource(CommonR.string.companion_setupFailedTitle)
                    },
                    message = status.message,
                    primaryLabel = stringResource(CommonR.string.common_tryAgain),
                    onPrimary = onPair,
                    onSecondary = onDismiss,
                )
                else -> ProgressStep(status = status, signIn = signIn, onCancel = onDismiss)
            }
        }
    }
}

@Composable
private fun AccountPicker(
    choice: CompanionAccountChoice,
    onContinue: (Set<String>) -> Unit,
    onCancel: () -> Unit,
) {
    // Only the account this phone is using starts selected (D2).
    var selected by remember(choice) { mutableStateOf(choice.initialSelection()) }
    val singlePerRow = choice.mode != CompanionSelectionMode.Several
    val count = choice.resolve(selected).size
    val tablet = isTablet()
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(bottom = 6.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Tv,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
            )
            Column(modifier = Modifier.padding(start = 12.dp)) {
                Text(
                    stringResource(
                        if (choice.mode == CompanionSelectionMode.One) {
                            CommonR.string.companion_chooseAccountTitle
                        } else {
                            CommonR.string.companion_chooseAccountsTitle
                        },
                    ),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = stringResource(CommonR.string.companion_chooseServersBody, choice.targetName),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // One section per saved server, the same shape for one account or many.
        AccountList {
            choice.servers.forEach { server ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 4.dp)) {
                        Text(
                            text = server.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // Two servers can share a display name, so the address is
                        // what actually tells them apart. Skipped when the name is
                        // already the address and the line would just repeat it.
                        val address = companionServerAddressLabel(server.url)
                        if (address != null && !address.equals(server.displayName, ignoreCase = true)) {
                            Text(
                                text = address,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                    server.offeredAccounts.forEach { account ->
                        val key = CompanionPairingDestination(server, account).key
                        val isSelected = key in selected
                        val enabled = choice.isEnabled(selected, key)
                        AccountRow(
                            name = companionAccountLabel(account, isPhones = server.isActive && account.isCurrent, tablet = tablet),
                            detail = if (account.needsSignIn) {
                                stringResource(if (tablet) CommonR.string.companion_accountSignInAgainTablet else CommonR.string.companion_accountSignInAgain)
                            } else {
                                null
                            },
                            selected = isSelected,
                            enabled = enabled,
                            radio = singlePerRow,
                            onClick = { selected = choice.toggle(selected, key) },
                        )
                    }
                }
            }
        }

        // Why rows are single-select or disabled.
        val limit = choice.limit
        val note = when {
            choice.mode == CompanionSelectionMode.OnePerServer ->
                stringResource(CommonR.string.companion_chooseOnePerServer, choice.targetName)
            limit != null && choice.mode == CompanionSelectionMode.Several ->
                pluralStringResource(CommonR.plurals.companion_chooseLimit, limit, choice.targetName, limit)
            else -> null
        }
        note?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Button(
            onClick = { onContinue(selected) },
            enabled = count > 0,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(top = 6.dp),
        ) {
            Text(
                if (count > 0) pluralStringResource(CommonR.plurals.companion_continueCount, count, count) else stringResource(CommonR.string.companion_continue),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(CommonR.string.common_cancel))
        }
    }
}

/**
 * The account rows. They scroll within the height the rest of the card
 * leaves, so a long list (or landscape, or large text) can't push the
 * actions below it off screen.
 */
@Composable
private fun ColumnScope.AccountList(content: @Composable ColumnScope.() -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .weight(1f, fill = false)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        content = content,
    )
}

/** One account row: its name, an optional line under it, and a checkbox or radio button. */
@Composable
private fun AccountRow(
    name: String,
    detail: String?,
    selected: Boolean,
    enabled: Boolean,
    radio: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = LocalContentColor.current.copy(alpha = if (enabled) 1f else 0.5f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                detail?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalContentColor.current.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            if (radio) {
                RadioButton(selected = selected, onClick = null, enabled = enabled)
            } else {
                Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
            }
        }
    }
}

/** "alex", "alex · this phone" for the one in use, or "Your account" when the name isn't saved. */
@Composable
private fun companionAccountLabel(account: CompanionPairingAccount, isPhones: Boolean, tablet: Boolean): String {
    val name = account.username?.takeIf { it.isNotBlank() } ?: stringResource(CommonR.string.companion_accountUnnamed)
    return if (isPhones) {
        stringResource(if (tablet) CommonR.string.companion_accountThisTablet else CommonR.string.companion_accountThisPhone, name)
    } else {
        name
    }
}

/**
 * Strips the parts of a server URL that carry no information for the reader.
 * `https://` goes because it is the default; a plain `http://` stays because
 * it is the exception worth noticing. The port and path survive — they are
 * often the only difference between two servers on one host.
 */
internal fun companionServerAddressLabel(url: String): String? {
    val trimmed = url.trim().trimEnd('/')
    if (trimmed.isBlank()) return null
    val withoutScheme = if (trimmed.startsWith("https://", ignoreCase = true)) {
        trimmed.substring("https://".length)
    } else {
        trimmed
    }
    return withoutScheme.takeIf { it.isNotBlank() }
}

/** A TV asking for a profile's PIN, named as the server names it. */
@Composable
private fun PinStep(pin: PinRequestSummary, onEnter: () -> Unit, onDismiss: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(imageVector = Icons.Outlined.Tv, contentDescription = null, modifier = Modifier.size(72.dp))
        Text(
            text = stringResourceWithNames(CommonR.string.phonePin_card_title, pin.deviceName, pin.profileName),
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = stringResource(CommonR.string.phonePin_card_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        PrimaryAction(
            label = stringResource(CommonR.string.phonePin_card_enter),
            onClick = onEnter,
            modifier = Modifier.padding(top = 14.dp),
        )
        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(CommonR.string.companion_offerNotNow))
        }
    }
}

@Composable
private fun DiscoveryStep(
    target: CompanionPairingTarget,
    signInServerName: String?,
    signInAccounts: List<CompanionPairingAccount>,
    signInAccountId: String?,
    onSignInAccountChosen: (String?) -> Unit,
    onPair: () -> Unit,
    onDismiss: () -> Unit,
) {
    // A signed-out TV wants one server this phone holds: "Sign in <TV>?".
    // A first-run TV gets the setup offer and the server chooser.
    val signIn = signInServerName != null
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.Tv,
            contentDescription = null,
            modifier = Modifier.size(72.dp),
        )
        Text(
            text = if (signIn) {
                stringResource(CommonR.string.companion_offerSigninTitle, target.name, signInServerName.orEmpty())
            } else {
                stringResource(CommonR.string.companion_offerSetupTitle, target.name)
            },
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Text(
            text = if (signInServerName != null) {
                stringResource(
                    if (target.isRoku) CommonR.string.companion_offerSigninBodyRoku else CommonR.string.companion_offerSigninBody,
                    target.name,
                )
            } else {
                stringResource(
                    if (isTablet()) CommonR.string.companion_offerSetupBodyTablet else CommonR.string.companion_offerSetupBody,
                    target.name,
                )
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        // A sign-in screen takes one account; with two or more on that
        // server the person picks which, the one in use to start with.
        if (signIn && signInAccounts.size >= 2) {
            val tablet = isTablet()
            Text(
                text = stringResource(CommonR.string.companion_offerSigninAs),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
            )
            AccountList {
                signInAccounts.forEach { account ->
                    AccountRow(
                        name = companionAccountLabel(account, isPhones = account.isCurrent, tablet = tablet),
                        detail = null,
                        selected = account.id == signInAccountId,
                        enabled = true,
                        radio = true,
                        onClick = { onSignInAccountChosen(account.id) },
                    )
                }
            }
        }
        PrimaryAction(
            label = stringResource(
                if (signIn) CommonR.string.companion_offerSigninAction else CommonR.string.companion_offerSetupAction,
            ),
            onClick = onPair,
            modifier = Modifier.padding(top = 14.dp),
        )
        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(CommonR.string.companion_offerNotNow))
        }
    }
}

@Composable
private fun MatchConfirmation(
    approval: CompanionPairingApproval,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // People compare the TV's sign-in code, the one it shows on screen;
        // the match words are checked in code and never shown.
        // A later target compared on its own names what it is for ("Check
        // that Living Room shows this code for sam on Lake House").
        val accountName = approval.accountName
        val check = when {
            !approval.isFollowUp -> stringResource(CommonR.string.companion_confirmCheck, approval.targetName)
            accountName != null ->
                stringResource(CommonR.string.companion_confirmCheckFor, approval.targetName, accountName, approval.serverName)
            else -> stringResource(CommonR.string.companion_confirmCheckForServer, approval.targetName, approval.serverName)
        }
        Text(
            text = if (approval.total > 1) {
                stringResource(CommonR.string.companion_progressPosition, check, approval.position, approval.total)
            } else {
                check
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        val spoken = DeviceCodeFormat.spoken(approval.userCode)
        Text(
            text = DeviceCodeFormat.display(approval.userCode),
            style = MaterialTheme.typography.headlineLarge.copy(fontFamily = FontFamily.Monospace),
            letterSpacing = 4.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = spoken },
        )
        // The same content model as "Sign in a TV or device", the web
        // /activate card and the iPhone app: which server and account, what
        // approving grants, and the warning.
        Text(
            text = companionSignInLine(approval),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            text = stringResource(CommonR.string.signInTv_profilesNote),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(CommonR.string.signInTv_warning),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        PrimaryAction(
            label = stringResource(CommonR.string.companion_confirmYes),
            onClick = onApprove,
            modifier = Modifier.padding(top = 14.dp),
        )
        TextButton(onClick = onDecline, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(CommonR.string.companion_confirmNo))
        }
    }
}

/** The same line as the code-entry approval ([tvSignInLine]). */
@Composable
private fun companionSignInLine(approval: CompanionPairingApproval): String =
    tvSignInLine(approval.serverName, approval.serverHost, approval.accountName) ?: approval.serverName

@Composable
private fun ProgressStep(status: CompanionPairingStatus, signIn: Boolean, onCancel: () -> Unit) {
    val working = stringResource(
        if (signIn) CommonR.string.companion_signinProgressTitle else CommonR.string.companion_setupProgressTitle,
    )
    val connecting = stringResource(CommonR.string.companion_connecting)
    val (title, message) = when (status) {
        is CompanionPairingStatus.Connecting -> connecting to status.targetName
        is CompanionPairingStatus.PickServers -> connecting to status.targetName
        // Later targets: "Signing in sam on Home… (2 of 4)".
        is CompanionPairingStatus.PushingServer -> working to if (status.position > 1) {
            stringResource(
                CommonR.string.companion_progressPosition,
                status.accountName?.let { stringResource(CommonR.string.companion_progressSigningInAccount, it, status.serverName) }
                    ?: stringResource(CommonR.string.companion_progressSigningInServer, status.serverName),
                status.position,
                status.total,
            )
        } else if (signIn) {
            stringResource(CommonR.string.companion_signinProgressAllow, status.targetName)
        } else {
            stringResource(
                if (isTablet()) CommonR.string.companion_setupProgressAllowTablet else CommonR.string.companion_setupProgressAllow,
                status.targetName,
            )
        }
        is CompanionPairingStatus.AwaitingMatchConfirmation ->
            working to stringResource(CommonR.string.companion_progressWaitingCode, status.approval.targetName)
        is CompanionPairingStatus.Approving ->
            working to stringResource(CommonR.string.companion_progressApproving, status.serverName, status.targetName)
        is CompanionPairingStatus.SignedIn ->
            working to stringResource(CommonR.string.companion_progressSignedIn, status.serverName)
        else -> working to stringResource(CommonR.string.companion_progressWait)
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        CircularProgressIndicator(
            modifier = Modifier
                .padding(top = 4.dp)
                .size(32.dp),
            strokeWidth = 3.dp,
        )
        TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(CommonR.string.common_cancel))
        }
    }
}

@Composable
private fun TerminalStep(
    successful: Boolean,
    title: String,
    message: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    onSecondary: (() -> Unit)? = null,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(
            imageVector = if (successful) Icons.Outlined.CheckCircle else Icons.Outlined.Warning,
            contentDescription = null,
            tint = if (successful) Color(0xFF34C759) else Color(0xFFFFC107),
            modifier = Modifier.size(48.dp),
        )
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        PrimaryAction(label = primaryLabel, onClick = onPrimary, modifier = Modifier.padding(top = 8.dp))
        onSecondary?.let { secondary ->
            TextButton(onClick = secondary, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(CommonR.string.companion_close))
            }
        }
    }
}

@Composable
private fun PrimaryAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp),
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}

/**
 * Whether the card calls this device a tablet rather than a phone, as the
 * iPhone app names its own model. The device's screen decides, not this
 * window's, so split screen doesn't turn a tablet into a phone. A folding
 * phone stays a phone, open or closed.
 */
@Composable
private fun isTablet(): Boolean {
    val context = LocalContext.current
    return remember {
        Resources.getSystem().configuration.smallestScreenWidthDp >= TABLET_SMALLEST_WIDTH_DP &&
            !(
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    context.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE)
                )
    }
}

private const val TABLET_SMALLEST_WIDTH_DP = 600
