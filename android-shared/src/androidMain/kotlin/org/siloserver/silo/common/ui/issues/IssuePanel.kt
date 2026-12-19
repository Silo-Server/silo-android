package org.siloserver.silo.common.ui.issues

import android.content.res.Resources
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.siloserver.silo.common.R.string as S
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.issues.*
import org.siloserver.silo.model.catalog.FileVersion

val LocalIssues = compositionLocalOf<IssueSession?> { null }

/** Only the controls and focus behavior differ between the touch and TV apps. */
interface IssueControls {
    @Composable fun Action(text: String, enabled: Boolean = true, destructive: Boolean = false, click: () -> Unit)
    @Composable fun Pick(label: String, labels: List<String>, selected: Int, enabled: Boolean, choose: (Int) -> Unit)
    @Composable
    fun Categories(label: String, labels: List<String>, selected: Int, enabled: Boolean, choose: (Int) -> Unit) =
        Pick(label, labels, selected, enabled, choose)

    @Composable fun Editor(label: String, hint: String?, value: String, enabled: Boolean, change: (String) -> Unit)
    @Composable fun versions(files: List<FileVersion>): List<String>
}

@Composable
fun IssueCopy(text: String, heading: Boolean = false, error: Boolean = false) {
    BasicText(text, style = TextStyle(
        color = if (error) Color(0xffffaaa5) else Color.White.copy(alpha = if (heading) 1f else .82f),
        fontSize = if (heading) 19.sp else 15.sp,
        lineHeight = if (heading) 24.sp else 21.sp,
        fontWeight = if (heading) FontWeight.SemiBold else FontWeight.Normal,
    ))
}

@Composable
fun IssueControls.Panel(
    modifier: Modifier,
    remote: Boolean = false,
    history: (LazyListScope.(IssueSession, IssueState, Resources) -> Unit)? = null,
) {
    val session = LocalIssues.current ?: return
    val state by session.state.collectAsState()
    val screen = state ?: return
    val r = localizedResources()
    val draft = screen.draft
    if (draft == null && history == null) return
    val list = screen.list
    val report = screen.report
    val sent = draft?.sent
    val title = when {
        sent != null -> r.getString(S.web_issues_report_sent_title)
        draft != null -> r.getString(S.web_issues_report_title)
        report != null -> r.reportTitle(report)
        else -> r.getString(S.web_issues_page_title)
    }
    val gap = if (remote) 6.dp else 12.dp
    val width = when {
        !remote -> if (LocalDensity.current.fontScale > 1.3f) 600.dp else 520.dp
        sent != null -> 360.dp
        else -> 624.dp
    }
    Dialog(onDismissRequest = session::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.Center) {
            key(session, screen.reportId, list?.filter, sent) {
                val focus = remember { FocusRequester() }
                if (remote) LaunchedEffect(screen.busy, report?.id) {
                    if (!screen.busy) withFrameNanos { focus.requestFocus() }
                }
                val inset = if (remote) Modifier.padding(horizontal = 28.dp, vertical = 16.dp) else Modifier
                Column(
                    modifier = Modifier.widthIn(max = width).fillMaxWidth().then(modifier)
                        .focusRequester(focus).focusGroup().then(inset),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    // Keep the remote actions in view even when the subject and version wrap.
                    // On touch they scroll with the form to leave the editor room above the IME.
                    LazyColumn(
                        modifier = Modifier.weight(1f, fill = false),
                        contentPadding = PaddingValues(if (remote) 0.dp else 22.dp),
                        verticalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        item { IssueCopy(title, heading = true) }
                        when {
                            sent != null -> if (history != null) item {
                                Action(r.getString(S.web_issues_report_sent_view)) { session.view(sent) }
                            }
                            draft != null -> item { Form(session, draft, screen.busy, gap) }
                            history != null -> history(session, screen, r)
                        }
                        if (!remote) item {
                            Column(verticalArrangement = Arrangement.spacedBy(gap)) { Footer(session, screen, remote) }
                        }
                    }
                    if (remote) Footer(session, screen, remote)
                }
            }
        }
    }
}

