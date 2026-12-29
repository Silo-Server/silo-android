package org.siloserver.silo.tv.ui.components

import org.siloserver.silo.common.ui.components.EpisodeRangeCountTag
import androidx.compose.ui.platform.LocalDensity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleInteger
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.ui.RatingEntry
import org.siloserver.silo.common.ui.RatingStar
import org.siloserver.silo.common.ui.WholeTokenRow
import org.siloserver.silo.common.ui.display
import org.siloserver.silo.common.ui.isRatingPending
import org.siloserver.silo.model.catalog.DisplayRating
import org.siloserver.silo.model.catalog.RatingScore
import org.siloserver.silo.tv.ui.theme.SuccessGreen
import java.util.Locale
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text

/**
 * Tokens for a hero facts row, mirroring tvOS `TVHeroFactToken`.
 *
 * - [TextToken] plain text (year / runtime / genre). [TextToken.truncates]
 *   lets a long value (an episode title) end in "…" instead of dropping.
 *   [TextToken.givesWayFirst] marks a source token (type, genre, episode
 *   number) that drops before any rating or format.
 * - [ResToken] plain text from a catalog string (runtime, "Season 2"), resolved
 *   when drawn so it follows the app language.
 * - [ExternalRating] one external rating as its source's mark and score.
 * - [OwnRating] the viewer's own rating, with the gold star external ones never use.
 * - [Rating] a maturity/check token: green check icon + label.
 * - [Chip] a playback-format value (4K / HDR / DOLBY VISION / ATMOS / CC).
 *   Detail renders these with the same quiet monospaced treatment as Home's
 *   format line rather than promoting every value to an outlined badge.
 */
sealed class TvHeroFactToken {
    data class TextToken(
        val value: String,
        val truncates: Boolean = false,
        val givesWayFirst: Boolean = false,
    ) : TvHeroFactToken()
    /** A catalog string; an argument can be another one, such as the length in "23 min left". */
    data class ResToken(@StringRes val id: Int, val args: List<Any> = emptyList()) : TvHeroFactToken()

    /** Shared-module text (a sports episode's air date), resolved when drawn. */
    data class UiTextToken(val text: UiText) : TvHeroFactToken()

    /** A number such as a release year, written in the app's digits when drawn (D77). */
    data class NumberToken(val value: LocaleInteger) : TvHeroFactToken()
    data class ExternalRating(val rating: DisplayRating) : TvHeroFactToken()

    /** The viewer's own rating: "You ★ 4.5", or "Your series rating ★ 4.5" beside an episode's facts. */
    data class OwnRating(val score: RatingScore, val isSeries: Boolean, val isSaving: Boolean = false) : TvHeroFactToken()
    data class Rating(val value: String) : TvHeroFactToken()
    data class Chip(val value: String) : TvHeroFactToken()

    /** "2 episodes" with a stack icon: the row's one video plays [count] episodes. */
    data class EpisodeCount(val count: Int) : TvHeroFactToken()
}

/**
 * One line of [tokens] with a "·" between them, used by the detail hero, the
 * Home marquee and request detail. Past the line's width, whole tokens drop
 * from the end. Text tokens marked [TvHeroFactToken.TextToken.givesWayFirst]
 * go first; then, with [ratingsDropFirst], external ratings go, from the end of
 * the list, before the other facts and formats. [leading] (a content-rating
 * chip) sits before the first token with no divider.
 *
 * [style] should carry the text's color and font size. Ratings keep their mark
 * at that size too: the ten-foot text floor rules out the smaller mark
 * [RatingEntry] draws by default.
 */
@Composable
internal fun TvFactsRow(
    tokens: List<TvHeroFactToken>,
    style: TextStyle,
    modifier: Modifier = Modifier,
    spacing: Dp = 7.dp,
    dividerColor: Color = style.color,
    ratingsDropFirst: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
) {
    WholeTokenRow(spacing = spacing, modifier = modifier) {
        leading?.invoke()
        tokens.forEachIndexed { index, token ->
            // The row shows a "·" only between two facts it keeps.
            if (index > 0) {
                Text(
                    text = "·",
                    style = style.merge(TextStyle(fontWeight = FontWeight.SemiBold, color = dividerColor)),
                    maxLines = 1,
                    modifier = Modifier.separator(),
                )
            }
            val tokenModifier = Modifier
                .then(
                    when {
                        token is TvHeroFactToken.TextToken && token.givesWayFirst -> Modifier.dropFirst(rank = 2)
                        ratingsDropFirst && token is TvHeroFactToken.ExternalRating -> Modifier.dropFirst()
                        else -> Modifier
                    },
                )
                .then(if (token is TvHeroFactToken.TextToken && token.truncates) Modifier.shrinkable() else Modifier)
            Box(modifier = tokenModifier, contentAlignment = Alignment.CenterStart) {
                FactToken(token = token, style = style)
            }
        }
    }
}

