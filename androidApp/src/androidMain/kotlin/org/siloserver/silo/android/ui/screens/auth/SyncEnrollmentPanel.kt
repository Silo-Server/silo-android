package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.R
import org.siloserver.silo.common.sync.EnrollmentFailure
import org.siloserver.silo.common.sync.EnrollmentMember
import org.siloserver.silo.common.sync.EnrollmentProfileOutcome
import org.siloserver.silo.common.sync.EnrollmentProgress
import org.siloserver.silo.common.sync.EnrollmentResult
import org.siloserver.silo.common.sync.EnrollmentRow
import org.siloserver.silo.common.sync.EnrollmentStep
import org.siloserver.silo.common.sync.IdentityChoice
import org.siloserver.silo.common.sync.MembershipOutcome
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.SyncEnrollmentCoordinator
import org.siloserver.silo.common.sync.SyncIdentityPrompt
import org.siloserver.silo.common.sync.SyncMembershipStatus
import org.siloserver.silo.common.sync.SyncPanelRequest
import org.siloserver.silo.common.sync.applyEnrollment
import org.siloserver.silo.common.sync.enrollProfiles
import org.siloserver.silo.common.sync.enrollmentReview

@Composable
internal fun SyncEnrollmentPanel(sync: PhoneSync, request: SyncPanelRequest) {
    val actions = rememberSecretActions()
    val unlock = rememberSyncUnlock(actions)
    val offer = rememberSyncWatchOffer()
    val saved by sync.state.collectAsState()
    var session by remember { mutableStateOf<SyncEnrollmentCoordinator?>(null) }
    var locked by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<EnrollmentMember?>(null) }
    var libraries by remember { mutableStateOf<EnrollmentRow?>(null) }
    var identity by remember { mutableStateOf<Pair<SyncIdentityPrompt, CompletableDeferred<IdentityChoice>>?>(null) }

    suspend fun confirm(prompt: SyncIdentityPrompt) = withContext(Dispatchers.Main.immediate) {
        val answer = CompletableDeferred<IdentityChoice>()
        identity = prompt to answer
        try { answer.await() } finally { identity = null }
    }

    fun prepare() = actions.work {
        sync.reload()
        session = sync.prepareEnrollment(request)
        locked = sync.state.value.enabled || sync.state.value.accounts.isNotEmpty() || sync.state.value.hasProfiles
    }
    LaunchedEffect(request) { prepare() }
    val coordinator = session
    if (coordinator == null) {
        SyncSecretDialog(actions, R.string.sync_title, sync::hidePanel) {
            if (!actions.busy && actions.failure != null) {
                TextButton(onClick = ::prepare) { Text(stringResource(R.string.common_retry)) }
            }
            TextButton(onClick = sync::hidePanel) { Text(stringResource(R.string.common_cancel)) }
        }
        return
    }
    val progress by coordinator.state.collectAsState()
    val step = progress.step
    val enrolled = coordinator.rows.mapNotNull { progress.results[it.id]?.member?.account }.filter { it in saved.accounts }
    val invite = enrolled.isNotEmpty() && saved.enabled && saved.devices.any { it.tv }
    LaunchedEffect(step, invite, progress.enabledHere) {
        if (progress.enabledHere || step == EnrollmentStep.Completed) offer.finish()
        if (step == EnrollmentStep.Completed && !invite) {
            delay(1200)
            sync.hidePanel()
        }
        if (step == EnrollmentStep.Dismissed) sync.hidePanel()
    }
    fun dismiss() {
        when {
            identity != null -> identity?.second?.complete(IdentityChoice.Cancel)
            actions.busy -> Unit
            progress.enabledHere -> coordinator.finishResolution()
            else -> {
                if (step == EnrollmentStep.Choosing && !locked) offer.finish()
                sync.hidePanel()
            }
        }
    }
    if (!locked && step == EnrollmentStep.Backup) {
        SyncBackupPanel(sync, issues = progress.selected.any { progress.results[it]?.resolved != true }, onDone = sync::hidePanel)
        return
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (!actions.external) {
            actions.cancel()
            identity = null
            review = null
            libraries = null
            locked = true
        }
    }
    if (locked) {
        SyncSecretDialog(actions, R.string.sync_title, ::dismiss) {
            Button(enabled = !actions.busy, onClick = { unlock { locked = false } }) {
                Text(stringResource(R.string.sync_locked))
            }
            if (!progress.enabledHere) TextButton(onClick = ::dismiss) { Text(stringResource(R.string.common_cancel)) }
        }
        return
    }
    review?.let { member ->
        EnrollmentProfilePanel(
            account = member.account,
            load = { sync.enrollmentReview(member) },
            applyChoice = { draft, choice -> sync.applyEnrollment(member, draft, choice) },
            keepSeparate = { sync.enrollProfiles(member, share = false) },
            onResult = { outcome -> coordinator.reviewed(member, outcome); review = null },
            onClose = { review = null },
        )
        return
    }
    libraries?.let { row ->
        val member = progress.results.getValue(row.id).member ?: return@let
        SyncProfilePanel(sync, member.account) {
            libraries = null
            actions.work { coordinator.retry(row, review = ::confirm) }
        }
        return
    }
    val multiple = coordinator.rows.size > 1
    val title = when (step) {
        EnrollmentStep.Choosing -> if (multiple) R.string.siloSync_setupOffer else R.string.siloSync_addLoginQuestion
        EnrollmentStep.Resolving -> if (progress.activationFailure == null && progress.selected.all {
            progress.results[it]?.member != null
        }) R.string.sync_profileReview else R.string.siloSync_attention
        else -> R.string.sync_title
    }
    key(step) {
        SyncSecretDialog(actions, title, ::dismiss) {
            val ask = identity
            if (ask != null) {
                val (prompt, answer) = ask
                Text(prompt.server)
                Text("${prompt.previous} → ${prompt.current}")
                Text(stringResource(if (prompt.replace) R.string.sync_replaceAccount else R.string.sync_confirmIdentity))
                TextButton(onClick = { answer.complete(IdentityChoice.Cancel) }) { Text(stringResource(R.string.common_cancel)) }
                if (!prompt.replace) TextButton(onClick = { answer.complete(IdentityChoice.Different) }) {
                    Text(stringResource(R.string.player_stats_no))
                }
                Button(onClick = { answer.complete(IdentityChoice.Continue) }) { Text(stringResource(R.string.companion_continue)) }
                return@SyncSecretDialog
            }
            when (step) {
                EnrollmentStep.Choosing -> {
                    EnrollmentPicker(coordinator, progress, saved.enabled, !actions.busy) {
                        // Android protects the app opener with an authenticated Keystore key.
                        if (!saved.enabled) unlock { coordinator.start(::confirm) }
                        else actions.work { coordinator.start(::confirm) }
                    }
                    TextButton(onClick = ::dismiss, enabled = !actions.busy) { Text(stringResource(R.string.siloSync_setupLater)) }
                }
                EnrollmentStep.Enrolling -> {
                    progress.current?.let { Text(it.name); Text(it.serverName) }
                    if (progress.total > 1) Text("${minOf(progress.completed + 1, progress.total)} / ${progress.total}")
                    TextButton(onClick = actions::cancel) { Text(stringResource(R.string.common_cancel)) }
                }
                EnrollmentStep.Resolving -> {
                    progress.activationFailure?.let { problem ->
                        Text(stringResource(problem.message()))
                        Button(enabled = !actions.busy, onClick = { unlock { coordinator.retryActivation() } }) {
                            Text(stringResource(R.string.common_retry))
                        }
                    }
                    for (row in coordinator.rows.filter { it.id in progress.selected }) key(row.id) {
                        val result = progress.results.getValue(row.id)
                        Text(row.name, style = MaterialTheme.typography.titleMedium)
                        Text(row.serverName)
                        EnrollmentResolution(result, !actions.busy,
                            renew = { actions.work { sync.renewEnrollment(coordinator, row) } },
                            retry = { pin, replace ->
                                val task: suspend () -> Unit = { coordinator.retry(row, pin, replace, ::confirm) }
                                if (!saved.enabled) unlock(task) else actions.work(task)
                            },
                            review = { review = result.member },
                            libraries = { libraries = row },
                        )
                        HorizontalDivider()
                    }
                    if (invite) SyncTvInvitations(sync, saved, enrolled)
                    Button(onClick = coordinator::finishResolution, enabled = !actions.busy) {
                        Text(stringResource(if (progress.enabledHere) R.string.companion_continue else R.string.common_done))
                    }
                }
                EnrollmentStep.Completed -> {
                    Text(stringResource(R.string.siloSync_accountAdded))
                    if (invite) {
                        SyncTvInvitations(sync, saved, enrolled)
                        Button(onClick = ::dismiss) { Text(stringResource(R.string.common_done)) }
                    }
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun EnrollmentPicker(
    coordinator: SyncEnrollmentCoordinator, progress: EnrollmentProgress, enabled: Boolean, idle: Boolean, start: () -> Unit,
) {
    val multiple = coordinator.rows.size > 1
    Text(stringResource(R.string.sync_description))
    for (group in coordinator.rows.groupBy { it.group }.values) {
        Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(group.first().serverName, style = MaterialTheme.typography.titleMedium)
                group.first().host?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                for (row in group) {
                    val included = row.id in progress.selected
                    val selectable = multiple && row.eligible && progress.results[row.id]?.member == null
                    val modifier = if (selectable) Modifier.toggleable(included, idle, Role.Checkbox) {
                        coordinator.select(row, it)
                    } else Modifier
                    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(row.name)
                            if (!row.eligible || progress.results[row.id]?.member != null) {
                                Text(stringResource(when (row.status) {
                                    SyncMembershipStatus.Paired -> R.string.siloSync_matchShared
                                    SyncMembershipStatus.NeedsSignIn -> R.string.account_signInAgain
                                    SyncMembershipStatus.NeedsAttention -> R.string.siloSync_attention
                                    else -> R.string.settings_on
                                }), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (selectable) Checkbox(checked = included, onCheckedChange = null, enabled = idle)
                    }
                }
            }
        }
    }
    if (multiple) Text("${stringResource(R.string.siloSync_setupIncluded)} · ${progress.selected.size}")
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(progress.syncProfiles, idle, Role.Switch, coordinator::useProfiles),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.siloSync_profileUse), modifier = Modifier.weight(1f))
        Switch(checked = progress.syncProfiles, onCheckedChange = null, enabled = idle)
    }
    Text(stringResource(if (multiple) R.string.siloSync_setupDetails else R.string.siloSync_addLoginDetail),
        style = MaterialTheme.typography.bodySmall)
    Button(onClick = start, modifier = Modifier.fillMaxWidth(),
        enabled = idle && (progress.selected.isNotEmpty() || (!enabled && coordinator.hadLocalAccounts))) {
        Text(stringResource(if (enabled) R.string.siloSync_addLoginAction else R.string.sync_turnOn))
    }
}

