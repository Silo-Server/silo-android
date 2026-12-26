package org.siloserver.silo.common.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale

/**
 * A book's cover in the upright frame every book has. The cover of a book that
 * is only an audiobook is square: it is drawn whole, over its own blurred
 * colours, instead of losing its sides to a crop.
 */
@Composable
fun BookCoverImage(
    url: String?,
    thumbhash: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    defaultArtwork: DefaultArtworkKind = DefaultArtworkKind.Book,
    holdPreviousImage: Boolean = false,
    crossfadeMillis: Int = 300,
) {
    if (url.isNullOrBlank() || thumbhash.isNullOrBlank()) {
        // Nothing to draw the wash from.
        Box(modifier.background(BookCoverSurround)) {
            ThumbhashImage(
                url = url,
                thumbhash = thumbhash,
                contentDescription = contentDescription,
                contentScale = if (url.isNullOrBlank()) ContentScale.Crop else ContentScale.Fit,
                defaultArtwork = defaultArtwork,
                holdPreviousImage = holdPreviousImage,
                crossfadeMillis = crossfadeMillis,
                modifier = Modifier.fillMaxSize(),
            )
        }
        return
    }
    Box(modifier) {
        ThumbhashImage(url = null, thumbhash = thumbhash, contentDescription = null, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.28f)))
        ThumbhashImage(
            url = url,
            thumbhash = null,
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            transparent = true,
            holdPreviousImage = holdPreviousImage,
            crossfadeMillis = crossfadeMillis,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private val BookCoverSurround = Color(0xFF16171C)
