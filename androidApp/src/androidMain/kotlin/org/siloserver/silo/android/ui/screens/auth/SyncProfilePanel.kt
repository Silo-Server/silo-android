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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.screens.profiles.ProfileAvatar
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.sync.EnrollmentProfileOutcome
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.keepProfilesSeparate
import org.siloserver.silo.common.sync.ProfileFace
import org.siloserver.silo.common.sync.ProfileField
import org.siloserver.silo.common.sync.ProfileAccess
import org.siloserver.silo.common.sync.profileAccess
import org.siloserver.silo.common.sync.profileLibraries
import org.siloserver.silo.common.sync.assignProfileLibraries
import org.siloserver.silo.common.sync.retryProfileDeletion
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.screens.servers.ChangeAccountViewModel
import org.siloserver.silo.common.sync.ProfileChoice
import org.siloserver.silo.common.sync.ProfileDeletion
import org.siloserver.silo.common.sync.ProfileRestrictionEdit
import org.siloserver.silo.common.sync.ProfileReview
import org.siloserver.silo.common.sync.SyncProfile
import org.siloserver.silo.common.sync.SyncAccount
import org.siloserver.silo.common.ui.components.ProfileAvatarRef

@Composable
internal fun SyncProfilePanel(sync: PhoneSync, account: SyncAccount, deleteId: String? = null, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var review by remember(account) { mutableStateOf<ProfileReview?>(null) }
    var deletion by remember(account) { mutableStateOf<ProfileDeletion?>(null) }
    var assigning by remember(account) { mutableStateOf<Pair<SyncProfile, Map<String, String>>?>(null) }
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
                assigning = null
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
    val choice = remember(account) {
        sync.state.value.takeIf { deleteId == null && account !in it.profileSharing }?.version
    }
    LaunchedEffect(account) { if (choice == null) reload() }
    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(CommonR.string.sync_profileReview), style = MaterialTheme.typography.titleLarge)
                Text("${account.server} · ${account.name}", style = MaterialTheme.typography.labelLarge)
                val current = review
                val removal = deletion
                val libraries = assigning
                when {
                    busy -> CircularProgressIndicator()
                    failed -> {
                        Text(stringResource(CommonR.string.sync_profileRetry), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = ::reload) { Text(stringResource(CommonR.string.common_retry)) }
                    }
                    choice != null && current == null -> {
                        Text(stringResource(CommonR.string.sync_useProfiles))
                        Button(onClick = ::reload) { Text(stringResource(CommonR.string.sync_profileReview)) }
                        TextButton(onClick = { submit { sync.keepProfilesSeparate(account, choice); onClose() } }) {
                            Text(stringResource(CommonR.string.sync_profileSeparate))
                        }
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
                                current.pendingDeletion -> {
                                    Text(stringResource(CommonR.string.sync_profilePending))
                                    Button(enabled = !current.mainPin || pin.length == 4, onClick = {
                                        submit { sync.retryProfileDeletion(current, pin.ifBlank { null }); onClose() }
                                    }) { Text(stringResource(CommonR.string.common_retry)) }
                                    TextButton(onClick = { separate = true }) { Text(stringResource(CommonR.string.sync_profileSeparate)) }
                                }
                                libraries != null -> {
                                    var selected by remember(libraries) { mutableStateOf(emptySet<String>()) }
                                    Text(libraries.first.name, style = MaterialTheme.typography.titleMedium)
                                    Text(stringResource(CommonR.string.sync_profileLibraryChoice))
                                    if (libraries.second.isEmpty()) Text(stringResource(CommonR.string.newProfile_librariesEmpty))
                                    for ((id, name) in libraries.second) {
                                        ProfileOption(name, id in selected) { selected = selected.toggle(id) }
                                    }
                                    Button(enabled = selected.isNotEmpty() && (!current.mainPin || pin.length == 4), onClick = {
                                        submit {
                                            sync.assignProfileLibraries(current, libraries.first.id, selected, pin.ifBlank { null })
                                            onClose()
                                        }
                                    }) { Text(stringResource(CommonR.string.common_save)) }
                                }
                                else -> ReviewProfiles(current, pin,
                                    save = { choice -> submit {
                                        sync.apply(current, choice)
                                        if (account in sync.state.value.pendingProfiles) {
                                            pin = ""
                                            review = sync.review(account)
                                        } else onClose()
                                    } },
                                    detach = { separate = true },
                                    remove = { id -> submit { deletion = sync.deletion(id) } },
                                    chooseLibraries = { profile -> submit {
                                        assigning = profile to sync.profileLibraries(current, profile.id)
                                    } })
                            }
                        }
                    }
                }
                TextButton(onClick = { if (!busy) onClose() }, enabled = !busy) { Text(stringResource(CommonR.string.common_cancel)) }
            }
        }
    }
}

