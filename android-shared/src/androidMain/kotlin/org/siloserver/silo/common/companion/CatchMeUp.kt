package org.siloserver.silo.common.companion

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.companion.CatchMeUpController
import org.siloserver.silo.companion.CatchMeUpState
import org.siloserver.silo.companion.CatchMeUpTarget
import org.siloserver.silo.companion.RecapStatus
import org.siloserver.silo.companion.WatchCompanionRepository
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.companion.RecapEpisode
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.playback.selectPlaybackVersion
import org.siloserver.silo.repository.CatalogRepository

/** A title Catch Me Up can be about, with the words the panel names it by. */
data class CatchMeUpSubject(
    val target: CatchMeUpTarget,
    /** "S01E04", or the air date for a series numbered by date; null for a movie. */
    val code: UiText? = null,
    /** The code as the Play button spells it. */
    val playCode: UiText? = null,
    val episodeNumber: Int? = null,
    val title: String? = null,
)

/** [episode] as the subject of Catch Me Up, or null for a special, which has none. */
fun catchMeUpSubject(
    episode: EpisodeListItem,
    episodeLabels: String?,
    /** The version the page would play, when it has resolved one for this very episode. */
    version: FileVersion? = null,
): CatchMeUpSubject? {
    val style = if (EpisodeRange.isMultiEpisode(episode)) EpisodeCodeStyle.Dotted else EpisodeCodeStyle.Colon
    return episodeSubject(
        contentId = episode.contentId,
        season = episode.seasonNumber,
        number = episode.episodeNumber,
        started = episode.userData?.played == true || (episode.userData?.positionSeconds ?: 0.0) > 0.0,
        version = version,
        code = EpisodeLabel.text(episode, episodeLabels),
        playCode = EpisodeLabel.text(episode, episodeLabels, style),
        labeledByDate = EpisodeLabel.airDate(episodeLabels, episode.airDate) != null,
        title = episode.title,
    )
}

/** A movie's or an episode's own page as the subject; null for anything else, such as a season or an extra. */
fun catchMeUpSubject(detail: ItemDetail, version: FileVersion?): CatchMeUpSubject? = when (detail.type) {
    "movie" -> CatchMeUpSubject(
        CatchMeUpTarget(detail.contentId, version?.fileId, isMovie = true, isPart = version.isPartOfSeveral()),
        title = detail.title,
    )
    "episode" -> {
        val season = detail.seasonNumber
        val number = detail.episodeNumber
        if (season == null || number == null) {
            null
        } else {
            episodeSubject(
                contentId = detail.contentId,
                season = season,
                number = number,
                started = detail.userData?.played == true || (detail.userData?.positionSeconds ?: 0.0) > 0.0,
                version = version,
                code = EpisodeLabel.text(season, number, detail.episodeLabels, detail.airDate),
                playCode = EpisodeLabel.text(season, number, detail.episodeLabels, detail.airDate, EpisodeCodeStyle.Colon),
                labeledByDate = EpisodeLabel.airDate(detail.episodeLabels, detail.airDate) != null,
                title = detail.title,
            )
        }
    }
    else -> null
}

private fun episodeSubject(
    contentId: String,
    season: Int,
    number: Int,
    started: Boolean,
    version: FileVersion?,
    code: UiText,
    playCode: UiText,
    labeledByDate: Boolean,
    title: String?,
): CatchMeUpSubject? {
    // Season 0 holds the specials.
    if (season <= 0) return null
    return CatchMeUpSubject(
        target = CatchMeUpTarget(
            contentId, version?.fileId, isMovie = false,
            isUnstartedOpener = season == 1 && number <= 1 && !started,
        ),
        code = code,
        playCode = playCode,
        episodeNumber = number.takeUnless { labeledByDate },
        title = title,
    )
}

/** Keeps a title page's Catch Me Up across a rotation. */
class CatchMeUpViewModel(
    repository: WatchCompanionRepository,
    private val catalog: CatalogRepository,
) : ViewModel() {
    val controller = CatchMeUpController(repository, viewModelScope)

    /** What the open panel is about. */
    var opened by mutableStateOf<Opened?>(null)
        private set

    /** [episode] is the card it was opened from; null from More, where the page's own Play starts the title. */
    class Opened(val subject: CatchMeUpSubject, val episode: EpisodeListItem?)

    /**
     * Opening is the request: from here on the recaps are asked for.
     * [findVersion] says which version Play starts, when [subject] does not.
     */
    fun open(subject: CatchMeUpSubject, episode: EpisodeListItem? = null, findVersion: (suspend () -> Int?)? = null) {
        opened = Opened(subject, episode)
        controller.open(subject.target, findVersion.takeIf { subject.target.fileId == null })
    }

    /** The version the player starts when Play names none; null when the title could not be read. */
    suspend fun startingVersion(contentId: String, libraryId: Int?, preferredQuality: String?): Int? {
        val detail = (catalog.getWatchDetail(contentId, libraryId) as? ApiResult.Success)?.data ?: return null
        if (detail.versions.isEmpty()) return null
        return selectPlaybackVersion(
            detail.versions, detail.userData?.lastFileId, preferredQuality, detail.playbackVariants,
        ).fileId
    }

    fun close() {
        opened = null
        controller.close()
    }

    override fun onCleared() = controller.close()
}

