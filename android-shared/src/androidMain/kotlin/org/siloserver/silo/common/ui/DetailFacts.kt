package org.siloserver.silo.common.ui

import androidx.annotation.StringRes
import java.time.LocalDate
import java.util.Locale
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.catalog.CrewMember
import org.siloserver.silo.model.catalog.ItemDetail

/** One row of a title page's Details list. */
data class DetailFact(@StringRes val label: Int, val value: String)

/** Director, writers, studio, network and country rows, each with up to three names. */
fun detailCreditFacts(detail: ItemDetail): List<DetailFact> = buildList {
    val crew = detail.crew
    crew.creditNames("director")?.let { add(DetailFact(R.string.detail_director, it)) }
    crew.creditNames("writer", "screenplay", "story", "teleplay")?.let { names ->
        add(DetailFact(if (crew.any { it.hasJob("screenplay") }) R.string.detail_writer else R.string.detail_writtenBy, names))
    }
    fun addNames(@StringRes label: Int, names: List<String>) {
        if (names.isNotEmpty()) add(DetailFact(label, names.take(MAX_NAMES).joinToString(", ")))
    }
    addNames(R.string.detail_studio, detail.studios)
    addNames(R.string.detail_network, detail.networks)
    addNames(R.string.detail_country, detail.countries)
}

/** When an episode aired, or when a movie or series was released, first aired and last aired. */
fun detailDateFacts(detail: ItemDetail, locale: Locale = LocaleFormat.locale()): List<DetailFact> = buildList {
    fun addDate(@StringRes label: Int, raw: String?) {
        longCalendarDate(raw, locale)?.let { add(DetailFact(label, it)) }
    }
    if (detail.type.equals("episode", ignoreCase = true)) {
        addDate(R.string.detail_aired, detail.airDate ?: detail.releaseDate)
    } else {
        addDate(R.string.detail_released, detail.releaseDate)
        addDate(R.string.detail_firstAired, detail.firstAirDate)
        addDate(R.string.detail_lastAired, detail.lastAirDate)
    }
}

private const val MAX_NAMES = 3

/** The whole job, so an "Art Director" is no director. */
private fun CrewMember.hasJob(name: String): Boolean = job?.trim().equals(name, ignoreCase = true)

private fun List<CrewMember>.creditNames(vararg jobs: String): String? {
    val names = filter { member -> jobs.any(member::hasJob) }
        .map { it.name.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
        .ifEmpty { return null }
    val joined = names.take(MAX_NAMES).joinToString(", ")
    return if (names.size > MAX_NAMES) "$joined, …" else joined
}

/** "July 8, 2026" in US English, in [locale]'s order elsewhere; text that isn't a date as is. */
private fun longCalendarDate(raw: String?, locale: Locale): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val date = runCatching { LocalDate.parse(trimmed.take(10)) }.getOrNull() ?: return trimmed
    return date.format(LocaleFormat.dateFormatter("yMMMMd", "MMMM d, y", locale, padYear = false))
}
