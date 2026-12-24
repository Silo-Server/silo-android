package org.siloserver.silo.android.ui.metadata

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R.string as S
import org.siloserver.silo.common.i18n.*
import org.siloserver.silo.network.apiv2.*
import android.app.DatePickerDialog
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.input.KeyboardType
import java.time.LocalDate
import org.koin.compose.koinInject
import org.siloserver.silo.common.R
import org.siloserver.silo.model.feature.MetadataAiFeatureStore
import org.siloserver.silo.model.settings.LanguageOptions
import org.siloserver.silo.model.settings.SettingKeys

@Composable
internal fun ColumnScope.MetadataEditor(panel: Panel) {
    val target = panel.target
    val api = panel.api
    val scope = rememberCoroutineScope()
    val store: MetadataAiFeatureStore = koinInject()
    val ai by store.status.collectAsState()
    var retry by remember { mutableIntStateOf(0) }
    var reset by remember { mutableStateOf(false) }
    LaunchedEffect(retry) {
        if (panel.draft == null) panel.attempt {
            val detail = api.detail(target.id, target.library)
            require(detail.string("type") == target.type)
            panel.draft = MetadataDraft(detail, panel.management.awaitCapabilities()?.slotLocks != false)
        }
    }
    val draft = panel.draft
    if (draft == null) {
        if (!panel.busy) TextButton(onClick = { retry++ }) { Text(stringResource(S.common_retry)) }
        return
    }
    val locks = draft.locks
    val invalid = draft.invalid
    val refreshActive = panel.management.running.containsKey(target.id to false)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        draft.fields.filter { it <= Field.Overview }.forEach { EditorField(draft, it, panel.busy) }
        Group(S.curation_sectionDatesRatings) {
            draft.fields.filter { it in Field.Year..Field.Audience }.forEach { EditorField(draft, it, panel.busy) }
        }
        if (target.matchable) Group(S.curation_sectionTags, initiallyOpen = true) {
            draft.fields.filter { it.list }.forEach { field -> TagList(draft, field, panel.busy) }
        }
        if (draft.type != "season") Group(S.curation_sectionExternalIds) {
            draft.fields.filter { it >= Field.ImdbId }.forEach { EditorField(draft, it, panel.busy) }
        }
        Group(S.curation_sectionFieldLocks) {
            val all = draft.supported.all { it in locks }
            TextButton(enabled = !panel.busy, onClick = { draft.supported.forEach { draft.setLock(it, !all) } }) {
                Text(stringResource(if (all) S.curation_unlockAllAction else S.curation_lockAllAction))
            }
            draft.supported.sorted().forEach { id ->
                Toggle(stringResource(lockLabels.getValue(id)), id in locks, !panel.busy) { draft.setLock(id, it) }
            }
            Text(stringResource(S.curation_locksManagerFooter), style = MaterialTheme.typography.bodySmall)
        }
        val count = draft.supported.count { it in locks }
        Text(pluralStringResource(R.plurals.curation_lockedCount, count, count), style = MaterialTheme.typography.labelLarge)
        Text(stringResource(S.curation_lockFooter), style = MaterialTheme.typography.bodySmall)
        if (ai.enabled) Translation(panel, draft)
        HorizontalDivider()
        val supported = panel.management.capabilities?.reset != false
        TextButton(
            enabled = supported && !panel.busy && !draft.dirty && !refreshActive,
            onClick = { reset = true },
        ) { Text(stringResource(S.curation_resetToProviderButton), color = if (supported && !draft.dirty) MaterialTheme.colorScheme.error else LocalContentColor.current) }
        if (!supported) Text(stringResource(S.curation_resetUnsupported))
    }
    if (invalid != null) Text(stringResource(S.curation_invalidNumber, stringResource(invalid.label)), color = MaterialTheme.colorScheme.error)
    Button(
        enabled = !panel.busy && draft.dirty && invalid == null && !refreshActive,
        modifier = Modifier.fillMaxWidth(),
        onClick = {
            scope.launch {
                panel.attempt {
                    draft.pending.keys.toList().forEach { draft.addPending(it) }
                    // Ask again unless the server said no: the first read may have failed,
                    // or the server may have been rolled back since. If this read fails, go by the first.
                    val known = panel.management.awaitCapabilities()
                    val lockChanges = known?.lockChanges != false &&
                        (api.capabilities() ?: known)?.lockChanges == true
                    val patch = draft.patch(if (lockChanges) null else api.detail(target.id, target.library))
                    val id = if (patch.isEmpty()) null else api.patch(target.id, patch)
                    panel.saved(S.curation_metadataSavedToast, id)
                }
            }
        },
    ) { Text(stringResource(S.common_save)) }
    if (reset) Confirm(S.curation_resetAlertTitle, stringResource(S.curation_resetAlertMessage), S.curation_resetAlertConfirm, { reset = false }) {
        reset = false
        scope.launch { panel.refresh("reset") }
    }
}

