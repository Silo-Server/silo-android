// shared/src/commonMain/kotlin/org/siloserver/silo/model/subtitles/SubtitleModels.kt
package org.siloserver.silo.model.subtitles

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.siloserver.silo.network.ApiResult

/** Provider ids the server may return for search results / downloaded subtitles. */
object SubtitleProvider {
    const val OpenSubtitles = "opensubtitles"
    const val Subdl = "subdl"
    const val Subsource = "subsource"
}

/** `kind` values for POST /api/v2/subtitles/ai/translate. */
object SubtitleAiJobKind {
    const val Translate = "translate"
    const val Transcribe = "transcribe"
    const val TranscribeTranslate = "transcribe_translate"
}

/** Job lifecycle statuses (internal/subtitles/ai/job.go). */
object SubtitleAiJobStatus {
    const val Pending = "pending"
    const val Running = "running"
    const val Completed = "completed"
    const val Failed = "failed"
    const val Cancelled = "cancelled"
}

/** Body for POST /api/v2/subtitles/search. */
@Serializable
data class SubtitleSearchRequest(
    @SerialName("media_file_id") val mediaFileId: Int,
    val languages: List<String>,
)

/** One provider hit. `id` is a provider-scoped string, echoed back on download. */
@Serializable
data class SubtitleResult(
    val id: String,
    val provider: String,
    val language: String,
    @SerialName("release_name") val releaseName: String,
    val format: String,
    /** Match score 0–100. */
    val score: Double = 0.0,
    val downloads: Int = 0,
    @SerialName("hearing_impaired") val hearingImpaired: Boolean = false,
    @SerialName("upload_date") val uploadDate: String? = null,
)

@Serializable
data class SubtitleSearchResponse(
    val results: List<SubtitleResult> = emptyList(),
    val warnings: List<String> = emptyList(),
)

/** Body for POST /api/v2/subtitles/download — echoes the chosen [SubtitleResult]. */
@Serializable
data class SubtitleDownloadRequest(
    @SerialName("media_file_id") val mediaFileId: Int,
    val provider: String,
    @SerialName("subtitle_id") val subtitleId: String,
    val language: String,
    @SerialName("release_name") val releaseName: String,
    val format: String,
    val score: Double,
    @SerialName("hearing_impaired") val hearingImpaired: Boolean,
)

/** A subtitle stored server-side, listed by GET /api/v2/subtitles/{media_file_id}. */
@Serializable
data class DownloadedSubtitle(
    val id: Int,
    @SerialName("media_file_id") val mediaFileId: Int,
    val provider: String,
    val language: String,
    val format: String,
    @SerialName("release_name") val releaseName: String,
    val score: Double = 0.0,
    @SerialName("hearing_impaired") val hearingImpaired: Boolean = false,
    @SerialName("created_at") val createdAt: String = "",
    val timing: SubtitleTiming = SubtitleTiming(),
    /** The latest sync job; null when the subtitle was never synced. */
    val sync: SubtitleSyncJob? = null,
)

/** Envelope for POST /api/v2/subtitles/download. */
@Serializable
data class SubtitleDownloadResponse(val subtitle: DownloadedSubtitle)

/** Envelope for GET /api/v2/subtitles/{media_file_id}. */
@Serializable
data class DownloadedSubtitlesResponse(
    val subtitles: List<DownloadedSubtitle> = emptyList(),
)

/**
 * GET /api/v2/subtitles/providers/status — whether this viewer can search
 * external subtitle providers. Search is offered only when the profile is
 * allowed, the capability is `available`, and a provider is enabled.
 */
@Serializable
data class SubtitleProviderStatus(
    val state: String = "",
    val allowed: Boolean = false,
    val enabled: Boolean = false,
    val providers: List<String> = emptyList(),
) {
    val searchAvailable: Boolean get() = allowed && enabled && state == "available"
}

/**
 * How long a provider-status probe may take before it counts as failed, so a
 * slow read doesn't keep search hidden for the full HTTP timeout.
 */
