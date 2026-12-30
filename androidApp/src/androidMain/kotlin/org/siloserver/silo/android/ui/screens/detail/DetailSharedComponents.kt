package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.material.icons.rounded.AutoAwesome
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.android.ui.metadata.*
import org.siloserver.silo.common.episodegaps.SeasonPickerModel
import org.siloserver.silo.common.episodegaps.iconTint
import org.siloserver.silo.common.episodegaps.foldRun
import org.siloserver.silo.common.episodegaps.selectableSeason
import org.siloserver.silo.common.episodegaps.holds
import org.siloserver.silo.common.episodegaps.icon
import org.siloserver.silo.common.episodegaps.seasonPickerAccessibilityLabel
import org.siloserver.silo.common.episodegaps.seasonPickerDate
import org.siloserver.silo.common.episodegaps.seasonPickerOutline
import org.siloserver.silo.common.episodegaps.seasonRunText
import org.siloserver.silo.model.catalog.SeasonPickerEntry
import org.siloserver.silo.model.catalog.SeasonPicker
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.i18n.localizedResources
import android.content.res.Resources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.catalog.seriesHeroBackdrop
import org.siloserver.silo.android.ui.components.MediaActionMenu
import org.siloserver.silo.android.ui.components.WatchedActionRow
import org.siloserver.silo.android.ui.components.MediaActionRow
import org.siloserver.silo.android.ui.screens.watchparty.DetailPartyAction
import org.siloserver.silo.android.ui.components.SiloDialogActionStyle
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.components.SiloDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import org.siloserver.silo.android.ui.components.CardMenuState
import org.siloserver.silo.android.ui.components.cardMenuClickable
import org.siloserver.silo.android.ui.components.CardActionMenu
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.FileDownload
import org.siloserver.silo.android.ui.components.NotInterestedActionRow
import org.siloserver.silo.android.ui.screens.collections.AddToCollectionRow
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.engagedStatus
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.theme.SiloBackground
import org.siloserver.silo.android.ui.theme.SiloOnSurface
import org.siloserver.silo.android.ui.theme.SiloOnOpaqueControl
import org.siloserver.silo.android.ui.theme.SiloDetailActionControl
import org.siloserver.silo.android.ui.theme.SiloDetailActionControlActive
import org.siloserver.silo.android.ui.theme.SiloOpaqueControl
import org.siloserver.silo.android.ui.theme.SiloOpaqueControlBorder
import org.siloserver.silo.android.ui.theme.SiloSecondaryText
import org.siloserver.silo.android.ui.theme.SiloSurfaceElevated
import org.siloserver.silo.android.ui.theme.PillShape
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.common.ui.RatingEntry
import org.siloserver.silo.common.ui.WholeTokenRow
import org.siloserver.silo.common.ui.detailCreditFacts
import org.siloserver.silo.common.ui.detailDateFacts
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.DetailTitleLogo
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.model.catalog.DisplayRating
import org.siloserver.silo.model.catalog.ExternalRatings
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.titleRatings
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.common.ui.resumeFill
import org.siloserver.silo.common.ui.seasonLabel
import org.siloserver.silo.model.settings.EpisodeSpoilers
import java.util.Locale
import kotlinx.coroutines.flow.first
import android.os.Build
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.common.i18n.text

// ── Tokens ────────────────────────────────────────────────────

internal val DetailPrimaryText = SiloOnSurface
internal val DetailSecondaryText = SiloOnSurface.copy(alpha = 0.78f)
internal val DetailTertiaryText = SiloOnSurface.copy(alpha = 0.55f)

internal val SafePadding = 16.dp
internal val SmallPadding = 8.dp
internal val LargePadding = 24.dp
internal const val DetailArtworkCrossfadeMs = 120

// ── Dynamic palette ───────────────────────────────────────────

internal val ExpandedDetailBreakpoint = 600.dp
internal fun expandedDetailHorizontalPadding(width: Dp) = if (width >= 840.dp) 48.dp else 32.dp
internal fun expandedDetailPosterWidth(width: Dp) = (width * 0.25f).coerceIn(200.dp, 224.dp)

data class DetailPortraitArtwork(
    val url: String?,
    val thumbhash: String?,
    val reserveSpace: Boolean = false,
    /** False while a fallback poster may still arrive, so a blank [url] keeps
     *  the box empty rather than showing the default artwork. */
    val isResolved: Boolean = true,
)

/**
 * Switches movie and series details from the compact phone hero to a
 * poster-led cinematic composition when an unfolded or otherwise large
 * window has enough horizontal room. Keeping the decision inside the
 * composable makes folding, unfolding, and freeform-window resizing update
 * the layout without changing navigation or screen state.
 */
@Composable
fun AdaptiveDetailHero(
    detail: ItemDetail,
    eyebrow: String?,
    sourceTokens: List<String>,
    factsLine: List<String>,
    portraitArtwork: DetailPortraitArtwork = DetailPortraitArtwork(
        url = detail.posterUrl,
        thumbhash = detail.posterThumbhash,
    ),
    modifier: Modifier = Modifier,
    dominantColor: Color = SiloBackground,
    directorText: String? = null,
    overviewText: String? = detail.overview,
    translation: (@Composable () -> Unit)? = null,
    belowOverview: (@Composable () -> Unit)? = null,
    /** Expanded-window replacement for [belowOverview]. Compact phones always
     *  keep [belowOverview], so tablet/fold sections can be reordered safely. */
    expandedBelowOverview: (@Composable () -> Unit)? = belowOverview,
    /** Shows [eyebrow] on the compact hero too; only the expanded hero draws it otherwise. */
    compactEyebrow: Boolean = false,
    /** Scales the compact hero's artwork height; see [DetailHeroArtwork]. */
    compactArtworkHeightFactor: Float = 1f,
    /** The title to draw; an audiobook passes its title without the series locator. */
    displayTitle: String = detail.title,
    /**
     * Width ÷ height of a cover to draw whole over a wash of itself (Apple's
     * `.cover` artwork style, for a book with no backdrop); null keeps the
     * cropped backdrop and 2:3 poster.
     */
    coverAspectRatio: Float? = null,
    /** A line under the title, such as a folded episode's "Part of …" link. */
    belowTitle: (@Composable () -> Unit)? = null,
    /** The page's height, on a page that [usesLandscapeDetail] and puts its pickers beside Play; null elsewhere. */
    landscapePageHeight: Dp? = null,
    actions: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        if (landscapePageHeight != null) {
            LandscapeDetailHero(
                detail = detail,
                pageWidth = maxWidth,
                pageHeight = landscapePageHeight,
                displayTitle = displayTitle,
                sourceTokens = sourceTokens,
                factsLine = factsLine,
                overviewText = overviewText,
                creditText = directorText,
                translation = translation,
                belowTitle = belowTitle,
                belowActions = expandedBelowOverview,
                actions = actions,
            )
        } else if (maxWidth >= ExpandedDetailBreakpoint) {
            val horizontalPadding = expandedDetailHorizontalPadding(maxWidth)
            // The expanded header keeps Play + the bottom action row inside
            // the portrait's vertical boundary. A 200pt minimum gives that
            // control stack the same breathing room as the tablet reference.
            val posterWidth = expandedDetailPosterWidth(maxWidth)
            ExpandedDetailHero(
                detail = detail,
                portraitArtwork = portraitArtwork,
                eyebrow = eyebrow,
                sourceTokens = sourceTokens,
                factsLine = factsLine,
                horizontalPadding = horizontalPadding,
                posterWidth = posterWidth,
                dominantColor = dominantColor,
                directorText = directorText,
                overviewText = overviewText,
                translation = translation,
                belowOverview = expandedBelowOverview,
                displayTitle = displayTitle,
                coverAspectRatio = coverAspectRatio,
                belowTitle = belowTitle,
                actions = actions,
            )
        } else {
            DetailHero(
                detail = detail,
                eyebrow = eyebrow,
                sourceTokens = sourceTokens,
                factsLine = factsLine,
                dominantColor = dominantColor,
                directorText = directorText,
                overviewText = overviewText,
                translation = translation,
                belowOverview = belowOverview,
                showEyebrow = compactEyebrow,
                artworkHeightFactor = compactArtworkHeightFactor,
                displayTitle = displayTitle,
                coverAspectRatio = coverAspectRatio,
                belowTitle = belowTitle,
                actions = actions,
            )
        }
    }
}