@Composable
internal fun EnrollmentProfilePanel(
    account: SyncAccount,
    load: suspend () -> ProfileReview,
    applyChoice: suspend (ProfileReview, ProfileChoice) -> EnrollmentProfileOutcome,
    keepSeparate: suspend () -> EnrollmentProfileOutcome,
    onResult: (EnrollmentProfileOutcome) -> Unit,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var review by remember(account) { mutableStateOf<ProfileReview?>(null) }
    var pin by remember(account) { mutableStateOf("") }
    var busy by remember(account) { mutableStateOf(false) }
    var wrongPin by remember(account) { mutableStateOf(false) }
    var failed by remember(account) { mutableStateOf(false) }
    fun submit(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        wrongPin = false
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                review = null
                failed = true
            } finally {
                pin = ""
                busy = false
            }
        }
    }
    fun reload() = submit { review = load() }
    LaunchedEffect(account) { reload() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        pin = ""
        review = null
        onClose()
    }
    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(CommonR.string.sync_profileReview), style = MaterialTheme.typography.titleLarge)
                Text("${account.server} · ${account.name}", style = MaterialTheme.typography.labelLarge)
                val current = review
                when {
                    busy -> CircularProgressIndicator()
                    failed -> {
                        Text(stringResource(CommonR.string.sync_profileRetry), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = ::reload) { Text(stringResource(CommonR.string.common_retry)) }
                    }
                    current != null -> Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (wrongPin) Text(stringResource(CommonR.string.pin_wrong), color = MaterialTheme.colorScheme.error)
                        if (current.mainPin) ProfilePin(stringResource(CommonR.string.sync_profileMainPin), pin) { pin = it }
                        ReviewProfiles(current, pin, enrollment = true, save = { choice -> submit {
                            val outcome = applyChoice(current, choice)
                            when (outcome) {
                                EnrollmentProfileOutcome.RequiresPin -> wrongPin = true
                                EnrollmentProfileOutcome.ReviewRequired -> {
                                    review = null
                                    failed = true
                                }
                                else -> onResult(outcome)
                            }
                        } })
                        TextButton(onClick = { submit { onResult(keepSeparate()) } }) {
                            Text(stringResource(CommonR.string.sync_profileSeparate))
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
private fun profileFieldText(change: ProfileField): String {
    val label = when (change.field) {
        "pin" -> stringResource(CommonR.string.profiles_form_pinTitle)
        "is_child" -> stringResource(CommonR.string.profiles_childProfile)
        "requests_blocked" -> stringResource(CommonR.string.newProfile_requestsAllowed)
        "max_content_rating" -> stringResource(CommonR.string.profiles_access_maxRating)
        "max_advisory_age" -> stringResource(CommonR.string.profiles_access_maxRating)
        "name" -> stringResource(CommonR.string.profiles_form_name)
        else -> change.field.removePrefix("settings.").replace('_', ' ')
    }
    val value = when (change.value) {
        "true", "false" -> {
            val on = (change.value == "true") != (change.field == "requests_blocked")
            stringResource(if (on) CommonR.string.player_stats_yes else CommonR.string.player_stats_no)
        }
        "", null, "null" -> if (change.field in setOf("max_content_rating", "max_advisory_age")) {
            stringResource(CommonR.string.profiles_access_anyRating)
        } else "—"
        else -> if (change.field == "max_advisory_age") "${change.value}+" else change.value
    }
    return "$label · $value"
}

internal fun conflictingProfileMatches(active: Map<String, String>): Set<String> {
    val counts = active.values.groupingBy { it }.eachCount()
    return active.filterValues { counts.getValue(it) > 1 }.keys
}

@Composable
private fun ReviewProfiles(
    review: ProfileReview, pin: String, save: (ProfileChoice) -> Unit, detach: (() -> Unit)? = null,
    remove: ((String) -> Unit)? = null, chooseLibraries: ((SyncProfile) -> Unit)? = null, enrollment: Boolean = false,
) {
    var selected by remember { mutableStateOf(review.shared.filter { it.selected }.map { it.id }.toSet()) }
    var matches by remember { mutableStateOf(review.shared.mapNotNull { p -> p.match?.let { p.id to it } }.toMap()) }
    var bring by remember { mutableStateOf(review.suggestedImports) }
    var pins by remember { mutableStateOf(emptyMap<String, String>()) }
    var clear by remember { mutableStateOf(emptySet<String>()) }
    var order by remember { mutableStateOf(review.shared) }
    var adopt by remember { mutableStateOf(emptyMap<String, Set<String>>()) }
    var names by remember { mutableStateOf(emptyMap<String, String>()) }
    var restrictions by remember { mutableStateOf(emptyMap<String, ProfileRestrictionEdit>()) }
    var accept by remember { mutableStateOf<Boolean?>(null) }
    fun match(id: String, localId: String?) {
        if (matches[id] == localId) return
        matches = if (localId == null) matches - id else matches + (id to localId)
        clear = clear - id
        pins = pins - id
        if (localId != null) bring = bring - localId
    }
    val active = matches.filterKeys { it in selected }
    val conflicts = conflictingProfileMatches(active)
    fun needsPinChoice(p: SyncProfile) = p.needsClear &&
        (if (p.fixed) p.hasPin else review.local.any { it.id == active[p.id] && it.hasPin })
    val additions = order.count { it.id in selected && it.id !in active && !it.owner }
    val fits = review.maximum == 0 || additions <= (review.maximum - review.occupied).coerceAtLeast(0)
    if (review.maximum > 0) Text(stringResource(CommonR.string.sync_profilePlaces, review.occupied, review.maximum))
    if (!fits) Text(stringResource(CommonR.string.sync_profileCapacity), color = MaterialTheme.colorScheme.error)
    Text(stringResource(CommonR.string.sync_profilePinWarning), style = MaterialTheme.typography.bodySmall)
    if (review.sensitive.isNotEmpty() || review.shared.any { it.deleted }) {
        Text(stringResource(CommonR.string.sync_profileChanges))
        for (change in review.sensitive) {
            Text("${change.name} · ${profileFieldText(change)}")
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
        if (p.child && !enrollment) Text(stringResource(CommonR.string.profiles_kidsProfile))
        if (p.id in selected) {
            OutlinedTextField(names[p.id] ?: p.name, { value ->
                if (value.codePointCount(0, value.length) <= 64) names = names + (p.id to value)
            }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(CommonR.string.profiles_form_name)) })
            if (enrollment && !p.main) {
                val edit = restrictions[p.id] ?: ProfileRestrictionEdit()
                val child = edit.child ?: p.child
                val blocked = edit.requestsBlocked ?: p.requestsBlocked
                ProfileOption(stringResource(CommonR.string.newProfile_child), child) {
                    restrictions = restrictions + (p.id to edit.copy(child = !child))
                }
                if (child) {
                    OutlinedTextField(edit.maximumRating ?: p.maximumRating, { value ->
                        restrictions = restrictions + (p.id to edit.copy(maximumRating = value))
                    }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(CommonR.string.profiles_access_maxRating)) })
                }
                ProfileOption(stringResource(CommonR.string.newProfile_requestsAllowed), !blocked) {
                    restrictions = restrictions + (p.id to edit.copy(requestsBlocked = !blocked))
                }
            }
            if (p.id in conflicts) {
                val localName = review.local.firstOrNull { it.id == active[p.id] }?.name
                val match = localName?.let { stringResource(CommonR.string.sync_profileMatch, it) } ?: p.name
                Text("$match · " + stringResource(CommonR.string.error_field_duplicate), color = MaterialTheme.colorScheme.error)
            }
            if (!p.fixed) {
                ProfileOption(stringResource(CommonR.string.sync_profileCreate), p.id !in active, true) { match(p.id, null) }
                for (item in review.local) {
                    if (item.id in active.values && active[p.id] != item.id) continue
                    ProfileOption(stringResource(CommonR.string.sync_profileMatch, item.name), active[p.id] == item.id, true) {
                        match(p.id, item.id)
                    }
                }
            }
            if (p.awaitingLibraries && p.member && chooseLibraries != null) {
                Text(stringResource(CommonR.string.sync_profileLibraryChoice))
                TextButton(onClick = { chooseLibraries(p) }) { Text(stringResource(CommonR.string.profiles_access_chooseLibraries)) }
            }
            for (override in p.overrides) {
                val fields = adopt[p.id].orEmpty()
                Text(profileFieldText(override))
                ProfileOption(stringResource(CommonR.string.sync_profileAdopt), override.field in fields) {
                    adopt = adopt + (p.id to fields.toggle(override.field))
                }
            }
            val protectedMatch = needsPinChoice(p)
            if (protectedMatch) {
                Text(stringResource(CommonR.string.sync_profileProtectedMatch))
            }
            if (p.needsRecovery) Text(stringResource(CommonR.string.sync_profileVerifyPin))
            if (p.hasPin || protectedMatch) ProfileOption(stringResource(CommonR.string.sync_profileClearPin), p.id in clear) {
                clear = clear.toggle(p.id)
                pins = pins - p.id
            }
            if (p.id !in clear && !(enrollment && p.main && p.needsRecovery && review.mainPin)) {
                val label = if (enrollment && p.needsRecovery) CommonR.string.pin_audio else CommonR.string.sync_profileNewPin
                ProfilePin(stringResource(label, p.name), pins[p.id].orEmpty()) {
                    pins = if (it.isEmpty()) pins - p.id else pins + (p.id to it)
                }
            }
        }
        if (!p.main) {
            fun move(by: Int) { order = order.toMutableList().apply { add(index + by, removeAt(index)) } }
            Row {
                if (index > 1) TextButton(onClick = { move(-1) }) { Text(stringResource(CommonR.string.sync_profileOrderUp)) }
                if (index < order.lastIndex) TextButton(onClick = { move(1) }) { Text(stringResource(CommonR.string.sync_profileOrderDown)) }
            }
            if (p.member && remove != null) TextButton(onClick = { remove(p.id) }) {
                Text(stringResource(CommonR.string.profiles_delete_named, p.name), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    for (p in review.local.filter { it.id !in active.values }) {
        HorizontalDivider()
        Text(p.name)
        ProfileOption(stringResource(CommonR.string.sync_profileBring), p.id in bring) { bring = bring.toggle(p.id) }
        if (p.id !in bring) Text(stringResource(CommonR.string.sync_profileLocal))
        else {
            val label = if (enrollment && p.hasPin) CommonR.string.pin_audio else CommonR.string.sync_profileNewPin
            ProfilePin(stringResource(label, p.name), pins[p.id].orEmpty()) {
                pins = if (it.isEmpty()) pins - p.id else pins + (p.id to it)
            }
        }
    }
    val values = pins.filterKeys { it in selected || it in bring }
    val clearsConfirmed = order.none { p ->
        p.id in selected && needsPinChoice(p) && p.id !in clear && p.id !in values
    }
    val valid = conflicts.isEmpty() && fits && clearsConfirmed && (!review.mainPin || pin.length == 4) && values.values.all { it.length == 4 } &&
        (accept != null || (review.sensitive.isEmpty() && review.shared.none { it.deleted })) && bring.none { it in active.values }
    Button(enabled = valid, onClick = {
        if (valid) save(ProfileChoice(selected, active, bring, pin.ifBlank { null }, values, clear.intersect(selected),
            accept, order.map { it.id }, names, adopt, restrictions.filterKeys { it in selected }))
    }) { Text(stringResource(CommonR.string.common_save)) }
    if (review.enabled && detach != null) TextButton(onClick = detach) { Text(stringResource(CommonR.string.sync_profileSeparate)) }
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
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                val result = sync.profileAccess(face, pin.ifBlank { null }, only)
                verified = result
                failed = result.isEmpty()
                if (only != null && result.size == 1) {
                    accounts.openSharedProfile(sync, face, result.single(), opened)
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
                    if (failed && !face.hasPin && verified == null) {
                        Button(onClick = { checkAccess() }) { Text(stringResource(CommonR.string.common_retry)) }
                    }
                    if (face.hasPin && verified.isNullOrEmpty()) {
                        ProfilePin(stringResource(CommonR.string.profiles_form_pin), pin) { pin = it }
                        Button(enabled = pin.length == 4, onClick = { checkAccess() }) { Text(stringResource(CommonR.string.common_signIn)) }
                    }
                    if (verified != null && (!face.hasPin || !verified.isNullOrEmpty())) {
                        if (face.hasPin && verified.orEmpty().size < face.members.size) {
                            ProfilePin(stringResource(CommonR.string.profiles_form_pin), pin) { pin = it }
                        }
                        for (account in face.members.keys) {
                            val access = verified?.singleOrNull { it.account == account }
                            TextButton(onClick = {
                                if (busy) return@TextButton
                                if (access == null) checkAccess(account)
                                else {
                                    busy = true
                                    scope.launch {
                                        try {
                                            accounts.openSharedProfile(sync, face, access, opened)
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
                    TextButton(onClick = { if (!busy) dismiss() }) { Text(stringResource(CommonR.string.common_cancel)) }
                }
            }
        }
    }
}
