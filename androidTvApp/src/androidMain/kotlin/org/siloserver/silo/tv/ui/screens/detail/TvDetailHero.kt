package org.siloserver.silo.tv.ui.screens.detail

import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.LocalTextStyle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.common.cards.LocalCardPresentation
import org.siloserver.silo.model.settings.CardPosterSize
import org.siloserver.silo.common.ui.components.DetailTitleLogo
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.tv.R
import org.siloserver.silo.tv.ui.components.TvFactsRow
import org.siloserver.silo.tv.ui.components.TvHeroFactToken
import org.siloserver.silo.tv.ui.components.bidiIsolated
import org.siloserver.silo.tv.ui.components.hasRightToLeftScript
import org.siloserver.silo.tv.ui.theme.fromLayoutStart
import org.siloserver.silo.tv.ui.theme.mirrored
import org.siloserver.silo.tv.ui.theme.tvTextGrowth

/**
 * Approved tvOS detail hero, mapped onto Android TV's half-scale layout
 * canvas. The page owns the sampled opaque tint; this composable draws only
 * the crisp top-trailing artwork and its alpha masks, so the image naturally
 * scrolls away with the hero instead of behaving like a fixed backdrop.
 *
 * The editorial and action stack is top-leading (50dp / 58dp = tvOS
 * 100pt / 116pt), while the artwork occupies the trailing 64 percent and
 * dissolves into the page surface at its leading and lower edges. The action
 * cluster remains full-width and focus-grouped; Version and Subtitles live in
 * that same row as circular actions.
 */