/**
 * The text and actions beside an expanded hero's portrait, in a column at
 * least [minHeight] (the poster's height) tall: text at the top, actions at
 * the bottom so Play ends level with the poster. When the text does not quite
 * fit, the title gives up the difference (it is weighted in [text]) and the
 * column stays the poster's height. When it would lose more than
 * [squeezeAllowance], as with a request's Notify me line and status card, the
 * column grows to fit the whole text and actions instead.
 */
@Composable
private fun PosterAlignedHeroColumn(
    minHeight: Dp,
    gap: Dp,
    squeezeAllowance: Dp,
    modifier: Modifier = Modifier,
    text: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    Layout(
        modifier = modifier,
        content = {
            text()
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                actions()
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val actionsPlaceable = measurables[1].measure(Constraints(maxWidth = width))
        val besidePoster = (minHeight.roundToPx() - gap.roundToPx() - actionsPlaceable.height).coerceAtLeast(0)
        val naturalText = measurables[0].maxIntrinsicHeight(width)
        val textHeight = if (naturalText - besidePoster <= squeezeAllowance.roundToPx()) {
            besidePoster
        } else {
            naturalText
        }
        val textPlaceable = measurables[0].measure(Constraints.fixed(width, textHeight))
        val height = constraints.constrainHeight(
            maxOf(minHeight.roundToPx(), textHeight + gap.roundToPx() + actionsPlaceable.height),
        )
        layout(width, height) {
            textPlaceable.placeRelative(0, 0)
            actionsPlaceable.placeRelative(
                (width - actionsPlaceable.width) / 2,
                height - actionsPlaceable.height,
            )
        }
    }
}

private val TitleSqueezeAllowance = 48.dp

/** The external scores on their own, without the rating control. */
private val ScoresLineHeight = 20.dp

/**
 * Expanded-window detail hero inspired by the reference foldable layout:
 * artwork ends at the shared poster/action baseline, then fades into the
 * opaque title-derived page surface used by the centered editorial column.
 */
@Composable
private fun ExpandedDetailHero(
    detail: ItemDetail,
    portraitArtwork: DetailPortraitArtwork,
    eyebrow: String?,
    sourceTokens: List<String>,
    factsLine: List<String>,
    horizontalPadding: Dp,
    posterWidth: Dp,
    dominantColor: Color,
    directorText: String?,
    overviewText: String?,
    translation: (@Composable () -> Unit)?,
    belowOverview: (@Composable () -> Unit)?,
    displayTitle: String,
    coverAspectRatio: Float?,
    belowTitle: (@Composable () -> Unit)?,
    actions: @Composable () -> Unit,
) {
    val hasPortrait = portraitArtwork.reserveSpace || !portraitArtwork.url.isNullOrBlank()
    val portraitAspect = coverAspectRatio ?: (2f / 3f)
    val posterHeight = posterWidth / portraitAspect
    val pageSurface = lerp(Color.Black, dominantColor, 0.42f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(pageSurface),
    ) {
        // This cinematic box is measured by the row. Its last opaque gradient
        // stop therefore lands exactly at the bottom of the poster/buttons.
        val seriesBackdrop = detail.seriesHeroBackdrop()
        // A cover-led page with no backdrop washes the hero with its cover.
        val coverWash = coverAspectRatio != null && detail.backdropUrl.isNullOrBlank()
        ExpandedDetailHeroBackdrop(
            artworkUrl = seriesBackdrop?.url ?: if (coverWash) detail.posterUrl else detail.backdropUrl,
            artworkThumbhash = when {
                seriesBackdrop != null -> seriesBackdrop.thumbhash
                coverWash -> detail.posterThumbhash
                else -> detail.backdropThumbhash
            },
            blurred = coverWash,
            hidden = seriesBackdrop == null && detail.hidesEpisodeArtwork(detail.backdropIsEpisodeStill),
            pageSurface = pageSurface,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPadding)
                    .padding(top = 88.dp),
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (hasPortrait) {
                    Box(
                        modifier = Modifier
                            .width(posterWidth)
                            .aspectRatio(portraitAspect)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(
                                width = 1.dp,
                                color = Color.White.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(12.dp),
                            ),
                    ) {
                        // A blank URL can mean the series poster is still loading,
                        // so the default artwork waits until the poster is resolved.
                        if (!portraitArtwork.url.isNullOrBlank() || portraitArtwork.isResolved) {
                            ThumbhashImage(
                                url = portraitArtwork.url,
                                thumbhash = portraitArtwork.thumbhash,
                                contentDescription = detail.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                                defaultArtwork = DefaultArtworkKind.forItemType(detail.type),
                                holdPreviousImage = true,
                            )
                        }
                    }
                }

                val textBlock: @Composable () -> Unit = {
                    // Beside a portrait only the title gives up height: it is
                    // weighted, so the facts and ratings rows are measured
                    // first and never clip, and a logo scales down to what is
                    // left.
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (hasPortrait) Modifier.clipToBounds() else Modifier),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (!eyebrow.isNullOrBlank()) {
                            EyebrowChip(text = eyebrow)
                        }
                        Box(
                            modifier = if (hasPortrait) Modifier.weight(1f, fill = false).clipToBounds() else Modifier,
                            contentAlignment = Alignment.Center,
                        ) {
                            ExpandedHeroTitle(detail = detail, displayTitle = displayTitle)
                        }
                        belowTitle?.invoke()
                        HeroSourceRow(detail, factsLine, sourceTokens, Modifier.fillMaxWidth())
                        DetailRatingsRow(ratings = detail.titleRatings())
                    }
                }
                if (hasPortrait) {
                    // Expanded/tablet only: Play and its bottom action row end
                    // level with the portrait. The compact phone branch is
                    // intentionally unchanged.
                    PosterAlignedHeroColumn(
                        minHeight = posterHeight,
                        gap = 12.dp,
                        // The rating control makes the scores' line taller; the title gives that up too.
                        squeezeAllowance = if (LocalTitleRating.current == null) {
                            TitleSqueezeAllowance
                        } else {
                            TitleSqueezeAllowance + TitleRatingLineHeight - ScoresLineHeight
                        },
                        modifier = Modifier.weight(1f),
                        text = textBlock,
                        actions = actions,
                    )
                } else {
                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        textBlock()
                        Spacer(modifier = Modifier.height(20.dp))
                        actions()
                    }
                }
            }
        }

        // Overview, fixed Starring and selectors are entirely off the artwork,
        // centered on the exact opaque surface used by the fade's final stop.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding)
                .padding(top = 24.dp, bottom = 40.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 920.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (!overviewText.isNullOrBlank()) OverviewBlock(text = overviewText)
                DetailCreditBlock(text = directorText, expanded = true)
                translation?.invoke()
                belowOverview?.invoke()
            }
        }
    }
}

@Composable
internal fun ExpandedDetailHeroBackdrop(
    artworkUrl: String?,
    artworkThumbhash: String?,
    pageSurface: Color,
    hidden: Boolean = false,
    /** Softens a cover standing in for a backdrop, which reads as noise when enlarged sharp. */
    blurred: Boolean = false,
    content: @Composable () -> Unit,
) {
    Box(modifier = Modifier.fillMaxWidth()) {
        SpoilerImage(
            url = artworkUrl,
            thumbhash = artworkThumbhash,
            hidden = hidden,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            crossfadeMillis = DetailArtworkCrossfadeMs,
            modifier = Modifier
                .matchParentSize()
                .then(if (blurred) Modifier.blur(44.dp, BlurredEdgeTreatment.Rectangle) else Modifier),
            holdPreviousImage = true,
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.horizontalGradient(
                        0.00f to Color.Black.copy(alpha = 0.88f),
                        0.48f to Color.Black.copy(alpha = 0.58f),
                        1.00f to Color.Black.copy(alpha = 0.32f),
                    ),
                ),
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.verticalGradient(
                        0.00f to Color.Black.copy(alpha = 0.08f),
                        0.56f to Color.Black.copy(alpha = 0.18f),
                        0.82f to pageSurface.copy(alpha = 0.62f),
                        1.00f to pageSurface,
                    ),
                ),
        )
        content()
    }
}

