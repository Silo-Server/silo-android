package org.siloserver.silo.android.ui.screens.auth

import android.app.Activity
import android.app.KeyguardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.sync.PairPurpose
import org.siloserver.silo.common.sync.EnrollmentPinRequired
import org.siloserver.silo.common.sync.EnrollmentRefused
import org.siloserver.silo.common.sync.AccountAccess
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.SyncDeviceMatch
import org.siloserver.silo.common.sync.SyncExitPending
import org.siloserver.silo.common.sync.SyncListFull
import org.siloserver.silo.common.sync.SyncReviewChanged
import org.siloserver.silo.common.sync.UnsupportedListFormat
import org.siloserver.silo.common.sync.SyncPanelRequest
import org.siloserver.silo.common.sync.PendingSignIn
import org.siloserver.silo.common.sync.answerSignIn
import org.siloserver.silo.common.sync.withdraw
import org.siloserver.silo.common.sync.pendingSignIns
import org.siloserver.silo.common.sync.SyncAccount
import org.siloserver.silo.common.sync.SyncExitReview
import org.siloserver.silo.common.sync.IdentityChoice
import org.siloserver.silo.common.sync.SyncIdentityPrompt
import kotlinx.coroutines.CompletableDeferred
import org.siloserver.silo.common.sync.retryDeparture
import org.siloserver.silo.common.sync.reviewExit
import org.siloserver.silo.common.sync.stop
import org.siloserver.silo.common.sync.SyncJoin
import org.siloserver.silo.common.sync.SyncEntry
import org.siloserver.silo.common.sync.openTransferredKey

private enum class Step {
    Home, Accounts, Account, Match, More, Advanced, Security, Transferred, Join, Confirm, Joined,
    Restore, Recovery, Save, Delete, Tv, Send, Receive, Devices, AddDevice, Remove, Invite, Services,
    Revoke, NextProfile, TurnOff, Stop, Import, Pending,
}

@Composable
internal fun SyncPanel(sync: PhoneSync, onSignedIn: () -> Unit) {
    SharedTabletInbox()
    val panel by sync.panelRequest.collectAsState()
    val current = panel ?: return
    key(current) { SyncPanelContent(sync, current, onSignedIn) }
}