@Composable
private fun IssueControls.Footer(session: IssueSession, screen: IssueState, remote: Boolean) {
    val r = localizedResources()
    val draft = screen.draft
    val editing = draft != null && draft.sent == null
    val status = draft?.status
    // Keep the audience visible alongside the submit action, even if the fields must scroll.
    if (editing && status != null) {
        val included = r.getString(
            if (draft.subject.playback != null) S.web_issues_report_playbackIncluded else S.web_issues_report_titleIncluded,
        )
        val audience = draft.category?.let { category ->
            r.getString(if (status.shares(category)) S.web_issues_report_descriptionTracker else S.web_issues_report_description)
        }
        IssueCopy(listOfNotNull(included, audience).joinToString("\n"))
    }
    if (screen.busy && status == null) IssueCopy(r.getString(S.common_loading))
    screen.errorLabel()?.let { IssueCopy(r.getString(it), error = true) }
    val actions: @Composable () -> Unit = {
        if (screen.error == IssueError.Load) Action(r.getString(S.common_retry), click = session::retry)
        if (editing && status != null) {
            Action(r.getString(if (screen.busy) S.web_issues_report_sending else S.web_issues_report_send),
                !screen.busy && draft.valid, click = session::submit)
        }
        if (screen.reportId != null) {
            if (session.fromList) Action(r.getString(S.common_back), click = session::back)
            else Action(r.getString(S.web_issues_detail_back)) { session.reports() }
        }
        Action(r.getString(if (editing) S.common_cancel else S.common_done), click = session::dismiss)
    }
    if (remote) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) { actions() }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { actions() }
    }
}

@Composable
private fun IssueControls.Form(session: IssueSession, draft: IssueDraft, busy: Boolean, gap: Dp) {
    val r = localizedResources()
    val subject = draft.subject
    val playback = subject.playback
    Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        IssueCopy(if (playback == null) subject.title else r.getString(S.web_issues_report_subjectAtPosition,
            subject.title, issueClock(playback.positionMs)))
        val status = draft.status ?: return@Column
        val categories = status.choices
        Categories(r.getString(S.web_issues_report_categoryLabel), categories.map(r::category),
            categories.indexOf(draft.category), !busy) { session.edit { copy(category = categories[it]) } }
        if (draft.subjects.size > 1) {
            Pick(r.getString(S.catalog_sort_title), draft.subjects.map { it.title },
                draft.subjects.indexOf(subject), !busy) { session.select(draft.subjects[it]) }
        }
        val files = subject.files
        if (files.isNotEmpty() && playback == null) {
            val labels = listOf(r.getString(S.web_issues_version_all)) + r.versionLabels(files, versions(files))
            Pick(r.getString(S.web_issues_report_versionLabel), labels,
                files.indexOfFirst { it.fileId.toString() == draft.file } + 1, !busy) {
                session.edit { copy(file = files.getOrNull(it - 1)?.fileId?.toString()) }
            }
        }
        val other = draft.category == "other"
        Editor(r.getString(if (other) S.web_issues_report_noteLabelRequired else S.web_issues_report_noteLabel),
            r.getString(S.web_issues_report_notePlaceholder), draft.text, !busy) { session.edit { copy(text = it) } }
        if (other && draft.text.isBlank()) IssueCopy(r.getString(S.web_issues_report_noteRequiredHint))
        IssueTextError(draft.text)
    }
}

@Composable
fun IssueTextError(text: String) {
    if (!validIssueText(text)) IssueCopy(issueTextError(text), error = true)
}

@Composable
fun issueTextError(text: String): String = with(localizedResources()) {
    if ('\u0000' in text) getString(S.error_validation_failed) else getString(S.web_issues_report_noteTooLong, IssueTextLimit)
}