@Composable
private fun ExpandedHeroTitle(detail: ItemDetail, displayTitle: String) {
    val isEpisode = detail.type == "episode"
    val seriesTitle = detail.seriesTitle?.takeIf { it.isNotBlank() }
    if (isEpisode && seriesTitle != null) {
        val (episodePrimary, episodeSubtitle) = splitHeroTitle(detail.title)
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = seriesTitle,
                fontSize = 34.sp,
                lineHeight = 39.sp,
                fontWeight = FontWeight.ExtraBold,
                color = DetailPrimaryText,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = episodePrimary,
                fontSize = 22.sp,
                lineHeight = 27.sp,
                fontWeight = FontWeight.SemiBold,
                color = DetailPrimaryText.copy(alpha = 0.9f),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            if (episodeSubtitle != null) {
                Text(
                    text = episodeSubtitle.uppercase(),
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.0.sp,
                    color = DetailPrimaryText.copy(alpha = 0.76f),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        return
    }

    DetailTitleLogo(
        logoUrl = detail.logoUrl,
        title = displayTitle,
        logoHeight = 112.dp,
        logoModifier = Modifier.fillMaxWidth(0.72f),
    ) {
        ExpandedHeroTextTitle(displayTitle)
    }
}

@Composable
private fun ExpandedHeroTextTitle(displayTitle: String) {
    val (primary, subtitle) = splitHeroTitle(displayTitle)
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = primary,
            fontSize = 36.sp,
            lineHeight = 41.sp,
            fontWeight = FontWeight.ExtraBold,
            color = DetailPrimaryText,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        if (subtitle != null) {
            Text(
                text = subtitle.uppercase(),
                fontSize = 14.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.2.sp,
                color = DetailPrimaryText.copy(alpha = 0.8f),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// ── Hero ──────────────────────────────────────────────────────

/**
 * iOS-aligned phone detail hero: backdrop on top fading into the page
 * background, then a centered editorial column on the dark surface.
 *
 * Action content is supplied by the caller — typically a full-width Play
 * pill, a row of circle toggles, and an optional version pill.
 */
@Composable
fun DetailHero(
    detail: ItemDetail,
    eyebrow: String?,
    sourceTokens: List<String>,
    factsLine: List<String>,
    modifier: Modifier = Modifier,
    dominantColor: Color = SiloBackground,
    directorText: String? = null,
    overviewText: String? = detail.overview,
    // Optional viewer-facing description-translation affordance, rendered
    // directly under the overview (Apple parity: DescriptionTranslationView).
    translation: (@Composable () -> Unit)? = null,
    belowOverview: (@Composable () -> Unit)? = null,
    /** Draws [eyebrow] above the metadata; off by default, as on episode pages. */
    showEyebrow: Boolean = false,
    /** Scales the artwork's height; see [DetailHeroArtwork]. */
    artworkHeightFactor: Float = 1f,
    /** The title to draw in place of the item's own. */
    displayTitle: String = detail.title,
    /** Draws the poster whole over a wash of itself; see [AdaptiveDetailHero]. */
    coverAspectRatio: Float? = null,
    /** See [AdaptiveDetailHero]. */
    belowTitle: (@Composable () -> Unit)? = null,
    actions: @Composable () -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        // An episode's series backdrop is never a still, so protection keeps it.
        val seriesBackdrop = detail.seriesHeroBackdrop()
        DetailHeroArtwork(
            heightFactor = artworkHeightFactor,
            artworkUrl = when {
                seriesBackdrop != null -> seriesBackdrop.url
                coverAspectRatio != null -> detail.posterUrl
                else -> detail.backdropUrl ?: detail.posterUrl
            },
            artworkThumbhash = when {
                seriesBackdrop != null -> seriesBackdrop.thumbhash
                coverAspectRatio != null -> detail.posterThumbhash
                else -> detail.backdropThumbhash ?: detail.posterThumbhash
            },
            coverAspectRatio = coverAspectRatio,
            hidden = seriesBackdrop == null && detail.hidesEpisodeArtwork(
                if (detail.backdropUrl != null) detail.backdropIsEpisodeStill else detail.posterIsEpisodeStill,
            ),
            contentDescription = detail.title,
        ) {
            HeroTitle(detail = detail, displayTitle = displayTitle)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = SafePadding)
                .padding(top = 8.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            belowTitle?.invoke()
            if (showEyebrow && !eyebrow.isNullOrBlank()) {
                EyebrowChip(text = eyebrow)
            }
            val metadataTokens = (factsLine + sourceTokens).distinct()
            val showAdvisoryAge = org.siloserver.silo.common.settings.LocalShowAdvisoryAge.current
            val advisoryAgeChip = detail.advisoryAgeBadgeLabel().takeIf { showAdvisoryAge }
            val ratings = detail.titleRatings()
            if (metadataTokens.isNotEmpty() || detail.contentRating != null || advisoryAgeChip != null || ratings.isNotEmpty() ||
                LocalTitleRating.current != null
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (metadataTokens.isNotEmpty() || detail.contentRating != null || advisoryAgeChip != null) {
                        SourceRow(
                            tokens = metadataTokens,
                            ratingChip = detail.contentRating,
                            advisoryAgeChip = advisoryAgeChip,
                        )
                    }
                    DetailRatingsRow(ratings = ExternalRatings.forPhone(ratings))
                }
            }
            actions()
            if (!overviewText.isNullOrBlank()) OverviewBlock(text = overviewText)
            DetailCreditBlock(text = directorText, expanded = false)
            translation?.invoke()
            belowOverview?.invoke()
        }
    }
}

/** Shared artwork frame keeps loading and loaded crops, height, and fades identical. */
@Composable
internal fun DetailHeroArtwork(
    artworkUrl: String?,
    artworkThumbhash: String?,
    contentDescription: String? = null,
    hidden: Boolean = false,
    /**
     * Scales the artwork's height. A page whose content matters more than its
     * art, such as a box set's movies, passes less than 1 so that content
     * starts on the first screen.
     */
    heightFactor: Float = 1f,
    /** Draws [artworkUrl] whole at this aspect over a blurred wash of itself instead of cropped. */
    coverAspectRatio: Float? = null,
    title: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val artworkHeight = (maxWidth * 1.18f).coerceIn(430.dp, 540.dp) * heightFactor
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(artworkHeight),
            contentAlignment = Alignment.BottomCenter,
        ) {
            // Parallax: the artwork trails the scroll so the page reads
            // as moving faster than the picture (iOS
            // PhoneDetailParallaxArtwork). Only the artwork translates —
            // the gradient below must stay pinned to the hero's bottom
            // edge or the fade-to-surface would slide out of place.
            val detailScroll = LocalDetailScrollState.current
            val parallaxDp = detailScroll?.parallaxDp ?: 0f
            val scrimAlpha = ParallaxScrimMaxAlpha *
                (parallaxDp / ParallaxScrimRangeDp).coerceIn(0f, 1f)
            // Artwork + its scrim are masked as one, the way iOS masks the
            // parallax stack. The mask is on this fixed wrapper, not on the
            // translating image, so the fade stays pinned to the hero's
            // bottom edge while the picture slides underneath it.
            //
            // It fades to TRANSPARENT so the blurred page surface behind
            // the whole page shows through. This used to fade into an
            // opaque lerp(black, tint, 0.42) instead — a dark slab that
            // scrolled with the hero and sat on top of that surface, which
            // is what made the background read as a stray black gradient.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        drawRect(
                            brush = Brush.verticalGradient(
                                0.00f to Color.Black,
                                0.72f to Color.Black,
                                0.84f to Color.Black.copy(alpha = 0.76f),
                                1.00f to Color.Transparent,
                            ),
                            blendMode = BlendMode.DstIn,
                        )
                    },
            ) {
                if (coverAspectRatio != null) {
                    DetailCoverArtwork(
                        url = artworkUrl,
                        thumbhash = artworkThumbhash,
                        hidden = hidden,
                        aspectRatio = coverAspectRatio,
                        coverHeight = (artworkHeight * 0.48f).coerceIn(190.dp, 250.dp),
                        contentDescription = contentDescription,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                translationY = parallaxDp * ParallaxFactor * density
                            },
                    )
                } else {
                    SpoilerImage(
                        url = artworkUrl,
                        thumbhash = artworkThumbhash,
                        hidden = hidden,
                        contentDescription = contentDescription,
                        contentScale = ContentScale.Crop,
                        crossfadeMillis = DetailArtworkCrossfadeMs,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                translationY = parallaxDp * ParallaxFactor * density
                            },
                        holdPreviousImage = true,
                    )
                }
                // Deepens as the hero leaves, so the artwork recedes
                // instead of just sliding.
                if (scrimAlpha > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = scrimAlpha)),
                    )
                }
            }
            // Top darkening only — keeps the back/remote controls legible
            // over bright artwork.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.00f to Color.Black.copy(alpha = 0.34f),
                            0.30f to Color.Transparent,
                        ),
                    ),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 6.dp),
                contentAlignment = Alignment.BottomCenter,
            ) {
                title()
            }
        }
    }
}

