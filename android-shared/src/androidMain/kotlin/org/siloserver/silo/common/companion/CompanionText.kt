package org.siloserver.silo.common.companion

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.companion.CompanionOffer
import org.siloserver.silo.companion.CompanionSection
import org.siloserver.silo.companion.EarlierView
import org.siloserver.silo.companion.JustSaidStatus
import org.siloserver.silo.companion.JustSaidView
import org.siloserver.silo.companion.PlayerCompanionState
import org.siloserver.silo.companion.RecapStatus
import org.siloserver.silo.companion.RecapTranslationView
import org.siloserver.silo.companion.RecapView
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapEpisode
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.model.companion.RecapRange
import org.siloserver.silo.model.companion.RecapSection

/** "12:46", or "1:05:00" from an hour on. */
fun companionClock(seconds: Double): String {
    val total = seconds.coerceAtLeast(0.0).toLong()
    return LocaleFormat.clock(total / 3_600, total / 60 % 60, total % 60)
}

@Composable
fun languageName(tag: String): String = UiText.LanguageName(tag).text()

/** The player button's name for what the server offers. */
@get:StringRes
val CompanionOffer.labelRes: Int
    get() = if (this == CompanionOffer.JustSaid) R.string.watchCompanion_tabs_justSaid else R.string.watchCompanion_button

@get:StringRes
val CompanionSection.labelRes: Int
    get() = when (this) {
        CompanionSection.Previously -> R.string.watchCompanion_tabs_previously
        CompanionSection.SoFar -> R.string.watchCompanion_tabs_soFar
        CompanionSection.JustSaid -> R.string.watchCompanion_tabs_justSaid
    }

/** What a section says in place of text. [help] is a second, quieter line. */
data class CompanionNotice(val text: String, val help: String? = null, val waiting: Boolean = false)

/** Why [view] shows no text, or null when it does. */
@Composable
fun recapNotice(view: RecapView, kind: RecapKind): CompanionNotice? = when (view.status) {
    RecapStatus.Closed, RecapStatus.Ready -> null
    RecapStatus.Preparing -> CompanionNotice(
        text = stringResource(
            when (kind) {
                RecapKind.Previously -> R.string.watchCompanion_state_preparingPreviously
                RecapKind.LastSeason -> R.string.watchCompanion_state_preparingLastSeason
                else -> R.string.watchCompanion_state_preparingSoFar
            },
        ),
        help = stringResource(R.string.watchCompanion_state_preparingHelp),
        waiting = true,
    )
    RecapStatus.Failed -> CompanionNotice(stringResource(R.string.watchCompanion_state_failed))
    RecapStatus.Off -> CompanionNotice(stringResource(R.string.watchCompanion_state_off))
    RecapStatus.Empty -> CompanionNotice(
        stringResource(
            when {
                view.emptyReason == RecapSection.REASON_NO_SUBTITLES -> R.string.watchCompanion_justSaid_noSubtitles
                kind == RecapKind.SoFar -> R.string.watchCompanion_state_nothingSoFar
                view.emptyReason == RecapSection.REASON_NOT_A_PREMIERE -> R.string.watchCompanion_state_notAPremiere
                kind == RecapKind.LastSeason -> R.string.watchCompanion_state_noEarlierSeason
                else -> R.string.watchCompanion_state_nothingEarlier
            },
        ),
    )
}

@Composable
fun soFarNotice(state: PlayerCompanionState): CompanionNotice? =
    if (state.soFarTooEarly) {
        CompanionNotice(stringResource(R.string.watchCompanion_soFar_tooEarly))
    } else {
        recapNotice(state.soFar, RecapKind.SoFar)
    }

@Composable
fun justSaidNotice(view: JustSaidView): CompanionNotice? = when (view.status) {
    JustSaidStatus.Preparing -> CompanionNotice(stringResource(R.string.watchCompanion_justSaid_preparing), waiting = true)
    JustSaidStatus.NoSubtitles -> CompanionNotice(stringResource(R.string.watchCompanion_justSaid_noSubtitles))
    JustSaidStatus.Failed -> CompanionNotice(stringResource(R.string.watchCompanion_justSaid_failed))
    JustSaidStatus.Ready ->
        if (view.lines.isEmpty()) CompanionNotice(stringResource(R.string.watchCompanion_justSaid_empty)) else null
}

@Composable
fun earlierNotice(view: EarlierView): CompanionNotice? = when {
    view.loading -> CompanionNotice(stringResource(R.string.watchCompanion_previously_earlierLoading), waiting = true)
    view.failed -> CompanionNotice(stringResource(R.string.watchCompanion_previously_earlierFailed))
    view.items.isEmpty() -> CompanionNotice(stringResource(R.string.watchCompanion_previously_earlierEmpty))
    else -> null
}

/** What the open section covers: "Season 1 · Episodes 1–3", "This episode · Up to 12:30", "Before 12:46". */
@Composable
fun companionScope(state: PlayerCompanionState): String? = when (state.section) {
    CompanionSection.Previously -> state.earlier?.let { earlierScope(it) } ?: previouslyScope(state.previously)
    CompanionSection.SoFar -> state.soFar.upToSeconds?.takeIf { state.soFar.bullets.isNotEmpty() }?.let { upTo ->
        stringResource(
            when {
                state.isEpisode -> R.string.watchCompanion_soFar_scopeEpisode
                state.isPart -> R.string.watchCompanion_soFar_scopePart
                else -> R.string.watchCompanion_soFar_scopeMovie
            },
            companionClock(upTo.toDouble()),
        )
    }
    CompanionSection.JustSaid -> {
        val time = companionClock(state.justSaid.atSeconds)
        state.justSaid.fallbackLanguage
            ?.let { stringResource(R.string.watchCompanion_justSaid_scopeFallback, time, languageName(it)) }
            ?: stringResource(R.string.watchCompanion_justSaid_scope, time)
    }
}

