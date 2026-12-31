package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.isUnspecified
import coil3.compose.asPainter
import coil3.imageLoader
import coil3.memory.MemoryCache
import org.siloserver.silo.common.ui.PlainImage
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.SpoilerImage

/**
 * The picture at [url] when it is already in memory, large enough to cover
 * [width] by [height] (or, unless it [fills] them, to fit inside); null
 * otherwise. The Home feed loads the hero's pictures ahead of the remote, and
 * handing one to the image loader again takes several times longer than drawing
 * it: its answer comes back as a second composition and layout.
 */
@Composable
internal fun rememberLoadedImage(url: String?, width: Dp, height: Dp, fills: Boolean = true): Painter? {
    val context = LocalContext.current
    val density = LocalDensity.current
    return remember(url, width, height, fills, density) {
        if (url.isNullOrBlank()) return@remember null
        val loaded = context.imageLoader.memoryCache?.get(MemoryCache.Key(url)) ?: return@remember null
        // A pixel less is a rounding difference.
        val wide = loaded.image.width >= with(density) { width.roundToPx() } - 1
        val tall = loaded.image.height >= with(density) { height.roundToPx() } - 1
        val sharp = loaded.extras[SampledKey] != true || if (fills) wide && tall else wide || tall
        if (sharp) loaded.image.asPainter(context) else null
    }
}

/** Coil's note that it decoded an image smaller than its file. */
private const val SampledKey = "coil#is_sampled"

/**
 * A card's artwork filling the card. A picture already in memory, as most are
 * when the remote comes back to a row, is painted as it is. The rest go through
 * [SpoilerImage], with its placeholder, fade and retries, which costs more than
 * everything else on a card together.
 */
@Composable
internal fun TvCardArtwork(
    url: String?,
    thumbhash: String?,
    hidden: Boolean,
    /** The card's size, or unspecified where only the layout knows it. */
    width: Dp,
    height: Dp,
    defaultArtwork: DefaultArtworkKind?,
) {
    val loaded = if (hidden || width.isUnspecified) null else rememberLoadedImage(url, width, height)
    if (loaded != null) {
        PlainImage(loaded, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    } else {
        SpoilerImage(
            url = url,
            thumbhash = thumbhash,
            hidden = hidden,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
            defaultArtwork = defaultArtwork,
        )
    }
}