/**
 * Apple's `PhoneDetailCoverArtwork`: the cover drawn whole, 100dp down so it
 * clears the floating top controls, over a blurred, saturated, dimmed wash
 * of itself that fills the hero. The title overlays the lower part as usual.
 * Below API 31, where `Modifier.blur` does nothing, the wash is the cover
 * dimmed further instead of a sharp enlarged copy.
 */
@Composable
private fun DetailCoverArtwork(
    url: String?,
    thumbhash: String?,
    /** Spoiler protection hides the artwork: draw the plain surface instead. */
    hidden: Boolean,
    aspectRatio: Float,
    coverHeight: Dp,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val canBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    Box(modifier = modifier, contentAlignment = Alignment.TopCenter) {
        if (hidden) {
            Box(modifier = Modifier.fillMaxSize().background(SiloSurfaceElevated))
            return@Box
        }
        if (!url.isNullOrBlank() || !thumbhash.isNullOrBlank()) {
            ThumbhashImage(
                url = url,
                thumbhash = thumbhash,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                decodeSizePx = 256,
                crossfadeMillis = 0,
                colorFilter = ColorFilter.colorMatrix(
                    ColorMatrix().apply { setToSaturation(1.2f) },
                ),
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = 1.25f
                        scaleY = 1.25f
                    }
                    .then(if (canBlur) Modifier.blur(44.dp, BlurredEdgeTreatment.Rectangle) else Modifier),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (canBlur) 0.26f else 0.62f)),
            )
        } else {
            Box(modifier = Modifier.fillMaxSize().background(SiloSurfaceElevated))
        }
        ThumbhashImage(
            url = url,
            thumbhash = thumbhash,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            crossfadeMillis = DetailArtworkCrossfadeMs,
            holdPreviousImage = true,
            defaultArtwork = DefaultArtworkKind.Audiobook,
            modifier = Modifier
                .padding(top = 100.dp)
                .height(coverHeight)
                .aspectRatio(aspectRatio)
                .clip(RoundedCornerShape(12.dp))
                .border(0.5.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp)),
        )
    }
}

/** The starring or director line under an overview. */
@Composable
internal fun DetailCreditBlock(text: String?, expanded: Boolean) {
    if (text.isNullOrBlank()) return
    Text(
        text = text,
        fontSize = if (expanded) 14.sp else 13.sp,
        fontWeight = FontWeight.Medium,
        color = Color.White.copy(alpha = if (expanded) 0.62f else 0.58f),
        textAlign = TextAlign.Start,
        maxLines = if (expanded) 1 else 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun Backdrop(
    backdropUrl: String?,
    backdropThumbhash: String?,
    contentDescription: String,
    contentId: String?,
) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
    ) {
        // Hero height tracks iOS — 360dp on compact, 420 on wider screens.
        val heroHeight: Dp = if (maxWidth >= 600.dp) 420.dp else 360.dp

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(heroHeight),
        ) {
            ThumbhashImage(
                url = backdropUrl,
                thumbhash = backdropThumbhash,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                crossfadeMillis = DetailArtworkCrossfadeMs,
                modifier = Modifier.fillMaxSize(),
            )
            // Soft single-direction fade — dissolves into the page
            // background exactly so there's no seam where the artwork
            // ends. Mirrors iOS `PhoneDetailHero.bottomFade`.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.00f to Color.Transparent,
                            0.55f to Color.Transparent,
                            0.85f to SiloBackground.copy(alpha = 0.6f),
                            1.00f to SiloBackground,
                        ),
                    ),
            )
        }
    }
}

/** Whether spoiler protection hides artwork of this episode with the given provenance. */
@Composable
private fun ItemDetail.hidesEpisodeArtwork(artworkIsEpisodeStill: Boolean?): Boolean =
    type.equals("episode", ignoreCase = true) &&
        LocalEpisodeSpoilerPrefs.current.hidesImage(EpisodeSpoilers.isUnwatched(userData), artworkIsEpisodeStill)

