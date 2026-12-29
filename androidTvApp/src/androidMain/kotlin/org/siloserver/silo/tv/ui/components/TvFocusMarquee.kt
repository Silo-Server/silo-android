package org.siloserver.silo.tv.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.LocalTextStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.settings.titleLogoUrl
import org.siloserver.silo.common.ui.LocalDescribedAsWhole
import org.siloserver.silo.common.ui.PlainImage
import org.siloserver.silo.common.ui.components.MachineTranslatedLabel
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.plainLayer
import org.siloserver.silo.model.catalog.hasMachineTranslatedOverview
import org.siloserver.silo.tv.ui.focus.quietSemantics
import org.siloserver.silo.tv.ui.theme.SiloOnSurface
import org.siloserver.silo.tv.ui.theme.SiloSecondaryText
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs

/**
 * Passive Skyline billboard, anchored bottom-left, that previews whichever row
 * card currently holds focus. Faithful Android port of tvOS `TVFocusMarquee` /
 * `TVMarqueeBlock` (§5.4): logo-or-title, a badge + meta line, a 3-line
 * synopsis, and a quieter detail line. It is never focusable or hit-testable —
 * the rows below own all focus. Content crossfades (~240 ms) when the focused
 * item changes; the parent debounces the focus-rest by ~150 ms before swapping.
 *
 * Metrics are scaled ~0.5x from the tvOS 1920×1080 tokens to the Android TV
 * ~960dp layout, matching the rest of the Skyline chrome (see [TvSkyline]).
 */
@Composable
fun TvFocusMarquee(
    /** Read outside composition, so a new item doesn't compose this again. */
    copy: () -> TvMarqueeCopy?,
    modifier: Modifier = Modifier,
    startPadding: androidx.compose.ui.unit.Dp = 44.dp,
    topPadding: androidx.compose.ui.unit.Dp = 0.dp,
    bottomPadding: androidx.compose.ui.unit.Dp = 0.dp,
    /** An extra line under the block for pages that preview more than catalog
     *  items (the Requests page's status and stage track). */
    footer: (@Composable (TvMarqueeContent) -> Unit)? = null,
    /** What [copy] is about to become, to have it ready by then. */
    upNext: () -> TvMarqueeCopy? = { null },
) {
    val latestCopy by rememberUpdatedState(copy)
    val latestUpNext by rememberUpdatedState(upNext)
    val spoilerPrefs = LocalEpisodeSpoilerPrefs.current
    // tvOS first-frame parity: the FIRST content snaps in with no
    // animation — a cold entry paints the finished marquee block instead
    // of fading it up. Focus-driven swaps keep the crossfade.
    val hasDisplayedContent = rememberHasDisplayed { latestCopy() != null }
    TvPreparedCrossfade(
        target = { latestCopy()?.content },
        next = { latestUpNext()?.content },
        millis = { if (hasDisplayedContent()) TvMarqueeCrossfadeMs else 0 },
        fading = { CompositingStrategy.Offscreen },
        // Blocks of different heights share their last line, not their first.
        contentAlignment = Alignment.BottomStart,
        modifier = modifier
            .fillMaxSize()
            // topPadding reserves the top-menu-bar zone: the block is
            // bottom-anchored, so any growth (typography floors) pushes it
            // upward — without this clamp it renders beneath the bar.
            .padding(start = startPadding, top = topPadding, bottom = bottomPadding)
            .clipToBounds(),
    ) { value ->
        // A block on its way out keeps the copy it had, so it fades as it was
        // and isn't composed again.
        val shown by remember {
            var last = Snapshot.withoutReadObservation { latestUpNext() }?.takeIf { it.content.id == value.id } ?: TvMarqueeCopy(value)
            derivedStateOf { latestCopy()?.takeIf { it.content.id == value.id }?.also { last = it } ?: last }
        }
        // A synopsis protection now hides doesn't fade out: it goes at once.
        val content = shown.content.underPrefs(spoilerPrefs)
        TvMarqueeBlock(
            // The same instance where nothing differs, or the block would be
            // composed again as it comes.
            content = if (content == value) value else content,
            detailLine = tvMarqueeDetailLine(shown.airDate, shown.detailLine),
            translation = shown.translation?.takeIf { it.contentId == value.contentId },
            footer = footer,
        )
    }
}

