package org.siloserver.silo.common.ui

import android.view.accessibility.CaptioningManager.CaptionStyle
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.font.FontFamily
import org.siloserver.silo.common.settings.DeviceCaptions

/**
 * What Android's caption style adds to a settings preview: the parts the
 * subtitle appearance can't hold. The outline edge is in the appearance.
 */
class DeviceCaptionPreview(captions: DeviceCaptions) {
    private val style = captions.style

    val fontFamily: FontFamily? = style.typeface?.let(::FontFamily)

    /** The block behind the whole caption; null when Android draws none. */
    val window: Color? = Color(style.windowColor).takeIf { style.hasWindowColor() && it.alpha > 0f }

    val shadow: Shadow? = Color(style.edgeColor).copy(alpha = 1f).let { color ->
        when (style.edgeType) {
            CaptionStyle.EDGE_TYPE_DROP_SHADOW -> Shadow(color, Offset(3f, 3f), blurRadius = 4f)
            CaptionStyle.EDGE_TYPE_RAISED -> Shadow(color, Offset(2f, 2f), blurRadius = 1f)
            CaptionStyle.EDGE_TYPE_DEPRESSED -> Shadow(color, Offset(-2f, -2f), blurRadius = 1f)
            else -> null
        }
    }
}