@Composable
private fun HeroTitle(detail: ItemDetail, displayTitle: String) {
    val isEpisode = detail.type == "episode"
    val seriesTitle = detail.seriesTitle?.takeIf { it.isNotBlank() }

    if (isEpisode && seriesTitle != null) {
        // iOS PhoneEpisodeHierarchyTitle: series 34pt heavy, episode 22pt
        // semibold, optional subtitle 13pt heavy tracked, spacing 6.
        val (episodePrimary, episodeSubtitle) = splitHeroTitle(detail.title)
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = seriesTitle,
                fontSize = 34.sp,
                lineHeight = 38.sp,
                fontWeight = FontWeight.ExtraBold,
                color = DetailPrimaryText,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = episodePrimary,
                fontSize = 22.sp,
                lineHeight = 26.sp,
                fontWeight = FontWeight.SemiBold,
                color = DetailPrimaryText.copy(alpha = 0.9f),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (episodeSubtitle != null) {
                Text(
                    text = episodeSubtitle.uppercase(),
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.0.sp,
                    color = DetailPrimaryText.copy(alpha = 0.76f),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        return
    }

    DetailTitleLogo(
        logoUrl = detail.logoUrl,
        title = displayTitle,
        logoHeight = 160.dp,
        logoModifier = Modifier.fillMaxWidth(),
    ) {
        HeroTextTitle(displayTitle)
    }
}

@Composable
private fun HeroTextTitle(displayTitle: String) {
    // iOS PhoneHeroTitle: primary 30pt heavy, optional subtitle 13pt heavy
    // tracked, spacing 4.
    val (primary, subtitle) = splitHeroTitle(displayTitle)
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = primary,
            fontSize = 30.sp,
            lineHeight = 34.sp,
            fontWeight = FontWeight.ExtraBold,
            color = DetailPrimaryText,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Text(
                text = subtitle.uppercase(),
                fontSize = 13.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.2.sp,
                color = DetailPrimaryText.copy(alpha = 0.8f),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Mirrors `PhoneHeroMetadata.splitTitle` — splits "Monarch: Legacy of
 * Monsters" into a heavier primary line over a lighter subtitle.
 */
internal fun splitHeroTitle(raw: String): Pair<String, String?> {
    val separators = listOf(": ", " — ", " – ", " - ")
    for (sep in separators) {
        val idx = raw.indexOf(sep)
        if (idx >= 0) {
            val head = raw.substring(0, idx).trim()
            val tail = raw.substring(idx + sep.length).trim()
            if (head.isNotEmpty() && tail.isNotEmpty()) {
                return head to tail
            }
        }
    }
    return raw to null
}

@Composable
private fun EyebrowChip(text: String) {
    Surface(
        shape = PillShape,
        color = SiloSurfaceElevated,
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.6.sp,
            color = DetailPrimaryText,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

/** The facts, certification and advisory age of a wide hero; nothing when the title has none. */
@Composable
internal fun HeroSourceRow(
    detail: ItemDetail,
    factsLine: List<String>,
    sourceTokens: List<String>,
    modifier: Modifier = Modifier,
) {
    val tokens = (factsLine + sourceTokens).distinct()
    val showAdvisoryAge = org.siloserver.silo.common.settings.LocalShowAdvisoryAge.current
    val advisoryAgeChip = detail.advisoryAgeBadgeLabel().takeIf { showAdvisoryAge }
    if (tokens.isEmpty() && detail.contentRating == null && advisoryAgeChip == null) return
    SourceRow(
        tokens = tokens,
        ratingChip = detail.contentRating,
        advisoryAgeChip = advisoryAgeChip,
        modifier = modifier,
    )
}

@Composable
private fun SourceRow(
    tokens: List<String>,
    ratingChip: String?,
    advisoryAgeChip: String? = null,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    // iOS PhoneDetailHero.sourceRow: HStack spacing 8, tokens 14pt medium
    // (0.85 alpha), middle-dot separators 14pt semibold (0.4 alpha).
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tokens.forEachIndexed { index, token ->
            if (index > 0) {
                Text(
                    text = "·",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DetailPrimaryText.copy(alpha = 0.4f),
                )
            }
            // The last token (usually the genres) gives way when a longer
            // translated token leaves too little room; the chip never wraps.
            Text(
                text = token,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = DetailPrimaryText.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (index == tokens.lastIndex) Modifier.weight(1f, fill = false) else Modifier,
            )
        }
        if (!ratingChip.isNullOrBlank()) {
            ContentRatingChip(text = ratingChip)
        }
        if (!advisoryAgeChip.isNullOrBlank()) {
            ContentRatingChip(text = advisoryAgeChip)
        }
    }
}

/**
 * External ratings centered on one line, in the order given, and on a movie or
 * series page the viewer's own rating after them ([TitleRatingLine]). When they do not
 * all fit, whole entries drop from the end; the row never wraps. The server
 * sends at most three; the phone layout also caps at
 * [ExternalRatings.PHONE_LIMIT].
 */
@Composable
internal fun DetailRatingsRow(ratings: List<DisplayRating>, titleRatingAlignment: Alignment = Alignment.Center) {
    LocalTitleRating.current?.let {
        return TitleRatingLine(ratings = ratings, rating = it, alignment = titleRatingAlignment)
    }
    if (ratings.isEmpty()) return
    val style = detailRatingStyle()
    WholeTokenRow(spacing = DetailRatingSpacing) {
        ratings.forEach { rating -> RatingEntry(rating = rating, style = style) }
    }
}

@Composable
internal fun detailRatingStyle(): TextStyle = LocalTextStyle.current.merge(
    TextStyle(color = DetailPrimaryText, fontSize = 15.sp, lineHeight = 20.sp),
)

internal val DetailRatingSpacing = 20.dp

@Composable
private fun ContentRatingChip(text: String) {
    Box(
        modifier = Modifier
            .border(
                width = 1.dp,
                color = DetailPrimaryText.copy(alpha = 0.55f),
                shape = RoundedCornerShape(3.dp),
            )
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            lineHeight = 15.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.8.sp,
            color = DetailPrimaryText,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
internal fun OverviewBlock(text: String) {
    // Not keyed to the text: a translation that lands must not close what someone is reading.
    var expanded by remember { mutableStateOf(false) }
    val canExpand = text.length > 140

    // iOS overviewBlock: 15pt regular (0.78 alpha), lineSpacing 3, top pad 8.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clickable(enabled = canExpand) { expanded = !expanded },
    ) {
        Text(
            text = text,
            fontSize = 15.sp,
            lineHeight = 21.sp,
            fontWeight = FontWeight.Normal,
            color = DetailPrimaryText.copy(alpha = 0.78f),
            maxLines = if (expanded) Int.MAX_VALUE else 3,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Start,
        )
    }
}

// ── Action buttons ────────────────────────────────────────────

/**
 * False while a detail page draws the card it was opened from
 * (`ItemDetailUiState.isProvisional`): the page's actions need the fetched
 * detail, so they show as unavailable and Play reads Loading until it lands.
 */
val LocalDetailActionsReady = compositionLocalOf { true }

internal const val DetailActionDisabledAlpha = 0.45f
private val DetailActionCaptionSize = 11.sp

/**
 * Primary Play pill for a movie, series or box set, matching the iOS
 * `PhoneVideoPlayButton`. Full width, 52dp tall, label inline with the icon.
 *
 * While this phone controls a TV, the pill carries a TV glyph and names the
 * TV underneath, so it is plain before the tap that playback starts there.
 */
@Composable
fun PrimaryPillButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Filled.PlayArrow,
    /** Fraction of the pill shaded behind the icon and label. */
    progress: Float? = null,
    /**
     * False when this Play always starts on the phone (audiobooks), so a
     * connected TV doesn't decorate a pill whose playback never goes there.
     */
    playsOnConnectedTv: Boolean = true,
    enabled: Boolean = true,
) {
    val castState by koinInject<SiloCastController>().state.collectAsState()
    val remoteStatus = castState.engagedStatus()?.takeIf { playsOnConnectedTv }
    val ready = LocalDetailActionsReady.current
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = onClick,
            enabled = ready && enabled,
            shape = PillShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = Color.White,
                contentColor = Color.Black,
                disabledContainerColor = Color.White.copy(alpha = 0.45f),
                disabledContentColor = Color.Black.copy(alpha = 0.7f),
            ),
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                // TalkBack reads the destination with Play, not as a separate stop.
                .semantics { remoteStatus?.let { stateDescription = it } },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .resumeFill(if (ready) progress else null)
                    .padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // iOS PhonePrimaryPillButton: icon 17pt bold, label 17pt semibold, spacing 10.
                Icon(
                    imageVector = if (remoteStatus == null) icon else Icons.Filled.OndemandVideo,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = if (ready) label else stringResource(CommonR.string.common_loading),
                    fontSize = 17.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (remoteStatus != null) {
            Row(
                modifier = Modifier.clearAndSetSemantics { },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.SettingsRemote,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.8f),
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = remoteStatus,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The caption and spoken labels of a [HeroActionStack] toggle, for a page
 * that names it in its own words (an audiobook's "Want to Listen" and
 * "Finished" in place of Watchlist and Watched).
 */
data class HeroToggleLabels(val caption: String, val turnOn: String, val turnOff: String)

/**
 * 42dp circle toggle used for favorite, watchlist, watched. Active
 * state lifts the fill and stroke alpha — same energy as the iOS pill.
 */
@Composable
fun CircleActionButton(
    icon: ImageVector,
    activeIcon: ImageVector,
    isActive: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    activeTint: Color = Color.White,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val ready = LocalDetailActionsReady.current && enabled
    Column(
        modifier = modifier
            .alpha(if (ready) 1f else DetailActionDisabledAlpha)
            .clickable(enabled = ready, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(if (isActive) SiloDetailActionControlActive else SiloDetailActionControl),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isActive) activeIcon else icon,
                contentDescription = contentDescription,
                tint = if (isActive) activeTint else Color.White,
                modifier = Modifier.size(19.dp),
            )
        }
        Text(
            text = label,
            fontSize = DetailActionCaptionSize,
            fontWeight = FontWeight.Medium,
            color = Color.White.copy(alpha = if (isActive) 0.92f else 0.60f),
            maxLines = 1,
        )
    }
}

@Composable
internal fun TitleMenuActions(
    detail: ItemDetail,
    addToCollection: () -> Unit,
    trailerFetch: TrailerFetchState,
    onFindTrailers: () -> Unit,
    dismiss: () -> Unit,
    onDownloadOptions: (() -> Unit)? = null,
) {
    AddToCollectionRow(addToCollection, dismiss)
    if (onDownloadOptions != null) {
        MediaActionRow(
            text = stringResource(CommonR.string.detail_more_downloadOptions),
            icon = Icons.Outlined.FileDownload,
            onClick = {
                dismiss()
                onDownloadOptions()
            },
        )
    }
    val trailersAtOpen = remember(detail.contentId) { trailerFetch.visible }
    if (trailersAtOpen && trailerFetch.visible) {
        MediaActionRow(
            text = stringResource(CommonR.string.detail_more_findTrailers),
            icon = Icons.Outlined.Movie,
            enabled = !trailerFetch.isFetching,
            onClick = {
                dismiss()
                onFindTrailers()
            },
        )
    }
    NotInterestedActionRow(detail.contentId, detail.type, detail.userState?.notInterested, dismiss, preloaded = true)
}

/** Opens Catch Me Up, a recap of the story up to where the viewer stopped. */
@Composable
internal fun CatchMeUpRow(onClick: () -> Unit, dismiss: () -> Unit) {
    MediaActionRow(
        text = stringResource(CommonR.string.watchCompanion_catchMeUp_action),
        icon = Icons.Rounded.AutoAwesome,
        onClick = {
            dismiss()
            onClick()
        },
    )
}

/** Catch Me Up for an episode card's menu, or null when that episode has none. */
internal val LocalEpisodeCatchMeUp = compositionLocalOf<(EpisodeListItem) -> (() -> Unit)?> { { null } }

@Composable
internal fun DetailPartyActionRow(action: DetailPartyAction, dismiss: () -> Unit) {
    MediaActionRow(
        text = action.label,
        icon = Icons.Outlined.Groups,
        onClick = {
            dismiss()
            action.onClick()
        },
    )
}

@Composable
fun CircleOverflowButton(
    contentDescription: String = stringResource(CommonR.string.detail_moreOptions),
    menuContent: @Composable (dismiss: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val ready = LocalDetailActionsReady.current
    Box(modifier = modifier, contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .alpha(if (ready) 1f else DetailActionDisabledAlpha)
                .clickable(enabled = ready) { expanded = true },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(SiloDetailActionControl),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.MoreHoriz,
                    contentDescription,
                    tint = Color.White,
                    modifier = Modifier.size(19.dp),
                )
            }
            Text(
                text = stringResource(CommonR.string.detail_more),
                fontSize = DetailActionCaptionSize,
                fontWeight = FontWeight.Medium,
                color = Color.White.copy(alpha = 0.60f),
            )
        }
        MediaActionMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            menuContent { expanded = false }
        }
    }
}

/**
 * Compact opaque capsule sitting under the action row that surfaces the
 * currently selected video version and opens the picker on tap.
 */
@Composable
fun VersionPillButton(
    currentValue: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = stringResource(CommonR.string.detail_version),
) {
    Surface(
        shape = PillShape,
        color = SiloOpaqueControl,
        border = androidx.compose.foundation.BorderStroke(1.dp, SiloOpaqueControlBorder),
        modifier = modifier
            .height(36.dp)
            .clickable(onClick = onClick),
    ) {
        // iOS PhoneVersionPillButton: leading version icon 13pt (0.78), label
        // 12pt medium (0.7), value 13pt semibold, chevron 10pt (0.6).
        Row(
            modifier = Modifier.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.VideoLibrary,
                contentDescription = null,
                tint = SiloOnOpaqueControl.copy(alpha = 0.78f),
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = SiloOnOpaqueControl.copy(alpha = 0.7f),
            )
            Text(
                text = currentValue,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = SiloOnOpaqueControl,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowDown,
                contentDescription = null,
                tint = SiloOnOpaqueControl.copy(alpha = 0.6f),
                modifier = Modifier.size(10.dp),
            )
        }
    }
}

/**
 * Full action stack: Play pill on top, circle row below, optional version pill.
 *
 * `downloadSlot` is rendered as a sibling of the favorite / watchlist /
 * watched buttons when non-null. Pass-through slot rather than baked-in
 * params keeps HeroActionStack agnostic of download concepts; the slot
 * function decides icon, state, and click behavior.
 */
@Composable
fun HeroActionStack(
    primaryLabel: String,
    /** A tap on Play, from [rememberPlayTap] on a page that can resume. Null hides Play, where there is nothing to play. */
    onPlay: (() -> Unit)?,
    isFavorite: Boolean,
    isInWatchlist: Boolean,
    isWatched: Boolean,
    onToggleFavorite: () -> Unit,
    onToggleWatchlist: () -> Unit,
    onToggleWatched: () -> Unit,
    versionLabel: String? = null,
    onVersionClick: (() -> Unit)? = null,
    overflow: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
    downloadSlot: (@Composable () -> Unit)? = null,
    /** Captions the control in [downloadSlot]. */
    downloadPhase: DetailDownloadPhase = DetailDownloadPhase.None,
    /** Replaces the Watchlist toggle's wording; null keeps it. */
    watchlistLabels: HeroToggleLabels? = null,
    /** Replaces the Watched toggle's wording; null keeps it. */
    watchedLabels: HeroToggleLabels? = null,
    /** False while there is nothing for the Watched toggle to mark. */
    watchedEnabled: Boolean = true,
    /** Resume progress drawn along the Play pill, 0..1. */
    primaryProgress: Float? = null,
    /** See [PrimaryPillButton]'s `playsOnConnectedTv`. */
    playsOnConnectedTv: Boolean = true,
    primaryIcon: ImageVector = Icons.Filled.PlayArrow,
    /** False shows Play disabled: there is nothing to play yet, as after a failed load. */
    playEnabled: Boolean = true,
    /** On a landscape tablet, the pickers to draw beside Play; the stack then lines up at the start. */
    besidePlay: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = if (besidePlay != null) Alignment.Start else Alignment.CenterHorizontally,
    ) {
        if (onPlay != null) {
            val playPill: @Composable () -> Unit = {
                PrimaryPillButton(
                    label = primaryLabel,
                    onClick = onPlay,
                    progress = primaryProgress,
                    playsOnConnectedTv = playsOnConnectedTv,
                    icon = primaryIcon,
                    enabled = playEnabled,
                )
            }
            if (besidePlay != null) LandscapePlayRow(play = playPill, pickers = besidePlay) else playPill()
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(if (besidePlay != null) LandscapeActionSpacing else 0.dp),
            verticalAlignment = Alignment.Top,
        ) {
            // Beside the pickers each button keeps its own width, so the first one starts where Play does.
            val buttonModifier = Modifier.weight(1f, fill = besidePlay == null)
            CircleActionButton(
                icon = Icons.Filled.FavoriteBorder,
                activeIcon = Icons.Filled.Favorite,
                isActive = isFavorite,
                contentDescription = stringResource(
                    if (isFavorite) CommonR.string.detail_favoriteRemove else CommonR.string.detail_favoriteAdd,
                ),
                onClick = onToggleFavorite,
                label = stringResource(CommonR.string.detail_favorite),
                modifier = buttonModifier,
            )
            CircleActionButton(
                icon = Icons.Filled.BookmarkBorder,
                activeIcon = Icons.Filled.Bookmark,
                isActive = isInWatchlist,
                contentDescription = watchlistLabels?.let { if (isInWatchlist) it.turnOff else it.turnOn }
                    ?: stringResource(
                        if (isInWatchlist) CommonR.string.detail_watchlistRemove else CommonR.string.detail_watchlistAdd,
                    ),
                onClick = onToggleWatchlist,
                label = watchlistLabels?.caption ?: stringResource(CommonR.string.detail_watchlist),
                modifier = buttonModifier,
            )
            CircleActionButton(
                icon = Icons.Filled.CheckCircleOutline,
                activeIcon = Icons.Filled.CheckCircle,
                isActive = isWatched,
                contentDescription = watchedLabels?.let { if (isWatched) it.turnOff else it.turnOn }
                    ?: stringResource(
                        if (isWatched) CommonR.string.detail_markUnwatched else CommonR.string.detail_markWatched,
                    ),
                onClick = onToggleWatched,
                label = watchedLabels?.caption ?: stringResource(CommonR.string.detail_watched),
                modifier = buttonModifier,
                enabled = watchedEnabled,
            )
            if (downloadSlot != null) {
                Column(
                    modifier = buttonModifier,
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    downloadSlot()
                    Text(
                        text = stringResource(downloadPhase.caption),
                        fontSize = DetailActionCaptionSize,
                        fontWeight = FontWeight.Medium,
                        color = downloadPhase.captionColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (overflow != null) {
                CircleOverflowButton(
                    menuContent = overflow,
                    modifier = buttonModifier,
                )
            }
        }
        if (besidePlay == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(Color.White.copy(alpha = 0.08f)),
            )
        }
        if (versionLabel != null && onVersionClick != null) {
            VersionPillButton(
                currentValue = versionLabel,
                onClick = onVersionClick,
            )
        }
    }
}

/** Keeps the labelled actions together under Play instead of spread across a landscape tablet. */
private val LandscapeActionSpacing = 28.dp

/**
 * What a tap on a page's Play does, for the hero's Play and the pinned one:
 * asks whether to resume where there is a resume point, and keeps a tap made
 * while [isLoading] until there is something to play. Belongs to the page,
 * above the layouts a rotation swaps, which would drop the question or the tap.
 */
@Composable
internal fun rememberPlayTap(
    /** What Play starts; the question about one title or episode never outlives it. */
    contentId: String?,
    /** Null where there is nothing to play; the result is then null too. */
    onPlay: (() -> Unit)?,
    /** Set where there is a resume point: a tap then asks, matching iOS. */
    onPlayFromBeginning: (() -> Unit)?,
    resumeStoppedAtLabel: String?,
    /** Whether a kept tap may still play once [isLoading] ends. */
    enabled: Boolean = true,
    isLoading: Boolean = false,
    /** A new value drops the kept tap: the viewer asked for something else. */
    keptTapKey: Any? = null,
): (() -> Unit)? {
    var showResumeDialog by remember(contentId) { mutableStateOf(false) }
    var keptTap by remember(keptTapKey) { mutableStateOf(false) }
    val play: () -> Unit = { if (onPlayFromBeginning != null) showResumeDialog = true else onPlay?.invoke() }
    LaunchedEffect(isLoading) {
        if (isLoading || !keptTap) return@LaunchedEffect
        keptTap = false
        if (enabled) play()
    }
    if (showResumeDialog && onPlay != null && onPlayFromBeginning != null) {
        ResumePlaybackDialog(
            stoppedAtLabel = resumeStoppedAtLabel,
            onResume = onPlay,
            onPlayFromBeginning = onPlayFromBeginning,
            onDismiss = { showResumeDialog = false },
        )
    }
    return { if (isLoading) keptTap = true else play() }.takeIf { onPlay != null }
}

/**
 * Asks whether to resume a partly watched title or play it from the
 * beginning. Either choice closes the dialog first.
 */
@Composable
internal fun ResumePlaybackDialog(
    stoppedAtLabel: String?,
    onResume: () -> Unit,
    onPlayFromBeginning: () -> Unit,
    onDismiss: () -> Unit,
) {
    SiloDialog(
        title = stringResource(CommonR.string.detail_resumeDialog_title),
        message = stoppedAtLabel?.let { stringResource(CommonR.string.detail_resumeDialog_stoppedAt, it) },
        onDismissRequest = onDismiss,
        actions = listOf(
            SiloDialogAction(
                label = stringResource(CommonR.string.detail_resumeDialog_resume),
                style = SiloDialogActionStyle.Primary,
                onClick = {
                    onDismiss()
                    onResume()
                },
            ),
            SiloDialogAction(
                label = stringResource(CommonR.string.detail_resumeDialog_playFromBeginning),
                onClick = {
                    onDismiss()
                    onPlayFromBeginning()
                },
            ),
        ),
    )
}

// ── Section header ────────────────────────────────────────────

@Composable
fun SectionHeader(
    title: String,
    label: String? = null,
    trailingText: String? = null,
    modifier: Modifier = Modifier,
) {
    // iOS PhoneSectionHeader: optional eyebrow label 11pt bold tracking 1.6
    // (0.55 alpha), title 22pt semibold (up to two lines), trailing 13pt medium,
    // column spacing 4.
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = SafePadding),
        verticalAlignment = Alignment.Bottom,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!label.isNullOrBlank()) {
                Text(
                    text = label.displayUppercase(),
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp,
                    color = SiloOnSurface.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // Two lines, so a longer translated title such as "Episodios de
            // Temporada 1" wraps instead of ellipsizing beside the count.
            Text(
                text = title,
                fontSize = 22.sp,
                lineHeight = 28.sp,
                fontWeight = FontWeight.SemiBold,
                color = DetailPrimaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!trailingText.isNullOrBlank()) {
            Text(
                text = trailingText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = SiloSecondaryText,
            )
        }
    }
}

// ── Season chips ──────────────────────────────────────────────

@Composable
fun SeasonChips(
    seasons: List<Season>,
    selectedSeasonNumber: Int,
    onSeasonSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** Long-press menu on a chip; null hides it. */
    onSeasonWatchedChange: ((Season, Boolean) -> Unit)? = null,
    /** The series' seasons with the ones the library has none of; null lists [seasons] alone. */
    picker: SeasonPickerModel? = null,
) {
    // The series overview deliberately keeps its single selected chip. iOS
    // renders "Season 1" even when there is no alternative season because it
    // anchors the browser before the "Season 1 Episodes" heading.
    val entries = picker?.entries ?: remember(seasons) { seasons.map { SeasonPickerEntry.Library(it) } }
    if (entries.isEmpty()) return

    val selectedSeasonIndex = entries.indexOfFirst { it.holds(selectedSeasonNumber) }
    // The row opens at its start, so Specials (always first) stay in view
    // whenever the selected chip fits there too.
    val listState = rememberLazyListState()
    var hasPositioned by remember { mutableStateOf(false) }

    // Bring the selected chip into view when it doesn't fit: on opening (a
    // later season on a narrow screen) and after pager swipes. Leave the row
    // alone while the chip is fully visible so nearby swipes don't move it.
    // Keyed on the selected season and the seasons listed, not the entries,
    // so unfolding or folding a run leaves the row where it is, even when the
    // run holds the selection.
    LaunchedEffect(selectedSeasonNumber, seasons.size, picker?.unavailableCount) {
        if (selectedSeasonIndex < 0) return@LaunchedEffect
        // Wait for the first layout; an empty one reads as "not visible".
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.isNotEmpty() }.first { it }

        fun selectedChipFullyVisible(): Boolean {
            val layoutInfo = listState.layoutInfo
            val item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == selectedSeasonIndex }
            return item != null &&
                item.offset >= layoutInfo.viewportStartOffset &&
                item.offset + item.size <= layoutInfo.viewportEndOffset
        }

        if (!selectedChipFullyVisible()) {
            // Keep the previous chip in view as a hint that the row continues.
            val target = (selectedSeasonIndex - 1).coerceAtLeast(0)
            if (hasPositioned) listState.animateScrollToItem(target) else listState.scrollToItem(target)
            if (!selectedChipFullyVisible()) listState.scrollToItem(selectedSeasonIndex)
        }
        hasPositioned = true
    }

    LazyRow(
        state = listState,
        contentPadding = PaddingValues(horizontal = SafePadding),
        horizontalArrangement = Arrangement.spacedBy(SmallPadding),
        modifier = modifier.fillMaxWidth(),
    ) {
        items(
            entries,
            key = { it.key },
            contentType = { "season-chip" },
        ) { entry ->
            val resources = localizedResources()
            val season = entry.selectableSeason
            val isSelected = entry.holds(selectedSeasonNumber)
            val label = season?.let { phoneSeasonLabel(resources, it) } ?: seasonRunText(entry).orEmpty()
            val accessibilityLabel = seasonPickerAccessibilityLabel(entry, label)
            val isWatched = season?.userData?.played == true
            val librarySeason = (entry as? SeasonPickerEntry.Library)?.season
            val markable = librarySeason != null && onSeasonWatchedChange != null && librarySeason.episodeCount > 0
            // Only a library season has metadata to manage.
            val manageable = librarySeason != null && LocalManagement.current != null
            val menu = remember { CardMenuState() }
            // iOS PhoneSeasonChips: 14pt (semibold selected / medium
            // unselected), hpad 16, height 36, unselected fill white-0.06.
            // A season the library has none of keeps its amber or dashed
            // outline and its marker icon, selected or not.
            Box {
                Surface(
                    shape = PillShape,
                    color = if (isSelected) Color.White else Color.White.copy(alpha = 0.06f),
                    border = if (isSelected || entry !is SeasonPickerEntry.Library) {
                        null
                    } else {
                        androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.25f))
                    },
                    modifier = Modifier
                        .height(36.dp)
                        .seasonPickerOutline(entry, cornerRadius = { it.height / 2 }, onLight = isSelected)
                        .then(
                            if (accessibilityLabel != null) {
                                Modifier.semantics { contentDescription = accessibilityLabel }
                            } else {
                                Modifier
                            },
                        )
                        .cardMenuClickable(
                            menu = menu,
                            hasMenu = markable || manageable,
                            onClick = {
                                val run = entry.foldRun
                                if (run != null) picker?.toggleRun(run) else season?.let { onSeasonSelected(it.seasonNumber) }
                            },
                        ),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            // The chip's own label stands in for its text.
                            .then(if (accessibilityLabel != null) Modifier.clearAndSetSemantics {} else Modifier),
                    ) {
                        entry.icon?.let { icon ->
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = entry.iconTint(onLight = isSelected),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Text(
                            text = label,
                            fontSize = 14.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isSelected) Color.Black else Color.White,
                        )
                        // An upcoming season names its premiere date.
                        seasonPickerDate(entry)?.let { date ->
                            Text(
                                text = date,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = (if (isSelected) Color.Black else Color.White).copy(alpha = 0.65f),
                            )
                        }
                    }
                }
                if (librarySeason != null && (markable || manageable)) {
                    CardActionMenu(menu) {
                        if (markable) WatchedActionRow(
                            text = stringResource(
                                if (isWatched) {
                                    CommonR.string.detail_more_markSeasonUnwatched
                                } else {
                                    CommonR.string.detail_more_markSeasonWatched
                                },
                            ),
                            isWatched = isWatched,
                            onClick = {
                                menu.dismiss()
                                onSeasonWatchedChange?.invoke(librarySeason, !isWatched)
                            },
                        )
                        ManageRow(MetadataTarget(librarySeason.contentId, "season", label, series = LocalSeries.current)) { menu.dismiss() }
                    }
                }
            }
        }
    }
}

