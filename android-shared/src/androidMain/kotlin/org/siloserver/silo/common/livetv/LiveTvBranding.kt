package org.siloserver.silo.common.livetv

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.network.HttpException
import kotlinx.coroutines.delay
import org.siloserver.silo.common.R
import org.siloserver.silo.livetv.TvChannelColor
import org.siloserver.silo.livetv.channelMonogram
import org.siloserver.silo.model.livetv.ProgramMark
import org.siloserver.silo.model.livetv.TvChannel

/**
 * The one place a channel's color name becomes a color in the Android apps.
 * Both apps are dark: each tile value carries white text at 4.5:1 or better,
 * and each accent is a lighter tint of the same hue for thin marks (a
 * progress bar, a cell's edge) on the dark page.
 */
object LiveTvChannelColors {
    /** A channel with no color, or one this build does not know. */
    val NeutralTile = Color(0xFF2A2E3A)
    val NeutralAccent = Color(0xFFE6E8EE)
    private val Edge = Color(0x52FFFFFF)

    fun tile(color: TvChannelColor?): Color = when (color) {
        TvChannelColor.Red -> Color(0xFFDC2626)
        TvChannelColor.Orange -> Color(0xFFC2410C)
        TvChannelColor.Amber -> Color(0xFFB45309)
        TvChannelColor.Green -> Color(0xFF15803D)
        TvChannelColor.Teal -> Color(0xFF0F766E)
        TvChannelColor.Cyan -> Color(0xFF0E7490)
        TvChannelColor.Blue -> Color(0xFF2563EB)
        TvChannelColor.Indigo -> Color(0xFF4F46E5)
        TvChannelColor.Purple -> Color(0xFF7E22CE)
        TvChannelColor.Pink -> Color(0xFFBE185D)
        TvChannelColor.Slate -> Color(0xFF475569)
        null -> NeutralTile
    }

    fun accent(color: TvChannelColor?): Color = when (color) {
        TvChannelColor.Red -> Color(0xFFF87171)
        TvChannelColor.Orange -> Color(0xFFFB923C)
        TvChannelColor.Amber -> Color(0xFFFBBF24)
        TvChannelColor.Green -> Color(0xFF4ADE80)
        TvChannelColor.Teal -> Color(0xFF2DD4BF)
        TvChannelColor.Cyan -> Color(0xFF22D3EE)
        TvChannelColor.Blue -> Color(0xFF60A5FA)
        TvChannelColor.Indigo -> Color(0xFF818CF8)
        TvChannelColor.Purple -> Color(0xFFC084FC)
        TvChannelColor.Pink -> Color(0xFFF472B6)
        TvChannelColor.Slate -> Color(0xFF94A3B8)
        null -> NeutralAccent
    }

    fun accent(channel: TvChannel): Color = accent(TvChannelColor.of(channel.color))

    /** The edge a tile gets where its color is close to the dark page; none otherwise. */
    fun edge(color: TvChannelColor?): Color? = Edge.takeIf { color == null || color.needsEdgeOnDark }
}

/**
 * A channel's mark: its logo on its color, or its initials when it has no
 * logo or the logo does not load. Decorative: whatever names the channel
 * beside it is what a screen reader reads.
 */
@Composable
fun LiveTvChannelTile(
    channel: TvChannel,
    size: Dp,
    modifier: Modifier = Modifier,
    /** With the corners, the plain color and the letters of the tiles in Apple TV's guide. */
    guide: Boolean = false,
) {
    val color = TvChannelColor.of(channel.color)
    val shape = RoundedCornerShape(size * if (guide) 0.26f else 0.28f)
    var loaded by remember(channel.logoUrl) { mutableStateOf(false) }
    val logo = channel.logoUrl?.takeIf { it.isNotBlank() }
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(when {
                loaded && channel.logoTone == "dark" -> Color.White
                guide && color == null -> GuideNeutralTile
                else -> LiveTvChannelColors.tile(color)
            })
            .then(LiveTvChannelColors.edge(color)?.let { Modifier.border(1.dp, it, shape) } ?: Modifier)
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center,
    ) {
        if (logo != null) {
            LiveImage(logo, ContentScale.Fit, Modifier.fillMaxSize().padding(size * 0.14f), onLoaded = { loaded = true })
        }
        if (!loaded) {
            BasicText(
                text = channelMonogram(channel.name, channel.number),
                style = TextStyle(color = Color.White, fontWeight = FontWeight.Bold, fontSize = (size.value * if (guide) 0.44f else 0.36f).sp),
                maxLines = 1,
            )
        }
    }
}

