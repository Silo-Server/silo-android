package org.siloserver.silo.common.episodegaps

import android.content.res.Resources
import kotlinx.coroutines.delay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.material.icons.outlined.UnfoldLess
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.ColorFilter.Companion.tint
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import org.koin.mp.KoinPlatform
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.model.catalog.EpisodeCardCaption
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeGap
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.GapImage
import org.siloserver.silo.model.catalog.MissingRun
import org.siloserver.silo.viewmodel.EpisodeGapsController
import org.siloserver.silo.viewmodel.GapRequestState

/*
 * Drawing shared by the phone and TV cards for episodes a season has no file
 * for: upcoming (faded, dashed, hatched, accent pill), missing (amber, "Aired"
 * pill, Request chip), a stack folding a long missing run, and the Fold card
 * at each end of an unfolded run. Sizes scale with `scale` (1 on phone).
 */

/** amber-500. */
val GapAmber = Color(0xFFF59E0B)

/** [GapAmber] darkened to read on a white fill (a selected or focused pill). */
val GapAmberOnLight = Color(0xFFB45309)

/**
 * The upcoming pill and tag colour: the app theme's primary, which each
 * app's theme provides (white until it does).
 */
val LocalGapAccent = staticCompositionLocalOf { Color.White }

private val GapSurface = Color(0xFF1E1E22)

/** Icons of a gap's main button on TV: request, sent or requested, and an upcoming air date. */
object GapIcons {
    val Request: ImageVector get() = Icons.Filled.Add
    val Requested: ImageVector get() = Icons.Outlined.Schedule
    val NotifyMe: ImageVector get() = Icons.Outlined.NotificationsNone
    val Notifying: ImageVector get() = Icons.Filled.NotificationsActive
    val AirDate: ImageVector get() = Icons.Outlined.CalendarMonth
}

/** The page's gap controller, read from the app's Koin graph. */
@Composable
fun rememberEpisodeGapsController(key: Any?, libraryId: Int?): EpisodeGapsController {
    val scope = rememberCoroutineScope()
    // A different library is a different presentation of the series.
    return remember(key, libraryId) {
        val koin = KoinPlatform.getKoin()
        EpisodeGapsController(koin.get(), koin.get(), koin.get(), scope, libraryId, today = ::gapToday)
    }
}

/** The viewer's local date, `YYYY-MM-DD`, that splits upcoming from missing. */
fun gapToday(): String = LocalDate.now().toString()

/**
 * [gapToday] that changes when the date does, so a page left open past
 * midnight moves the episodes that aired from upcoming to missing. Checked
 * each minute rather than timed to midnight: a sleeping device's delays stop.
 */
@Composable
fun rememberGapToday(): String = produceState(gapToday()) {
    while (true) {
        delay(60_000)
        value = gapToday()
    }
}.value

/** Days from today until [gap] airs; null when undated. */
fun daysUntilAirs(gap: EpisodeGap, today: LocalDate = LocalDate.now()): Long? =
    gap.episode.airDate?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        ?.let { ChronoUnit.DAYS.between(today, it) }

/** "Oct 18, 2026" in the viewer's locale; recomposes after an in-place language change. */
@Composable
fun gapAirDate(gap: EpisodeGap, locale: Locale = currentFormatLocale()): String = gapDateText(gap.episode.airDate, locale)

/** An episode gap's or unavailable season's date in the viewer's locale ("Jan 7, 2027"); the raw text when it isn't one. */
@Composable
fun gapDateText(date: String?, locale: Locale = currentFormatLocale()): String {
    val raw = date?.take(10).orEmpty()
    return runCatching { LocalDate.parse(raw).format(LocaleFormat.dateFormatter("yMMMd", "MMM d, yyyy", locale)) }
        .getOrDefault(raw)
}

/** "S04E03 · Original Parts". */
fun gapTitle(resources: Resources, gap: EpisodeGap): String = EpisodeCardCaption.title(gap.episode).text(resources)

/** "S60E101–E200". */
fun runCode(resources: Resources, run: MissingRun): String =
    EpisodeLabel.code(run.seasonNumber, run.first.episodeNumber, EpisodeCodeStyle.Tag, run.last.episodeNumber)
        .text(resources)

