package org.siloserver.silo.model.catalog

import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.section.SectionItem

/**
 * The years line under a card title, null without a year. A series shows the
 * years it ran: "2019 – 2023" once it has ended, "2021 – Present" while it is
 * running. Everything else shows its year, and so does a series whose row
 * doesn't say when it ended or whether it is still running.
 */
fun BrowseItem.cardYears(): UiText? = cardYears(type, year, showStatus, lastAirDate)

/** As [BrowseItem.cardYears], for a Home row's card. */
fun SectionItem.cardYears(): UiText? = cardYears(type, year, showStatus, lastAirDate)

private fun cardYears(type: String, year: Int, showStatus: String?, lastAirDate: String?): UiText? {
    if (year <= 0) return null
    val first = UiText.Number(year)
    if (!type.equals("series", ignoreCase = true)) return first
    // The server stores one spelling of each airing state.
    return when (showStatus) {
        "returning" -> UiText.Key(SharedString.CardYearsToPresent, listOf(first))
        "ended", "cancelled" -> {
            // A calendar date, "2023-05-28".
            val last = lastAirDate?.take(4)?.toIntOrNull()?.takeIf { it > year } ?: return first
            UiText.Key(SharedString.CardYearRange, listOf(first, UiText.Number(last)))
        }
        else -> first
    }
}