// ── Hero metadata helpers (mirror PhoneHeroMetadata.swift) ────

object HeroMetadata {

    fun episodeEyebrow(resources: Resources, detail: ItemDetail): String? {
        val s = detail.seasonNumber
        val e = detail.episodeNumber
        // A date-labeled series (sports): the game's date stands for "Season 2026 · Episode 296".
        if (s != null && e != null) EpisodeLabel.airDate(detail.episodeLabels, detail.airDate)?.let { return it.text(resources) }
        return when {
            s != null && e != null ->
                resources.getString(CommonR.string.detail_episodeEyebrow, phoneSeasonNumberLabel(resources, s), LocaleFormat.integer(e))
            s != null -> phoneSeasonNumberLabel(resources, s)
            else -> null
        }
    }

    fun movieSourceTokens(detail: ItemDetail): List<String> =
        detail.genres.take(2).takeIf { it.isNotEmpty() }
            ?.let { listOf(it.joinToString(", ")) }
            .orEmpty()

    fun seriesSourceTokens(detail: ItemDetail): List<String> =
        detail.genres.take(2).takeIf { it.isNotEmpty() }
            ?.let { listOf(it.joinToString(", ")) }
            .orEmpty()

    @Composable
    fun movieFactsLine(
        detail: ItemDetail,
        runtimeMinutes: Int = detail.runtime,
    ): List<String> = movieFactsLine(localizedResources(), detail, runtimeMinutes)

