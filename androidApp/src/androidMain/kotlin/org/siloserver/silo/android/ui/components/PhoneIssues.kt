package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import org.siloserver.silo.common.requests.RequestRowCopy
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.screens.detail.formatVersionMenuLabel
import org.siloserver.silo.android.ui.screens.settings.SettingsIndexedDropdownRow
import org.siloserver.silo.common.R.string as S
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.issues.*
import org.siloserver.silo.issues.*
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.editionLabel

@Composable
internal fun ReportIssueRow(subjects: List<IssueSubject>, dismiss: () -> Unit) {
    val session = LocalIssues.current ?: return
    if (subjects.none { it.supported }) return
    MediaActionRow(
        text = localizedResources().getString(S.web_issues_report_title),
        icon = Icons.Outlined.Flag,
    ) {
        dismiss()
        session.open(subjects)
    }
}

@Composable
internal fun PhoneIssues() {
    val session = LocalIssues.current ?: return
    val r = localizedResources()
    PhoneControls.Panel(Modifier.clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) { owner, screen, resources ->
        val list = screen.list
        val report = screen.report
        with(PhoneControls) {
            when {
                list != null -> {
                    item { IssueCopy(resources.getString(S.web_issues_page_subtitle)) }
                    item {
                        val filters = listOf(null, "open", "resolved", "dismissed")
                        Pick(resources.getString(S.web_issues_list_filter_label), filters.map(resources::status),
                            filters.indexOf(list.filter), true) { owner.reports(filters[it]) }
                    }
                    if (list.items.isEmpty() && !screen.busy && screen.error == null) {
                        if (list.filter == null) {
                            item { IssueCopy(resources.getString(S.web_issues_list_empty_title), heading = true) }
                            item { IssueCopy(resources.getString(S.web_issues_list_empty_detail)) }
                        } else item { IssueCopy(resources.getString(S.web_issues_list_noMatches)) }
                    }
                    items(list.items, key = { it.id }) { row ->
                        ListItem(
                            headlineContent = { Text(resources.reportTitle(row)) },
                            supportingContent = {
                                Text(resources.getString(S.web_issues_list_rowDetail, resources.status(row.status),
                                    resources.category(row.category), RequestRowCopy.stamp(resources, row.updated).orEmpty()))
                            },
                            modifier = Modifier.clip(MaterialTheme.shapes.medium)
                                .clickable(enabled = !screen.busy) { owner.view(row.id) },
                        )
                    }
                    if (list.cursor != null && screen.error == null) item {
                        Action(resources.getString(S.web_issues_list_loadMore), !screen.busy, click = owner::more)
                    }
                }
                report != null -> {
                    item { Summary(report) }
                    if (report.activity.isNotEmpty()) item { IssueCopy(resources.getString(S.web_issues_detail_timeline), true) }
                    items(report.activity) { entry -> ActivityEntry(entry) }
                    item { Actions(owner, screen, report) }
                }
            }
        }
    }
    if (session.state.collectAsState().value?.confirming == true) SiloConfirmDialog(
        r.getString(S.web_issues_detail_withdrawConfirm_title), r.getString(S.web_issues_detail_withdrawHint),
        r.getString(S.web_issues_detail_withdraw), { session.act(IssueAction.Withdraw) }, { session.confirm(false) },
    )
}

private object PhoneControls : IssueControls {
    @Composable
    override fun Action(text: String, enabled: Boolean, destructive: Boolean, click: () -> Unit) {
        FilledTonalButton(
            onClick = click, modifier = Modifier.fillMaxWidth(), enabled = enabled,
            colors = if (destructive) ButtonDefaults.filledTonalButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
            ) else ButtonDefaults.filledTonalButtonColors(),
        ) { Text(text) }
    }

    @Composable
    override fun Pick(label: String, labels: List<String>, selected: Int, enabled: Boolean, choose: (Int) -> Unit) {
        SettingsIndexedDropdownRow(label, labels.getOrNull(selected) ?: localizedResources().getString(S.detail_picker_select),
            labels, selected, choose, enabled = enabled, showDivider = false)
    }

    @Composable
    override fun Editor(label: String, hint: String?, value: String, enabled: Boolean, change: (String) -> Unit) {
        OutlinedTextField(value, change, Modifier.fillMaxWidth(), enabled = enabled,
            label = { Text(label) }, placeholder = { hint?.let { Text(it) } }, minLines = 2, maxLines = 5,
            isError = !validIssueText(value))
    }

    @Composable
    override fun versions(files: List<FileVersion>): List<String> {
        val r = localizedResources()
        return files.map { file ->
            val quality = formatVersionMenuLabel(r, file, fallback = "")
            val edition = file.editionLabel
            when {
                edition == null -> quality
                quality.isBlank() -> edition
                else -> r.getString(S.web_issues_version_editionQuality, edition, quality)
            }
        }
    }
}

