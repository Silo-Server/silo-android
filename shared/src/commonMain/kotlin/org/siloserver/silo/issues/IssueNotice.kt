package org.siloserver.silo.issues

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.siloserver.silo.model.notifications.NotificationRow

const val IssuesRoute = "issues"
fun isIssueRoute(route: String): Boolean = route == IssuesRoute ||
    (route.startsWith("$IssuesRoute/") && safeReportId(route.substringAfter('/')))

fun IssueSession.openRoute(route: String) {
    if (route == IssuesRoute) reports()
    else if (isIssueRoute(route)) view(route.substringAfter('/'))
}

data class IssueNotice(val route: String, val type: String, val subject: IssueTitle?, val note: String?)

fun NotificationRow.issueNotice(): IssueNotice? {
    if (rawType != "issue.reply" && rawType != "issue.resolved" && rawType != "issue.dismissed") return null
    fun flag(key: String) = (reasonFlags[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    val id = (reasonFlags["report_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(::safeReportId)
        ?: display?.url?.takeIf { it.startsWith("/issues/") }?.removePrefix("/issues/")?.takeIf(::safeReportId)
    // The server withholds these fields after access loss. Never recover them from a media join.
    val subject = flag("title")?.let {
        IssueTitle(it, flag("target_kind").orEmpty(), flag("season_number")?.toIntOrNull(),
            flag("episode_number")?.toIntOrNull(), flag("episode_title").orEmpty())
    }
    return IssueNotice(id?.let { "$IssuesRoute/$it" } ?: IssuesRoute, rawType, subject,
        flag("note").takeIf { subject != null })
}
