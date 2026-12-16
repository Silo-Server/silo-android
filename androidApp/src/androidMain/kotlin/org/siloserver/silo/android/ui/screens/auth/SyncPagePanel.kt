package org.siloserver.silo.android.ui.screens.auth

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.sync.PageAction
import org.siloserver.silo.common.sync.PagePairRequest
import org.siloserver.silo.common.sync.PagePrompt
import org.siloserver.silo.common.sync.PageReview
import org.siloserver.silo.common.sync.PageTarget
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.WrongPairPurpose
import org.siloserver.silo.common.sync.openPage

internal class Approval<T>(val prompt: PagePrompt, private val onAnswer: (T) -> Unit) {
    private val result = CompletableDeferred<T>()
    fun answer(value: T) {
        if (result.isCompleted) return
        onAnswer(value)
        result.complete(value)
    }
    suspend fun await() = result.await()
}

internal class SyncPageReview : PageReview {
    var change by mutableStateOf<Approval<Boolean>?>(null)
    var access by mutableStateOf<Approval<List<PageTarget>>?>(null)
    var waiting by mutableStateOf(false)

    var committing by mutableStateOf(false)
        private set

    override fun changeDelivered() { committing = false }

    override suspend fun confirm(change: PagePrompt.Change): Boolean {
        val request = Approval<Boolean>(change) { committing = it && change.action != PageAction.Share }
        this.change = request
        try {
            val answer = request.await()
            if (change.action == PageAction.Share) waiting = answer
            return answer
        } finally {
            this.change = null
        }
    }

    override suspend fun choose(access: PagePrompt.Access): List<PageTarget> {
        val request = Approval<List<PageTarget>>(access) { committing = it.isNotEmpty() }
        this.access = request
        try {
            return request.await()
        } finally {
            this.access = null
        }
    }
}

