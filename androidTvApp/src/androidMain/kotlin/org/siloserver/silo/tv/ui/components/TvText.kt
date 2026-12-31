package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.LocalTextStyle
import org.siloserver.silo.common.ui.LabelText

/**
 * tv-material's Text, drawn with the rest of its surroundings. That one keeps
 * every text as a picture of its own on the GPU, which costs a moving row of
 * cards or a crossfading hero more than drawing the letters does.
 */
@Composable
internal fun TvText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textAlign: TextAlign = TextAlign.Unspecified,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    maxLines: Int = Int.MAX_VALUE,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    style: TextStyle = LocalTextStyle.current,
) {
    val textColor = color.takeOrElse { style.color.takeOrElse { LocalContentColor.current } }
    val merged = style.merge(
        color = textColor,
        fontSize = fontSize,
        fontWeight = fontWeight,
        letterSpacing = letterSpacing,
        textAlign = textAlign,
        lineHeight = lineHeight,
    )
    if (onTextLayout == null) {
        LabelText(text = text, style = merged, modifier = modifier, overflow = overflow, maxLines = maxLines)
    } else {
        BasicText(
            text = text,
            modifier = modifier,
            style = merged,
            onTextLayout = onTextLayout,
            overflow = overflow,
            maxLines = maxLines,
        )
    }
}