/** The pill text: "Airs – Jan 17, 2027", "Airs today" or "Aired Oct 18, 2026". */
@Composable
fun gapPillText(gap: EpisodeGap): String = when {
    gap.kind == EpisodeGapKind.Missing -> stringResource(R.string.detail_missing_aired, gapAirDate(gap))
    (daysUntilAirs(gap) ?: 1) <= 0 -> stringResource(R.string.detail_upcoming_airsToday)
    else -> stringResource(R.string.detail_upcoming_airs, gapAirDate(gap))
}

/** "Tomorrow", "In 39 days"; null today and for missing episodes. */
@Composable
fun gapRelativeText(gap: EpisodeGap): String? {
    if (gap.kind != EpisodeGapKind.Upcoming) return null
    val days = daysUntilAirs(gap) ?: return null
    return when {
        days == 1L -> stringResource(R.string.detail_upcoming_tomorrow)
        days >= 2L -> pluralStringResource(R.plurals.detail_upcoming_inDays, days.toInt(), days.toInt())
        else -> null
    }
}

@Composable
fun gapAccessibilityLabel(resources: Resources, gap: EpisodeGap): String = stringResourceWithNames(
    if (gap.kind == EpisodeGapKind.Upcoming) R.string.detail_upcoming_accessibilityLabel else R.string.detail_missing_accessibilityLabel,
    gapTitle(resources, gap),
    gapAirDate(gap),
)

@Composable
fun stackCountText(run: MissingRun): String =
    pluralStringResource(R.plurals.detail_missing_stackCount, run.gaps.size, run.gaps.size)

@Composable
fun stackAiredText(run: MissingRun): String =
    stringResource(R.string.detail_missing_stackAired, gapAirDate(run.first), gapAirDate(run.last))

/** Test tag of a gap card's centred pill. */
const val GAP_PILL_TAG = "episode-gap-pill"

private val grayscale = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

/**
 * A gap card's artwork box: faded grayscale art (hatched for upcoming), the
 * centred pill ([pillText] replaces the air-date pill) and the kind's outline.
 */
@Composable
fun EpisodeGapStill(
    gap: EpisodeGap,
    art: GapImage?,
    modifier: Modifier = Modifier,
    scale: Float = 1f,
    cornerRadius: Dp = 8.dp,
    pillText: String? = null,
    /** A line under the pill, such as a run's air dates. */
    pillSubtext: String? = null,
    outlined: Boolean = true,
    /**
     * Art to try in turn when [art] fails to load, ending at the plain card;
     * null keeps a failed [art]'s placeholder.
     */
    artFallbacks: List<GapImage>? = null,
    accessory: @Composable () -> Unit = {},
) {
    val shape = RoundedCornerShape(cornerRadius)
    val upcoming = gap.kind == EpisodeGapKind.Upcoming
    var failedArt by remember(art, artFallbacks) { mutableIntStateOf(0) }
    val shownArt = if (artFallbacks == null) art else (listOfNotNull(art) + artFallbacks).getOrNull(failedArt)
    Box(
        modifier = modifier
            .clip(shape)
            .background(GapSurface)
            .then(if (outlined) Modifier.gapOutline(gap.kind, cornerRadius, scale) else Modifier),
    ) {
        if (shownArt != null) {
            key(shownArt) {
                ThumbhashImage(
                    url = shownArt.url,
                    thumbhash = shownArt.thumbhash,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    colorFilter = grayscale,
                    onError = if (artFallbacks != null) ({ failedArt++ }) else null,
                    modifier = Modifier.fillMaxSize().alpha(if (upcoming) 0.25f else 0.4f),
                )
            }
        } else {
            GapIcon(
                Icons.Outlined.CalendarMonth,
                color = Color.White.copy(alpha = 0.18f),
                size = 30.dp * scale,
                modifier = Modifier.align(Alignment.Center).padding(bottom = 48.dp * scale),
            )
        }
        if (upcoming) GapHatch(scale)
        GapPillLayout(accessory = accessory, modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    // A long date or translation ellipsizes clear of the outline.
                    .padding(horizontal = 8.dp * scale),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp * scale),
            ) {
                GapPill(
                    text = pillText ?: gapPillText(gap),
                    icon = if (upcoming) Icons.Outlined.CalendarMonth else Icons.Outlined.ErrorOutline,
                    color = if (upcoming) LocalGapAccent.current else GapAmber,
                    scale = scale,
                    // Callers label the still with everything the pill says.
                    modifier = Modifier.testTag(GAP_PILL_TAG).clearAndSetSemantics {},
                )
                pillSubtext?.let {
                    BasicText(
                        text = it,
                        style = TextStyle(color = Color.White.copy(alpha = 0.75f), fontSize = 10.5.sp * scale, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
        }
    }
}

/**
 * Centres [pill] and puts [accessory] (the Request chip) in the bottom end
 * corner. On a narrow card, where the chip would reach under the centred
 * pill, the pill moves up into the space above the chip.
 */
@Composable
private fun GapPillLayout(
    accessory: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    pill: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { pill() }
            Box { accessory() }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val pillPlaceable = measurables[0].measure(loose)
        val chip = measurables[1].measure(loose)
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val pillX = (width - pillPlaceable.width) / 2
        val chipX = width - chip.width
        val chipY = height - chip.height
        val centredY = (height - pillPlaceable.height) / 2
        val reachesUnderChip = chip.width > 0 && chip.height > 0 &&
            pillX + pillPlaceable.width > chipX && centredY + pillPlaceable.height > chipY
        val pillY = if (reachesUnderChip) ((chipY - pillPlaceable.height) / 2).coerceAtLeast(0) else centredY
        layout(width, height) {
            // Relative, so the chip keeps to the end corner in right-to-left layouts.
            pillPlaceable.placeRelative(pillX, pillY)
            chip.placeRelative(chipX, chipY)
        }
    }
}

/** Dashed (upcoming) or solid amber (missing) outline drawn inside the bounds. */
fun Modifier.gapOutline(kind: EpisodeGapKind, cornerRadius: Dp, scale: Float = 1f): Modifier =
    drawWithContent {
        drawContent()
        val width = 1.5.dp.toPx() * scale
        val inset = width / 2
        val radius = cornerRadius.toPx() - inset
        drawRoundRect(
            color = if (kind == EpisodeGapKind.Upcoming) Color.White.copy(alpha = 0.35f) else GapAmber.copy(alpha = 0.6f),
            topLeft = Offset(inset, inset),
            size = androidx.compose.ui.geometry.Size(size.width - width, size.height - width),
            cornerRadius = CornerRadius(radius, radius),
            style = Stroke(
                width = width,
                pathEffect = if (kind == EpisodeGapKind.Upcoming) {
                    PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx() * scale, 4.dp.toPx() * scale))
                } else {
                    null
                },
            ),
        )
    }