@Composable
private fun EditorField(draft: MetadataDraft, field: Field, busy: Boolean) {
    val value = draft.text(field)
    val label = stringResource(field.label)
    if (field.date) {
        val context = LocalContext.current
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                val date = runCatching { LocalDate.parse(value) }.getOrElse { LocalDate.now() }
                DatePickerDialog(context, { _, y, m, d -> draft.edit(field, LocalDate.of(y, m + 1, d).toString()) },
                    date.year, date.monthValue - 1, date.dayOfMonth).show()
            }) {
                Text(label, Modifier.weight(1f))
                Text(value.ifBlank { "—" })
            }
            if (value.isNotBlank()) IconButton(onClick = { draft.edit(field, "") }, enabled = !busy) {
                Icon(Icons.Default.Close, stringResource(S.shell_field_clear))
            }
        }
        return
    }
    val keyboard = when (field) {
        Field.Year, Field.Runtime, Field.Season, Field.Episode, Field.Critic, Field.Audience -> KeyboardType.Number
        Field.Imdb, Field.Tmdb -> KeyboardType.Decimal
        else -> KeyboardType.Text
    }
    OutlinedTextField(
        value, { draft.edit(field, it) }, Modifier.fillMaxWidth(), enabled = !busy,
        label = { Text(label) }, isError = draft.invalid == field,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        minLines = if (field == Field.Overview) 3 else 1,
        maxLines = if (field == Field.Overview) 10 else 3,
        trailingIcon = field.lock?.let { id ->
            @Composable {
                val locked = id in draft.locks
                IconButton(onClick = { draft.setLock(id, !locked) }, enabled = !busy) {
                    Icon(if (locked) Icons.Default.Lock else Icons.Default.LockOpen,
                        stringResource(if (locked) S.curation_unlockField else S.curation_lockField, label))
                }
            }
        },
    )
}

private fun MetadataDraft.addPending(field: Field) {
    val additions = pending.remove(field).orEmpty().split(',').map(String::trim).filter(String::isNotBlank)
    if (additions.isNotEmpty()) edit(field, (values(field) + additions).distinctBy { it.lowercase() })
}

@Composable
private fun TagList(draft: MetadataDraft, field: Field, busy: Boolean) {
    val values = draft.values(field)
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.clickable { open = !open }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(field.label), style = MaterialTheme.typography.labelLarge)
                if (!open) Text(values.joinToString().ifBlank { "—" })
            }
            Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
        }
        if (open) {
            values.forEachIndexed { index, value ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(value, Modifier.weight(1f))
                    IconButton(enabled = !busy, onClick = { draft.edit(field, values.filterIndexed { i, _ -> i != index }) }) {
                        Icon(Icons.Default.RemoveCircleOutline, stringResource(S.curation_removeValue, value))
                    }
                }
            }
            OutlinedTextField(draft.pending[field].orEmpty(), { draft.pending[field] = it },
                Modifier.fillMaxWidth(), enabled = !busy, label = { Text(stringResource(S.curation_addTagPlaceholder)) },
                trailingIcon = {
                    IconButton(enabled = !busy, onClick = { draft.addPending(field) }) {
                        Icon(Icons.Default.Add, stringResource(S.curation_addedValue))
                    }
                })
        }
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, change, enabled = enabled)
    }
}

@Composable
private fun Translation(panel: Panel, draft: MetadataDraft) {
    val scope = rememberCoroutineScope()
    val target = panel.target
    val languages = remember { LanguageOptions.namedOptions(SettingKeys.CATALOG_METADATA_LANGUAGE).filterNot { it.first == LanguageOptions.ORIGINAL } }
    var language by remember { mutableStateOf(languages.firstOrNull()?.first.orEmpty()) }
    var force by remember { mutableStateOf(false) }
    Group(S.curation_sectionTranslate) {
        Text(stringResource(when (target.type) {
            "movie" -> S.curation_translateBodyMovie
            "series" -> S.curation_translateBodySeries
            else -> S.curation_translateBodyOther
        }))
        Choice(S.curation_translateLanguageLabel, language, languages.associate { it.first to it.second.text() }) { language = it }
        Toggle(stringResource(S.curation_translateForceLabel), force, !panel.busy) { force = it }
        val active = panel.management.running[target.id to true]
        if (active != null) Text(active.text())
        else TextButton(enabled = !panel.busy && !draft.dirty && language.isNotBlank(), onClick = {
            scope.launch {
                panel.attempt {
                    val job = panel.api.translate(target.id, language, target.type == "series", force)
                    panel.management.track(target, job)
                    panel.management.panel = null
                }
            }
        }) { Text(stringResource(S.curation_translateStartButton)) }
    }
}