    fun movieFactsLine(
        resources: Resources,
        detail: ItemDetail,
        runtimeMinutes: Int = detail.runtime,
    ): List<String> = buildList {
        if (detail.year > 0) add(LocaleFormat.integer(detail.year))
        if (runtimeMinutes > 0) add(runtimeText(resources, runtimeMinutes))
    }

    /** The year and season count; only [librarySeasons] count once read, not missing or upcoming ones. */
    @Composable
    fun seriesFactsLine(detail: ItemDetail, librarySeasons: List<Season> = emptyList()): List<String> {
        val seasons = SeasonPicker.seasonCount(librarySeasons, detail.seasonCount)
            ?.let { pluralStringResource(CommonR.plurals.catalog_seasons, it, it) }
        return buildList {
            if (detail.year > 0) add(LocaleFormat.integer(detail.year))
            seasons?.let { add(it) }
        }
    }
}

internal fun phoneSeasonLabel(resources: Resources, season: Season): String =
    resources.seasonLabel(season)

internal fun phoneSeasonNumberLabel(resources: Resources, seasonNumber: Int): String =
    resources.seasonLabel(seasonNumber)

/** "S1·E2", the short episode code on play buttons and party subtitles. */
internal fun episodeCode(resources: Resources, seasonNumber: Int, episodeNumber: Int): String =
    EpisodeLabel.code(seasonNumber, episodeNumber, EpisodeCodeStyle.Dotted).text(resources)