private val GuideNeutralTile = Color(0xFF2A2D34)

/** Draw the station while artwork loads, and keep it for missing or expired art. */
@Composable
fun LiveProgramArt(entry: org.siloserver.silo.livetv.OnNowEntry, modifier: Modifier = Modifier) {
    val summary = entry.now?.summary
    val wide = summary?.backdropUrl?.takeIf { it.isNotBlank() }
    val poster = summary?.posterUrl?.takeIf { wide == null && it.isNotBlank() }
    val background = wide ?: poster ?: entry.now?.program?.imageUrl
    val accent = LiveTvChannelColors.accent(entry.channel)
    Box(
        modifier.background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(accent.copy(alpha = .24f), Color(0xFF11131B)))),
        contentAlignment = Alignment.Center,
    ) {
        LiveTvChannelTile(entry.channel, 52.dp)
        if (background != null) {
            LiveImage(background, ContentScale.Crop, Modifier.fillMaxSize().blur(if (poster == null) 0.dp else 14.dp))
        }
        if (poster != null) {
            LiveImage(poster, ContentScale.Fit, Modifier.fillMaxSize())
        }
    }
}

/**
 * A logo or a program's picture. The server answers 503 or 429 while it has yet to fetch one. It is then asked for
 * again a few times, for as long as it is on screen. Any other failure stands for that URL.
 */
@Composable
private fun LiveImage(url: String, contentScale: ContentScale, modifier: Modifier, onLoaded: () -> Unit = {}) {
    var retries by remember(url) { mutableIntStateOf(0) }
    var waiting by remember(url) { mutableStateOf(false) }
    if (waiting) LaunchedEffect(url) {
        delay(IMAGE_RETRY_MS[retries])
        retries++
        waiting = false
    }
    key(retries) {
        AsyncImage(
            model = url,
            contentDescription = null,
            contentScale = contentScale,
            onSuccess = { onLoaded() },
            onError = { error ->
                val status = (error.result.throwable as? HttpException)?.response?.code
                waiting = (status == 503 || status == 429) && retries < IMAGE_RETRY_MS.size
            },
            modifier = modifier,
        )
    }
}

private val IMAGE_RETRY_MS = longArrayOf(3_000, 6_000, 12_000)

@get:StringRes
val ProgramMark.text: Int
    get() = when (this) {
        ProgramMark.Live -> R.string.tv_program_live
        ProgramMark.Premiere -> R.string.tv_program_premiere
        ProgramMark.New -> R.string.tv_onNow_new
    }

/**
 * A program's title with its one mark after it, on cards, in the details, the
 * guide and the player. [color] is the title's: the mark is drawn in it, but
 * for a live broadcast, which has a color of its own. What is read out as one
 * description says the mark after the title too ([LiveTvFormat]).
 */
@Composable
fun MarkedTitle(
    mark: ProgramMark?,
    modifier: Modifier = Modifier,
    color: Color = Color.White,
    size: Int = 11,
    title: @Composable (Modifier) -> Unit,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        title(Modifier.weight(1f, fill = false))
        if (mark == null) return@Row
        val live = mark == ProgramMark.Live
        val shape = RoundedCornerShape(4.dp)
        BasicText(
            stringResource(mark.text),
            Modifier.clip(shape)
                .then(if (live) Modifier.background(LiveMark) else Modifier.border(1.dp, color.copy(alpha = .55f), shape))
                .padding(horizontal = 5.dp, vertical = 1.dp),
            style = TextStyle(if (live) Color.White else color, size.sp, FontWeight.Bold),
            maxLines = 1,
        )
    }
}

/** Dark enough for white letters. */
private val LiveMark = Color(0xFFC92139)