/** Faint diagonal stripes over an upcoming card's art. */
@Composable
private fun GapHatch(scale: Float) {
    Canvas(Modifier.fillMaxSize()) {
        val spacing = 9.dp.toPx() * scale
        val stroke = 1.dp.toPx() * scale
        var x = -size.height
        while (x < size.width) {
            drawLine(
                color = Color.White.copy(alpha = 0.07f),
                start = Offset(x, size.height),
                end = Offset(x + size.height, 0f),
                strokeWidth = stroke,
            )
            x += spacing
        }
    }
}

/** What pressing a chip in [state] does, for screen readers; null when it does nothing. */
@Composable
fun gapChipHint(state: GapRequestState, seasonNumber: Int): String? = when (state) {
    GapRequestState.Requestable -> stringResource(R.string.detail_missing_requestHint, seasonNumber)
    GapRequestState.NotifyMe -> stringResource(R.string.detail_missing_notifyHint, seasonNumber)
    GapRequestState.Notifying -> stringResource(R.string.detail_missing_stopNotifyHint, seasonNumber)
    else -> null
}

/** Notify me / Notifying read as a switch, off or on; other chips have no toggle state. */
fun GapRequestState.followToggleState(): ToggleableState? = when (this) {
    GapRequestState.NotifyMe -> ToggleableState.Off
    GapRequestState.Notifying -> ToggleableState.On
    else -> null
}

/** A small turning arc, for a chip whose action is in flight. */
@Composable
fun GapSpinner(color: Color, size: Dp, modifier: Modifier = Modifier) {
    val turn by rememberInfiniteTransition(label = "gapSpinner").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing)),
        label = "gapSpinnerTurn",
    )
    Canvas(modifier.size(size).padding(1.dp)) {
        drawArc(color, startAngle = turn, sweepAngle = 270f, useCenter = false, style = Stroke(width = this.size.minDimension / 7f))
    }
}