@Composable
private fun SyncPanelContent(sync: PhoneSync, panel: SyncPanelRequest, onSignedIn: () -> Unit) {
    val link = panel.join
    if (panel.pairing != null) {
        SyncPairingPanel(sync, requireNotNull(panel.pairing), onClose = sync::hidePanel)
        return
    }
    val allowLink = panel.page
    var pageOpen by remember { mutableStateOf(false) }
    if (allowLink != null || pageOpen) {
        SyncPagePanel(sync, allowLink) {
            pageOpen = false
            if (allowLink != null) sync.hidePanel()
        }
        return
    }
    val state by sync.state.collectAsState()
    val root = when (panel.entry) {
        SyncEntry.Settings -> Step.Home
        SyncEntry.Accounts -> if (panel.account == null) Step.Accounts else Step.Account
        SyncEntry.Enroll -> Step.Accounts
        SyncEntry.Devices -> Step.Devices
        SyncEntry.Join -> Step.Join
        SyncEntry.Receive -> Step.Receive
        SyncEntry.Transferred -> Step.Transferred
        SyncEntry.More -> Step.More
    }
    var step by remember { mutableStateOf(if (link != null || panel.enrollment != null) Step.Confirm else root) }
    val teardown = org.koin.compose.koinInject<org.siloserver.silo.android.auth.SignOutTeardown>()
    val registry = org.koin.compose.koinInject<org.siloserver.silo.network.ServerRegistry>()
    val auth = org.koin.compose.koinInject<org.siloserver.silo.repository.AuthRepository>()
    val profiles = org.koin.compose.koinInject<org.siloserver.silo.repository.ProfileRepository>()
    var selected by remember { mutableStateOf(panel.account) }
    var match by remember { mutableStateOf<SyncDeviceMatch?>(null) }
    var enabling by remember { mutableStateOf(panel.entry == SyncEntry.Enroll) }
    var kitOffered by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var enrollment by remember { mutableStateOf(panel.enrollment) }
    var refusal by remember { mutableStateOf<EnrollmentRefused?>(null) }
    var pinProfile by remember { mutableStateOf<String?>(null) }
    var pin by remember { mutableStateOf("") }
    var pendingProfiles by remember { mutableStateOf<Boolean?>(null) }
    var joined by remember { mutableStateOf<SyncAccount?>(null) }
    var join by remember(link) { mutableStateOf(link) }
    var text by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var storeUrl by remember { mutableStateOf(sync.services.store) }
    var relayUrl by remember { mutableStateOf(sync.services.relay) }
    var pageUrl by remember { mutableStateOf(sync.services.page) }
    var password by remember { mutableStateOf("") }
    var kit by remember { mutableStateOf("") }
    var invitationQr by remember { mutableStateOf<String?>(null) }
    var invite by remember { mutableStateOf<org.siloserver.silo.common.sync.SyncDevice?>(null) }
    var requests by remember { mutableStateOf(emptyList<PendingSignIn>()) }
    var removeAccount by remember { mutableStateOf<org.siloserver.silo.common.sync.SyncAccount?>(null) }
    var removeDevice by remember { mutableStateOf<org.siloserver.silo.common.sync.SyncDevice?>(null) }
    var profileReview by remember { mutableStateOf<org.siloserver.silo.common.sync.SyncAccount?>(null) }
    var resumeSignIn by remember { mutableStateOf(false) }
    var reviewedVersion by remember { mutableStateOf(0L) }
    var reviewedRecovery by remember { mutableStateOf<String?>(null) }
    val initialSignIn = remember { sync.lastSignIn }
    var scanning by remember { mutableStateOf(root == Step.Join) }
    var working by remember { mutableStateOf(false) }
    // Keep the exit form mounted while its own checks run. Hiding it would
    // cancel the in-flight password update when Compose disposes its scope.
    val exitWork = remember(step) { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var failure by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val consent = org.koin.compose.koinInject<org.siloserver.silo.common.network.CleartextConsentStore>()
    var imports by remember(state.accounts) { mutableStateOf<Set<SyncAccount>?>(null) }
    var identity by remember { mutableStateOf<Pair<SyncIdentityPrompt, CompletableDeferred<IdentityChoice>>?>(null) }
    suspend fun confirmIdentity(prompt: SyncIdentityPrompt): IdentityChoice {
        val answer = CompletableDeferred<IdentityChoice>()
        identity = prompt to answer
        return try { answer.await() } finally { identity = null }
    }
    var allowCleartext by remember(join) { mutableStateOf(false) }

    fun home(message: Int? = null) {
        step = when (root) {
            Step.Accounts, Step.Devices -> root
            Step.More -> if (!sync.state.value.enabled) root else Step.Accounts
            else -> Step.Home
        }
        match = null
        selected = null
        imports = null
        if (root == Step.Home) enabling = false
        text = ""
        password = ""
        kit = ""
        join = null
        enrollment = null
        refusal = null
        pinProfile = null
        pin = ""
        scanning = false
        invitationQr = null
        removeAccount = null
        removeDevice = null
        failure = null
        notice = message
    }

    fun work(task: suspend () -> Unit) {
        if (working) return
        working = true
        failure = null
        notice = null
        scope.launch {
            try { task() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (e: EnrollmentRefused) {
                pinProfile = null
                pin = ""
                refusal = e
            }
            catch (e: EnrollmentPinRequired) {
                pinProfile = e.profile
                pin = ""
                if (e.wrong) failure = CommonR.string.pin_wrong
            }
            catch (_: SyncReviewChanged) { home(CommonR.string.sync_reviewAgain) }
            catch (_: SyncExitPending) { failure = CommonR.string.sync_disconnectPending }
            catch (_: SyncListFull) { failure = CommonR.string.sync_listCapacity }
            catch (_: UnsupportedListFormat) { failure = CommonR.string.sync_updateRequired }
            catch (_: org.siloserver.silo.common.sync.IdentityDeclined) { home() }
            catch (_: org.siloserver.silo.common.sync.SyncPinMismatch) { failure = CommonR.string.sync_serverKeyChanged }
            catch (_: org.siloserver.silo.common.sync.PairExpired) { failure = CommonR.string.sync_pairExpired }
            catch (_: Exception) {
                val saved = sync.state.value
                if (!ready) failure = CommonR.string.sync_retry
                else if (saved.recoveryPending || saved.deletePending || saved.unavailable) home()
                else failure = CommonR.string.sync_retry
            }
            finally { working = false }
        }
    }

    fun loadMatch() {
        match = null
        step = Step.Match
        work { match = sync.readDeviceMatch() }
    }

    fun signed(result: Boolean) {
        if (result) {
            sync.hidePanel()
            onSignedIn()
        } else home(CommonR.string.sync_approval)
    }

    val receiver = org.koin.compose.koinInject<org.siloserver.silo.common.sync.TvSync>()
    LaunchedEffect(receiver) {
        receiver.requestInboxRefresh()
        work {
            sync.reload()
            panel.login?.let { login ->
                if (login !in sync.state.value.savedLogins ||
                    (panel.enrollment != null && sync.state.value.enabled != (panel.entry == SyncEntry.Accounts))) {
                    home(CommonR.string.sync_reviewAgain)
                    return@work
                }
                enrollment = panel.enrollment ?: sync.enrollmentLogin(login.localId)
                step = Step.Confirm
            }
            ready = true
        }
    }
    var afterUnlock by remember { mutableStateOf<(suspend () -> Unit)?>(null) }
    val unlock = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val action = afterUnlock
        afterUnlock = null
        if (result.resultCode == Activity.RESULT_OK && action != null) work(action)
    }

    @Suppress("DEPRECATION")
    fun confirm(task: suspend () -> Unit) {
        if (working || afterUnlock != null || exitWork.intValue > 0) return
        val manager = context.getSystemService(KeyguardManager::class.java)
        val intent = manager?.createConfirmDeviceCredentialIntent(context.getString(CommonR.string.sync_locked), null)
        if (intent == null) failure = CommonR.string.sync_screenLock
        else {
            afterUnlock = task
            unlock.launch(intent)
        }
    }

    fun restored() {
        if (sync.lastSignIn !== initialSignIn) signed(true)
        else {
            home()
            step = Step.Accounts
        }
    }

    fun turnOn() {
        confirm {
            val target = enrollment
            if (target != null) {
                val current = sync.state.value
                if (current.enabled || current.accounts.isNotEmpty()) {
                    home(CommonR.string.sync_reviewAgain)
                    return@confirm
                }
                val entered = pin
                pin = ""
                if (!sync.enroll(target, null, pinProfile, entered, ::confirmIdentity)) {
                    signed(false)
                    return@confirm
                }
                enrollment = null
                pinProfile = null
                step = Step.Home
            }
            sync.enable()
            enabling = false
            kitOffered = true
            step = Step.Recovery
        }
    }

    LaunchedEffect(ready) {
        if (!ready) return@LaunchedEffect
        if (root == Step.Transferred && !sync.state.value.enabled && sync.state.value.accounts.isEmpty()) {
            confirm { sync.openTransferredKey(); restored() }
        }
        if (panel.login != null && enabling && enrollment != null) turnOn()
    }

    fun back() {
        identity?.let { it.second.complete(IdentityChoice.Cancel); return }
        if (working || exitWork.intValue > 0 || afterUnlock != null) return
        when {
            step == Step.NextProfile || step == Step.Joined -> signed(true)
            (step == Step.Home || step == root || kitOffered) && sync.lastSignIn !== initialSignIn -> signed(true)
            scanning -> scanning = false
            step == root || step == Step.Home || kitOffered ||
                (step == Step.Confirm && root == Step.Join) ||
                (step == Step.Accounts && root == Step.More && state.enabled) ||
                (step == Step.Confirm && (link != null || panel.enrollment != null || panel.login != null)) -> sync.hidePanel()
            step == Step.Account || step == Step.Match -> {
                selected = null
                match = null
                step = Step.Accounts
                failure = null
            }
            step == Step.AddDevice || step == Step.Invite -> step = Step.Devices
            step == Step.Remove || step == Step.Pending -> {
                step = if (selected != null) Step.Account else Step.Devices
                removeAccount = null
                removeDevice = null
                failure = null
            }
            step == Step.Revoke || (step == Step.Recovery && state.enabled) -> {
                password = ""
                step = Step.Security
            }
            else -> home()
        }
    }

    fun readCode(input: String) {
        text = input
        scanning = false
        if (step == Step.Join) work {
            join = SyncJoin.parse(input, address)
            step = Step.Confirm
        }
    }

    val reviewing = profileReview
    if (reviewing != null) {
        SyncProfilePanel(sync, reviewing) {
            profileReview = null
            if (resumeSignIn) signed(true)
        }
        return
    }

    LaunchedEffect(step, ready) {
        if (!ready) return@LaunchedEffect
        if (step == Step.Receive) {
            if (state.enabled || (state.accounts.isNotEmpty() && imports == null)) {
                home(CommonR.string.sync_reviewAgain)
                return@LaunchedEffect
            }
            try {
                sync.receiveDevice(imports) { invitationQr = it }
                restored()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                home()
                failure = CommonR.string.sync_retry
            }
        }
    }
    if (step == Step.Tv || step == Step.Send) {
        SyncPairingPanel(sync, expected = if (step == Step.Tv) PairPurpose.Tv else PairPurpose.Device) { step = Step.AddDevice }
        return
    }
    val secret = pinProfile != null || step in setOf(Step.Receive, Step.Send, Step.Stop, Step.Match) || scanning || step in setOf(Step.Save, Step.Recovery, Step.Restore, Step.Tv, Step.Join)
    Dialog(
        onDismissRequest = ::back,
        properties = DialogProperties(
            dismissOnBackPress = exitWork.intValue == 0 && afterUnlock == null,
            dismissOnClickOutside = exitWork.intValue == 0 && afterUnlock == null,
            securePolicy = if (secret) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
        ),
    ) {
        Surface(shape = RoundedCornerShape(24.dp), tonalElevation = 4.dp) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(key(step, scanning) { rememberScrollState() }).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    stringResource(when (step) {
                        Step.Home -> CommonR.string.sync_title
                        Step.Accounts, Step.Account -> CommonR.string.accounts_title
                        Step.Match -> CommonR.string.siloSync_matchDevice
                        Step.AddDevice -> CommonR.string.siloSync_addDevice
                        Step.Security -> CommonR.string.siloSync_security
                        Step.More -> CommonR.string.sync_moreSignInOptions
                        Step.Advanced -> CommonR.string.sync_turnOff
                        Step.Transferred -> CommonR.string.sync_continueScreenLock
                        Step.Join, Step.Joined -> CommonR.string.sync_join
                        Step.Confirm -> if (enrollment == null) CommonR.string.sync_join else CommonR.string.sync_title
                        Step.Restore -> CommonR.string.sync_useRecovery
                        Step.Recovery, Step.Save -> CommonR.string.sync_recoveryCode
                        Step.Delete -> CommonR.string.sync_deleteTitle
                        Step.Tv -> CommonR.string.sync_pairTv
                        Step.Send -> CommonR.string.sync_addDevice
                        Step.Receive -> CommonR.string.sync_fromDevice
                        Step.Devices -> CommonR.string.sync_devices
                        Step.Pending -> CommonR.string.sync_pendingApproval
                        Step.Invite -> CommonR.string.sync_sendOffer
                        Step.Services -> CommonR.string.sync_selectService
                        Step.NextProfile -> CommonR.string.account_profiles
                        Step.Revoke -> CommonR.string.sync_revokeRecovery
                        Step.Stop -> CommonR.string.sync_stopUsing
                        Step.Import -> CommonR.string.sync_importAccounts
                        Step.TurnOff -> CommonR.string.sync_turnOff
                        Step.Remove -> if (removeAccount == null) CommonR.string.watchParty_code_delete else CommonR.string.sync_removeAccount
                    }),
                    style = MaterialTheme.typography.headlineSmall,
                )
                failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                notice?.takeUnless { state.pending && it == CommonR.string.sync_finished }?.let { Text(stringResource(it)) }
                val ask = identity
                if (ask != null) {
                    val (prompt, answer) = ask
                    Text(prompt.server)
                    Text("${prompt.previous} → ${prompt.current}")
                    Text(stringResource(if (prompt.replace) CommonR.string.sync_replaceAccount else CommonR.string.sync_confirmIdentity))
                    SyncLink(CommonR.string.common_cancel) { answer.complete(IdentityChoice.Cancel) }
                    if (!prompt.replace) SyncLink(CommonR.string.player_stats_no) { answer.complete(IdentityChoice.Different) }
                    SyncButton(CommonR.string.companion_continue) { answer.complete(IdentityChoice.Continue) }
                } else if (working || afterUnlock != null || (!ready && failure == null && notice == null)) {
                    CircularProgressIndicator()
                } else if (!ready) {
                    SyncLink(CommonR.string.common_done, sync::hidePanel)
                } else if (scanning) {
                    SyncScanner(onRead = ::readCode)
                } else when (step) {
                    Step.Home -> {
                        if (!state.needsAttention) {
                            Text(syncStatusLabel(state), style = MaterialTheme.typography.titleMedium)
                            if (state.enabled) SyncLink(CommonR.string.sync_refresh) {
                                work {
                                    sync.refresh()
                                    val latest = sync.state.value
                                    if (!latest.needsAttention && latest.accounts.isNotEmpty() &&
                                        latest.access.values.all { it == AccountAccess.Connected }) {
                                        notice = CommonR.string.siloSync_ready
                                    }
                                }
                            }
                        }
                        if (!state.enabled) Text(stringResource(CommonR.string.sync_description))
                        SyncAttention(state) {
                            val retry: suspend () -> Unit = {
                                if (state.backupPending) sync.retryBackup()
                                sync.refresh()
                                for (recovery in sync.state.value.signOuts.mapNotNull { it.recovery }) {
                                    if (!sync.retryDeparture(recovery)) failure = CommonR.string.sync_logoutPending
                                }
                            }
                            if (state.backupPending) confirm(retry) else work(retry)
                        }
                        if (state.reviewAgain || state.recoveryConfirmed) {
                            Text(stringResource(if (state.reviewAgain) CommonR.string.sync_reviewAgain else CommonR.string.sync_recoveryActive))
                            SyncLink(CommonR.string.common_done) { work { sync.clearNotice() } }
                        }
                        if (!state.enabled) {
                            state.accounts.forEach { Text("${it.name} · ${it.server}") }
                            SyncButton(CommonR.string.sync_turnOn) {
                                if (state.accounts.isEmpty() && state.savedLogins.isNotEmpty()) {
                                    enabling = true
                                    step = Step.Accounts
                                } else turnOn()
                            }
                            if (state.accounts.isEmpty()) {
                                SyncLink(CommonR.string.sync_useAnotherDevice) { step = Step.Receive }
                                SyncLink(CommonR.string.sync_moreSignInOptions) { step = Step.More }
                            } else SyncLink(CommonR.string.sync_importAccounts) {
                                imports = emptySet()
                                step = Step.Import
                            }
                            SharedTabletSetup { signed(true) }
                        }
                        SyncRow(stringResource(CommonR.string.accounts_title), count = state.accounts.size) {
                            enabling = false
                            step = Step.Accounts
                        }
                        SyncRow(stringResource(CommonR.string.sync_devices), count = state.deviceCount) { step = Step.Devices }
                        if (state.enabled) {
                            SyncRow(stringResource(CommonR.string.siloSync_security)) { step = Step.Security }
                            SyncLink(CommonR.string.sync_turnOff) { step = Step.Advanced }
                        } else SyncLink(CommonR.string.sync_selectService) { step = Step.Services }
                    }
                    Step.Security -> {
                        if (state.enabled) {
                            SyncKeyControls(sync, state, ::confirm, ::work) { home(CommonR.string.sync_finished) }
                            SyncLink(if (state.hasRecovery) CommonR.string.sync_replaceRecovery else CommonR.string.sync_newRecoveryCode) {
                                step = Step.Recovery
                            }
                            if (state.hasRecovery) {
                                SyncLink(CommonR.string.sync_changeRecoveryPassword) { step = Step.Recovery }
                                SyncLink(CommonR.string.sync_revokeRecovery) { reviewedRecovery = state.recovery; step = Step.Revoke }
                            }
                        }
                        SyncLink(CommonR.string.sync_selectService) { step = Step.Services }
                    }
                    Step.Transferred -> SyncButton(CommonR.string.sync_continueScreenLock, !state.enabled && state.accounts.isEmpty()) {
                        confirm { sync.openTransferredKey(); restored() }
                    }
                    Step.More -> {
                        SyncKeyControls(sync, state, ::confirm, ::work, onDone = ::restored)
                        SyncLink(CommonR.string.sync_useRecovery) { step = Step.Restore }
                        if (!state.enabled) SharedTabletSetup { signed(true) }
                        SyncLink(CommonR.string.sync_selectService) { step = Step.Services }
                    }
                    Step.Accounts -> {
                        if (enabling) Text(stringResource(CommonR.string.sync_description))
                        if (!enabling) {
                            for (account in state.accounts) {
                                SyncRow(account.name, account.server) {
                                    selected = account
                                    step = Step.Account
                                }
                            }
                            if (state.enabled) SyncLink(CommonR.string.siloSync_matchDevice, ::loadMatch)
                            SyncLink(CommonR.string.sync_join) { step = Step.Join }
                        }
                        if (state.savedLogins.isNotEmpty()) Text(stringResource(CommonR.string.sync_savedLogins))
                        for (saved in state.savedLogins) {
                            SyncRow(saved.name, saved.server) {
                                work {
                                    join = null
                                    enrollment = sync.enrollmentLogin(saved.localId)
                                    step = Step.Confirm
                                }
                            }
                        }
                    }
                    Step.Match -> {
                        val review = match
                        if (review == null) {
                            SyncLink(CommonR.string.common_retry, ::loadMatch)
                        } else SyncMatchSummary(
                            summary = review.summary,
                            access = state.access,
                            restore = {
                                work {
                                    match = null
                                    sync.restoreForMatch(review)
                                    match = sync.readDeviceMatch()
                                }
                            },
                            signIn = { account -> work { sync.signInOnServer(account) } },
                            remove = {
                                confirm {
                                    match = null
                                    sync.removeForMatch(
                                        review,
                                        switch = { server, slot ->
                                            check(org.siloserver.silo.android.ui.screens.servers.switchActiveAccount(
                                                registry, auth, server, slot, teardown::flushPendingSettings,
                                                teardown::clearAccountCaches, profiles::clearProfile,
                                            ))
                                        },
                                        signOut = teardown::signOutReviewedAccount,
                                    )
                                    if (sync.lastSignIn !== initialSignIn) signed(true)
                                    else match = sync.readDeviceMatch()
                                }
                            },
                            reload = ::loadMatch,
                        )
                    }
                    Step.Account -> {
                        val account = selected
                        if (account == null || account !in state.accounts) {
                            Text(stringResource(CommonR.string.sync_reviewAgain))
                        } else {
                            Text("${account.name} · ${account.server}", style = MaterialTheme.typography.titleMedium)
                            if (account in state.pendingProfiles) Text(stringResource(CommonR.string.sync_profilePending))
                            val access = state.access[account]
                            when (access) {
                                AccountAccess.Approval -> Text(stringResource(CommonR.string.sync_approval))
                                AccountAccess.Offline -> Text(stringResource(CommonR.string.sync_introOffline))
                                AccountAccess.SignIn -> Text(stringResource(CommonR.string.sync_introSignIn))
                                AccountAccess.ChangedKey -> Text(stringResource(CommonR.string.sync_serverKeyChanged))
                                AccountAccess.Connected -> Text(stringResource(CommonR.string.companion_progressSignedIn, account.name))
                                AccountAccess.Waiting -> Text(stringResource(CommonR.string.sync_pending))
                                null -> Unit
                            }
                            if (account in state.unverified || access == AccountAccess.SignIn) {
                                SyncLink(CommonR.string.common_signIn) { work { sync.signInOnServer(account) } }
                            } else if (access == AccountAccess.Waiting || access == AccountAccess.Offline || access == AccountAccess.Approval) {
                                SyncLink(CommonR.string.common_retry) { work { signed(sync.signIn(account)) } }
                            }
                            SyncRow(stringResource(CommonR.string.account_profiles), stringResource(when (state.profileSharing[account]) {
                                true -> CommonR.string.siloSync_profilesShared
                                false -> CommonR.string.siloSync_profilesSeparate
                                null -> CommonR.string.siloSync_profilesUndecided
                            })) {
                                if (account in state.unverified || access == AccountAccess.SignIn) {
                                    work { sync.signInOnServer(account) }
                                } else profileReview = account
                            }
                            if (account in state.admins) {
                                SyncLink(CommonR.string.sync_pendingApproval) {
                                    work {
                                        requests = sync.pendingSignIns(account)
                                        step = Step.Pending
                                    }
                                }
                            }
                            SyncLink(CommonR.string.sync_removeAccount) {
                                removeAccount = account
                                step = Step.Remove
                            }
                        }
                    }
                    Step.Advanced -> {
                        if (state.enabled) {
                            SyncLink(CommonR.string.sync_turnOff) { step = Step.TurnOff }
                            SyncLink(CommonR.string.sync_deleteTitle) { reviewedVersion = state.version; step = Step.Delete }
                            SyncLink(CommonR.string.sync_stopUsing) { reviewedVersion = state.version; step = Step.Stop }
                        }
                    }
                    Step.Import -> {
                        Text(stringResource(CommonR.string.sync_importWarning))
                        val choices = imports.orEmpty()
                        for (account in state.accounts) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(account in choices, { imports = if (it) choices + account else choices - account })
                                Text("${account.name} · ${account.server}")
                            }
                        }
                        SyncLink(CommonR.string.sync_useRecovery) { step = Step.Restore }
                        SyncLink(CommonR.string.sync_fromDevice) { confirm { step = Step.Receive } }
                        SyncKeyControls(sync, state, ::confirm, ::work, imports, ::restored)
                    }
                    Step.Stop -> SyncExitPanel(sync, state.accounts, reviewedVersion, exitWork, ::confirm) { home(CommonR.string.sync_finished) }
                    Step.NextProfile -> {
                        Text(stringResource(CommonR.string.sync_reviewAfterSignIn))
                        SyncButton(CommonR.string.companion_continue) { signed(true) }
                    }
                    Step.Revoke -> {
                        Text(stringResource(CommonR.string.sync_confirmRevokeRecovery))
                        SyncButton(CommonR.string.sync_revokeRecovery) {
                            confirm { sync.revokeRecovery(reviewedRecovery); home(CommonR.string.sync_finished) }
                        }
                    }
                    Step.TurnOff -> {
                        Text(stringResource(CommonR.string.sync_offlineWarning))
                        SyncButton(CommonR.string.sync_turnOff) {
                            confirm { sync.turnOff(); home() }
                        }
                    }
                    Step.Services -> {
                        OutlinedTextField(storeUrl, { storeUrl = it }, enabled = !state.enabled && !state.pending,
                            singleLine = true, label = { Text(stringResource(CommonR.string.sync_serviceStore)) })
                        OutlinedTextField(relayUrl, { relayUrl = it }, singleLine = true,
                            label = { Text(stringResource(CommonR.string.sync_serviceRelay)) })
                        OutlinedTextField(pageUrl, { pageUrl = it }, enabled = !state.enabled && !state.pending,
                            singleLine = true, label = { Text(stringResource(CommonR.string.siloSync_page)) })
                        Text(stringResource(CommonR.string.sync_customPageHelp))
                        SyncButton(CommonR.string.common_save) {
                            work {
                                sync.configure(storeUrl, relayUrl, pageUrl)
                                storeUrl = sync.services.store
                                relayUrl = sync.services.relay
                                pageUrl = sync.services.page
                                home()
                            }
                        }
                    }
                    Step.Pending -> {
                        if (requests.isEmpty()) Text(stringResource(CommonR.string.detail_none))
                        for (entry in requests) {
                            Text("${entry.account.name} · ${entry.account.server}", style = MaterialTheme.typography.titleMedium)
                            Text(listOfNotNull(entry.name, entry.platform, entry.address, entry.at).joinToString(" · "))
                            Row {
                                SyncLink(CommonR.string.tvPair_deny) {
                                    work { sync.answerSignIn(entry, false); home(CommonR.string.sync_finished) }
                                }
                                SyncLink(CommonR.string.tvPair_approve) {
                                    work { sync.answerSignIn(entry, true); home(CommonR.string.sync_finished) }
                                }
                            }
                        }
                    }
                    Step.AddDevice -> {
                        SyncRow(stringResource(CommonR.string.sync_pairTv)) { step = Step.Tv }
                        if (state.enabled || state.accounts.isNotEmpty()) {
                            SyncRow(stringResource(CommonR.string.sync_addDevice)) { step = Step.Send }
                        }
                        if (state.enabled || state.canEnroll) SyncRow(stringResource(CommonR.string.siloSync_scanOther)) { pageOpen = true }
                    }
                    Step.Devices -> {
                        SyncButton(CommonR.string.siloSync_addDevice) { step = Step.AddDevice }
                        state.currentDevice?.let {
                            Text(listOf(it, stringResource(CommonR.string.changeAccount_current)).joinToString(" · "),
                                style = MaterialTheme.typography.titleMedium)
                        }
                        for (device in state.devices) {
                            if (device.app && device == state.devices.first { it.app }) {
                                Text(stringResource(CommonR.string.sync_connectedApps), style = MaterialTheme.typography.titleLarge)
                            }
                            SyncDeviceLabel(device, state.accounts)
                            if (device.inboxPending) {
                                Text(stringResource(CommonR.string.sync_retry))
                                SyncLink(CommonR.string.sync_pairTv) {
                                    text = ""
                                    step = Step.Tv
                                }
                            }
                            for (invitation in state.invitations.filter { it.tv == device.id }) {
                                Text(invitation.name)
                                SyncLink(CommonR.string.sync_withdraw) {
                                    work { sync.withdraw(invitation); home(CommonR.string.sync_finished) }
                                }
                            }
                            if (device.tv && state.enabled) SyncLink(CommonR.string.sync_sendOffer) {
                                invite = device
                                step = Step.Invite
                            }
                            SyncLink(CommonR.string.watchParty_code_delete) {
                                removeDevice = device
                                step = Step.Remove
                            }
                        }
                    }
                    Step.Invite -> {
                        Text(requireNotNull(invite).name, style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(CommonR.string.sync_chooseTv))
                        for (account in state.accounts) {
                            TextButton(onClick = {
                                work { sync.invite(requireNotNull(invite), account); home(CommonR.string.sync_finished) }
                            }) { Text("${account.name} · ${account.server}") }
                        }
                    }
                    Step.Remove -> {
                        val account = removeAccount
                        val device = removeDevice
                        if (account != null) {
                            Text("${account.name} · ${account.server}")
                            Text(stringResource(CommonR.string.sync_removeExplanation))
                        } else {
                            if (device != null) SyncDeviceLabel(device, state.accounts)
                            Text(stringResource(if (device?.app == true) CommonR.string.sync_pageRemoveApp else CommonR.string.sync_confirmRemoveDevice))
                        }
                        SyncButton(CommonR.string.watchParty_code_delete) {
                            work {
                                if (account != null) sync.remove(account) else sync.remove(requireNotNull(device))
                                home(CommonR.string.sync_finished)
                            }
                        }
                    }
                    Step.Receive -> {
                        Text(
                            stringResource(
                                CommonR.string.sync_scanDevice,
                                stringResource(CommonR.string.sync_devices),
                                stringResource(CommonR.string.siloSync_addDevice),
                                stringResource(CommonR.string.sync_addDevice),
                            ),
                        )
                        val qr = invitationQr
                        if (qr == null) CircularProgressIndicator() else SyncQr(qr)
                    }
                    Step.Tv, Step.Send -> Unit
                    Step.Join, Step.Restore -> {
                        if (step == Step.Join) {
                            OutlinedTextField(address, { address = it }, singleLine = true,
                                label = { Text(stringResource(CommonR.string.setup_phone_enterAddress)) })
                        }
                        OutlinedTextField(text, { text = it }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            label = { Text(stringResource(when (step) {
                                Step.Restore -> CommonR.string.sync_recoveryCode
                                else -> CommonR.string.sync_code
                            })) })
                        SyncLink(CommonR.string.sync_scan) { scanning = true }
                        if (step == Step.Restore) {
                            PasswordField(password) { password = it }
                            SyncButton(CommonR.string.companion_continue) {
                                confirm { sync.restore(text.trim(), password.ifEmpty { null }, imports); restored() }
                            }
                        } else {
                            SyncButton(CommonR.string.companion_continue, text.isNotBlank()) { readCode(text) }
                        }
                    }
                    Step.Joined -> {
                        val account = checkNotNull(joined)
                        Text("${account.name} · ${account.server}", style = MaterialTheme.typography.titleMedium)
                        Text(checkNotNull(join).address)
                        if (state.hasProfiles) {
                            Text(stringResource(CommonR.string.sync_useProfiles))
                            SyncButton(CommonR.string.sync_profileReview) {
                                work {
                                    if (sync.needsProfileSelection()) step = Step.NextProfile
                                    else {
                                        resumeSignIn = true
                                        profileReview = account
                                    }
                                }
                            }
                        }
                    }
                    Step.Confirm -> {
                        val target = enrollment
                        if (target != null) {
                            Text("${target.name} · ${target.serverName}", style = MaterialTheme.typography.titleMedium)
                            if (!enabling && target.restored == null) Text(stringResource(CommonR.string.sync_description))
                        }
                        join?.let {
                            Text(stringResource(CommonR.string.sync_confirmServer))
                            Text(it.address, style = MaterialTheme.typography.titleMedium)
                        }
                        val insecure = join?.address?.let { org.siloserver.silo.common.network.cleartextOrigin(it) }
                        if (insecure != null) {
                            Text(stringResource(CommonR.string.setup_cleartext_warning), color = MaterialTheme.colorScheme.error)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(allowCleartext, { allowCleartext = it })
                                Text(stringResource(CommonR.string.setup_cleartext_connect))
                            }
                        }
                        if (pinProfile != null) {
                            OutlinedTextField(pin, { value -> if (value.length <= 4 && value.all { it in '0'..'9' }) pin = value },
                                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                                label = { Text(stringResource(CommonR.string.sync_profileMainPin)) })
                        }
                        fun add(profiles: Boolean?) {
                            pendingProfiles = profiles
                            work {
                                val input = pin
                                pin = ""
                                val result = sync.enroll(requireNotNull(target), profiles, pinProfile, input, ::confirmIdentity)
                                if (profiles == true && result && sync.lastSignIn != null) {
                                    if (sync.needsProfileSelection()) step = Step.NextProfile
                                    else {
                                        resumeSignIn = true
                                        profileReview = sync.lastSignIn
                                    }
                                } else if (result) signed(true) else signed(false)
                            }
                        }
                        when {
                            join != null -> SyncButton(CommonR.string.companion_continue, insecure == null || allowCleartext) {
                                work {
                                    check(target == null)
                                    val request = checkNotNull(join)
                                    if (insecure != null) {
                                        require(allowCleartext)
                                        consent.approve(insecure)
                                    }
                                    val account = sync.join(request, ::confirmIdentity)
                                    if (account == null) signed(false)
                                    else {
                                        joined = account
                                        text = ""
                                        step = Step.Joined
                                    }
                                }
                            }
                            target?.restored != null -> {
                                Text(stringResource(CommonR.string.sync_confirmIdentity))
                                SyncButton(CommonR.string.sync_addAccount) { work { sync.confirmRestoredLogin(target); home(CommonR.string.sync_finished) } }
                            }
                            refusal?.disabled == true -> Text(stringResource(CommonR.string.error_capability_disabled))
                            refusal?.signInAgain == true && target != null -> {
                                Text(stringResource(CommonR.string.pairing_error_signInAgain, target.serverName))
                                SyncButton(CommonR.string.account_signInAgain) { work { sync.renewEnrollment(target, enabling) } }
                            }
                            refusal != null -> Text(stringResource(CommonR.string.error_permission_denied))
                            enabling && target != null -> {
                                Text(stringResource(CommonR.string.sync_description))
                                SyncButton(CommonR.string.sync_turnOn, pinProfile == null || pin.length == 4, ::turnOn)
                            }
                            pinProfile != null -> SyncButton(CommonR.string.companion_continue, pin.length == 4) { add(pendingProfiles) }
                            !state.hasProfiles -> SyncButton(CommonR.string.companion_continue) { add(null) }
                            else -> {
                                Text(stringResource(CommonR.string.sync_useProfiles))
                                Row {
                                    SyncLink(CommonR.string.player_stats_no) { add(false) }
                                    SyncLink(CommonR.string.player_stats_yes) { add(true) }
                                }
                            }
                        }
                    }
                    Step.Recovery -> {
                        Text(stringResource(CommonR.string.sync_offlineWarning))
                        if (kitOffered) SyncLink(CommonR.string.sync_skipRecovery, ::back)
                        PasswordField(password) { password = it }
                        SyncButton(CommonR.string.companion_continue) {
                            work {
                                require(password.isEmpty() || password.isNotBlank())
                                kit = sync.prepareRecovery(password.isNotEmpty())
                                step = Step.Save
                            }
                        }
                    }
                    Step.Save -> {
                        Text(stringResource(CommonR.string.sync_saveCode))
                        SelectionContainer { Text(kit) }
                        SyncQr(kit)
                        RecoveryKitActions(kit)
                        SyncButton(CommonR.string.sync_saved) {
                            work {
                                sync.saveRecovery(kit, password.ifEmpty { null })
                                if (kitOffered) {
                                    if (sync.lastSignIn !== initialSignIn) signed(true) else sync.hidePanel()
                                } else home(CommonR.string.sync_finished)
                            }
                        }
                    }
                    Step.Delete -> {
                        state.accounts.forEach { Text("${it.name} · ${it.server}") }
                        Text(stringResource(CommonR.string.sync_deleteWarning))
                        Text(stringResource(CommonR.string.sync_deleteInboxes))
                        SyncButton(CommonR.string.sync_deleteConfirm) {
                            confirm { sync.delete(reviewedVersion); home(CommonR.string.sync_finished) }
                        }
                    }
                }
                if (ready && !working && exitWork.intValue == 0 && afterUnlock == null && !(step == Step.Recovery && kitOffered)) {
                    val done = !scanning && (step == Step.Home || step == root || step == Step.Joined)
                    val label = when {
                        scanning -> CommonR.string.tvPair_enterCode
                        step == Step.Joined && state.hasProfiles -> CommonR.string.sync_tvLater
                        done -> CommonR.string.common_done
                        step in setOf(Step.Accounts, Step.Account, Step.Match, Step.Devices, Step.AddDevice, Step.Security, Step.Advanced) ->
                            CommonR.string.common_back
                        else -> CommonR.string.common_cancel
                    }
                    SyncLink(label, ::back)
                }
            }
        }
    }
}

