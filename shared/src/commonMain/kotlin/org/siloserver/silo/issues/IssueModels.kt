package org.siloserver.silo.issues

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.network.apiv2.PageInfo
import kotlin.uuid.Uuid

const val IssueTextLimit = 2000

fun validIssueText(text: String): Boolean {
    if ('\u0000' in text || text.length > 2 * IssueTextLimit) return false
    var index = 0
    var count = 0
    while (index < text.length) {
        val c = text[index++]
        if (++count > IssueTextLimit || c.isLowSurrogate()) return false
        if (c.isHighSurrogate() && text.getOrNull(index++)?.isLowSurrogate() != true) return false
    }
    return true
}

fun issueCategory(value: String) = when (value) {
    "video", "audio", "subtitles", "metadata", "version" -> value
    else -> "other"
}

@Serializable
data class IssueStatus(
    val state: String,
    val allowed: Boolean,
    val categories: List<String> = emptyList(),
    @SerialName("comments_supported") val comments: Boolean = false,
    @SerialName("shared_with_tracker") val tracker: Boolean = false,
    @SerialName("tracker_categories") val trackerCategories: List<String> = emptyList(),
    @SerialName("comments_shared_with_tracker") val sharedComments: Boolean = false,
) {
    val available get() = state == "available" && allowed
    val choices get() = categories.map(::issueCategory).distinct()

    fun shares(category: String) = (tracker || sharedComments) &&
        (trackerCategories.isEmpty() || category in trackerCategories)
}

@Serializable
data class IssueTarget(
    val kind: String,
    @SerialName("content_id") val contentId: String,
)

data class IssuePlayback(val fileId: String?, val positionMs: Long, val sessionId: String?, val subtitleDelayMs: Int?)

data class IssueSubject(
    val target: IssueTarget,
    val title: String,
    val files: List<FileVersion> = emptyList(),
    val selectedFileId: String? = null,
    val playback: IssuePlayback? = null,
    val fetchFiles: Boolean = false,
) {
    val supported get() = target.contentId.isNotBlank() && when (target.kind) {
        "movie", "episode" -> true
        "series", "season" -> playback == null
        else -> false
    }
}

fun ItemDetail.issueSubject(selectedFileId: Int? = null): IssueSubject {
    val files = versions.takeIf { type == "movie" || type == "episode" }.orEmpty()
        .distinctBy { it.fileId }.takeIf { it.size > 1 }.orEmpty()
    return IssueSubject(IssueTarget(type, contentId), title, files,
        selectedFileId?.takeIf { id -> files.any { it.fileId == id } }?.toString())
}

@Serializable
internal data class IssueObservations(@SerialName("subtitle_delay_ms") val subtitleDelayMs: Int)

@Serializable
internal data class IssueSubmission(
    val target: IssueTarget,
    val category: String,
    val description: String?,
    @SerialName("media_file_id") val file: String?,
    @SerialName("position_ms") val position: Long?,
    @SerialName("playback_session_id") val session: String?,
    @SerialName("client_observations") val observations: IssueObservations?,
    @SerialName("submission_id") val id: String,
)

data class IssueDraft(
    val subject: IssueSubject,
    val subjects: List<IssueSubject> = listOf(subject),
    val category: String? = null,
    val text: String = "",
    val file: String? = subject.selectedFileId,
    val status: IssueStatus? = null,
    val sent: String? = null,
) {
    val valid get() = !subject.fetchFiles && category != null && category in status?.choices.orEmpty() &&
        (category != "other" || text.isNotBlank()) && validIssueText(text) &&
        (file == null || subject.files.any { it.fileId.toString() == file })

    internal fun submission(previous: IssueSubmission?): IssueSubmission {
        check(valid && subject.supported)
        val playback = subject.playback
        val body = IssueSubmission(
            subject.target, checkNotNull(category), text.trim().ifEmpty { null },
            playback?.fileId ?: file, playback?.positionMs?.coerceAtLeast(0), playback?.sessionId,
            playback?.subtitleDelayMs?.takeIf { it in -600000..600000 }?.let(::IssueObservations),
            previous?.id.orEmpty(),
        )
        return if (previous == body) previous else body.copy(id = Uuid.random().toString())
    }
}

@Serializable
data class IssueActivity(
    val kind: String,
    val author: String,
    @SerialName("author_name") val name: String = "",
    val body: String = "",
    @SerialName("status_to") val status: String? = null,
    @SerialName("created_at") val date: String,
)

@Serializable
data class IssueTitle(
    val title: String = "",
    val kind: String = "",
    @SerialName("season_number") val season: Int? = null,
    @SerialName("episode_number") val episode: Int? = null,
    @SerialName("episode_title") val episodeTitle: String = "",
    val year: Int? = null,
)

@Serializable
data class IssueVersion(@SerialName("file_id") val id: String, val label: String = "")

@Serializable
data class IssueReport(
    val id: String,
    val status: String,
    val category: String,
    val receipt: Boolean,
    @SerialName("created_at") val created: String,
    @SerialName("updated_at") val updated: String,
    @SerialName("resolved_at") val resolved: String? = null,
    val target: IssueTitle? = null,
    val version: IssueVersion? = null,
    val description: String = "",
    @SerialName("resolution_note") val note: String = "",
    @SerialName("position_ms") val position: Long? = null,
    @SerialName("playback_attached") val attached: Boolean = false,
    @SerialName("comments_shared_with_tracker") val sharedComments: Boolean = false,
    val activity: List<IssueActivity> = emptyList(),
) {
    internal fun visible(): IssueReport {
        require(safeReportId(id))
        return if (receipt) IssueReport(id, status, category, true, created, updated, resolved) else this
    }
}

@Serializable
internal data class IssuePage(val items: List<IssueReport>, val page: PageInfo)

private val reportId = Regex("[A-Za-z0-9_~-][A-Za-z0-9_.~-]*")
fun safeReportId(id: String) = reportId.matches(id)
