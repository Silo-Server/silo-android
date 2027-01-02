package org.siloserver.silo.playback

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.siloserver.silo.network.PlaybackRealtimeEvent

/** One line of an AI subtitle as the server makes it, in seconds of the source file. */
data class LiveSubtitleCue(val startSeconds: Double, val endSeconds: Double, val text: String)

/**
 * A step of an AI subtitle job the server streams to the session that asked
 * for it. Best effort: missed events are not sent again, so polling the job
 * decides how it ends and the `completed` and `failed` events are not read.
 */
sealed interface PlaybackSubtitleTranslation {
    val mediaFileId: Int
    val jobId: Long

    /** `subtitle_translation_started`: [label] names the track being made. */
    data class Started(
        override val mediaFileId: Int,
        override val jobId: Long,
        val label: String?,
        val language: String?,
    ) : PlaybackSubtitleTranslation

    /** `subtitle_translation_cues`: from the playhead on, then from the start of the file. */
    data class Cues(
        override val mediaFileId: Int,
        override val jobId: Long,
        val cues: List<LiveSubtitleCue>,
    ) : PlaybackSubtitleTranslation
}

/** Null for another event, or one that doesn't name its file and job. */
fun decodePlaybackSubtitleTranslation(event: PlaybackRealtimeEvent.ServerEvent): PlaybackSubtitleTranslation? =
    decodePlaybackSubtitleTranslation(event.name, event.payload)

fun decodePlaybackSubtitleTranslation(name: String, payload: JsonObject): PlaybackSubtitleTranslation? {
    val mediaFileId = payload.primitive("file_id")?.intOrNull ?: return null
    val jobId = payload.primitive("job_id")?.longOrNull ?: return null
    return when (name) {
        "subtitle_translation_started" -> PlaybackSubtitleTranslation.Started(
            mediaFileId = mediaFileId,
            jobId = jobId,
            label = payload.primitive("label")?.contentOrNull?.takeIf(String::isNotBlank),
            language = payload.primitive("language")?.contentOrNull?.takeIf(String::isNotBlank),
        )
        "subtitle_translation_cues" -> PlaybackSubtitleTranslation.Cues(
            mediaFileId = mediaFileId,
            jobId = jobId,
            cues = (payload["cues"] as? JsonArray).orEmpty().mapNotNull { liveSubtitleCue(it as? JsonObject) },
        )
        else -> null
    }
}

private fun liveSubtitleCue(cue: JsonObject?): LiveSubtitleCue? {
    val start = cue?.primitive("start")?.doubleOrNull?.takeIf(Double::isFinite) ?: return null
    val end = cue.primitive("end")?.doubleOrNull?.takeIf { it.isFinite() && it > start } ?: return null
    val text = cue.primitive("text")?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return LiveSubtitleCue(start, end, text)
}

private fun JsonObject.primitive(name: String): JsonPrimitive? = this[name] as? JsonPrimitive
