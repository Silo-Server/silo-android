package org.siloserver.silo.common.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.paint
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout

/**
 * Compose's Image without its clip and its element for accessibility services,
 * for the reason given in [LabelText]. A [contentScale] that overflows needs a
 * [plainClipToBounds] on [modifier], unless something around it already clips.
 */
@Composable
fun PlainImage(
    painter: Painter,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.Center,
    contentScale: ContentScale = ContentScale.Fit,
    colorFilter: ColorFilter? = null,
) {
    Layout(
        modifier.paint(painter, alignment = alignment, contentScale = contentScale, colorFilter = colorFilter),
    ) { _, constraints ->
        // The picture is scaled to this size. A Spacer's is 0 along any side
        // that isn't fixed, which draws nothing.
        layout(constraints.minWidth, constraints.minHeight) {}
    }
}
