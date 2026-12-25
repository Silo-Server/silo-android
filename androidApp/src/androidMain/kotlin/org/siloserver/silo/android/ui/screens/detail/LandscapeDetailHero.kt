package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.ui.components.DetailTitleLogo
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.titleRatings

/**
 * Whether a movie or series page puts its pickers beside Play: at least
 * Android's expanded width and clearly wider than tall, Apple's ratio. A phone
 * on its side is too short and keeps its own layout.
 */
internal fun usesLandscapeDetail(width: Dp, height: Dp): Boolean =
    // A window exactly 1.2 times wider than tall can round to just under that.
    width >= 840.dp && height >= LandscapeMinHeight && width * 5 + 0.01.dp >= height * 6

/** Shorter than this is a phone on its side. */
internal val LandscapeMinHeight = 480.dp

/** The text over the artwork keeps to this width, which [LandscapeDetailBackdrop] darkens. */
internal val LandscapeTextWidth = 640.dp

/** Space above the title: the artwork stays open, and the row below the hero still starts on the first screen. */
internal fun landscapeHeroTop(pageHeight: Dp): Dp = (pageHeight * 0.2f).coerceAtLeast(88.dp)

/**
 * A movie's or series' hero on a landscape tablet, after Apple's landscape
 * canvas: artwork across the top of the page, with the title, facts, overview
 * and Play low on it, aligned with the rows below.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LandscapeDetailHero(
    detail: ItemDetail,
    pageWidth: Dp,
    pageHeight: Dp,
    displayTitle: String,
    sourceTokens: List<String>,
    factsLine: List<String>,
    overviewText: String?,
    creditText: String?,
    translation: (@Composable () -> Unit)?,
    belowTitle: (@Composable () -> Unit)?,
    /** Drawn edge to edge under the actions: a series' seasons and episodes. */
    belowActions: (@Composable () -> Unit)?,
    actions: @Composable () -> Unit,
) {
    Box(modifier = Modifier.fillMaxWidth()) {
        LandscapeDetailBackdrop(detail.backdropUrl, detail.backdropThumbhash, pageWidth, pageHeight)
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = landscapeHeroTop(pageHeight)),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = SafePadding),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DetailTitleLogo(
                    logoUrl = detail.logoUrl,
                    title = displayTitle,
                    logoHeight = 84.dp,
                    logoModifier = Modifier.widthIn(max = 400.dp).fillMaxWidth(),
                    alignment = Alignment.BottomStart,
                ) {
                    LandscapeTextTitle(displayTitle)
                }
                Column(
                    modifier = Modifier.widthIn(max = LandscapeTextWidth),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    belowTitle?.invoke()
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HeroSourceRow(detail, factsLine, sourceTokens)
                        DetailRatingsRow(ratings = detail.titleRatings(), titleRatingAlignment = Alignment.CenterStart)
                    }
                    if (!overviewText.isNullOrBlank()) OverviewBlock(text = overviewText)
                    DetailCreditBlock(text = creditText, expanded = true)
                    translation?.invoke()
                }
                actions()
            }
            belowActions?.invoke()
        }
    }
}

/**
 * The page-wide artwork behind [LandscapeDetailHero], taller than the hero so
 * it runs on behind the first row. It fades out as the hero scrolls away, since
 * it leaves the list with the hero.
 */