@Composable
internal fun TvDetailHero(
    title: String,
    seriesTitle: String?,
    logoUrl: String?,
    backdropUrl: String?,
    backdropThumbhash: String?,
    sourceTokens: List<String>,
    ratingChip: String?,
    advisoryAgeChip: String? = null,
    overview: String?,
    tagline: String?,
    factsLine: List<TvHeroFactToken>,
    directorText: String?,
    actions: @Composable () -> Unit,
    playbackSummary: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** Series reserves its editorial and disclosure slots as episodes change. */
    compactSeries: Boolean = false,
    // Optional description-translation affordance (Apple tvOS parity),
    // rendered as its own focus stop directly under the synopsis.
    translation: (@Composable () -> Unit)? = null,
    /** The shown synopsis was machine-translated: mark it "Translated by AI". */
    machineTranslated: Boolean = false,
    /** Grows the hero, not the artwork, for a taller summary strip (request
     *  detail's status and stage track) so the actions stay inside its clip. */
    extraHeight: Dp = 0.dp,
    /** A folded episode's "Part of …" link, in the credit line's place above the actions. */
    partOfLink: (@Composable () -> Unit)? = null,
    /**
     * A multi-episode video's episode tabs, just under the synopsis. On a
     * Series page they take the synopsis's third line, so the hero keeps its height.
     */
    episodeTabs: (@Composable () -> Unit)? = null,
    /**
     * A Series hero's focused episode keeps its name in the synopsis slot
     * when it has no synopsis to show (hidden or empty): an upcoming or
     * missing episode, whose hero has no other place for it.
     */
    namesEpisodeWithoutSynopsis: Boolean = false,
) {
    // tvOS 690pt on a 1080pt canvas. Android TV's 1920×1080 emulator reports
    // a 960×540dp layout canvas, so the same fraction produces 345dp.
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    // At the Large card size the Series episode rail's two-line caption runs
    // past the bottom of the pinned first screen, so the Series hero gives up
    // that much of its empty top inset; the rest of the page moves up with it.
    val seriesLift = if (compactSeries && LocalCardPresentation.current.posterSize == CardPosterSize.Large) {
        SERIES_LARGE_CARD_LIFT
    } else {
        0.dp
    }
    val textGrowth = tvTextGrowth()
    val seriesGrowth = if (compactSeries) seriesHeroTextGrowth() else 0.dp
    val heroHeight = screenHeight * HERO_HEIGHT_FRACTION + extraHeight - seriesLift + seriesGrowth

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            // Large text needs more than the hero's usual height. A series hero
            // keeps one height as episodes change; the others follow their text.
            .then(if (compactSeries) Modifier.height(heroHeight) else Modifier.heightIn(min = heroHeight).clipToBounds()),
    ) {
        val artworkWidth = maxWidth * ARTWORK_WIDTH_FRACTION
        val artworkHeight = maxWidth * 9f / 16f * ARTWORK_HEIGHT_FRACTION

        // Crisp artwork in the top corner, across from the text. DstIn multiplies the horizontal and
        // vertical alpha ramps without painting black over the sampled page.
        if (!backdropUrl.isNullOrEmpty() || !backdropThumbhash.isNullOrEmpty()) {
            ThumbhashImage(
                url = backdropUrl,
                thumbhash = backdropThumbhash,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                // Keeps the opening card's artwork until the full-size image loads.
                holdPreviousImage = true,
                modifier = Modifier
                    // The artwork can be taller than the hero, so it must not
                    // take part in sizing one that grows with its text.
                    .matchParentSize()
                    .wrapContentSize(Alignment.TopEnd)
                    // Movie and Series artwork share the same top edge. A
                    // layout offset here exposed the sampled page tint as a
                    // grey strip above only the Series image.
                    .width(artworkWidth)
                    .height(artworkHeight)
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        mirrored {
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    0.00f to Color.Transparent,
                                    0.68f to Color.Black,
                                    1.00f to Color.Black,
                                ),
                                blendMode = BlendMode.DstIn,
                            )
                        }
                        drawRect(
                            brush = Brush.verticalGradient(
                                0.00f to Color.Black,
                                0.38f to Color.Black,
                                0.52f to Color.Black.copy(alpha = 0.88f),
                                0.68f to Color.Black.copy(alpha = 0.58f),
                                0.81f to Color.Black.copy(alpha = 0.24f),
                                0.90f to Color.Transparent,
                            ),
                            size = Size(size.width, size.height),
                            blendMode = BlendMode.DstIn,
                        )
                    },
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = HERO_TOP_INSET - seriesLift,
                    start = TvDetailHorizontalInset,
                    end = TvDetailHorizontalInset,
                    // A hero that large text grows would otherwise end at the
                    // actions. A series hero has a set height, with room of its own.
                    bottom = if (compactSeries || textGrowth <= 1f) 0.dp else HERO_HINT_GAP + HERO_HINT_LINE_HEIGHT * textGrowth,
                ),
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(if (compactSeries) 2.dp else HERO_CONTENT_SPACING),
        ) {
            EditorialColumn(
                title = title,
                seriesTitle = seriesTitle,
                logoUrl = logoUrl,
                sourceTokens = sourceTokens,
                ratingChip = ratingChip,
                advisoryAgeChip = advisoryAgeChip,
                overview = overview,
                tagline = tagline,
                factsLine = factsLine,
                directorText = directorText,
                contentMaxWidth = HERO_CONTENT_MAX_WIDTH,
                verticalSpacing = EDITORIAL_SPACING,
                collapsedSynopsisLines = 3,
                compactSeries = compactSeries,
                translation = translation.takeUnless { compactSeries },
                machineTranslated = machineTranslated && !compactSeries,
                playbackSummary = playbackSummary,
                partOfLink = partOfLink,
                episodeTabs = episodeTabs,
                namesEpisodeWithoutSynopsis = namesEpisodeWithoutSynopsis,
            )

            Box(
                modifier = Modifier
                    .padding(top = 1.dp)
                    .fillMaxWidth()
                    .focusGroup(),
                contentAlignment = Alignment.CenterStart,
            ) {
                // Keep actions() at one call site: moving it between branches
                // would recreate the row and drop focus from a focused button
                // whenever the translation state changes.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { actions() }
                    // Series reserves fixed editorial slots, so the marker sits
                    // at the end of the action row where the translate button
                    // would; it is not focusable and adds no D-pad stop.
                    if (compactSeries && translation != null) {
                        translation()
                    } else if (compactSeries && machineTranslated) {
                        TvMachineTranslatedLabel()
                    }
                }
            }
        }
    }
}