@Composable
internal fun SyncPagePanel(
    sync: PhoneSync,
    initialLink: String?,
    connected: PagePairRequest? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var link by remember(initialLink) { mutableStateOf(initialLink) }
    var input by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var failure by remember(link) { mutableStateOf<Int?>(null) }
    val review = remember(link) { SyncPageReview() }
    LaunchedEffect(link, connected) {
        if (link == null && connected == null) return@LaunchedEffect
        try {
            val reply = if (connected != null) {
                sync.openPage(connected, review)
                null
            } else sync.openPage(requireNotNull(link), review)
            currentCoroutineContext().ensureActive()
            if (reply != null) {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(reply)).addCategory(Intent.CATEGORY_BROWSABLE))
            }
            onClose()
        } catch (cancel: CancellationException) {
            if (currentCoroutineContext().isActive) onClose()
            throw cancel
        } catch (error: Exception) {
            failure = if (error is WrongPairPurpose) CommonR.string.sync_wrongPairCode else CommonR.string.sync_retry
        } finally {
            review.changeDelivered()
        }
    }

    val change = review.change
    if (change != null && (change.prompt as PagePrompt.Change).action == PageAction.Share) {
        SyncPairingAlert(
            title = stringResource(CommonR.string.siloSync_reviewPageTitle),
            message = stringResource(CommonR.string.sync_pageShare),
            detail = sync.services.page,
            onAllow = { change.answer(true) },
            onDecline = { change.answer(false) },
        )
        return
    }

    val secure = if (connected != null || scanning || link != null || input.isNotEmpty()) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
    Dialog(onDismissRequest = { if (!review.committing) onClose() }, properties = DialogProperties(
        securePolicy = secure,
        dismissOnBackPress = !review.committing,
        dismissOnClickOutside = !review.committing,
    )) {
        Surface(shape = RoundedCornerShape(24.dp), tonalElevation = 4.dp) {
            val access = review.access
            key(link, change, access, failure) {
                // PlayerPrompt scrolls its content inside the space left by the actions.
                val panel = if (access == null) Modifier.verticalScroll(rememberScrollState()) else Modifier
                Column(Modifier.fillMaxWidth().then(panel).padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val title = if (review.waiting) CommonR.string.sync_title else CommonR.string.sync_pageOpen
                    Text(stringResource(title), style = MaterialTheme.typography.headlineSmall)
                    when {
                        review.committing -> CircularProgressIndicator()
                        failure != null -> {
                            Text(stringResource(requireNotNull(failure)), color = MaterialTheme.colorScheme.error)
                            if (connected == null) TextButton(onClick = { link = null }) { Text(stringResource(CommonR.string.sync_scan)) }
                        }
                        link == null && scanning -> SyncScanner { if (link == null) { scanning = false; link = it } }
                        link == null && connected == null -> {
                            Text(stringResource(CommonR.string.sync_pageIntro))
                            Button(onClick = { scanning = true }) { Text(stringResource(CommonR.string.sync_scan)) }
                            OutlinedTextField(input, { input = it }, singleLine = true,
                                label = { Text(stringResource(CommonR.string.sync_code)) },
                                visualTransformation = PasswordVisualTransformation())
                            TextButton(onClick = { link = input; input = "" }, enabled = input.isNotBlank()) {
                                Text(stringResource(CommonR.string.companion_continue))
                            }
                        }
                        change != null -> ChangePrompt(change.prompt as PagePrompt.Change, change::answer)
                        access != null -> PlayerPrompt(access.prompt as PagePrompt.Access, access::answer)
                        review.waiting -> {
                            Text(sync.services.page, style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(CommonR.string.siloSync_pageConnectedHelp))
                        }
                        else -> CircularProgressIndicator()
                    }
                    if (change == null && access == null && !review.committing) {
                        TextButton(onClick = { if (scanning) scanning = false else onClose() }) {
                            Text(stringResource(CommonR.string.common_cancel))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChangePrompt(change: PagePrompt.Change, answer: (Boolean) -> Unit) {
    val message = when (change.action) {
        PageAction.Share -> CommonR.string.sync_pageShare
        PageAction.Delete -> CommonR.string.sync_deleteWarning
        PageAction.RemoveAccount -> CommonR.string.sync_removeExplanation
        PageAction.RemoveServer -> CommonR.string.sync_pageRemoveServer
        PageAction.RemoveApp -> CommonR.string.sync_pageRemoveApp
        PageAction.RemoveDevice -> CommonR.string.sync_pageRemoveDevice
        PageAction.Rename -> CommonR.string.sync_pageRename
        PageAction.Picture -> CommonR.string.sync_pagePicture
    }
    Text(stringResource(message))
    if (change.action == PageAction.RemoveApp) Text(stringResource(CommonR.string.sync_pageThirdParty))
    change.details.forEach { Text(it, style = MaterialTheme.typography.titleMedium) }
    Button(onClick = { answer(true) }) {
        Text(stringResource(when (change.action) {
            PageAction.Delete -> CommonR.string.sync_deleteConfirm
            else -> CommonR.string.sync_pageApply
        }))
    }
    TextButton(onClick = { answer(false) }) { Text(stringResource(CommonR.string.sync_pageDecline)) }
}

@Composable
private fun ColumnScope.PlayerPrompt(access: PagePrompt.Access, answer: (List<PageTarget>) -> Unit) {
    var selected by remember { mutableStateOf(emptySet<PageTarget>()) }
    var reviewing by remember { mutableStateOf(false) }
    val chosen = access.targets.filter(selected::contains)
    val tooMany = chosen.count { it.accountId != null } > access.keys
    key(reviewing) {
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(CommonR.string.sync_pageThirdParty), color = MaterialTheme.colorScheme.primary)
            Text(access.name, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(CommonR.string.sync_pageAccess))
            access.destination?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (access.targets.isEmpty()) Text(stringResource(CommonR.string.sync_pageUnavailable))
            if (reviewing) Text(stringResource(CommonR.string.sync_pageReview), style = MaterialTheme.typography.titleMedium)
            if (reviewing && chosen.any { it.accountId != null }) Text(stringResource(CommonR.string.sync_pagePlayerPermissions))
            for (target in if (reviewing) chosen else access.targets) {
                Row {
                    if (!reviewing) {
                        Checkbox(target in selected, onCheckedChange = {
                            selected = if (it) selected + target else selected - target
                        })
                    }
                    Column {
                        Text(target.server, style = MaterialTheme.typography.titleMedium)
                        Text(target.account?.let { "$it · ${target.accountId}" } ?: stringResource(CommonR.string.sync_pageAddress))
                        target.addresses.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
        if (tooMany) Text(stringResource(CommonR.string.sync_pageKeyLimit), color = MaterialTheme.colorScheme.error)
        if (access.targets.isNotEmpty()) {
            Button(onClick = { if (reviewing) answer(chosen) else reviewing = true },
                enabled = chosen.isNotEmpty() && !tooMany && (!access.fromBrowser || chosen == access.targets)) {
                Text(stringResource(if (reviewing) CommonR.string.sync_pageApprove else CommonR.string.sync_pageReview))
            }
        }
        TextButton(onClick = { answer(emptyList()) }) { Text(stringResource(CommonR.string.sync_pageDecline)) }
    }
}
