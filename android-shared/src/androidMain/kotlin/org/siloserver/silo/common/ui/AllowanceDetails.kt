package org.siloserver.silo.common.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.profile.AllowanceKind
import org.siloserver.silo.model.profile.AllowedCollection
import org.siloserver.silo.model.profile.AllowedTitle

/**
 * A title's type and year. Allowing a series allows every episode, so it must
 * not look like a movie of the same name. Also says when only an allowed
 * collection still lets the profile watch it.
 */
@Composable
fun allowedTitleDetail(title: AllowedTitle, throughCollection: Boolean): String = listOfNotNull(
    stringResource(if (title.type == "series") R.string.detail_type_series else R.string.detail_type_movie),
    title.year?.let { LocaleFormat.integer(it) },
    if (throughCollection) stringResource(R.string.web_profiles_allowances_allowedByCollection) else null,
).joinToString(" · ")

/** How many titles an allowed collection holds, and why it is paused when it allows none of them. */
@Composable
fun allowedCollectionDetail(kind: AllowanceKind, collection: AllowedCollection): String {
    val server = kind == AllowanceKind.ServerCollection
    val text = when {
        server && collection.live -> R.plurals.web_profiles_allowedTitles_serverTitleCount
        server -> R.plurals.web_profiles_allowedTitles_serverTitleCountPaused
        collection.live -> R.plurals.web_profiles_allowedTitles_titleCount
        else -> R.plurals.web_profiles_allowedTitles_titleCountPaused
    }
    return pluralStringResource(text, collection.itemCount, collection.itemCount, LocaleFormat.integer(collection.itemCount))
}
