package org.siloserver.silo.common.requests

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestDraft
import org.siloserver.silo.model.request.RequestOptionLabels
import org.siloserver.silo.model.request.RequestStatus
import org.siloserver.silo.viewmodel.RequestDetailUiState
import org.siloserver.silo.viewmodel.RequestDetailViewModel

/** A single scrollable form for touch and D-pad. Keep the title and Back
 * outside the scroll area so focus always has a home across offer reloads. */
@Composable
fun RequestOptionsDialog(state: RequestDetailUiState, viewModel: RequestDetailViewModel, tv: Boolean = false) {
    if (!state.optionsOpen) return
    Dialog(onDismissRequest = viewModel::dismissOptions) {
        val focus = remember { FocusRequester() }
        val draft = state.draft
        val editing = draft?.editingId != null
        Column(
            Modifier.widthIn(max = 480.dp).fillMaxWidth()
                .background(Color(0xFF17191F), RoundedCornerShape(22.dp)).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BasicText(
                state.detail?.title.orEmpty(),
                style = TextStyle(color = Color.White, fontWeight = FontWeight.Bold, fontSize = 21.sp),
                maxLines = 2,
            )
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (draft?.stale == true || draft?.seasonsNeeded == true) {
                    Label(stringResource(R.string.requests_plan_expired))
                }
                if (draft != null) {
                    if (!editing) {
                        SelectionActions(state, draft, viewModel)
                        VersionChoices(draft, viewModel)
                    } else {
                        state.records.find { it.id == draft.editingId }?.let { SavedSettings(it) }
                    }
                    if (draft.automatic || draft.selected != null) {
                        SettingChoices(draft, viewModel)
                    }
                    if (!state.optionsLoading && draft.offer != null &&
                        ((draft.version != null && draft.selected == null) ||
                            (draft.titleOffer.explicitOnly && draft.versions.isEmpty() && draft.titleOffer.selections.isEmpty()) ||
                            (editing && draft.fields.isEmpty()))
                    ) Label(stringResource(R.string.requests_detailTitle_unavailable))
                }
                if (state.busy) Label(stringResource(R.string.common_loading))
                state.actionErrorMessage?.let { Label(it.text.text()) }
                if (state.actionErrorMessage != null && !state.busy) {
                    Choice(stringResource(R.string.states_refresh), onClick = viewModel::refreshOptions)
                }
            }
            if (draft != null && (draft.automatic || draft.selected != null) && (!editing || draft.fields.isNotEmpty())) {
                Choice(
                    stringResource(if (editing) R.string.common_save else R.string.requests_action_request),
                    enabled = state.canConfirmOptions,
                    primary = true,
                    onClick = viewModel::confirmOptions,
                )
            }
            Choice(
                stringResource(R.string.requests_actionDialog_close),
                modifier = Modifier.focusRequester(focus),
                onClick = viewModel::dismissOptions,
            )
        }
        LaunchedEffect(editing, draft != null) {
            if (tv) focus.requestFocus()
        }
    }
}

@Composable
private fun SelectionActions(state: RequestDetailUiState, draft: RequestDraft, viewModel: RequestDetailViewModel) {
    if (!state.selectionsSupported) return
    for (selection in draft.titleOffer.selections) {
        val status = when (selection.status) {
            RequestStatus.Pending -> R.string.requests_short_pending
            RequestStatus.Downloading -> R.string.requests_short_downloading
            RequestStatus.Queued -> R.string.requests_short_queued
            RequestStatus.Completed -> R.string.requests_short_adding
            RequestStatus.Failed -> R.string.requests_short_failed
            else -> R.string.requests_short_onTheWay
        }
        val resources = requestResources()
        Label(
            RequestRowCopy.joined(
                RequestRowCopy.copies(resources, selection.version, emptyList(), selection.resultLabels),
                stringResource(status),
                RequestRowCopy.seasons(resources, selection.seasons),
            ),
        )
        // The buttons repeat across selections, so a screen reader hears which one each is for.
        val about = RequestRowCopy.selection(resources, selection)
        if (selection.requestedByViewer) {
            state.records.find { it.id == selection.id }?.let { SavedSettings(it) }
            if (state.canEdit(selection.id)) {
                Choice(stringResource(R.string.requests_plan_settings), about = about, enabled = !state.busy) { viewModel.editOptions(selection.id) }
            }
            if (selection.canCancel) {
                Choice(stringResource(R.string.requests_action_cancel), about = about, enabled = !state.busy && !state.isCancelHeld(selection.id)) {
                    viewModel.cancelSelection(selection.id)
                }
            }
        } else {
            Choice(
                stringResource(if (selection.following) R.string.requests_follow_stop else R.string.requests_follow_start),
                about = about,
                enabled = !state.busy,
            ) { viewModel.toggleSelectionFollow(selection.id) }
        }
    }
}

