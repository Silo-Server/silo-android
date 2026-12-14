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
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.sync.EnrollmentPinRequired
import org.siloserver.silo.common.sync.EnrollmentRefused
import org.siloserver.silo.common.sync.AccountAccess
import org.siloserver.silo.common.sync.PhoneSync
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

private enum class Step { Home, Pair, Join, Confirm, Restore, Recovery, Save, Delete, Tv, Choose, Send, Receive, Share, Devices, Remove, Invite, Services, Revoke, NextProfile, TurnOff, Stop, Import, Pending, Offer, Results }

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
    val allowLink = panel.page
    var pageOpen by remember { mutableStateOf(false) }
    if (allowLink != null || pageOpen) {
        SyncPagePanel(sync, allowLink ?: panel.pairing) {
            pageOpen = false
            if (allowLink != null || panel.pairing != null) sync.hidePanel()
        }
        return
    }
    val state by sync.state.collectAsState()
    var step by remember { mutableStateOf(when {
        link != null || panel.enrollment != null -> Step.Confirm
        panel.pairing != null -> Step.Pair
        else -> Step.Home
    }) }
    var enrollment by remember { mutableStateOf(panel.enrollment) }
    var refusal by remember { mutableStateOf<EnrollmentRefused?>(null) }
    var pinProfile by remember { mutableStateOf<String?>(null) }
    var pin by remember { mutableStateOf("") }
    var pendingProfiles by remember { mutableStateOf(false) }
    var join by remember(link) { mutableStateOf(link) }
    var text by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var storeUrl by remember { mutableStateOf(sync.services.store) }
    var relayUrl by remember { mutableStateOf(sync.services.relay) }
    var pageUrl by remember { mutableStateOf(sync.services.page) }
    var password by remember { mutableStateOf("") }
    var kit by remember { mutableStateOf("") }
    var deviceRequest by remember { mutableStateOf<org.siloserver.silo.common.sync.DevicePairRequest?>(null) }
    var invitationQr by remember { mutableStateOf<String?>(null) }
    var invite by remember { mutableStateOf<org.siloserver.silo.common.sync.SyncDevice?>(null) }
    var requests by remember { mutableStateOf(emptyList<PendingSignIn>()) }
    var removeAccount by remember { mutableStateOf<org.siloserver.silo.common.sync.SyncAccount?>(null) }
    var removeDevice by remember { mutableStateOf<org.siloserver.silo.common.sync.SyncDevice?>(null) }
    var profileReview by remember { mutableStateOf<org.siloserver.silo.common.sync.SyncAccount?>(null) }
    var resumeSignIn by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<org.siloserver.silo.common.sync.TvPairingRequest?>(null) }
    var choices by remember { mutableStateOf(emptyList<CompanionPairingDestination>()) }
    var reviewedVersion by remember { mutableStateOf(0L) }
    var reviewedRecovery by remember { mutableStateOf<String?>(null) }
    var offerAccount by remember { mutableStateOf<SyncAccount?>(null) }
    var pairResults by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    val initialSignIn = remember { sync.lastSignIn }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var scanning by remember { mutableStateOf(false) }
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

    androidx.compose.runtime.DisposableEffect(request, deviceRequest) {
        val tvSession = request
        val deviceSession = deviceRequest
        onDispose {
            tvSession?.disconnect()
            deviceSession?.disconnect()
        }
    }

    fun home(message: Int? = null) {
        if (panel.pairing != null) {
            sync.hidePanel()
            return
        }
        step = Step.Home
        imports = null
        text = ""
        password = ""
        kit = ""
        join = null
        enrollment = null
        refusal = null
        pinProfile = null
        pin = ""
        scanning = false
        request?.disconnect()
        request = null
        deviceRequest?.disconnect()
        deviceRequest = null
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
                if (saved.recoveryPending || saved.deletePending || saved.unavailable) home()
                else failure = CommonR.string.sync_retry
            }
            finally { working = false }
        }
    }

    fun signed(result: Boolean) {
        if (result) {
            sync.hidePanel()
            onSignedIn()
        } else home(CommonR.string.sync_approval)
    }

    fun afterJoin() {
        val account = sync.lastSignIn
        if (account != null && sync.state.value.enabled && sync.state.value.devices.any { it.tv }) {
            offerAccount = account
            selected = emptySet()
            step = Step.Offer
        } else signed(true)
    }

    val receiver = org.koin.compose.koinInject<org.siloserver.silo.common.sync.TvSync>()
    LaunchedEffect(receiver) {
        receiver.requestInboxRefresh()
        work { sync.reload() }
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

    fun back() {
        identity?.let { it.second.complete(IdentityChoice.Cancel); return }
        if (working || exitWork.intValue > 0 || afterUnlock != null) return
        when {
            step == Step.NextProfile -> afterJoin()
            step == Step.Offer -> signed(true)
            step == Step.Home && sync.lastSignIn !== initialSignIn -> signed(true)
            scanning -> scanning = false
            step == Step.Home || (step == Step.Confirm && link != null) -> sync.hidePanel()
            else -> home()
        }
    }

    fun readCode(input: String) {
        text = input
        scanning = false
        work {
            when (step) {
                Step.Join -> {
                    join = SyncJoin.parse(input, address)
                    step = Step.Confirm
                }
                Step.Send -> {
                    deviceRequest = sync.prepareDevice(input.trim())
                    step = Step.Share
                }
                Step.Tv -> {
                    choices = sync.tvAccounts()
                    if (choices.isEmpty()) {
                        failure = CommonR.string.servers_accountPage_needsSignIn
                        return@work
                    }
                    request = sync.prepareTv(input.trim())
                    selected = emptySet()
                    step = Step.Choose
                }
                else -> Unit
            }
        }
    }

    val reviewing = profileReview
    if (reviewing != null) {
        SyncProfilePanel(sync, reviewing) {
            profileReview = null
            if (resumeSignIn) afterJoin() else home()
        }
        return
    }

    LaunchedEffect(step) {
        if (step != Step.Home) {
            failure = null
            notice = null
        }
        if (step == Step.Receive) {
            try {
                sync.receiveDevice(imports) { invitationQr = it }
                home(CommonR.string.sync_finished)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                home()
                failure = CommonR.string.sync_retry
            }
        }
    }
    val secret = pinProfile != null || step in setOf(Step.Receive, Step.Send, Step.Share, Step.Stop) || scanning || step in setOf(Step.Save, Step.Recovery, Step.Restore, Step.Tv, Step.Choose, Step.Join)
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
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    stringResource(when (step) {
                        Step.Home, Step.Pair -> CommonR.string.sync_title
                        Step.Join, Step.Confirm -> CommonR.string.sync_join
                        Step.Restore -> CommonR.string.sync_useRecovery
                        Step.Recovery, Step.Save -> CommonR.string.sync_recoveryCode
                        Step.Delete -> CommonR.string.sync_deleteTitle
                        Step.Tv -> CommonR.string.sync_pairTv
                        Step.Choose -> CommonR.string.sync_chooseTv
                        Step.Offer -> CommonR.string.sync_invitePaired
                        Step.Results -> CommonR.string.sync_pairTv
                        Step.Send, Step.Share -> CommonR.string.sync_addDevice
                        Step.Receive -> CommonR.string.sync_fromDevice
                        Step.Devices -> CommonR.string.sync_manageDevices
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
                } else if (working) {
                    CircularProgressIndicator()
                } else if (scanning) {
                    SyncScanner(onRead = ::readCode)
                } else when (step) {
                    Step.Pair -> {
                        val code = requireNotNull(panel.pairing)
                        if (state.canEnroll) SyncLink(CommonR.string.sync_pairTv) {
                            step = Step.Tv
                            readCode(code)
                        }
                        if (state.enabled || state.accounts.isNotEmpty()) SyncLink(CommonR.string.sync_addDevice) {
                            step = Step.Send
                            readCode(code)
                        }
                        if (state.enabled || state.canEnroll) {
                            TextButton(onClick = { pageOpen = true }) { Text(sync.services.page) }
                        } else if (state.accounts.isEmpty()) {
                            Text(stringResource(CommonR.string.sync_pageUnavailable))
                            SyncLink(CommonR.string.common_signIn) { sync.showPanel() }
                        }
                    }
                    Step.Home -> {
                        Text(stringResource(CommonR.string.sync_description))
                        if (state.logoutPending) {
                            Text(stringResource(CommonR.string.sync_logoutPending))
                            for (job in state.signOuts) {
                                val tasks = listOfNotNull(
                                    if (job.televisions) stringResource(CommonR.string.sync_pendingTvSessions) else null,
                                    if (job.players) stringResource(CommonR.string.sync_connectedApps) else null,
                                    if (job.keys) stringResource(CommonR.string.sync_pendingServerKeys) else null,
                                    if (job.logout) stringResource(CommonR.string.common_signOut) else null,
                                )
                                Text((listOf(job.account, job.server) + tasks).joinToString(" · "))
                                job.recovery?.let { recovery ->
                                    SyncLink(CommonR.string.common_retry) {
                                        work {
                                            if (!sync.retryDeparture(recovery)) failure = CommonR.string.sync_logoutPending
                                        }
                                    }
                                }
                            }
                        }
                        if (state.recoveryPending) Text(stringResource(CommonR.string.sync_recoveryUncertain))
                        if (state.deletePending) Text(stringResource(CommonR.string.sync_deleteUncertain))
                        if (state.unavailable) Text(stringResource(CommonR.string.sync_hostUnavailable))
                        if (state.reviewAgain || state.recoveryConfirmed) {
                            Text(stringResource(if (state.reviewAgain) CommonR.string.sync_reviewAgain else CommonR.string.sync_recoveryActive))
                            SyncLink(CommonR.string.common_done) { work { sync.clearNotice() } }
                        }
                        if (state.backupPending) {
                            Text(stringResource(CommonR.string.sync_backupPending))
                            SyncLink(CommonR.string.sync_retryBackup) { confirm { sync.retryBackup() } }
                        }
                        if (state.pending) {
                            if (!state.logoutPending) Text(stringResource(CommonR.string.sync_pending))
                            if (state.pendingApps.isNotEmpty()) {
                                Text(stringResource(CommonR.string.sync_pendingAppAccess))
                                state.pendingApps.forEach { Text(it) }
                            }
                            if (!state.enabled) SyncLink(CommonR.string.common_retry) { work { sync.refresh(); home(CommonR.string.sync_finished) } }
                        }
                        if (state.enabled) {
                            SyncButton(CommonR.string.sync_refresh) { work { sync.refresh(); home(CommonR.string.sync_finished) } }
                        } else {
                            SharedTabletSetup { signed(true) }
                            SyncButton(CommonR.string.sync_turnOn) {
                                confirm { sync.enable(); step = Step.Recovery }
                            }
                            if (state.accounts.isEmpty()) {
                                SyncLink(CommonR.string.sync_useRecovery) { step = Step.Restore }
                                SyncLink(CommonR.string.sync_fromDevice) { step = Step.Receive }
                            } else SyncLink(CommonR.string.sync_importAccounts) {
                                imports = emptySet()
                                step = Step.Import
                            }
                        }
                        SyncKeyControls(sync, state, ::confirm, ::work) { home(CommonR.string.sync_finished) }
                        SyncLink(CommonR.string.sync_join) { step = Step.Join }
                        if (state.enabled || state.canEnroll) SyncLink(CommonR.string.sync_pageOpen) { pageOpen = true }
                        if (state.enabled || state.accounts.isNotEmpty()) SyncLink(CommonR.string.sync_addDevice) { step = Step.Send }
                        if (state.canEnroll) {
                            SyncLink(CommonR.string.sync_addAccount) {
                                work {
                                    join = null
                                    enrollment = sync.enrollmentLogin()
                                    step = Step.Confirm
                                }
                            }
                            SyncLink(CommonR.string.sync_pairTv) { step = Step.Tv }
                        }
                        if (state.savedLogins.isNotEmpty()) Text(stringResource(CommonR.string.sync_savedLogins))
                        for (saved in state.savedLogins) {
                            TextButton(onClick = {
                                work {
                                    join = null
                                    enrollment = sync.enrollmentLogin(saved.localId)
                                    step = Step.Confirm
                                }
                            }) { Text("${saved.name} · ${saved.server}") }
                        }
                        for (account in state.accounts) {
                            Text("${account.name} · ${account.server}", style = MaterialTheme.typography.titleMedium)
                            if (account in state.pendingProfiles) Text(stringResource(CommonR.string.sync_profilePending))
                            val access = state.access[account]
                            when (access) {
                                AccountAccess.Approval -> Text(stringResource(CommonR.string.sync_approval))
                                AccountAccess.Offline -> Text(stringResource(CommonR.string.sync_introOffline))
                                AccountAccess.SignIn -> Text(stringResource(CommonR.string.sync_introSignIn))
                                AccountAccess.ChangedKey -> Text(stringResource(CommonR.string.sync_serverKeyChanged))
                                AccountAccess.Connected -> Text(stringResource(CommonR.string.companion_progressSignedIn, account.name))
                                AccountAccess.Waiting -> CircularProgressIndicator()
                                null -> Unit
                            }
                            if (account in state.unverified || access == AccountAccess.SignIn) {
                                SyncLink(CommonR.string.common_signIn) { work { sync.signInOnServer(account) } }
                            } else Row {
                                if (access != AccountAccess.Connected) {
                                    SyncLink(CommonR.string.common_signIn) { work { signed(sync.signIn(account)) } }
                                }
                                SyncLink(CommonR.string.account_profiles) { profileReview = account }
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
                        if (state.devices.isNotEmpty()) SyncLink(CommonR.string.sync_manageDevices) { step = Step.Devices }
                        if (state.enabled) {
                            SyncLink(if (state.hasRecovery) CommonR.string.sync_replaceRecovery else CommonR.string.sync_newRecoveryCode) {
                                step = Step.Recovery
                            }
                            if (state.hasRecovery) {
                                SyncLink(CommonR.string.sync_changeRecoveryPassword) { step = Step.Recovery }
                                SyncLink(CommonR.string.sync_revokeRecovery) { reviewedRecovery = state.recovery; step = Step.Revoke }
                            }
                            SyncLink(CommonR.string.sync_turnOff) { step = Step.TurnOff }
                            SyncLink(CommonR.string.sync_deleteTitle) { reviewedVersion = state.version; step = Step.Delete }
                            SyncLink(CommonR.string.sync_stopUsing) { reviewedVersion = state.version; step = Step.Stop }
                        }
                        SyncLink(CommonR.string.sync_selectService) { step = Step.Services }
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
                        SyncKeyControls(sync, state, ::confirm, ::work, imports) { home(CommonR.string.sync_finished) }
                    }
                    Step.Stop -> SyncExitPanel(sync, state.accounts, reviewedVersion, exitWork, ::confirm) { home(CommonR.string.sync_finished) }
                    Step.NextProfile -> {
                        Text(stringResource(CommonR.string.sync_reviewAfterSignIn))
                        SyncButton(CommonR.string.companion_continue) { afterJoin() }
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
                    Step.Devices -> {
                        for (device in state.devices) {
                            if (device.app && device == state.devices.first { it.app }) {
                                Text(stringResource(CommonR.string.sync_connectedApps), style = MaterialTheme.typography.titleLarge)
                            }
                            SyncDeviceLabel(device)
                            if (device.inboxPending) {
                                device.memberships.forEach { Text(it) }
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
                            if (device != null) SyncDeviceLabel(device)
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
                        Text(stringResource(CommonR.string.sync_scanDevice))
                        val qr = invitationQr
                        if (qr == null) CircularProgressIndicator() else SyncQr(qr)
                    }
                    Step.Share -> {
                        Text(requireNotNull(deviceRequest).name, style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(CommonR.string.sync_confirmDevice))
                        SyncButton(CommonR.string.sync_addDevice) {
                            work { sync.sendDevice(requireNotNull(deviceRequest)); home(CommonR.string.sync_finished) }
                        }
                    }
                    Step.Join, Step.Tv, Step.Send, Step.Restore -> {
                        if (step == Step.Join) {
                            OutlinedTextField(address, { address = it }, singleLine = true,
                                label = { Text(stringResource(CommonR.string.setup_phone_enterAddress)) })
                        }
                        OutlinedTextField(text, { text = it }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            label = { Text(stringResource(when (step) {
                                Step.Tv -> CommonR.string.sync_tvCode
                                Step.Send -> CommonR.string.sync_addDevice
                                Step.Restore -> CommonR.string.sync_recoveryCode
                                else -> CommonR.string.sync_code
                            })) })
                        SyncLink(CommonR.string.sync_scan) { scanning = true }
                        if (step == Step.Restore) {
                            PasswordField(password) { password = it }
                            SyncButton(CommonR.string.companion_continue) {
                                confirm { sync.restore(text.trim(), password.ifEmpty { null }, imports); home(CommonR.string.sync_finished) }
                            }
                        } else {
                            SyncButton(CommonR.string.companion_continue, text.isNotBlank()) { readCode(text) }
                        }
                    }
                    Step.Confirm -> {
                        val target = enrollment
                        if (target != null) Text("${target.name} · ${target.serverName}", style = MaterialTheme.typography.titleMedium)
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
                        fun add(profiles: Boolean) {
                            pendingProfiles = profiles
                            work {
                                val request = join
                                check((request == null) != (target == null))
                                val input = pin
                                pin = ""
                                if (insecure != null) {
                                    require(allowCleartext)
                                    consent.approve(insecure)
                                }
                                val result = if (request != null) sync.join(request, profiles, ::confirmIdentity)
                                    else sync.enroll(requireNotNull(target), profiles, pinProfile, input, ::confirmIdentity)
                                if (profiles && result && sync.lastSignIn != null) {
                                    if (sync.needsProfileSelection()) step = Step.NextProfile
                                    else {
                                        resumeSignIn = true
                                        profileReview = sync.lastSignIn
                                    }
                                } else if (result) afterJoin() else signed(false)
                            }
                        }
                        when {
                            target?.restored != null -> {
                                Text(stringResource(CommonR.string.sync_confirmIdentity))
                                SyncButton(CommonR.string.sync_addAccount) { work { sync.confirmRestoredLogin(target); home(CommonR.string.sync_finished) } }
                            }
                            refusal?.disabled == true -> Text(stringResource(CommonR.string.error_capability_disabled))
                            refusal?.signInAgain == true && target != null -> {
                                Text(stringResource(CommonR.string.pairing_error_signInAgain, target.serverName))
                                SyncButton(CommonR.string.account_signInAgain) { work { sync.renewEnrollment(target) } }
                            }
                            refusal != null -> Text(stringResource(CommonR.string.error_permission_denied))
                            pinProfile != null -> SyncButton(CommonR.string.companion_continue, pin.length == 4) { add(pendingProfiles) }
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
                            work { sync.saveRecovery(kit, password.ifEmpty { null }); home(CommonR.string.sync_finished) }
                        }
                    }
                    Step.Delete -> {
                        Text(stringResource(CommonR.string.sync_deleteWarning))
                        Text(stringResource(CommonR.string.sync_deleteInboxes))
                        SyncButton(CommonR.string.sync_deleteConfirm) {
                            confirm { sync.delete(reviewedVersion); home(CommonR.string.sync_finished) }
                        }
                    }
                    Step.Offer -> {
                        val account = requireNotNull(offerAccount)
                        Text("${account.name} · ${account.server}")
                        val paired = state.devices.filter { it.tv }
                        for (device in paired) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(device.id in selected, { selected = if (it) selected + device.id else selected - device.id })
                                Text(device.name)
                            }
                        }
                        SyncButton(CommonR.string.companion_continue, selected.isNotEmpty()) {
                            work {
                                for (device in paired.filter { it.id in selected }) {
                                    sync.invite(device, account)
                                    selected -= device.id
                                }
                                signed(true)
                            }
                        }
                        SyncLink(CommonR.string.firstRun_tour_skip) { signed(true) }
                    }
                    Step.Results -> {
                        for (choice in choices.filter { it.key in selected }) {
                            Text(listOfNotNull(choice.account.username, choice.server.displayName).joinToString(" · "))
                            Text(stringResource(if (pairResults[choice.key] == true) CommonR.string.sync_finished else CommonR.string.sync_retry))
                        }
                        if (state.enabled && pairResults.values.any { !it }) {
                            SyncLink(CommonR.string.sync_pairTv) {
                                text = ""
                                step = Step.Tv
                            }
                        }
                        if (!state.enabled) Text(stringResource(CommonR.string.sync_tvAddServerHelp))
                        SyncButton(CommonR.string.common_done) { home() }
                    }
                    Step.Choose -> {
                        Text(request?.name.orEmpty(), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(CommonR.string.sync_pairConfirm))
                        for (account in choices) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(account.key in selected, {
                                    selected = if (it) selected + account.key else selected - account.key
                                })
                                Text(listOfNotNull(account.account.username, account.server.displayName).joinToString(" · "))
                            }
                        }
                        SyncButton(CommonR.string.companion_continue, selected.isNotEmpty()) {
                            work {
                                pairResults = sync.pairTv(requireNotNull(request), choices.filter { it.key in selected })
                                step = Step.Results
                            }
                        }
                    }
                }
                if (!working && exitWork.intValue == 0 && afterUnlock == null && step !in setOf(Step.Offer, Step.Results)) SyncLink(if (step == Step.Home) CommonR.string.common_done else CommonR.string.common_cancel, ::back)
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
private fun SyncDeviceLabel(device: org.siloserver.silo.common.sync.SyncDevice) {
    if (device.app) Text(stringResource(CommonR.string.sync_pageThirdParty), color = MaterialTheme.colorScheme.primary)
    Text(device.name, style = MaterialTheme.typography.titleMedium)
    if (device.app) {
        device.memberships.forEach { Text(it) }
        Text(device.id, style = MaterialTheme.typography.bodySmall)
    }
}
