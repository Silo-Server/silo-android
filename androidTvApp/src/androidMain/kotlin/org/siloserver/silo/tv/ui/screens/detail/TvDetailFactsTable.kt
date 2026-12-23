package org.siloserver.silo.tv.ui.screens.detail

import java.util.Locale
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.uppercaseForUi
import org.siloserver.silo.common.ui.DetailFact
import org.siloserver.silo.common.ui.detailCreditFacts
import org.siloserver.silo.common.ui.detailDateFacts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.model.catalog.ItemDetail
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR

/**
 * Key/value grid that lists directors, writers, studios, networks, countries
 * and dates beneath the detail page hero. Mirrors `TVDetailFactsSection` with
 * tvOS geometry mapped to Android TV's half-scale canvas and text lifted to a
 * 10-foot readability floor.
 */
@Composable
internal fun TvDetailFactsTable(
    detail: ItemDetail,
    modifier: Modifier = Modifier,
) {
    val locale = currentFormatLocale()
    val facts = remember(detail, locale) { detail.assembleFacts(locale) }
    if (facts.isEmpty()) return

    Column(
        modifier = modifier.widthIn(max = 700.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        facts.forEachIndexed { index, fact ->
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(Color.White.copy(alpha = 0.08f)),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 11.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = stringResource(fact.label).uppercaseForUi(),
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.0.sp,
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                    ),
                    color = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.width(140.dp),
                )
                Text(
                    text = fact.value,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Normal,
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                    ),
                    color = Color.White,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

internal fun ItemDetail.hasTvDetailFacts(): Boolean = assembleFacts().isNotEmpty()

private fun ItemDetail.assembleFacts(locale: Locale = LocaleFormat.locale()): List<DetailFact> = buildList {
    addAll(detailCreditFacts(this@assembleFacts))
    // Full genre list: the hero eyebrow only shows the first two.
    genres.filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.let {
        add(DetailFact(CommonR.string.detail_genres, it.joinToString(", ")))
    }
    if (type.equals("episode", ignoreCase = true)) {
        TvDetailMetadata.abbreviatedDate(airDate ?: releaseDate, locale = locale)
            ?.let { add(DetailFact(CommonR.string.detail_aired, it)) }
    } else {
        addAll(detailDateFacts(this@assembleFacts, locale))
    }
}