/** The server names no range for Previously on, so it is the episodes the recap cites. */
@Composable
private fun previouslyScope(view: RecapView): String? {
    val episodes = view.bullets.mapNotNull { it.episode }
    val first = episodes.minOfOrNull { it.number } ?: return null
    val last = episodes.maxOf { it.number }
    val season = codeNumber(episodes.first().season)
    return if (first == last) {
        stringResource(R.string.watchCompanion_previously_scopeEpisode, season, codeNumber(first))
    } else {
        stringResource(R.string.watchCompanion_previously_scopeRange, season, codeNumber(first), codeNumber(last))
    }
}

@Composable
private fun earlierScope(view: EarlierView): String? {
    val numbers = view.items.map { it.episode.number }
    val first = numbers.minOrNull() ?: return null
    val last = numbers.max()
    return if (first == last) {
        stringResource(R.string.watchCompanion_previously_earlierScopeEpisode, codeNumber(first))
    } else {
        stringResource(R.string.watchCompanion_previously_earlierScopeRange, codeNumber(first), codeNumber(last))
    }
}

/** An episode's number inside a code or a range stays ASCII in every language (D78). */
private fun codeNumber(number: Int): String = number.toString()

/** Where a sentence comes from: "E2 · 21:04", "S1 · E9 · 21:04", or that it rests on the episode's description. */
@Composable
fun bulletPlace(bullet: RecapBullet, showSeason: Boolean): String? {
    val episode = bullet.episode
    val line = bullet.line
    return when {
        episode == null -> line?.let { companionClock(it.startSeconds) }
        line == null && showSeason ->
            stringResource(R.string.detail_episodeCode, codeNumber(episode.season), codeNumber(episode.number))
        line == null -> stringResource(R.string.calendar_episodeShort, codeNumber(episode.number))
        showSeason -> stringResource(
            R.string.watchCompanion_bullet_seasonEpisodeTime,
            codeNumber(episode.season), codeNumber(episode.number), companionClock(line.startSeconds),
        )
        else -> stringResource(
            R.string.watchCompanion_bullet_episodeTime,
            codeNumber(episode.number), companionClock(line.startSeconds),
        )
    }
}

/** The caption over a quoted subtitle line in the player. So far names none: the row already shows its time. */
@Composable
fun citedLineCaption(bullet: RecapBullet, showSeason: Boolean): String? {
    val episode = bullet.episode ?: return null
    val time = companionClock((bullet.line ?: return null).startSeconds)
    return if (showSeason) {
        stringResource(R.string.watchCompanion_bullet_citedLineSeason, codeNumber(episode.season), codeNumber(episode.number), time)
    } else {
        stringResource(R.string.watchCompanion_bullet_citedLine, codeNumber(episode.number), time)
    }
}

/** The caption over a quoted subtitle line on a title page: "Subtitle line · S01E02 · 21:04". */
@Composable
fun citedLineCaption(episode: RecapEpisode, startSeconds: Double): String = stringResource(
    R.string.watchCompanion_catchMeUp_citedLine,
    EpisodeLabel.code(episode.season, episode.number).text(),
    companionClock(startSeconds),
)

/** The Last season row: the season it covers and whether it opens or closes. */
@Composable
fun lastSeasonTitle(range: RecapRange?): String =
    range?.let { stringResource(R.string.detail_season, LocaleFormat.integer(it.season)) }
        ?: stringResource(R.string.watchCompanion_lastSeason_title)

@Composable
fun lastSeasonMeta(range: RecapRange?, open: Boolean): String? = range?.let {
    val count = it.lastEpisode - it.firstEpisode + 1
    pluralStringResource(
        if (open) R.plurals.watchCompanion_lastSeason_expandedMeta else R.plurals.watchCompanion_lastSeason_collapsedMeta,
        count, count,
    )
}

/** What the text on screen says about its language, with the switch beside it when there is one. */
data class TranslationNote(
    val text: String?,
    @field:StringRes val switchRes: Int? = null,
    val switchShowsOriginal: Boolean = false,
    /** The translation is on its way. */
    val waiting: Boolean = false,
)

@Composable
fun translationNote(view: RecapTranslationView): TranslationNote = when (view) {
    RecapTranslationView.Translating -> TranslationNote(stringResource(R.string.watchCompanion_translation_translating), waiting = true)
    RecapTranslationView.Failed -> TranslationNote(stringResource(R.string.watchCompanion_translation_failed))
    RecapTranslationView.Original ->
        TranslationNote(text = null, switchRes = R.string.watchCompanion_translation_showTranslation)
    is RecapTranslationView.Translated -> TranslationNote(
        text = if (view.originalFailed) {
            stringResource(R.string.watchCompanion_translation_originalFailed)
        } else {
            stringResource(R.string.watchCompanion_translation_from, languageName(view.language))
        },
        switchRes = R.string.watchCompanion_translation_showOriginal,
        switchShowsOriginal = true,
    )
}