@Composable
private fun SavedSettings(record: MediaRequest) {
    RequestRowCopy.copies(requestResources(), record.requestedVersion, record.includedVersions, record.resultLabels)
        .takeIf { it.isNotBlank() }?.let { Label(it) }
    for (option in record.options) {
        val labels = RequestOptionLabels(option.label)
        val destination = versionLabel(option.version).ifBlank { labels.destination(option.destination).text() }
        Label(listOf(destination, labels.caption.text(), labels.choice(option.valueLabel).text()).distinct()
            .filter { it.isNotBlank() }.joinToString(" · "))
    }
    for (target in record.targets) {
        val label = when {
            target.closed -> R.string.requests_target_closed
            target.status == RequestStatus.Completed -> R.string.common_done
            target.status == RequestStatus.Failed -> R.string.requests_short_failed
            target.status == RequestStatus.Downloading -> R.string.requests_short_downloading
            target.status == RequestStatus.Pending -> R.string.requests_short_pending
            else -> R.string.requests_short_queued
        }
        Label(listOf(target.quality, stringResource(label)).filter { it.isNotBlank() }.joinToString(" · "))
    }
}

@Composable
private fun VersionChoices(draft: RequestDraft, viewModel: RequestDetailViewModel) {
    if (draft.versions.isNotEmpty()) {
        Label(stringResource(R.string.requests_plan_selectVersion))
        if (!draft.titleOffer.explicitOnly) {
            Choice(stringResource(R.string.requests_plan_automatic), checked = draft.version == null) { viewModel.chooseVersion(null) }
        }
        for (version in draft.versions) {
            val approval = if (version.requiresApproval) " · " + stringResource(R.string.requests_plan_needsApproval) else ""
            Choice(
                RequestRowCopy.copies(requestResources(), version.version, version.includes, emptyList()) + approval,
                checked = draft.version == version.version,
            ) { viewModel.chooseVersion(version.version) }
        }
    }
    if (!draft.titleOffer.explicitOnly || draft.version != null) {
        if (!draft.titleOffer.upgrade && draft.availableSeasons.isNotEmpty()) {
            Choice(
                stringResource(R.string.requests_plan_missingSeasons),
                checked = draft.seasons.isEmpty() && !draft.seasonsNeeded,
                onClick = viewModel::clearSeasons,
            )
        }
        for (number in draft.availableSeasons) {
            Choice(RequestRowCopy.seasons(requestResources(), listOf(number)), checked = number in draft.seasons) { viewModel.toggleSeason(number) }
        }
    }
}

@Composable
private fun SettingChoices(draft: RequestDraft, viewModel: RequestDetailViewModel) {
    val versions = (draft.profiles.map { it.version } + draft.fields.map { it.version }).distinct()
    for (version in versions) {
        val header = versionLabel(version)
        if (header.isNotBlank()) Label(header)
        for (profile in draft.profiles.filter { it.version == version && !it.editable }) {
            Row(
                modifier = Modifier.semantics(mergeDescendants = true) { disabled() },
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    colorFilter = ColorFilter.tint(Color(0xFFCDD3DD)),
                )
                Label(profile.label.takeIf { it.isNotBlank() } ?: stringResource(R.string.requests_plan_defaultProfile))
            }
        }
        for (field in draft.fields.filter { it.version == version }) {
            // Grouped fields repeat the English version name as their destination.
            val labels = RequestOptionLabels(field.label)
            val destination = if (header.isBlank() && field.destination.isNotBlank()) labels.destination(field.destination).text() else null
            Label(listOfNotNull(destination, labels.caption.text()).joinToString(" · "))
            for (choice in field.choices) {
                val caption = labels.choice(choice.label).text()
                if (field.singleProfile && choice.value == field.default) {
                    Label(caption)
                } else {
                    Choice(caption, checked = choice.value == draft.value(field)) {
                        viewModel.pickOption(field.key, choice.value)
                    }
                }
            }
        }
    }
}

@Composable
private fun versionLabel(version: String) = RequestRowCopy.version(requestResources(), version)

@Composable
private fun Label(text: String) {
    BasicText(text, style = TextStyle(color = Color(0xFFCDD3DD), fontSize = 15.sp, fontWeight = FontWeight.Medium))
}

@Composable
private fun Choice(
    label: String,
    modifier: Modifier = Modifier,
    checked: Boolean? = null,
    /** What the button acts on, for a screen reader. */
    about: String = "",
    enabled: Boolean = true,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    val light = focused || (primary && enabled)
    BasicText(
        if (checked == true) "✓  $label" else label,
        modifier.fillMaxWidth().heightIn(min = 46.dp).clip(shape)
            .background(if (light) Color.White else if (checked == true) Color(0xFF164665) else Color(0xFF282C34))
            .then(if (focused) Modifier.border(3.dp, RequestColors.Sky, shape) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .semantics {
                if (checked != null) selected = checked
                if (about.isNotBlank()) contentDescription = "$label, $about"
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        style = TextStyle(
            color = if (!enabled) Color(0xFF9097A4) else if (light) Color.Black else Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
        ),
    )
}