/** What the marquee says about an item. All but [content] may arrive later and updates the block in place. */
data class TvMarqueeCopy(
    val content: TvMarqueeContent,
    val detailLine: String? = content.detailLine,
    /** Opens the detail line as "Aired …". */
    val airDate: String? = content.airDate,
    /** The rested item's description translation. */
    val translation: TvMarqueeTranslation? = null,
)

/** Whether [displays] has held for a frame, from then on. */
@Composable
internal fun rememberHasDisplayed(displays: () -> Boolean): () -> Boolean {
    val latest by rememberUpdatedState(displays)
    val displayed = remember { mutableStateOf(false) }
    LaunchedEffect(displayed) {
        snapshotFlow { latest() }.first { it }
        withFrameNanos {}
        displayed.value = true
    }
    return remember { { displayed.value } }
}

@Composable
private fun TvMarqueeBlock(
    content: TvMarqueeContent,
    detailLine: String?,
    translation: TvMarqueeTranslation? = null,
    footer: (@Composable (TvMarqueeContent) -> Unit)? = null,
) {
    // tvOS parity (TVFocusMarquee): when the text-fallback title wraps to two
    // lines the synopsis drops to one, keeping the bottom-anchored block's
    // height bounded so it never climbs into the top-menu-bar zone.
    var titleLineCount by remember(content.id) { mutableStateOf(1) }
    // "Show title art" off: the marquee always names the title in text.
    val logoUrl = titleLogoUrl(content.logoUrl)
    // A logo already in memory is part of the block from its first frame.
    val readyLogo = rememberLoadedImage(logoUrl, MarqueeLogoMaxWidth, MarqueeLogoMaxHeight, fills = false)
    var logoLoaded by remember(logoUrl) { mutableStateOf(readyLogo != null) }
    // The text fallback waits while the logo gets a short grace period, so a
    // cached or fast logo never flashes the text title first. A failed or slow
    // logo still falls back to the text.
    var showTitleFallback by remember(logoUrl) { mutableStateOf(false) }
    LaunchedEffect(logoUrl) {
        delay(MarqueeLogoGraceMs)
        // A logo that decoded inside the grace period fades in alone.
        if (!logoLoaded) showTitleFallback = true
    }
    // Read the fade only through drawAlpha (draw phase): reading it during
    // composition recomposed the whole block on every frame of the fade.
    val logoAlpha = animateFloatAsState(
        targetValue = if (logoLoaded) 1f else 0f,
        animationSpec = tween(TvMarqueeCrossfadeMs, easing = TvMarqueeEasing),
        label = "marqueeLogoAlpha",
    )
    val logoFadeDone by remember(logoAlpha) { derivedStateOf { logoAlpha.value >= 1f } }
    val hidesSynopsis = content.isEpisode && LocalEpisodeSpoilerPrefs.current.hidesOverview(
        org.siloserver.silo.model.settings.EpisodeSpoilers.isUnwatched(content.source),
    )
    val synopsisText = (translation?.synopsis ?: content.synopsis)
        ?.takeIf { it.isNotBlank() && !hidesSynopsis }
    val translating = translation?.translating == true
    val machineTranslated = !translating && synopsisText != null &&
        (translation?.machineTranslated ?: hasMachineTranslatedOverview(content.source.machineTranslatedFields))
    // The whole block is one element to accessibility services, for the reason
    // given in [cardDescription]. It keeps its elements where one of them can't be
    // put into words here: a page's own footer, or a fact without plain text.
    val facts = content.metaParts.map { it.spokenText() }
    val translatedLabel = stringResource(CommonR.string.detail_translation_translated).takeIf { machineTranslated }
    val describesItself = footer == null && null !in facts
    val description = if (!describesItself) {
        Modifier
    } else {
        Modifier.quietSemantics(clearsDescendants = true) {
            contentDescription =
                (listOf(content.title) + content.badges + facts + translatedLabel + synopsisText + detailLine + content.specLine)
                    .filterNot { it.isNullOrBlank() }
                    .joinToString(", ")
        }
    }
    // 6dp rows and an 84dp logo slot: the marquee viewport (screen minus the
    // top-bar zone minus the row band) fits five text rows only if the block
    // stays under ~206dp, and the format spec line is the fifth row.
    CompositionLocalProvider(LocalDescribedAsWhole provides describesItself) {
        Column(
            modifier = Modifier.widthIn(max = MarqueeContentWidth).then(description),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // The text title only appears after the grace period or on error, so a
            // bad/slow URL never leaves a blank title slot.
            if (!logoUrl.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .height(MarqueeLogoMaxHeight)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (showTitleFallback && !(logoLoaded && logoFadeDone)) {
                        TvText(
                            text = content.title,
                            style = marqueeTitleStyle(LocalTextStyle.current),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.drawAlpha { 1f - logoAlpha.value },
                        )
                    }
                    // Both sides fixed: a logo from a small file is only
                    // enlarged to fill a box that is.
                    val logoBox = Modifier
                        .fillMaxHeight()
                        .width(MarqueeLogoMaxWidth)
                    if (readyLogo != null) {
                        PlainImage(
                            painter = readyLogo,
                            modifier = logoBox
                                .then(if (describesItself) Modifier else Modifier.semantics { contentDescription = content.title }),
                            alignment = Alignment.CenterStart,
                        )
                    } else {
                        ThumbhashImage(
                            url = logoUrl,
                            thumbhash = null,
                            contentDescription = content.title,
                            contentScale = ContentScale.Fit,
                            // Flush with the editorial text below it; the default
                            // centre alignment floated wide logos toward the middle
                            // of the block, away from the meta/synopsis left edge.
                            alignment = Alignment.CenterStart,
                            transparent = true,
                            crossfadeMillis = 0,
                            onSuccess = { logoLoaded = true },
                            onError = { showTitleFallback = true },
                            modifier = logoBox.drawAlpha { logoAlpha.value },
                        )
                    }
                }
            } else {
                TvText(
                    text = content.title,
                    style = marqueeTitleStyle(LocalTextStyle.current),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { titleLineCount = it.lineCount },
                )
            }

            // Badge + meta line.
            if (content.badges.isNotEmpty() || content.metaParts.isNotEmpty() || machineTranslated) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    content.badges.forEach { badge -> MarqueeBadge(badge) }
                    if (content.metaParts.isNotEmpty()) {
                        TvFactsRow(
                            tokens = content.metaParts,
                            style = LocalTextStyle.current.merge(
                                TextStyle(
                                    color = SiloSecondaryText,
                                    fontSize = MarqueeMetaSize,
                                    fontWeight = FontWeight.Medium,
                                ),
                            ),
                            spacing = MarqueeMetaGap,
                            // Leaves room for the icon after it.
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    // The block has no spare row, so the machine-translation
                    // marker is the compact icon at the end of the meta line.
                    if (machineTranslated) {
                        MachineTranslatedLabel(
                            color = SiloSecondaryText,
                            compact = true,
                            iconSize = 14.dp,
                        )
                    }
                }
            }

            // Two synopsis lines (one when a text title wraps): the raised
            // typography floors made the old three-line block tall enough to
            // climb under the top menu bar, and the bar zone wins.
            synopsisText?.let { synopsis ->
                // A running translation pulses the original text until the
                // translated description replaces it.
                val pulse: State<Float>? = if (translating) {
                    rememberInfiniteTransition(label = "marqueeTranslating").animateFloat(
                        initialValue = 0.35f,
                        targetValue = 0.7f,
                        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
                        label = "marqueeTranslatingAlpha",
                    )
                } else {
                    null
                }
                TvText(
                    // Without a description of the whole block, this is all TalkBack has to read.
                    text = if (describesItself) synopsis.take(MarqueeSynopsisChars) else synopsis,
                    style = marqueeSynopsisStyle(LocalTextStyle.current),
                    maxLines = if (titleLineCount > 1) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .widthIn(max = MarqueeSynopsisMaxWidth)
                        .drawAlpha { pulse?.value ?: 1f },
                )
            }

            // Reserve the detail row before the async item-detail response lands.
            // The real line fades over this fixed slot, so the bottom-anchored
            // title/meta/synopsis never jump upward on a cold first focus.
            // The lift sits on the slot, not the Text: the crossfade draws each line
            // in a layer clipped to its bounds, which would cut the top
            // off a Text shifted above them for the whole fade.
            Box(
                modifier = Modifier
                    .offset(y = (-4).dp)
                    .height(MarqueeDetailLineHeight)
                    .widthIn(max = MarqueeSynopsisMaxWidth),
                contentAlignment = Alignment.TopStart,
            ) {
                TvCrossfade(
                    targetState = detailLine?.takeIf { it.isNotBlank() },
                    millis = TvMarqueeCrossfadeMs,
                    fading = { CompositingStrategy.Offscreen },
                ) { line ->
                    if (line != null) {
                        TvText(
                            text = line,
                            style = marqueeDetailStyle(LocalTextStyle.current),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = MarqueeSynopsisMaxWidth),
                        )
                    }
                }
            }

            // tvOS keeps resolution, dynamic range and audio as separate outlined
            // badges below the aired/cast line, rather than a dot-joined spec line.
            content.specLine
                ?.split(" · ")
                ?.filter { it.isNotBlank() }
                ?.takeIf { it.isNotEmpty() }
                ?.let { badges ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.offset(y = (-6).dp),
                    ) {
                        badges.forEach { badge -> MarqueeBadge(badge.uppercase()) }
                    }
                }

            footer?.invoke(content)
        }
    }
}