/** This token as plain text; null for one whose own element says more than its text, such as the viewer's rating. */
@Composable
internal fun TvHeroFactToken.spokenText(): String? = when (this) {
    is TvHeroFactToken.TextToken -> value
    is TvHeroFactToken.NumberToken -> value.format(currentNumberLocale())
    is TvHeroFactToken.ResToken -> resolved()
    is TvHeroFactToken.UiTextToken -> text.text()
    is TvHeroFactToken.ExternalRating -> "${rating.name} ${rating.display}"
    is TvHeroFactToken.Rating -> value
    is TvHeroFactToken.Chip -> value
    is TvHeroFactToken.OwnRating, is TvHeroFactToken.EpisodeCount -> null
}

/** The catalog string with its arguments, in the app language. */
@Composable
internal fun TvHeroFactToken.ResToken.resolved(): String {
    val resolvedArgs = args.map { if (it is TvHeroFactToken.ResToken) it.resolved() else it }
    return stringResource(id, *copy(args = resolvedArgs).formatArgs(currentNumberLocale()))
}

/** [TvHeroFactToken.ResToken.args] ready for a format string, numbers written for [locale]. */
internal fun TvHeroFactToken.ResToken.formatArgs(locale: Locale): Array<Any> =
    args.map { if (it is LocaleInteger) it.format(locale) else it }.toTypedArray()

@Composable
private fun FactToken(token: TvHeroFactToken, style: TextStyle) {
    when (token) {
        is TvHeroFactToken.TextToken -> Text(
            text = token.value,
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        is TvHeroFactToken.NumberToken -> Text(
            text = token.value.format(currentNumberLocale()),
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        is TvHeroFactToken.ResToken -> Text(
            text = token.resolved(),
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        is TvHeroFactToken.UiTextToken -> Text(
            text = token.text.text(),
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        is TvHeroFactToken.ExternalRating -> RatingEntry(
            rating = token.rating,
            style = style,
            markFontSize = style.fontSize,
        )
        is TvHeroFactToken.OwnRating -> OwnRatingFact(token, style)
        is TvHeroFactToken.Rating -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = SuccessGreen.copy(alpha = 0.9f),
                modifier = Modifier.height(12.dp),
            )
            Text(text = token.value, style = style, maxLines = 1)
        }
        is TvHeroFactToken.EpisodeCount -> EpisodeRangeCountTag(
            count = token.count,
            color = style.color,
            fontSize = style.fontSize,
            iconSize = with(LocalDensity.current) { style.fontSize.toDp() },
        )
        is TvHeroFactToken.Chip -> Text(
            text = formatChipLabel(token.value),
            style = style.merge(
                TextStyle(
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.52.sp,
                    color = Color.White.copy(alpha = 0.55f),
                ),
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun OwnRatingFact(rating: TvHeroFactToken.OwnRating, style: TextStyle) {
    val value = rating.score.display()
    val spoken = stringResource(
        if (rating.isSeries) CommonR.string.detail_rating_a11y_yoursSeries else CommonR.string.detail_rating_a11y_yours,
        value,
    )
    Row(
        modifier = Modifier
            .alpha(if (isRatingPending(rating.isSaving)) 0.45f else 1f)
            .clearAndSetSemantics { contentDescription = spoken },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(
                if (rating.isSeries) CommonR.string.detail_rating_yourSeriesRating else CommonR.string.detail_rating_you,
            ),
            style = style.merge(TextStyle(fontWeight = FontWeight.SemiBold)),
            maxLines = 1,
            modifier = Modifier.alpha(0.75f),
        )
        RatingStar(fill = 1f, size = with(LocalDensity.current) { style.fontSize.toDp() })
        Text(text = value, style = style.merge(TextStyle(fontWeight = FontWeight.Bold)), maxLines = 1)
    }
}

private fun formatChipLabel(value: String): String = when (value.uppercase()) {
    "DOLBY VISION" -> "Dolby Vision"
    "ATMOS" -> "Atmos"
    else -> value
}
