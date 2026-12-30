package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import org.siloserver.silo.common.R as CommonR

/**
 * The last card of a Home or library row: opens the row's full page. Takes
 * the row's card size and shape — a poster (square when the row's cards are),
 * or a 16:9 thumbnail — and the same focus lift as the cards beside it.
 */
@Composable
internal fun TvExploreAllCard(
    style: TvRowStyle,
    cardLayout: TvRowCardLayout,
    artworkAspectRatio: Float?,
    posterWidth: Dp,
    onClick: () -> Unit,
    cardModifier: Modifier = Modifier,
) {
    val wide = style == TvRowStyle.Backdrop || cardLayout == TvRowCardLayout.ReferenceShelf
    val width = if (wide) tvEpisodeCardWidth() else posterWidth
    val aspectRatio = if (wide) 16f / 9f else artworkAspectRatio ?: (2f / 3f)
    val focus = remember { TvCardFocus() }
    TvFocusCard(
        onClick = onClick,
        shape = TvExploreAllShape,
        focus = focus,
        containerColor = Color.White.copy(alpha = 0.08f),
        focusedContainerColor = Color.White.copy(alpha = 0.16f),
        modifier = cardModifier
            .width(width)
            .aspectRatio(aspectRatio),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(Color.White.copy(alpha = if (focus.isFocused) 0.24f else 0.14f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                }
                TvText(
                    text = stringResource(CommonR.string.rows_exploreAll),
                    style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.5.sp, lineHeight = 18.5.sp),
                    color = if (focus.isFocused) Color.White else Color.White.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

private val TvExploreAllShape = RoundedCornerShape(8.dp)
