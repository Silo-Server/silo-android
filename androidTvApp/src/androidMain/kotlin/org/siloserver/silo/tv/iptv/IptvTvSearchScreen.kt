package org.siloserver.silo.tv.iptv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import org.siloserver.silo.iptv.IptvChannel
import org.siloserver.silo.iptv.IptvGuideTimeline
import org.siloserver.silo.iptv.IptvProgram
import org.siloserver.silo.iptv.repository.IptvSearchResult
import org.siloserver.silo.iptv.ui.IptvDesignTokens

/**
 * 10-foot Guide Search matching `silo-apple`'s `21-guide-search.png`:
 * compact horizontal keyboard + split CHANNELS cards and PROGRAMMES rows (with CATCH-UP badges).
 */
@Composable
fun IptvTvSearchScreen(
    query: String,
    result: IptvSearchResult,
    contentTopInset: Dp,
    onQueryChange: (String) -> Unit,
    onWatchChannel: (IptvChannel) -> Unit,
    onOpenProgram: (IptvChannel, IptvProgram) -> Unit,
    onBack: () -> Unit,
) {
    var numericMode by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IptvDesignTokens.BackgroundBrush)
            .padding(top = contentTopInset, start = IptvDesignTokens.Tv.PageMargin, end = IptvDesignTokens.Tv.PageMargin),
    ) {
        // Search query header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = IptvDesignTokens.TextSecondary, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                text = query.ifEmpty { "Search channels or programmes…" },
                color = if (query.isEmpty()) IptvDesignTokens.TextTertiary else Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            IptvTvPillButton("Clear") { onQueryChange("") }
            Spacer(Modifier.width(8.dp))
            IptvTvPillButton("Done") { onBack() }
        }

        Spacer(Modifier.height(10.dp))

        // Compact single-row TV keyboard (matching 21-guide-search.png)
        val keys = if (numericMode) {
            listOf("ABC", "SPACE") + ('0'..'9').map { it.toString() }
        } else {
            listOf("123", "SPACE") + ('a'..'z').map { it.toString() }
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(keys) { key ->
                var focused by remember { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (focused) IptvDesignTokens.FocusBg else IptvDesignTokens.Surface1)
                        .onFocusChanged { focused = it.isFocused }
                        .focusable()
                        .clickable {
                            when (key) {
                                "123" -> numericMode = true
                                "ABC" -> numericMode = false
                                "SPACE" -> onQueryChange("$query ")
                                else -> onQueryChange(query + key)
                            }
                        }
                        .padding(horizontal = if (key.length > 1) 10.dp else 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = key,
                        color = if (focused) IptvDesignTokens.FocusFg else Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            item {
                var focused by remember { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (focused) IptvDesignTokens.FocusBg else IptvDesignTokens.Surface2)
                        .onFocusChanged { focused = it.isFocused }
                        .focusable()
                        .clickable { if (query.isNotEmpty()) onQueryChange(query.dropLast(1)) }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Backspace,
                        contentDescription = "Backspace",
                        tint = if (focused) IptvDesignTokens.FocusFg else Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(IptvDesignTokens.BorderSubtle))
        Spacer(Modifier.height(12.dp))

        // Results
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            if (result.channels.isNotEmpty()) {
                item {
                    Text(
                        text = "CHANNELS",
                        color = IptvDesignTokens.TextTertiary,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(result.channels, key = { "${it.accountId}|${it.channelKey}" }) { ch ->
                            var focused by remember { mutableStateOf(false) }
                            Row(
                                modifier = Modifier
                                    .width(190.dp)
                                    .height(54.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (focused) IptvDesignTokens.FocusBg else IptvDesignTokens.Surface1)
                                    .onFocusChanged { focused = it.isFocused }
                                    .focusable()
                                    .clickable { onWatchChannel(ch) }
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(IptvDesignTokens.channelTint(ch.channelKey)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (!ch.logoUrl.isNullOrBlank()) {
                                        AsyncImage(model = ch.logoUrl, contentDescription = ch.name, contentScale = ContentScale.Fit, modifier = Modifier.size(26.dp))
                                    } else {
                                        Text(ch.name.take(3).uppercase(), color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = ch.number.toString(),
                                        color = if (focused) IptvDesignTokens.FocusFg.copy(alpha = 0.65f) else IptvDesignTokens.TextTertiary,
                                        fontSize = 9.sp,
                                    )
                                    Text(
                                        text = ch.name,
                                        color = if (focused) IptvDesignTokens.FocusFg else Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }

            if (result.programs.isNotEmpty()) {
                item {
                    Text(
                        text = "PROGRAMMES",
                        color = IptvDesignTokens.TextTertiary,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp,
                    )
                }
                items(result.programs, key = { (ch, p) -> "${ch.accountId}|${ch.channelKey}|${p.startUtcMs}" }) { (ch, prog) ->
                    var focused by remember { mutableStateOf(false) }
                    val now = System.currentTimeMillis()
                    val isCatchUp = prog.isPastAt(now) && ch.hasArchive
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (focused) IptvDesignTokens.FocusBg else IptvDesignTokens.Surface1)
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            .clickable { onOpenProgram(ch, prog) }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(IptvDesignTokens.channelTint(ch.channelKey)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(ch.name.take(3).uppercase(), color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = prog.title,
                                color = if (focused) IptvDesignTokens.FocusFg else Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${ch.name} · ${IptvGuideTimeline.formatClockHm(prog.startUtcMs)} – ${IptvGuideTimeline.formatClockHm(prog.endUtcMs)}",
                                color = if (focused) IptvDesignTokens.FocusFg.copy(alpha = 0.65f) else IptvDesignTokens.TextTertiary,
                                fontSize = 10.sp,
                            )
                        }
                        if (isCatchUp) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(if (focused) IptvDesignTokens.FocusFg.copy(alpha = 0.12f) else IptvDesignTokens.Surface2)
                                    .padding(horizontal = 7.dp, vertical = 3.dp),
                            ) {
                                Text(
                                    text = "CATCH-UP",
                                    color = if (focused) IptvDesignTokens.FocusFg else Color.White,
                                    fontSize = 8.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }
            }

            if (query.isNotBlank() && result.channels.isEmpty() && result.programs.isEmpty()) {
                item {
                    Text(
                        text = "No channels or programmes matching \"$query\".",
                        color = IptvDesignTokens.TextTertiary,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}