@Composable
private fun PasswordField(value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        label = { Text(stringResource(CommonR.string.sync_passwordOptional)) })
}

@Composable
private fun SyncButton(label: Int, enabled: Boolean = true, action: () -> Unit) {
    Button(onClick = action, modifier = Modifier.fillMaxWidth(), enabled = enabled) { Text(stringResource(label)) }
}

@Composable
private fun SyncLink(label: Int, action: () -> Unit) {
    TextButton(onClick = action) { Text(stringResource(label)) }
}

@Composable
private fun SyncExitPanel(
    sync: PhoneSync,
    accounts: List<SyncAccount>,
    reviewedVersion: Long,
    exitWork: MutableIntState,
    confirm: (suspend () -> Unit) -> Unit,
    finished: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var reviews by remember(accounts) { mutableStateOf(emptyMap<SyncAccount, SyncExitReview>()) }
    var confirmed by remember(accounts) { mutableStateOf(emptySet<SyncExitReview>()) }
    var failed by remember(accounts) { mutableStateOf(emptySet<SyncAccount>()) }
    var keep by remember { mutableStateOf(true) }
    val busy = exitWork.intValue > 0

    suspend fun check(account: SyncAccount, pin: String? = null, password: String? = null) {
        confirmed = confirmed.filterNot { it.account == account }.toSet()
        failed -= account
        try {
            val result = sync.reviewExit(account, pin, password)
            reviews += account to result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed += account
        }
    }
    LaunchedEffect(accounts) {
        exitWork.intValue++
        try { accounts.forEach { check(it) } }
        finally { exitWork.intValue-- }
    }
    Text(stringResource(CommonR.string.sync_stopCheck))
    for (account in accounts) androidx.compose.runtime.key(account) {
        Text("${account.name} · ${account.server}", style = MaterialTheme.typography.titleMedium)
        var pin by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        val review = reviews[account]
        if (account in failed) Text(stringResource(CommonR.string.sync_retry), color = MaterialTheme.colorScheme.error)
        if (review?.needsPin == true) {
            OutlinedTextField(pin, { pin = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                label = { Text(stringResource(CommonR.string.sync_profileMainPin)) })
        }
        if (review?.canAddPassword == true) {
            OutlinedTextField(password, { password = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                label = { Text(stringResource(CommonR.string.sync_addPassword)) })
        }
        if (review?.needsPin == true || review?.canAddPassword == true || account in failed) {
            val add = review?.canAddPassword == true && password.isNotEmpty()
            SyncButton(if (add) CommonR.string.sync_addPassword else CommonR.string.common_tryAgain, !busy) {
                if (exitWork.intValue > 0) return@SyncButton
                exitWork.intValue++
                scope.launch {
                    try {
                        check(account, pin, password.takeIf { add })
                        password = ""
                    } finally { exitWork.intValue-- }
                }
            }
        }
        if (review != null && !review.needsPin && account !in failed) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(review in confirmed, { confirmed = if (it) confirmed + review else confirmed - review })
                Text(stringResource(CommonR.string.sync_confirmProvider))
            }
        }
    }
    if (busy) CircularProgressIndicator()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(keep, { keep = it })
        Text(stringResource(CommonR.string.sync_keepKeys))
    }
    Text(stringResource(CommonR.string.sync_deleteWarning))
    Text(stringResource(CommonR.string.sync_deleteInboxes))
    SyncButton(CommonR.string.sync_deleteConfirm, !busy && failed.isEmpty() && confirmed.size == accounts.size) {
        confirm { sync.stop(confirmed, keep, reviewedVersion); finished() }
    }
}

@Composable
private fun SyncDeviceLabel(device: org.siloserver.silo.common.sync.SyncDevice, accounts: List<SyncAccount>) {
    if (!device.app && !device.sharedTv) {
        Text(device.name, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(CommonR.string.sync_personalAccess))
        accounts.forEach { Text("${it.name} · ${it.server}") }
        return
    }
    if (device.app) Text(stringResource(CommonR.string.sync_pageThirdParty), color = MaterialTheme.colorScheme.primary)
    Text(device.name, style = MaterialTheme.typography.titleMedium)
    device.memberships.forEach { Text(it) }
    device.uncertainMemberships.forEach { Text(stringResource(CommonR.string.sync_tvAccessUnconfirmed, it)) }
    if (device.app) {
        Text(device.id, style = MaterialTheme.typography.bodySmall)
    }
}