@Composable
internal fun BoxScope.LandscapeDetailBackdrop(url: String?, thumbhash: String?, pageWidth: Dp, pageHeight: Dp) {
    val artworkHeight = (pageWidth * 9f / 16f).coerceIn(pageHeight * 0.8f, pageHeight * 0.92f)
    val scroll = LocalDetailScrollState.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Box(
        modifier = Modifier
            .matchParentSize()
            .wrapContentHeight(Alignment.Top, unbounded = true)
            .height(artworkHeight)
            .graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
                alpha = 1f - (scroll?.parallaxDp ?: 0f) / ParallaxRangeDp
            }
            .drawWithContent {
                drawContent()
                // As dark at the end of a line as at its start, then clear on the open side.
                val textEnd = (SafePadding + LandscapeTextWidth).toPx() / size.width
                drawRect(
                    Brush.horizontalGradient(
                        0f to TextShade,
                        textEnd.coerceAtMost(1f) to TextShade,
                        (textEnd + 0.22f).coerceAtMost(1f) to Color.Transparent,
                        startX = if (isRtl) Float.POSITIVE_INFINITY else 0f,
                        endX = if (isRtl) 0f else Float.POSITIVE_INFINITY,
                    ),
                )
                drawRect(
                    Brush.verticalGradient(
                        0.00f to Color.Black.copy(alpha = 0.34f),
                        0.24f to Color.Transparent,
                        0.42f to Color.Black.copy(alpha = 0.10f),
                        0.66f to Color.Black.copy(alpha = 0.60f),
                    ),
                )
                drawRect(
                    brush = Brush.verticalGradient(
                        0.60f to Color.Black,
                        0.80f to Color.Black.copy(alpha = 0.60f),
                        1.00f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            },
    ) {
        ThumbhashImage(
            url = url,
            thumbhash = thumbhash,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            crossfadeMillis = DetailArtworkCrossfadeMs,
            modifier = Modifier.fillMaxSize(),
            holdPreviousImage = true,
        )
    }
}

/** Alone keeps the description at 4.5:1 over plain white artwork. */
private val TextShade = Color.Black.copy(alpha = 0.66f)

@Composable
private fun LandscapeTextTitle(displayTitle: String) {
    val (primary, subtitle) = splitHeroTitle(displayTitle)
    Column(
        modifier = Modifier.widthIn(max = LandscapeTextWidth),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = primary,
            fontSize = 36.sp,
            lineHeight = 41.sp,
            fontWeight = FontWeight.ExtraBold,
            color = DetailPrimaryText,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Text(
                text = subtitle.uppercase(),
                fontSize = 14.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.2.sp,
                color = DetailPrimaryText.copy(alpha = 0.8f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Play with the pickers beside it, or under it at large text sizes. It tells
 * the page's scroll state when Play has gone under the top bar, which then
 * shows its own.
 */
@Composable
internal fun LandscapePlayRow(play: @Composable () -> Unit, pickers: @Composable () -> Unit) {
    val scroll = LocalDetailScrollState.current
    val density = LocalDensity.current
    val barBottom = with(density) {
        (WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + DetailHeaderBarHeight).toPx()
    }
    val measuredPlay: @Composable () -> Unit = {
        Box(
            Modifier.widthIn(max = 280.dp).onGloballyPositioned {
                scroll?.isPlayScrolledPast = it.positionInRoot().y + it.size.height <= barBottom
            },
        ) { play() }
    }
    CompositionLocalProvider(LocalPlaybackSelectorPills provides true) {
        if (density.fontScale >= 1.5f) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                measuredPlay()
                pickers()
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                measuredPlay()
                pickers()
            }
        }
    }
}

/**
 * Lays the picker pills on one line. When they do not all fit, the longest
 * give up width first, so a row never wraps and moves the page below it while
 * another episode's tracks load.
 */
@Composable
internal fun SelectorPillRow(modifier: Modifier = Modifier, pills: @Composable () -> Unit) {
    Layout(content = pills, modifier = modifier) { measurables, constraints ->
        val gap = 8.dp.roundToPx()
        var room = constraints.maxWidth - gap * (measurables.size - 1).coerceAtLeast(0)
        // Shortest first: each pill takes at most an even share of what is left.
        val widths = measurables.map { it.maxIntrinsicWidth(constraints.maxHeight) }
        val caps = IntArray(measurables.size)
        widths.indices.sortedBy { widths[it] }.forEachIndexed { placed, index ->
            caps[index] = widths[index].coerceAtMost((room / (measurables.size - placed)).coerceAtLeast(0))
            room -= caps[index]
        }
        val placeables = measurables.mapIndexed { index, pill -> pill.measure(constraints.copy(minWidth = 0, maxWidth = caps[index])) }
        val width = placeables.sumOf { it.width } + gap * (placeables.size - 1).coerceAtLeast(0)
        layout(constraints.constrainWidth(width), placeables.maxOfOrNull { it.height } ?: 0) {
            var x = 0
            placeables.forEach { pill ->
                pill.placeRelative(x, 0)
                x += pill.width + gap
            }
        }
    }
}
