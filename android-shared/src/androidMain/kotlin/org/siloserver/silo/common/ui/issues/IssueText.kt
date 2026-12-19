package org.siloserver.silo.common.ui.issues

import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.Season
import android.content.res.Resources
import org.siloserver.silo.common.R.string as S
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.ui.seasonLabel
import org.siloserver.silo.issues.*
import org.siloserver.silo.model.catalog.FileVersion

fun Resources.category(value: String) = getString(when (issueCategory(value)) {
    "video" -> S.web_issues_category_video
    "audio" -> S.web_issues_category_audio
    "subtitles" -> S.web_issues_category_subtitles
    "metadata" -> S.web_issues_category_metadata
    "version" -> S.web_issues_category_version
    else -> S.web_issues_category_otherProblem
})

fun Resources.status(value: String?) = getString(when (value) {
    null -> S.web_issues_list_filter_all
    "open" -> S.web_issues_status_open
    "resolved" -> S.web_issues_status_resolved
    "dismissed" -> S.web_issues_status_dismissed
    else -> S.web_issues_activity_updated
})

internal fun IssueState.errorLabel() = when (error) {
    IssueError.Load -> when {
        list != null -> S.web_issues_list_loadFailed
        draft != null -> S.web_issues_report_error_generic
        else -> S.web_issues_detail_loadFailed
    }
    IssueError.Unavailable -> S.web_issues_report_error_unavailable
    IssueError.Missing -> S.web_issues_detail_notFound
    IssueError.Invalid -> S.error_validation_failed
    IssueError.Conflict -> S.error_conflict
    IssueError.ReopenConflict -> S.web_issues_detail_reopenConflict
    IssueError.Quota -> S.web_issues_report_error_quota
    IssueError.Later -> S.web_issues_report_error_later
    IssueError.Submit -> S.web_issues_report_error_generic
    IssueError.Action -> S.web_issues_detail_actionFailed
    null -> null
}

fun Resources.issueTitle(subject: IssueTitle): String {
    val title = subject.title.ifBlank { getString(S.web_issues_target_untitled) }
    val detail = when (subject.kind) {
        "season" -> seasonLabel(subject.season)
        "episode" -> {
            val season = subject.season
            val episode = subject.episode
            val code = if (season != null && episode != null) {
                getString(S.catalog_episodeTag, LocaleFormat.codeNumber(season), LocaleFormat.codeNumber(episode))
            } else null
            if (code != null && subject.episodeTitle.isNotBlank()) {
                getString(S.web_issues_target_episodeWithTitle, code, subject.episodeTitle)
            } else code ?: subject.episodeTitle.ifBlank { null }
        }
        else -> subject.year?.takeIf { it > 0 }?.let { LocaleFormat.integer(it) }
    }
    return if (detail == null) title else getString(S.web_issues_target_titleWithDetail, title, detail)
}

fun Resources.reportTitle(report: IssueReport) = when {
    report.receipt -> getString(S.web_issues_receipt_title)
    else -> issueTitle(report.target ?: IssueTitle())
}

fun Resources.versionLabels(files: List<FileVersion>, labels: List<String>): List<String> {
    val parts = files.mapIndexed { i, file ->
        val label = labels[i].ifBlank { getString(S.detail_versionFileId, file.fileId.toString()) }
        file.presentationPartIndex?.takeIf { (file.presentationPartTotal ?: 0) > 1 }?.let {
            getString(S.web_issues_version_part, it, label)
        } ?: label
    }
    val counts = parts.groupingBy { it }.eachCount()
    return parts.mapIndexed { i, label ->
        if (counts[label] == 1) label else getString(S.detail_versionFileId, files[i].fileId.toString())
    }
}

fun issueClock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return LocaleFormat.clock(seconds / 3600, seconds / 60 % 60, seconds % 60)
}

/** Keep the actual season and episode keys, including synthetic and folded episodes. */
fun Resources.issueSubjects(
    detail: ItemDetail,
    file: Int? = null,
    season: Season? = null,
    episodeId: String? = null,
    episodeTitle: String? = null,
    episode: ItemDetail? = null,
    episodeFile: Int? = null,
): List<IssueSubject> = buildList {
    add(detail.issueSubject(file))
    if (detail.type != "series" && detail.type != "season") return@buildList
    if (season != null && detail.type == "series") {
        add(IssueSubject(IssueTarget("season", season.contentId), seasonLabel(season)))
    }
    if (!episodeId.isNullOrBlank()) {
        val title = episodeTitle?.takeIf(String::isNotBlank) ?: episode?.title ?: getString(S.detail_type_episode)
        add(episode?.takeIf { it.contentId == episodeId && it.type == "episode" }
            ?.issueSubject(episodeFile)?.copy(title = title)
            ?: IssueSubject(IssueTarget("episode", episodeId), title, fetchFiles = true))
    }
}