@Composable
private fun GapIcon(icon: ImageVector, color: Color, size: Dp, modifier: Modifier = Modifier) {
    Image(imageVector = icon, contentDescription = null, colorFilter = tint(color), modifier = modifier.size(size))
}

@Composable
fun GapPill(text: String, icon: ImageVector, color: Color, scale: Float, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(color)
            .padding(horizontal = 10.dp * scale, vertical = 4.dp * scale),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp * scale),
    ) {
        GapIcon(icon, Color.Black, 13.dp * scale)
        BasicText(
            text = text,
            style = TextStyle(color = Color.Black, fontSize = 12.sp * scale, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

/** "UPCOMING" / "MISSING" outlined tag. */
@Composable
fun EpisodeGapTag(kind: EpisodeGapKind, scale: Float = 1f) {
    val color = if (kind == EpisodeGapKind.Upcoming) LocalGapAccent.current else GapAmber
    val text = stringResource(if (kind == EpisodeGapKind.Upcoming) R.string.detail_upcoming_tag else R.string.detail_missing_tag)
    BasicText(
        text = text.displayUppercase(),
        style = TextStyle(color = color, fontSize = 9.5.sp * scale, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.6.sp * scale),
        maxLines = 1,
        modifier = Modifier
            .border(1.dp * scale, color, RoundedCornerShape(4.dp * scale))
            .padding(horizontal = 5.dp * scale, vertical = 1.dp * scale),
    )
}

/**
 * The Request chip in a missing card's corner: Request / Requesting… /
 * Requested, or Notify me / Notifying for someone else's request; nothing
 * when the season can't be requested. [label] replaces the Request, Notify
 * me or Notifying text (TV's "Hold to request Season N"). While a follow is
 * [followPending] the follow chips spin instead of showing their bell.
 * [refreshStatus] lets a phone show Refresh after a failed status read.
 */
@Composable
fun GapRequestChip(
    state: GapRequestState,
    modifier: Modifier = Modifier,
    scale: Float = 1f,
    label: String? = null,
    followPending: Boolean = false,
    refreshStatus: Boolean = false,
) {
    val (icon, text) = when (state) {
        GapRequestState.None -> return
        GapRequestState.Requestable -> Icons.Filled.Add to (label ?: stringResource(R.string.detail_missing_request))
        GapRequestState.Pending -> if (refreshStatus) {
            Icons.Filled.Refresh to stringResource(R.string.states_refresh)
        } else {
            Icons.Outlined.Schedule to stringResource(R.string.detail_missing_requesting)
        }
        GapRequestState.Requested -> Icons.Outlined.Schedule to stringResource(R.string.detail_missing_requested)
        GapRequestState.NotifyMe -> GapIcons.NotifyMe to (label ?: stringResource(R.string.detail_missing_notifyMe))
        GapRequestState.Notifying -> GapIcons.Notifying to (label ?: stringResource(R.string.detail_missing_notifying))
    }
    val following = state == GapRequestState.NotifyMe || state == GapRequestState.Notifying
    val spinning = following && followPending
    Row(
        modifier = modifier
            .padding(8.dp * scale)
            .clip(RoundedCornerShape(50))
            .background(Color.Black.copy(alpha = 0.78f))
            .padding(horizontal = 10.dp * scale, vertical = 5.dp * scale),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp * scale),
    ) {
        val color = when {
            spinning -> Color.White.copy(alpha = 0.7f)
            state == GapRequestState.Requestable || following || refreshStatus -> Color.White
            else -> Color.White.copy(alpha = 0.7f)
        }
        if (spinning) GapSpinner(color, 13.dp * scale) else GapIcon(icon, color, 13.dp * scale)
        BasicText(
            text = text,
            style = TextStyle(color = color, fontSize = 12.sp * scale, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

/** Below this design width (a TV card's is 250) the stack's air dates are left to its caption and hero. */
private val MinStackAiredWidth = 200.dp

/**
 * A folded run's front card: the first missing episode's card at the
 * episode cards' full size, with the run's count on its pill and a softer
 * amber outline than a single missing card. [outlined] is off while a TV
 * focus look takes the outline's place. [EpisodeGapStackEdges] draws the
 * pile under it.
 */
@Composable
fun EpisodeGapStackStill(
    run: MissingRun,
    art: GapImage?,
    modifier: Modifier = Modifier,
    scale: Float = 1f,
    cornerRadius: Dp = 8.dp,
    outlined: Boolean = true,
    accessory: @Composable () -> Unit = {},
) {
    BoxWithConstraints(modifier) {
        EpisodeGapStill(
            gap = run.first,
            art = art,
            scale = scale,
            cornerRadius = cornerRadius,
            pillText = stackCountText(run),
            // The run's air dates, when the card is wide enough to read them.
            pillSubtext = stackAiredText(run).takeIf { maxWidth / scale >= MinStackAiredWidth },
            outlined = false,
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (outlined) {
                        Modifier.border(1.5.dp * scale, GapAmber.copy(alpha = 0.6f), RoundedCornerShape(cornerRadius))
                    } else {
                        Modifier
                    },
                ),
            accessory = accessory,
        )
    }
}

/**
 * The two edges peeking out under a folded run's front card, like a pile of
 * notifications: 92% then 84% of the card's width, each [edgeHeight] tall.
 * Each is the bottom of a card with the front card's [cornerRadius] tucked
 * behind the one above, so its corners curve like the card's. Callers take
 * their height out of the gap above the caption, so the row keeps its height.
 */
@Composable
fun EpisodeGapStackEdges(
    edgeHeight: Dp,
    modifier: Modifier = Modifier,
    scale: Float = 1f,
    cornerRadius: Dp = 8.dp,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        GapStackEdge(0.92f, fillAlpha = 0.9f, borderAlpha = 0.45f, edgeHeight, cornerRadius * scale, scale)
        GapStackEdge(0.84f, fillAlpha = 0.7f, borderAlpha = 0.25f, edgeHeight, cornerRadius * scale, scale)
    }
}

@Composable
private fun GapStackEdge(
    widthFraction: Float,
    fillAlpha: Float,
    borderAlpha: Float,
    edgeHeight: Dp,
    cornerRadius: Dp,
    scale: Float,
) {
    Canvas(Modifier.fillMaxWidth(widthFraction).height(edgeHeight).clipToBounds()) {
        val stroke = 1.5.dp.toPx() * scale
        val r = minOf(cornerRadius.toPx(), size.width / 2)
        // A whole rounded card whose top sits out of bounds above the strip:
        // only its bottom shows, with no top line.
        val top = -2 * r
        drawRoundRect(
            GapSurface.copy(alpha = fillAlpha),
            topLeft = Offset(0f, top),
            size = Size(size.width, size.height - top),
            cornerRadius = CornerRadius(r),
        )
        drawRoundRect(
            GapAmber.copy(alpha = borderAlpha),
            topLeft = Offset(stroke / 2, top),
            size = Size(size.width - stroke, size.height - top - stroke / 2),
            cornerRadius = CornerRadius(r),
            style = Stroke(width = stroke),
        )
    }
}

/** The card at either end of an unfolded run: a fold icon, "Fold" and the run's size. */
@Composable
fun EpisodeGapFoldStill(
    run: MissingRun,
    modifier: Modifier = Modifier,
    scale: Float = 1f,
    cornerRadius: Dp = 8.dp,
    focused: Boolean = false,
) {
    val shape = RoundedCornerShape(cornerRadius)
    val content = if (focused) Color.Black else GapAmber
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (focused) GapAmber else GapAmber.copy(alpha = 0.08f))
            .drawWithContent {
                drawContent()
                val width = 1.5.dp.toPx() * scale
                drawRoundRect(
                    color = GapAmber.copy(alpha = 0.7f),
                    topLeft = Offset(width / 2, width / 2),
                    size = androidx.compose.ui.geometry.Size(size.width - width, size.height - width),
                    cornerRadius = CornerRadius(cornerRadius.toPx()),
                    style = Stroke(width, pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx() * scale, 4.dp.toPx() * scale))),
                )
            }
            .padding(horizontal = 6.dp * scale),
        verticalArrangement = Arrangement.spacedBy(5.dp * scale, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        GapIcon(Icons.Outlined.UnfoldLess, content, 22.dp * scale)
        BasicText(
            text = stringResource(R.string.detail_missing_fold),
            style = TextStyle(color = content, fontSize = 13.sp * scale, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
            maxLines = 1,
        )
        BasicText(
            text = stackCountText(run),
            style = TextStyle(
                color = if (focused) Color.Black.copy(alpha = 0.75f) else Color.White.copy(alpha = 0.6f),
                fontSize = 11.sp * scale,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