/** "Before you resume S01E04 at 12:46"; null until the server has said where Play starts. */
@Composable
fun catchMeUpSubtitle(subject: CatchMeUpSubject, state: CatchMeUpState): String? {
    val resume = state.resumeSeconds ?: return null
    val time = companionClock(resume)
    val code = subject.code?.text()
    val title = subject.title?.takeIf { it.isNotBlank() }
    return when {
        code == null -> if (resume > 0) stringResource(R.string.watchCompanion_catchMeUp_subtitleResumeMovie, time) else null
        resume > 0 -> stringResource(R.string.watchCompanion_catchMeUp_subtitleResumeEpisode, code, time)
        title != null -> stringResource(R.string.watchCompanion_catchMeUp_subtitleEpisodeWithTitle, code, title)
        else -> stringResource(R.string.watchCompanion_catchMeUp_subtitleEpisode, code)
    }
}

/** The panel's Play button: "Resume S1:E4", "Play S1:E4", "Resume" or "Play". */
@Composable
fun catchMeUpPlayLabel(subject: CatchMeUpSubject, state: CatchMeUpState): String {
    val resumes = (state.resumeSeconds ?: 0.0) > 0
    val code = subject.playCode?.text()
    return when {
        code != null -> stringResource(if (resumes) R.string.detail_resumeEpisodeCode else R.string.detail_playEpisodeCode, code)
        else -> stringResource(if (resumes) R.string.detail_resume else R.string.common_play)
    }
}

/** "Episode 2: Low Water". An unmatched episode's own title is "Episode 2" in English, which says nothing more. */
@Composable
fun recapEpisodeHeading(episode: RecapEpisode): String {
    val number = episode.number.toString()
    val title = episode.title?.takeIf { it.isNotBlank() && it != "Episode ${episode.number}" }
    return if (title != null) {
        stringResource(R.string.watchCompanion_catchMeUp_episodeTitled, number, title)
    } else {
        stringResource(R.string.watchCompanion_catchMeUp_episode, number)
    }
}

/** The last stop: "Episode 4, up to 12:30", or for a movie "So far · Up to 48:30". */
@Composable
fun recapCurrentHeading(subject: CatchMeUpSubject, state: CatchMeUpState): String {
    val upTo = state.soFar.upToSeconds?.takeIf { state.soFar.bullets.isNotEmpty() }?.let { companionClock(it.toDouble()) }
    val number = subject.episodeNumber
    return when {
        upTo == null -> stringResource(R.string.watchCompanion_tabs_soFar)
        subject.target.isMovie && subject.target.isPart -> stringResource(R.string.watchCompanion_catchMeUp_soFarPart, upTo)
        subject.target.isMovie || number == null -> stringResource(R.string.watchCompanion_catchMeUp_soFarMovie, upTo)
        else -> stringResource(R.string.watchCompanion_catchMeUp_currentEpisode, number.toString(), upTo)
    }
}

/** What came where [earlierRecapNotice] said it was on its way. A movie has only its own recap. */
@Composable
fun earlierRecapArrival(subject: CatchMeUpSubject, state: CatchMeUpState): String? = when {
    state.stops.isNotEmpty() -> stringResource(R.string.watchCompanion_tabs_previously)
    state.soFar.bullets.isNotEmpty() -> recapCurrentHeading(subject, state)
    else -> null
}

/** What is on its way, or went wrong, while older text about the title itself stays readable. */
@Composable
fun soFarStatus(state: CatchMeUpState): String? {
    if (state.soFar.bullets.isEmpty()) return null
    val writingUpTo = state.soFarWritingUpTo
    return when {
        writingUpTo != null -> stringResource(R.string.watchCompanion_soFar_writingUpTo, companionClock(writingUpTo.toDouble()))
        state.soFar.status == RecapStatus.Failed -> stringResource(R.string.watchCompanion_state_failed)
        else -> null
    }
}

/**
 * What stands in for the earlier episodes: that they are being written, or
 * why there are none. Null when they show, or when the rest of the panel
 * already has something to read and there was nothing earlier.
 */
@Composable
fun earlierRecapNotice(subject: CatchMeUpSubject, state: CatchMeUpState): CompanionNotice? {
    val view = state.previously
    val hasMore = state.hasSoFar || state.hasLastSeason
    // The title's own recap was all there could be, and the file has no subtitles to write it from.
    val lacksSubtitles = state.soFar.status == RecapStatus.Empty && state.soFar.emptyReason == RecapSection.REASON_NO_SUBTITLES
    return when {
        lacksSubtitles && view.status == RecapStatus.Empty && !hasMore -> recapNotice(state.soFar, RecapKind.SoFar)
        subject.target.isMovie -> when {
            state.hasSoFar -> null
            view.status == RecapStatus.Empty -> CompanionNotice(stringResource(R.string.watchCompanion_state_nothingSoFar))
            view.status == RecapStatus.Preparing -> recapNotice(view, RecapKind.SoFar)
            else -> recapNotice(view, RecapKind.Previously)
        }
        view.status == RecapStatus.Empty && hasMore -> null
        else -> recapNotice(view, RecapKind.Previously)
    }
}
