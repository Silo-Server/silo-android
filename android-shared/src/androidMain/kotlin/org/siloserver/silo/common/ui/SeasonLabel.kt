package org.siloserver.silo.common.ui

import android.content.res.Resources
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.isSpecialsForDisplay

fun Resources.seasonLabel(season: Season): String =
    if (season.isSpecialsForDisplay()) getString(R.string.detail_specials) else seasonLabel(season.seasonNumber)

fun Resources.seasonLabel(number: Int?): String = when (number) {
    null -> getString(R.string.detail_type_season)
    0 -> getString(R.string.detail_specials)
    else -> getString(R.string.detail_season, LocaleFormat.integer(number))
}

/** A season can open on its own when its parent series is unavailable. */
fun ItemDetail.withSeasonDisplayTitle(resources: Resources): ItemDetail {
    if (!type.equals("season", ignoreCase = true)) return this
    val number = if (isSpecials == true) 0 else seasonNumber
    return copy(title = resources.seasonLabel(number), logoUrl = null)
}