/**
 * [Modifier.alpha] that reads [alpha] in the draw phase, so an animated value
 * redraws the layer without recomposing its caller. Like [Modifier.alpha], it
 * clips only while translucent.
 */
private fun Modifier.drawAlpha(alpha: () -> Float): Modifier = plainLayer {
    val value = alpha()
    this.alpha = value
    clip = value != 1f
}

@Composable
private fun MarqueeBadge(label: String) {
    val shape = RoundedCornerShape(3.dp)
    Box(
        modifier = Modifier
            .background(Color.White.copy(alpha = 0.08f), shape)
            .border(
                width = 0.5.dp,
                color = Color.White.copy(alpha = 0.24f),
                shape = shape,
            )
            .padding(horizontal = 6.dp, vertical = 2.5.dp),
    ) {
        TvText(
            text = label,
            color = Color.White.copy(alpha = 0.92f),
            fontSize = MarqueeBadgeSize,
            lineHeight = MarqueeBadgeSize * 1.25f,
            letterSpacing = 0.55.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

// Skyline marquee metrics. Geometry stays ~0.5x of the tvOS 1920×1080 tokens;
// body text stays at the 10-ft legibility floor; the compact outlined badges
// intentionally follow the smaller tvOS metadata treatment.
private val MarqueeContentWidth = 440.dp
private val MarqueeSynopsisMaxWidth = 390.dp
private val MarqueeLogoMaxWidth = 440.dp
private val MarqueeLogoMaxHeight = 84.dp
private val MarqueeDetailLineHeight = 20.dp
private val MarqueeTitleSize = 44.sp
private val MarqueeMetaSize = 14.sp

/** About a space at [MarqueeMetaSize], so `·` spacing matches the joined text. */
private val MarqueeMetaGap = 4.dp
private val MarqueeDetailSize = 14.sp
private val MarqueeSynopsisSize = 16.sp
private val MarqueeBadgeSize = 10.5.sp

internal fun marqueeTitleStyle(base: TextStyle): TextStyle =
    base.merge(color = Color.White, fontWeight = FontWeight.Black, fontSize = MarqueeTitleSize, lineHeight = MarqueeTitleSize * 1.15f)

internal fun marqueeSynopsisStyle(base: TextStyle): TextStyle =
    base.merge(color = SiloSecondaryText, fontSize = MarqueeSynopsisSize, lineHeight = MarqueeSynopsisSize * 1.35f)

internal fun marqueeDetailStyle(base: TextStyle): TextStyle =
    base.merge(color = SiloOnSurface.copy(alpha = 0.7f), fontSize = MarqueeDetailSize, fontWeight = FontWeight.Medium)

/** More than the synopsis lines can show. Laying out text takes time for all of it, shown or not. */
internal const val MarqueeSynopsisChars = 300

/** How long the marquee waits on a logo before showing the text title. */
private const val MarqueeLogoGraceMs = 700L