@Composable
private fun EditorialColumn(
    title: String,
    seriesTitle: String?,
    logoUrl: String?,
    sourceTokens: List<String>,
    ratingChip: String?,
    advisoryAgeChip: String? = null,
    overview: String?,
    tagline: String?,
    factsLine: List<TvHeroFactToken>,
    directorText: String?,
    contentMaxWidth: androidx.compose.ui.unit.Dp,
    verticalSpacing: androidx.compose.ui.unit.Dp,
    collapsedSynopsisLines: Int,
    compactSeries: Boolean,
    translation: (@Composable () -> Unit)? = null,
    machineTranslated: Boolean = false,
    playbackSummary: (@Composable () -> Unit)? = null,
    partOfLink: (@Composable () -> Unit)? = null,
    episodeTabs: (@Composable () -> Unit)? = null,
    namesEpisodeWithoutSynopsis: Boolean = false,
) {
    val isCombinedSeriesEpisode = compactSeries && !seriesTitle.isNullOrBlank()
    Column(
        modifier = Modifier.widthIn(max = contentMaxWidth)
            // tvOS reserves 435pt for Series editorial content and its disclosure block.
            .then(if (compactSeries) Modifier.height(217.5.dp + seriesHeroTextGrowth()) else Modifier),
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(if (compactSeries) 2.dp else verticalSpacing),
    ) {
        Column(
            modifier = if (compactSeries) Modifier.weight(1f).clipToBounds() else Modifier,
            verticalArrangement = Arrangement.spacedBy(verticalSpacing),
        ) {
            TitleBlock(
                // A focused episode must not shrink or move the Show identity.
                // Its name belongs to the bounded synopsis slot below instead.
                title = if (isCombinedSeriesEpisode) seriesTitle!! else title,
                seriesTitle = seriesTitle.takeUnless { isCombinedSeriesEpisode },
                logoUrl = logoUrl,
            )

            val hasEpisodeHierarchy = !compactSeries && !seriesTitle.isNullOrBlank()
            if (hasEpisodeHierarchy && sourceTokens.isNotEmpty()) SourceRow(tokens = sourceTokens)
            val metadataSourceTokens = sourceTokens.takeUnless { hasEpisodeHierarchy }.orEmpty()
            val hasMetadata = factsLine.isNotEmpty() || !ratingChip.isNullOrBlank() || !advisoryAgeChip.isNullOrBlank() || metadataSourceTokens.isNotEmpty()
            if (compactSeries || hasMetadata) {
                Box(
                    modifier = Modifier.height(SERIES_METADATA_SLOT_HEIGHT * tvTextGrowth()).clipToBounds(),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (hasMetadata) {
                        MetadataRow(
                            tokens = factsLine,
                            sourceTokens = metadataSourceTokens,
                            ratingChip = ratingChip,
                            advisoryAgeChip = advisoryAgeChip,
                            compactRating = true,
                        )
                    }
                }
            }

            // The synopsis opens its full text without resizing the hero.
            if (compactSeries) {
                // Reserve three lines even when the focused episode has no
                // synopsis; episode tabs below take the third.
                Box(
                    modifier = Modifier
                        .height((if (episodeTabs != null) SERIES_EPISODE_SYNOPSIS_TABS_HEIGHT else SERIES_EPISODE_SYNOPSIS_HEIGHT) * tvTextGrowth())
                        .clipToBounds(),
                ) {
                    overview?.takeIf { it.isNotBlank() }?.let { line ->
                        TvExpandableSynopsis(
                            overview = line,
                            tagline = tagline.takeUnless { isCombinedSeriesEpisode },
                            collapsedMaxLines = if (episodeTabs != null) 2 else 3,
                            dialogTitle = title,
                            // The title is isolated whenever any of it reads right to left,
                            // so the overview, not the title, sets the paragraph direction.
                            // Left-to-right text keeps its bytes (D28).
                            previewText = if (isCombinedSeriesEpisode) {
                                "${bidiIsolated(title, line.hasRightToLeftScript())} · $line"
                            } else {
                                line
                            },
                        )
                    } ?: run {
                        // A tab whose episode has no description still names it,
                        // as does a gap episode's hero.
                        if ((episodeTabs != null || namesEpisodeWithoutSynopsis) && isCombinedSeriesEpisode && title.isNotBlank()) {
                            Text(
                                text = title,
                                style = TvSynopsisPreviewStyle.fromLayoutStart(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            } else {
                overview?.takeIf { it.isNotBlank() }?.let { line ->
                    TvExpandableSynopsis(
                        overview = line,
                        tagline = tagline,
                        collapsedMaxLines = collapsedSynopsisLines,
                        dialogTitle = title,
                    )
                }
                episodeTabs?.invoke()
            }
            if (machineTranslated && !overview.isNullOrBlank()) TvMachineTranslatedLabel()
            translation?.invoke()
        }
        // Outside the clipped slot above, so a focused tab's ring is not cut.
        if (compactSeries && episodeTabs != null) {
            Box(Modifier.height(SERIES_EPISODE_TABS_HEIGHT * tvTextGrowth()), contentAlignment = Alignment.CenterStart) { episodeTabs() }
        }
        // Bottom-lock the credit and playback readout independently of synopsis length.
        Column(verticalArrangement = Arrangement.spacedBy(if (compactSeries) 4.dp else verticalSpacing)) {
            if (compactSeries) {
                // Keep this slot mounted even while episode data changes so the
                // playback readout and action row remain completely locked.
                Box(
                    modifier = Modifier
                        // The link is a focus stop, so it takes a tab's height.
                        .height((if (partOfLink != null) SERIES_PART_OF_SLOT_HEIGHT else SERIES_CREDIT_SLOT_HEIGHT) * tvTextGrowth())
                        .then(if (partOfLink != null) Modifier else Modifier.clipToBounds()),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (partOfLink != null) {
                        partOfLink()
                    } else {
                        directorText?.takeIf { it.isNotBlank() }?.let { line ->
                            HeroCreditLine(line)
                        }
                    }
                }
            } else {
                partOfLink?.invoke()
                directorText?.takeIf { it.isNotBlank() }?.let { line ->
                    HeroCreditLine(line)
                }
            }
            playbackSummary?.invoke()
        }
    }
}

@Composable
private fun HeroCreditLine(line: String) {
    Text(
        text = line,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 14.sp,
        color = Color.White.copy(alpha = 0.62f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun TitleBlock(
    title: String,
    seriesTitle: String?,
    logoUrl: String?,
) {
    val seriesContext = seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
    if (seriesContext != null) {
        EpisodeHierarchyTitle(
            seriesTitle = seriesContext,
            episodeTitle = title,
            logoUrl = logoUrl,
        )
    } else {
        DetailTitleLogo(
            logoUrl = logoUrl,
            title = title,
            logoHeight = 80.dp,
            logoModifier = Modifier.widthIn(max = 325.dp),
            alignment = Alignment.BottomStart,
        ) {
            HeroTextTitle(title = title)
        }
    }
}

@Composable
private fun HeroTextTitle(title: String) {
    val parts = remember(title) { splitDisplayTitle(title) }
    Column(
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = parts.first.uppercase(),
            style = heroDisplayHero.fromLayoutStart(),
            color = Color.White,
            maxLines = 2,
        )
        parts.second?.let { sub ->
            Text(
                text = sub.uppercase(),
                style = heroDisplayHero.fromLayoutStart().copy(
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 20.sp,
                    lineHeight = 22.sp,
                    // tvOS `.tracking(1.5)` → 0.75sp at half scale.
                    letterSpacing = 0.75.sp,
                ),
                color = Color.White.copy(alpha = 0.95f),
                maxLines = 2,
            )
        }
    }
}

@Composable
private fun EpisodeHierarchyTitle(
    seriesTitle: String,
    episodeTitle: String,
    logoUrl: String?,
) {
    Column(
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        DetailTitleLogo(
            logoUrl = logoUrl,
            title = seriesTitle,
            logoHeight = 64.dp,
            logoModifier = Modifier.widthIn(max = 325.dp),
            alignment = Alignment.BottomStart,
        ) {
            Text(
                text = seriesTitle.uppercase(),
                style = heroDisplayHero.fromLayoutStart(),
                color = Color.White,
                maxLines = 2,
            )
        }
        Text(
            text = episodeTitle,
            style = heroDisplayHero.fromLayoutStart().copy(
                fontWeight = FontWeight.ExtraBold,
                // The episode hierarchy shares the compact Series hero with
                // its persistent actions. A slightly smaller two-line title
                // keeps long episode names readable without colliding with
                // Play or the selector below.
                fontSize = 20.sp,
                lineHeight = 22.sp,
            ),
            color = Color.White.copy(alpha = 0.94f),
            maxLines = 2,
        )
    }
}

@Composable
private fun SourceRow(tokens: List<String>) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        tokens.forEachIndexed { index, token ->
            if (index > 0) {
                Text(
                    text = "·",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = Color.White.copy(alpha = 0.7f),
                )
            }
            Text(
                text = token,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                color = Color.White.copy(alpha = 0.92f),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MetadataRow(
    tokens: List<TvHeroFactToken>,
    sourceTokens: List<String>,
    ratingChip: String?,
    advisoryAgeChip: String? = null,
    compactRating: Boolean = false,
) {
    // Like tvOS: the source tokens (type, genres) give way first, then
    // ratings from the end of the list, so the other facts and any playback
    // formats stay visible.
    val validRating = ratingChip?.takeIf { it.isNotBlank() }
    val validAdvisory = advisoryAgeChip?.takeIf { it.isNotBlank() }
    TvFactsRow(
        tokens = tokens + sourceTokens.map { TvHeroFactToken.TextToken(it, givesWayFirst = true) },
        style = LocalTextStyle.current.merge(
            TextStyle(
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                lineHeight = 16.sp,
                color = Color.White.copy(alpha = 0.88f),
            ),
        ),
        dividerColor = Color.White.copy(alpha = 0.45f),
        ratingsDropFirst = true,
        leading = if (validRating != null || validAdvisory != null) {
            {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (validRating != null) RatingChip(text = validRating, compact = compactRating)
                    if (validAdvisory != null) RatingChip(text = validAdvisory, compact = compactRating)
                }
            }
        } else {
            null
        },
    )
}

@Composable
private fun RatingChip(text: String, compact: Boolean) {
    Box(
        modifier = Modifier
            .border(
                width = 0.75.dp,
                color = Color.White.copy(alpha = 0.7f),
                shape = RoundedCornerShape(2.5.dp),
            )
            .padding(
                horizontal = if (compact) 6.dp else 8.dp,
                vertical = if (compact) 2.dp else 3.dp,
            ),
    ) {
        // Compact detail ratings use the tvOS 20pt badge mapped to Android's
        // half-scale canvas.
        Text(
            text = text,
            fontWeight = FontWeight.Black,
            fontSize = if (compact) 10.5.sp else 14.sp,
            lineHeight = if (compact) 12.sp else 16.sp,
            letterSpacing = if (compact) 0.35.sp else 0.5.sp,
            color = Color.White,
            maxLines = 1,
        )
    }
}

private fun splitDisplayTitle(raw: String): Pair<String, String?> {
    val separators = listOf(": ", " — ", " – ", " - ")
    for (sep in separators) {
        val idx = raw.indexOf(sep)
        if (idx > 0) {
            val head = raw.substring(0, idx).trim()
            val tail = raw.substring(idx + sep.length).trim()
            if (head.isNotEmpty() && tail.isNotEmpty()) return head to tail
        }
    }
    return raw to null
}

/** Approved tvOS detail geometry mapped onto Android TV's half-scale canvas. */
private const val HERO_HEIGHT_FRACTION = 690f / 1080f
private const val ARTWORK_WIDTH_FRACTION = 0.64f
private const val ARTWORK_HEIGHT_FRACTION = 0.70f
private val HERO_TOP_INSET = 58.dp
/** Room under the actions for the rating button's hint. */
private val HERO_HINT_GAP = 7.dp
private val HERO_HINT_LINE_HEIGHT = 15.dp
private val SERIES_LARGE_CARD_LIFT = 16.dp
private val HERO_CONTENT_MAX_WIDTH = 540.dp
private val HERO_CONTENT_SPACING = 9.dp
private val EDITORIAL_SPACING = 7.dp
private val SERIES_METADATA_SLOT_HEIGHT = 18.dp
private val SERIES_EPISODE_SYNOPSIS_HEIGHT = 56.dp
private val SERIES_EPISODE_SYNOPSIS_TABS_HEIGHT = 38.dp
private val SERIES_EPISODE_TABS_HEIGHT = 28.dp
private val SERIES_CREDIT_SLOT_HEIGHT = 14.dp
private val SERIES_PART_OF_SLOT_HEIGHT = 30.dp

/** The tallest set of text slots a Series hero shows: metadata, synopsis, "Part of" link and playback readout. */
private val SERIES_TEXT_SLOTS_HEIGHT =
    SERIES_METADATA_SLOT_HEIGHT + SERIES_EPISODE_SYNOPSIS_HEIGHT + SERIES_PART_OF_SLOT_HEIGHT + TV_PLAYBACK_SUMMARY_HEIGHT

/** How much taller a Series hero, and the text column in it, is at the viewer's font size. */
@Composable
internal fun seriesHeroTextGrowth(): Dp = SERIES_TEXT_SLOTS_HEIGHT * (tvTextGrowth() - 1f)

/**
 * Condensed family for the hero display title. tvOS renders the title in SF
 * Pro `.width(.compressed)` at `.black`; Inter has no width axis, so this
 * uses Inter Tight Black — the official narrow Inter companion — keeping the
 * hero on-brand with the app's Inter type system. (The most condensed system
 * alternative is `DeviceFontFamilyName("sans-serif-condensed")` / Roboto
 * Condensed, which is narrower but off-brand.)
 */
private val heroCondensedFamily = FontFamily(
    Font(R.font.inter_tight_black, weight = FontWeight.Bold),
    Font(R.font.inter_tight_black, weight = FontWeight.ExtraBold),
    Font(R.font.inter_tight_black, weight = FontWeight.Black),
)

/**
 * Hero display title — primary line. Mirrors tvOS `TVHeroTitle` /
 * `TVEpisodeHierarchyTitle` (92pt `.black` `.width(.compressed)`) on Android
 * TV's half-scale layout canvas, via the condensed device family above. Kept
 * local so the shared home `heroDisplay` token stays unchanged.
 */
private val heroDisplayHero = TextStyle(
    fontFamily = heroCondensedFamily,
    fontWeight = FontWeight.Black,
    // tvOS uses 92pt in its 1920x1080 POINT canvas; Android TV is a 960x540 DP
    // canvas (≈half) → 46sp, trimmed to 42sp per design review (2026-07-11).
    fontSize = 42.sp,
    lineHeight = 46.sp,
    letterSpacing = 0.sp,
    textDirection = TextDirection.Content,
    // Apple shadows the hero title (black@0.55, r16, y4) for legibility on
    // bright backdrops. Inherited by the subtitle/episode `.copy()` variants.
    shadow = Shadow(color = Color.Black.copy(alpha = 0.55f), offset = Offset(0f, 4f), blurRadius = 16f),
)
