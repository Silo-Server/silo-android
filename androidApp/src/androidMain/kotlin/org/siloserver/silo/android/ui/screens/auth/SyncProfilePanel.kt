package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.screens.profiles.ProfileAvatar
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.ProfileFace
import org.siloserver.silo.common.sync.ProfileAccess
import org.siloserver.silo.common.sync.profileAccess
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.screens.servers.ChangeAccountViewModel
import org.siloserver.silo.common.sync.ProfileChoice
import org.siloserver.silo.common.sync.ProfileDeletion
import org.siloserver.silo.common.sync.ProfileReview
import org.siloserver.silo.common.sync.SyncAccount
import org.siloserver.silo.common.ui.components.ProfileAvatarRef

@Composable
internal fun SyncProfilePanel(sync: PhoneSync, account: SyncAccount, deleteId: String? = null, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var review by remember(account) { mutableStateOf<ProfileReview?>(null) }
    var deletion by remember(account) { mutableStateOf<ProfileDeletion?>(null) }
    var separate by remember(account) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var pin by remember(account) { mutableStateOf("") }
    fun submit(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                pin = ""
                failed = true
                deletion = null
                separate = false
                review = null
            } finally {
                busy = false
            }
        }
    }
    fun reload() = submit {
        review = sync.review(account)
        if (deleteId != null) deletion = sync.deletion(deleteId)
    }
    LaunchedEffect(account) { reload() }
    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(CommonR.string.sync_profileReview), style = MaterialTheme.typography.titleLarge)
                Text("${account.server} · ${account.name}", style = MaterialTheme.typography.labelLarge)
                val current = review
                val removal = deletion
                when {
                    busy -> CircularProgressIndicator()
                    failed -> {
                        Text(stringResource(CommonR.string.sync_profileRetry), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = ::reload) { Text(stringResource(CommonR.string.common_retry)) }
                    }
                    current != null -> key(current, separate, removal) {
                        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (current.mainPin) ProfilePin(stringResource(CommonR.string.sync_profileMainPin), pin) { pin = it }
                            when {
                                removal != null -> DeleteProfile(removal, account, !current.mainPin || pin.length == 4) { typed ->
                                    submit { sync.delete(removal, account, typed, pin.ifBlank { null }); onClose() }
                                }
                                separate || current.detaching -> {
                                    Text(stringResource(CommonR.string.sync_profileSeparateWarning))
                                    Button(onClick = { submit { sync.separate(account, pin.ifBlank { null }); onClose() } },
                                        enabled = !current.mainPin || pin.length == 4) {
                                        Text(stringResource(CommonR.string.sync_profileSeparate))
                                    }
                                }
                                current.offline -> {
                                    Text(stringResource(CommonR.string.sync_profileUnavailable))
                                    TextButton(onClick = ::reload) { Text(stringResource(CommonR.string.common_retry)) }
                                    TextButton(onClick = { separate = true }) { Text(stringResource(CommonR.string.sync_profileSeparate)) }
                                }
                                else -> ReviewProfiles(current, pin,
                                    save = { choice -> submit { sync.apply(current, choice); onClose() } },
                                    detach = { separate = true },
                                    remove = { id -> submit { deletion = sync.deletion(id) } })
                            }
                        }
                    }
                }
                TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(CommonR.string.common_cancel)) }
            }
        }
    }
}

@Composable
private fun ProfilePin(label: String, value: String, update: (String) -> Unit) {
    OutlinedTextField(value, { text -> if (text.length <= 4 && text.all { it in '0'..'9' }) update(text) },
        modifier = Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
}

@Composable
private fun DeleteProfile(review: ProfileDeletion, account: SyncAccount, verified: Boolean, submit: (String) -> Unit) {
    var typed by remember { mutableStateOf("") }
    ProfileAvatar(ProfileAvatarRef(review.avatar ?: review.picture?.takeIf { it.startsWith("preset:") }, review.avatarUrl), review.name)
    Text(review.name, style = MaterialTheme.typography.titleLarge)
    Text(stringResource(CommonR.string.sync_profileDeleteWarning))
    for (entry in review.accounts) {
        Text("${entry.account.server} · ${entry.account.name}")
        if (entry.offline) Text(stringResource(CommonR.string.sync_profileUnavailable))
        if (entry.deleted) Text(stringResource(CommonR.string.sync_profileDeleted))
    }
    OutlinedTextField(typed, { typed = it }, label = { Text(stringResource(CommonR.string.sync_profileTypeName, review.name)) },
        singleLine = true, modifier = Modifier.fillMaxWidth())
    val count = review.accounts.map { it.account.serverId }.distinct().size
    Button(onClick = { submit(typed) },
        enabled = typed == review.name && verified && review.accounts.any { it.account == account && !it.offline },
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
        Text(stringResource(CommonR.string.sync_profileDeleteConfirm, review.name, count))
    }
}

@Composable
private fun ProfileOption(label: String, checked: Boolean, radio: Boolean = false, change: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (radio) RadioButton(checked, onClick = change) else Checkbox(checked, { change() })
        Text(label)
    }
}

