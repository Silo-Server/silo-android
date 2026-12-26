package org.siloserver.silo.common.catalog

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.model.catalog.BrowseItem

/** A Settings → Not Interested row's caption: "2004 · Movie", or the kind alone without a year. */
@Composable
fun BrowseItem.notInterestedCaption(): String = listOfNotNull(
    year.takeIf { it > 0 }?.let { LocaleFormat.integer(it, currentNumberLocale()) },
    stringResource(if (type == "series") R.string.settings_notInterested_series else R.string.settings_notInterested_movie),
).joinToString(" · ")