// ── Play label helper ─────────────────────────────────────────

// The same resume decision controls both the wording and the confirmation on tap.
fun computePlayLabel(
    resources: Resources,
    detail: ItemDetail,
    nextEpisodeLabel: String? = null,
    resumes: Boolean,
): String {
    val episodeLabel = if (resumes) CommonR.string.detail_resumeEpisodeCode else CommonR.string.detail_playEpisodeCode
    if (detail.type == "series" && nextEpisodeLabel != null) {
        return resources.getString(episodeLabel, nextEpisodeLabel)
    }
    if (detail.type == "episode") {
        val s = detail.seasonNumber
        val e = detail.episodeNumber
        if (s != null && e != null) {
            val code = EpisodeLabel.airDate(detail.episodeLabels, detail.airDate)?.text(resources) ?: if (s == 0) {
                // A `%d` code read without arguments: resources would print the app's digits (D75), codes stay ASCII (D78).
                String.format(Locale.ROOT, resources.getString(CommonR.string.detail_episodeCodeNoSeason), e)
            } else {
                episodeCode(resources, s, e)
            }
            return resources.getString(episodeLabel, code)
        }
    }
    return resources.getString(if (resumes) CommonR.string.detail_resume else CommonR.string.common_play)
}

/** Clock for the "Continue Watching?" dialog's "You stopped at …" line. */
fun formatResumeStoppedAt(positionSeconds: Double): String {
    val totalSec = positionSeconds.toInt().coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return LocaleFormat.clock(h, m, s)
}

// ── Details list (key/value facts) ────────────────────────────

@Composable
fun DetailFactsList(
    detail: ItemDetail,
    runtimeMinutes: Int = detail.runtime,
    modifier: Modifier = Modifier,
    /** Rows to show in place of the film facts (an audiobook's author, narrator, length and format). */
    facts: List<Pair<String, String>>? = null,
) {
    val rows = facts ?: buildDetailFacts(detail, runtimeMinutes)
    if (rows.isEmpty()) return

    SectionHeader(title = stringResource(CommonR.string.detail_details))
    Spacer(modifier = Modifier.height(14.dp))
    DetailFactRows(rows, modifier)
}

/** Label and value rows with a thin divider between them. */
@Composable
internal fun DetailFactRows(rows: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    val labels = rows.map { (label, _) -> label.displayUppercase() }
    val labelStyle = LocalTextStyle.current.merge(FactLabelStyle)
    val labelColumnWidth = factLabelColumnWidth(labels, labelStyle)

    // iOS PhoneDetailFactsSection: thin 1px dividers (white 0.08) between
    // rows, label 11pt bold tracking 1.2 (0.5 alpha) width 100, value 14pt
    // regular, top-aligned, hspacing 16, row vpad 12.
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = SafePadding),
    ) {
        rows.forEachIndexed { index, (_, value) ->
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
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = labels[index],
                    style = labelStyle,
                    color = SiloOnSurface.copy(alpha = 0.7f),
                    modifier = Modifier.width(labelColumnWidth),
                )
                Text(
                    text = value,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Normal,
                    color = DetailPrimaryText,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private val FactLabelStyle = TextStyle(
    fontSize = 12.sp,
    lineHeight = 15.sp,
    fontWeight = FontWeight.Bold,
    letterSpacing = 1.2.sp,
)

/**
 * The facts label column: 100dp, as on iOS, widened to the longest single word
 * when a translated label has one that would otherwise break mid-word, up to
 * [FactLabelMaxWidth]. English labels fit in 100dp.
 */
@Composable
private fun factLabelColumnWidth(labels: List<String>, style: TextStyle): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(labels, style, density) {
        val widestWord = labels
            .flatMap { it.split(' ') }
            .maxOfOrNull { measurer.measure(it, style, softWrap = false).size.width }
            ?: 0
        with(density) { widestWord.toDp() + 1.dp }.coerceIn(FactLabelMinWidth, FactLabelMaxWidth)
    }
}

private val FactLabelMinWidth = 100.dp
private val FactLabelMaxWidth = 160.dp

@Composable
private fun buildDetailFacts(
    detail: ItemDetail,
    runtimeMinutes: Int,
): List<Pair<String, String>> = buildList {
    val formatLocale = currentFormatLocale()
    (detailCreditFacts(detail) + detailDateFacts(detail, formatLocale)).forEach { fact ->
        add(stringResource(fact.label) to fact.value)
    }
    if (runtimeMinutes > 0) add(stringResource(CommonR.string.detail_facts_runtime) to runtimeText(localizedResources(), runtimeMinutes))
    detail.contentRating?.takeIf { it.isNotBlank() }?.let { add(stringResource(CommonR.string.detail_facts_rated) to it) }
    // Genres are already carried by the hero facts line (HeroMetadata); iOS's
    // detail facts list omits them, so listing them here duplicated them.
}

/** A runtime such as "2h 4m", "2h" or "45m". */
private fun runtimeText(resources: Resources, minutes: Int): String {
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h > 0 && m > 0 -> resources.getString(CommonR.string.catalog_runtimeHoursMinutes, LocaleFormat.integer(h), LocaleFormat.integer(m))
        h > 0 -> resources.getString(CommonR.string.catalog_runtimeHours, LocaleFormat.integer(h))
        else -> resources.getString(CommonR.string.catalog_runtimeMinutesShort, LocaleFormat.integer(m))
    }
}
