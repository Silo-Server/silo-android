package org.siloserver.silo.model.companion

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** GET /api/v2/capabilities/watch-companion. */
@Serializable
data class WatchCompanionCapability(
    val state: String = "",
    @SerialName("just_said") val justSaid: Boolean = false,
    val recaps: Boolean = false,
)

/** The states a recap section reports. A state this app does not know reads as [Failed]. */
enum class RecapState(val wire: String) {
    NotStarted("not_started"),
    Preparing("preparing"),
    Ready("ready"),
    Empty("empty"),
    Failed("failed"),
    Off("off"),
    ;

    companion object {
        fun of(wire: String): RecapState = entries.firstOrNull { it.wire == wire } ?: Failed
    }
}

/** An episode a recap cites. */
@Serializable
data class RecapEpisode(
    val id: String,
    val season: Int,
    val number: Int,
    val title: String? = null,
)

/** The subtitle line a sentence rests on. */
@Serializable
data class RecapLine(
    val text: String,
    @SerialName("start_seconds") val startSeconds: Double,
)

/** One sentence of a recap. "So far" and an episode's own events name no [episode]. */
@Serializable
data class RecapBullet(
    val text: String,
    val episode: RecapEpisode? = null,
    /** Absent for a sentence that rests on an episode's description. */
    val line: RecapLine? = null,
)

/** The episodes a Last season recap covers. */
@Serializable
data class RecapRange(
    val season: Int,
    @SerialName("first_episode") val firstEpisode: Int,
    @SerialName("last_episode") val lastEpisode: Int,
)

/** How a ready recap's translation into the app language stands; [state] is a [RecapState]. */
@Serializable
data class RecapTranslation(
    val state: String,
    val language: String = "",
) {
    val status: RecapState get() = RecapState.of(state)
}

/** One recap: Previously on, Last season or So far. */
@Serializable
data class RecapSection(
    val state: String,
    val reason: String? = null,
    @SerialName("retry_after_seconds") val retryAfterSeconds: Int? = null,
    /** The language the recap is, or would be, written in. It can change until the recap is there. */
    val language: String? = null,
    val translation: RecapTranslation? = null,
    val bullets: List<RecapBullet> = emptyList(),
    val range: RecapRange? = null,
    /** On So far: the point [events] stand for. */
    @SerialName("up_to_seconds") val upToSeconds: Int? = null,
    /** On So far: false while an earlier stored point stands in for the one asked for. */
    val exact: Boolean? = null,
    val events: List<RecapBullet> = emptyList(),
) {
    val status: RecapState get() = RecapState.of(state)

    /** Something to recap, now or once it is written. */
    val offersRecap: Boolean get() = status != RecapState.Empty && status != RecapState.Off

    companion object {
        const val REASON_NOT_AN_EPISODE = "not_an_episode"
        const val REASON_NOT_A_PREMIERE = "not_a_premiere"

        /** On So far: the file has no subtitles the server can read. */
        const val REASON_NO_SUBTITLES = "no_subtitles"
    }
}

/** What Play starts under a title page. */
@Serializable
data class CompanionTarget(
    @SerialName("content_id") val contentId: String,
    @SerialName("file_id") val fileId: String,
    @SerialName("resume_seconds") val resumeSeconds: Double = 0.0,
)

/** GET /api/v2/watch/{id}/companion. */
@Serializable
data class WatchCompanionRead(
    val target: CompanionTarget? = null,
    @SerialName("earlier_available") val earlierAvailable: Boolean = false,
    val previously: RecapSection,
    @SerialName("last_season") val lastSeason: RecapSection,
    @SerialName("so_far") val soFar: RecapSection? = null,
) {
    /** The library sends no text to an AI provider, or no provider can write. */
    val isOff: Boolean get() = previously.status == RecapState.Off && lastSeason.status == RecapState.Off

    val isMovie: Boolean
        get() = previously.status == RecapState.Empty && previously.reason == RecapSection.REASON_NOT_AN_EPISODE

    val hasEarlierRecap: Boolean get() = previously.offersRecap || lastSeason.offersRecap

    val offersRecap: Boolean get() = hasEarlierRecap || soFar?.offersRecap == true
}

/** One episode of the earlier list: its stored events, else its description. */
@Serializable
data class RecappedEpisode(
    val episode: RecapEpisode,
    val events: List<RecapBullet> = emptyList(),
    val synopsis: String? = null,
    val translation: RecapTranslation? = null,
) {
    /** What there is to read about the episode, each sentence naming it. */
    val sentences: List<RecapBullet>
        get() = when {
            events.isNotEmpty() -> events.map { it.copy(episode = episode) }
            !synopsis.isNullOrBlank() -> listOf(RecapBullet(synopsis, episode))
            else -> emptyList()
        }
}

@Serializable
data class RecapPage(
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("next_cursor") val nextCursor: String? = null,
)

/** GET /api/v2/watch/{id}/companion/earlier. */
@Serializable
data class EarlierEpisodes(
    val items: List<RecappedEpisode> = emptyList(),
    val page: RecapPage? = null,
)

/** One spoken line. */
@Serializable
data class DialogueLine(
    val text: String,
    @SerialName("start_seconds") val startSeconds: Double,
    @SerialName("end_seconds") val endSeconds: Double = 0.0,
)

/** GET /api/v2/watch/{id}/dialogue/lines. */
@Serializable
data class DialogueLines(
    val state: String,
    val lines: List<DialogueLine> = emptyList(),
    val language: String? = null,
    /** The lines are not in the viewer's own first choice of language. */
    val fallback: Boolean = false,
) {
    companion object {
        const val READY = "ready"
        const val PREPARING = "preparing"
        const val NO_SUBTITLES = "no_subtitles"
    }
}

enum class RecapKind(val wire: String) {
    Previously("previously"),
    LastSeason("last_season"),
    SoFar("so_far"),

    /** Translates one covered episode's stored events. It writes nothing new. */
    Episode("episode"),
}

/** POST /api/v2/watch/{id}/companion/recaps. A title page names no attempt and no position. */
@Serializable
data class RecapRequest(
    @SerialName("file_id") val fileId: String? = null,
    val kind: String,
    @SerialName("episode_id") val episodeId: String? = null,
    @SerialName("playback_attempt_id") val playbackAttemptId: String? = null,
    @SerialName("at_seconds") val atSeconds: Double? = null,
    @SerialName("app_language") val appLanguage: String? = null,
)