@Composable
private fun Summary(report: IssueReport) {
    val r = localizedResources()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        IssueCopy(listOf(r.category(report.category), r.status(report.status)).joinToString(" · "), heading = true)
        fun date(label: Int, value: String?) = RequestRowCopy.stamp(r, value)?.let { r.getString(label) + " · " + it }
        date(S.web_issues_detail_reported, report.created)?.let { IssueCopy(it) }
        date(S.web_issues_detail_updated, report.updated)?.let { IssueCopy(it) }
        date(if (report.status == "dismissed") S.web_issues_detail_dismissedAt else S.web_issues_detail_resolvedAt,
            report.resolved)?.let { IssueCopy(it) }
        if (report.receipt) {
            IssueCopy(r.getString(S.web_issues_receipt_detail))
            return@Column
        }
        if (report.target?.kind in setOf("movie", "episode")) {
            val version = report.version?.let { it.label.ifBlank { r.getString(S.detail_versionFileId, it.id) } }
                ?: r.getString(S.web_issues_version_all)
            IssueCopy(r.getString(S.web_issues_detail_version) + " · " + version)
        }
        report.position?.let { IssueCopy(r.getString(S.web_issues_detail_position) + " · " + issueClock(it)) }
        if (report.attached) IssueCopy(r.getString(S.web_issues_detail_playbackAttached))
        if (report.description.isNotBlank()) {
            IssueCopy(r.getString(S.web_issues_detail_yourDescription), true)
            IssueCopy(report.description)
        }
        if (report.note.isNotBlank()) {
            IssueCopy(r.getString(S.web_issues_detail_adminNote), true)
            IssueCopy(report.note)
        }
    }
}

@Composable
private fun ActivityEntry(entry: IssueActivity) {
    val r = localizedResources()
    val author = when (entry.author) {
        "you" -> r.getString(S.web_issues_activity_author_you)
        "admin" -> entry.name.ifBlank { r.getString(S.web_issues_activity_author_admin) }
        else -> r.getString(S.web_issues_activity_author_system)
    }
    Column {
        IssueCopy(r.getString(S.web_issues_activity_byline, author, RequestRowCopy.stamp(r, entry.date).orEmpty()), true)
        if (entry.kind == "status") IssueCopy(r.getString(when (entry.status) {
            "open" -> S.web_issues_activity_reopened
            "resolved" -> S.web_issues_activity_resolved
            "dismissed" -> S.web_issues_activity_dismissed
            else -> S.web_issues_activity_updated
        }))
        if (entry.body.isNotBlank()) IssueCopy(entry.body)
    }
}

@Composable
private fun IssueControls.Actions(session: IssueSession, screen: IssueState, report: IssueReport) {
    val r = localizedResources()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!report.receipt) {
            if (screen.commentsSupported) {
                Editor(r.getString(S.web_issues_detail_commentLabel),
                    if (report.sharedComments) null else r.getString(S.web_issues_detail_commentPlaceholder),
                    screen.comment, !screen.busy, session::comment)
                if (report.sharedComments) IssueCopy(r.getString(S.web_issues_detail_commentSharedWithTracker))
                IssueTextError(screen.comment)
                Action(r.getString(S.web_issues_detail_commentSend),
                    !screen.busy && screen.comment.isNotBlank() && validIssueText(screen.comment)) {
                    session.act(IssueAction.Comment)
                }
            }
            val open = report.status == "open"
            IssueCopy(r.getString(if (open) S.web_issues_detail_fixedForMeHint else S.web_issues_detail_reopenHint))
            Action(r.getString(if (open) S.web_issues_detail_fixedForMe else S.web_issues_detail_reopen), !screen.busy) {
                session.act(if (open) IssueAction.Resolve else IssueAction.Reopen)
            }
        }
        IssueCopy(r.getString(S.web_issues_detail_withdrawHint))
        Action(r.getString(S.web_issues_detail_withdraw), !screen.busy, destructive = true) { session.confirm(true) }
    }
}