private fun EnrollmentFailure?.message() = when (this) {
    EnrollmentFailure.Capacity -> R.string.sync_listCapacity
    EnrollmentFailure.Unsupported -> R.string.sync_updateRequired
    EnrollmentFailure.ServerKeyChanged -> R.string.sync_serverKeyChanged
    EnrollmentFailure.Changed -> R.string.sync_reviewAgain
    else -> R.string.sync_retry
}

@Composable
private fun EnrollmentResolution(
    result: EnrollmentResult, idle: Boolean, renew: () -> Unit,
    retry: (String?, Boolean) -> Unit, review: () -> Unit, libraries: () -> Unit,
) {
    val needsPin = result.membership == MembershipOutcome.RequiresPin ||
        result.profiles == EnrollmentProfileOutcome.RequiresPin || result.needsPinForConflict
    var pin by remember(result) { mutableStateOf("") }
    var replacing by remember(result) { mutableStateOf(false) }
    if (result.member != null) Text(stringResource(R.string.siloSync_accountAdded))
    if (needsPin) {
        if (result.wrongPin) Text(stringResource(R.string.pin_wrong), color = MaterialTheme.colorScheme.error)
        OutlinedTextField(pin, { input -> if (input.length <= 4 && input.all { it in '0'..'9' }) pin = input },
            label = { Text(stringResource(R.string.sync_profileMainPin)) }, enabled = idle, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
    }
    val action = when {
        result.membership == MembershipOutcome.Conflict -> {
            if (!replacing) {
                TextButton(enabled = idle, onClick = { replacing = true }) { Text(stringResource(R.string.siloSync_replacePersonKeyTitle)) }
                return
            }
            Text(stringResource(R.string.siloSync_replacePersonKeyPrompt))
            TextButton(enabled = idle, onClick = { replacing = false; pin = "" }) { Text(stringResource(R.string.common_cancel)) }
            R.string.siloSync_replacePersonKeyTitle
        }
        needsPin -> R.string.common_retry
        result.membership == MembershipOutcome.Renew -> {
            Button(enabled = idle, onClick = renew) { Text(stringResource(R.string.account_signInAgain)) }
            return
        }
        result.membership == MembershipOutcome.Unavailable -> {
            Text(stringResource(result.failure.message()))
            R.string.common_retry
        }
        result.profiles == EnrollmentProfileOutcome.Unavailable -> {
            Text(stringResource(R.string.sync_profilePending))
            R.string.common_retry
        }
        else -> {
            when {
                result.membership == MembershipOutcome.Denied -> Text(stringResource(R.string.error_permission_denied))
                result.membership == MembershipOutcome.Disabled -> Text(stringResource(R.string.error_capability_disabled))
                result.membership == MembershipOutcome.Changed -> Text(stringResource(R.string.siloSync_identityError))
                result.profiles == EnrollmentProfileOutcome.Unsupported -> Text(stringResource(R.string.sync_updateRequired))
                result.profiles == EnrollmentProfileOutcome.ReviewRequired ->
                    Button(enabled = idle, onClick = review) { Text(stringResource(R.string.sync_profileReview)) }
                result.profiles == EnrollmentProfileOutcome.AwaitingLibraries -> {
                    Text(stringResource(R.string.sync_profileLibraryChoice))
                    Button(enabled = idle, onClick = libraries) { Text(stringResource(R.string.sync_profileReview)) }
                }
                result.profiles == EnrollmentProfileOutcome.Separate -> Text(stringResource(R.string.siloSync_profilesSeparate))
                result.profiles == EnrollmentProfileOutcome.Synced -> Text(stringResource(R.string.siloSync_profilesShared))
            }
            return
        }
    }
    Button(enabled = idle && (!needsPin || pin.length == 4), onClick = {
        retry(pin.takeIf { needsPin }, replacing)
        replacing = false
        pin = ""
    }) { Text(stringResource(action)) }
}