const val SUBTITLE_PROVIDER_STATUS_TIMEOUT_MS = 5_000L

/**
 * Next "Search subtitles" availability after a provider-status probe. A
 * server answer decides it. A failed probe (an older server without the
 * endpoint, or no network) or a timed-out one (null) keeps a known answer
 * and otherwise offers search, because hiding it would remove a working
 * feature on those servers.
 */
fun subtitleSearchAvailabilityAfter(result: ApiResult<SubtitleProviderStatus>?, previous: Boolean?): Boolean =
    when (result) {
        is ApiResult.Success -> result.data.searchAvailable
        else -> previous ?: true
    }

/** GET /api/v2/subtitles/ai/status — both false when AI is unconfigured. */
@Serializable
data class SubtitleAiStatus(
    val enabled: Boolean = false,
    @SerialName("transcribe_enabled") val transcribeEnabled: Boolean = false,
)

/**
 * GET /api/v2/subtitles/ai/quota — transcribe-kind budget. Exempt callers
 * (admins) and disabled quotas get the zero value with `limited = false`;
 * the remaining fields are only meaningful when `limited` is true.
 */
@Serializable
data class SubtitleAiQuota(
    val limited: Boolean = false,
    val limit: Int = 0,
    val used: Int = 0,
    val remaining: Int = 0,
    /** "day" | "week" | "month"; empty when not limited. */
    val period: String = "",
)

/**
 * Input for subtitle AI creation. The v2 adapter emits required strings and a string file ID.
 *
 * [sessionId] is the playback session the job was started from. The server
 * runs a new job with a session as a foreground job: transcription extracts
 * audio from the playhead in short chunks, so progress moves with each chunk.
 * Without one, it extracts the whole file first and sends long chunks (ten
 * minutes by default). A job already running for the same source keeps its
 * mode. The server also streams the lines to that session as it makes them,
 * which [org.siloserver.silo.playback.LiveSubtitleCoordinator] shows; polling
 * (SubtitlesRepository.pollJob) still decides how the job ends.
 *
 * [sourceIndex] is the combined subtitle index for `translate`, and the audio
 * track index for the transcribe kinds. [targetLanguage] is optional only for
 * a plain `transcribe` (acts as a language hint).
 */
@Serializable
data class SubtitleTranslateRequest(
    @SerialName("media_file_id") val mediaFileId: Int,
    val kind: String = SubtitleAiJobKind.Translate,
    @SerialName("source_index") val sourceIndex: Int,
    @SerialName("source_language") val sourceLanguage: String? = null,
    @SerialName("target_language") val targetLanguage: String? = null,
    @SerialName("start_position") val startPosition: Double? = null,
    @SerialName("session_id") val sessionId: String? = null,
)

@Serializable
data class SubtitleAiJob(
    val id: Long,
    @SerialName("media_file_id") val mediaFileId: Int,
    val kind: String = SubtitleAiJobKind.Translate,
    @SerialName("source_index") val sourceIndex: Int = 0,
    @SerialName("source_language") val sourceLanguage: String = "",
    @SerialName("target_language") val targetLanguage: String = "",
    val engine: String = "",
    val model: String = "",
    val status: String,
    /** 0.0 .. 1.0 */
    val progress: Double = 0.0,
    @SerialName("progress_message") val progressMessage: String = "",
    @SerialName("result_subtitle_id") val resultSubtitleId: Int? = null,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
) {
    val isTerminal: Boolean
        get() = status == SubtitleAiJobStatus.Completed ||
            status == SubtitleAiJobStatus.Failed ||
            status == SubtitleAiJobStatus.Cancelled
}

/** Envelope for translate (202) and GET /ai/jobs/{id}. */
@Serializable
data class SubtitleAiJobResponse(
    val job: SubtitleAiJob,
    @SerialName("live_delivery_attached") val liveDeliveryAttached: Boolean = false,
)

/** Envelope for GET /ai/jobs?media_file_id=N. */
@Serializable
data class SubtitleAiJobsResponse(val jobs: List<SubtitleAiJob> = emptyList())
