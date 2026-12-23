package org.siloserver.silo.common.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.catalog.EpisodeRange

/**
 * "2 episodes" with a stack icon, on the metadata line of a row whose one
 * video plays several episodes ([EpisodeRange]). Never focusable, so it adds
 * no D-pad stop.
 */
@Composable
fun EpisodeRangeCountTag(
    count: Int,
    color: Color,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 12.sp,
    iconSize: Dp = 12.dp,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            imageVector = Icons.Outlined.Layers,
            contentDescription = null,
            colorFilter = ColorFilter.tint(color),
            modifier = Modifier.size(iconSize),
        )
        BasicText(
            text = EpisodeRange.countText(count).text(),
            style = TextStyle(color = color, fontSize = fontSize, fontWeight = FontWeight.Medium),
            maxLines = 1,
            softWrap = false,
        )
    }
}