private fun Set<String>.toggle(id: String) = if (id in this) this - id else this + id

@Composable
private fun ReviewProfiles(
    review: ProfileReview, pin: String, save: (ProfileChoice) -> Unit, detach: () -> Unit, remove: (String) -> Unit,
) {
    var selected by remember { mutableStateOf(review.shared.filter { it.selected }.map { it.id }.toSet()) }
    var matches by remember { mutableStateOf(review.shared.mapNotNull { p -> p.match?.let { p.id to it } }.toMap()) }
    var bring by remember { mutableStateOf(emptySet<String>()) }
    var pins by remember { mutableStateOf(emptyMap<String, String>()) }
    var clear by remember { mutableStateOf(emptySet<String>()) }
    var order by remember { mutableStateOf(review.shared) }
    var names by remember { mutableStateOf(emptyMap<String, String>()) }
    var accept by remember { mutableStateOf<Boolean?>(null) }
    val active = matches.filterKeys { it in selected }
    val additions = order.count { it.id in selected && it.id !in active && !it.owner }
    val fits = review.maximum == 0 || additions <= (review.maximum - review.occupied).coerceAtLeast(0)
    if (review.maximum > 0) Text(stringResource(CommonR.string.sync_profilePlaces, review.occupied, review.maximum))
    if (!fits) Text(stringResource(CommonR.string.sync_profileCapacity), color = MaterialTheme.colorScheme.error)
    Text(stringResource(CommonR.string.sync_profilePinWarning), style = MaterialTheme.typography.bodySmall)
    if (review.sensitive.isNotEmpty() || review.shared.any { it.deleted }) {
        Text(stringResource(CommonR.string.sync_profileChanges))
        for (change in review.sensitive) {
            val label = when (change.field) {
                "pin" -> stringResource(CommonR.string.profiles_form_pinTitle)
                "is_child" -> stringResource(CommonR.string.profiles_childProfile)
                "requests_blocked" -> stringResource(CommonR.string.newProfile_requestsAllowed)
                "max_content_rating" -> stringResource(CommonR.string.profiles_access_maxRating)
                "max_advisory_age" -> stringResource(CommonR.string.profiles_access_maxRating)
                else -> change.field.replace('_', ' ')
            }
            val value = when (change.value) {
                "true", "false" -> {
                    val on = (change.value == "true") != (change.field == "requests_blocked")
                    stringResource(if (on) CommonR.string.player_stats_yes else CommonR.string.player_stats_no)
                }
                "", null, "null" -> stringResource(CommonR.string.profiles_access_anyRating)
                else -> if (change.field == "max_advisory_age") "${change.value}+" else change.value
            }
            Text("${change.name} · $label · $value")
        }
        if (review.shared.none { it.deleted }) ProfileOption(stringResource(CommonR.string.player_stats_yes), accept == true, true) { accept = true }
        ProfileOption(stringResource(CommonR.string.player_stats_no), accept == false, true) { accept = false }
    }
    for ((index, p) in order.withIndex()) key(p.id) {
        HorizontalDivider()
        if (p.main) Text(p.name, style = MaterialTheme.typography.titleMedium)
        else ProfileOption(p.name, p.id in selected) { selected = selected.toggle(p.id) }
        if (p.owner) Text(stringResource(CommonR.string.sync_profileOwner))
        if (p.deleted) Text(stringResource(CommonR.string.sync_profileDeleted))
        if (p.child) Text(stringResource(CommonR.string.profiles_kidsProfile))
        if (p.id in selected) {
            OutlinedTextField(names[p.id] ?: p.name, { value ->
                if (value.codePointCount(0, value.length) <= 64) names = names + (p.id to value)
            }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(CommonR.string.profiles_form_name)) })
            if (!p.fixed) {
                ProfileOption(stringResource(CommonR.string.sync_profileCreate), p.id !in active, true) { matches = matches - p.id }
                for (item in review.local) {
                    if (item.id in active.values && active[p.id] != item.id) continue
                    ProfileOption(stringResource(CommonR.string.sync_profileMatch, item.name), active[p.id] == item.id, true) {
                        matches = matches + (p.id to item.id)
                        bring = bring - item.id
                    }
                }
            }
            if (p.hasPin) ProfileOption(stringResource(CommonR.string.sync_profileClearPin), p.id in clear) {
                clear = clear.toggle(p.id)
                pins = pins - p.id
            }
            if (p.id !in clear) ProfilePin(stringResource(CommonR.string.sync_profileNewPin, p.name), pins[p.id].orEmpty()) {
                pins = if (it.isEmpty()) pins - p.id else pins + (p.id to it)
            }
        }
        if (!p.main) {
            fun move(by: Int) { order = order.toMutableList().apply { add(index + by, removeAt(index)) } }
            Row {
                if (index > 1) TextButton(onClick = { move(-1) }) { Text(stringResource(CommonR.string.sync_profileOrderUp)) }
                if (index < order.lastIndex) TextButton(onClick = { move(1) }) { Text(stringResource(CommonR.string.sync_profileOrderDown)) }
            }
            if (p.member) TextButton(onClick = { remove(p.id) }) {
                Text(stringResource(CommonR.string.profiles_delete_named, p.name), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    for (p in review.local.filter { it.id !in active.values }) {
        HorizontalDivider()
        Text(p.name)
        ProfileOption(stringResource(CommonR.string.sync_profileBring), p.id in bring) { bring = bring.toggle(p.id) }
        if (p.id !in bring) Text(stringResource(CommonR.string.sync_profileLocal))
        else ProfilePin(stringResource(CommonR.string.sync_profileNewPin, p.name), pins[p.id].orEmpty()) {
            pins = if (it.isEmpty()) pins - p.id else pins + (p.id to it)
        }
    }
    val values = pins.filterKeys { it in selected || it in bring }
    val valid = fits && (!review.mainPin || pin.length == 4) && values.values.all { it.length == 4 } &&
        (accept != null || (review.sensitive.isEmpty() && review.shared.none { it.deleted })) && bring.none { it in active.values }
    Button(enabled = valid, onClick = {
        save(ProfileChoice(selected, active, bring, pin.ifBlank { null }, values, clear.intersect(selected), accept, order.map { it.id }, names))
    }) { Text(stringResource(CommonR.string.common_save)) }
    if (review.enabled) TextButton(onClick = detach) { Text(stringResource(CommonR.string.sync_profileSeparate)) }
}

@Composable
internal fun SharedProfileDestinations(
    sync: PhoneSync, face: ProfileFace, dismiss: () -> Unit, opened: () -> Unit,
    accounts: ChangeAccountViewModel = koinViewModel(),
) {
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var verified by remember { mutableStateOf<List<ProfileAccess>?>(null) }
    fun checkAccess(only: SyncAccount? = null) {
        busy = true
        scope.launch {
            try {
                val result = sync.profileAccess(face, pin.ifBlank { null }, only)
                verified = result
                failed = result.isEmpty()
                if (only != null && result.size == 1) {
                    accounts.openSharedProfile(sync, face, result.single())
                    opened()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally {
                pin = ""
                busy = false
            }
        }
    }
    LaunchedEffect(face) { if (!face.hasPin) checkAccess() }
    Dialog(onDismissRequest = { if (!busy) dismiss() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(face.name, style = MaterialTheme.typography.titleLarge)
                if (busy) {
                    CircularProgressIndicator()
                } else {
                    if (failed) Text(stringResource(CommonR.string.sync_profileRetry), color = MaterialTheme.colorScheme.error)
                    if (face.hasPin && verified.isNullOrEmpty()) {
                        ProfilePin(stringResource(CommonR.string.profiles_form_pin), pin) { pin = it }
                        Button(enabled = pin.length == 4, onClick = { checkAccess() }) { Text(stringResource(CommonR.string.common_signIn)) }
                    }
                    if (verified != null && (!face.hasPin || !verified.isNullOrEmpty())) {
                        if (verified.orEmpty().size < face.members.size) {
                            ProfilePin(stringResource(CommonR.string.profiles_form_pin), pin) { pin = it }
                        }
                        for (account in face.members.keys) {
                            val access = verified?.singleOrNull { it.account == account }
                            TextButton(onClick = {
                                if (access == null) checkAccess(account)
                                else {
                                    busy = true
                                    scope.launch {
                                        try {
                                            accounts.openSharedProfile(sync, face, access)
                                            opened()
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            failed = true
                                            verified = emptyList()
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }
                            }) { Text("${account.name} · ${account.server}" + if (access == null) " · " + stringResource(CommonR.string.common_retry) else "") }
                        }
                    }
                    TextButton(onClick = dismiss) { Text(stringResource(CommonR.string.common_cancel)) }
                }
            }
        }
    }
}
