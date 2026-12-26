package org.siloserver.silo.android.iptv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.CalendarViewWeek
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import org.siloserver.silo.iptv.IptvChannel
import org.siloserver.silo.iptv.IptvGuideTimeline
import org.siloserver.silo.iptv.IptvProgram
import org.siloserver.silo.iptv.ui.IptvDesignTokens
import org.siloserver.silo.iptv.viewmodel.IptvFilterChip
import org.siloserver.silo.iptv.viewmodel.IptvGuideUiState
import org.siloserver.silo.iptv.viewmodel.IptvSidebarCategory

/**
 * Touch-optimized Phone / Tablet Live TV Guide sharing `silo-apple`'s visual language.
 * Supports instant toggle between Channel List (Now/Next) and horizontal EPG Timeline Grid.
 */
@Composable
fun IptvPhoneGuideScreen(
    state: IptvGuideUiState,
    bottomPadding: Dp,
    onSelectCategory: (String) -> Unit,
    onUnlockCategory: (String, String, (Boolean) -> Unit) -> Unit,
    onSetFilter: (IptvFilterChip) -> Unit,
    onShiftDay: (Int) -> Unit,
    onJumpToNow: () -> Unit,
    onWatchLive: (IptvChannel, IptvProgram?) -> Unit,
    onStartOver: (IptvChannel, IptvProgram) -> Unit,
    onToggleFavorite: (IptvChannel) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var showTimelineGrid by remember { mutableStateOf(false) }
    var pendingLockedCategory by remember { mutableStateOf<IptvSidebarCategory?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IptvDesignTokens.BackgroundBrush)
            .statusBarsPadding(),
    ) {
        // Header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(IptvDesignTokens.LiveRed),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Live TV",
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onOpenSearch) {
                Icon(Icons.Rounded.Search, contentDescription = "Search Live TV", tint = Color.White)
            }
            IconButton(onClick = { showTimelineGrid = !showTimelineGrid }) {
                Icon(
                    imageVector = if (showTimelineGrid) Icons.Rounded.ViewList else Icons.Rounded.CalendarViewWeek,
                    contentDescription = if (showTimelineGrid) "Channel list view" else "EPG timeline view",
                    tint = Color.White,
                )
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Rounded.Settings, contentDescription = "Live TV Settings", tint = Color.White)
            }
        }

        // Category chip strip
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(state.sidebarCategories, key = { it.id }) { cat ->
                val selected = cat.id == state.selectedCategoryId
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (selected) IptvDesignTokens.FocusBg else IptvDesignTokens.Surface1)
                        .border(
                            0.5.dp,
                            if (selected) Color.Transparent else IptvDesignTokens.BorderSubtle,
                            CircleShape,
                        )
                        .clickable {
                            if (cat.isLocked) pendingLockedCategory = cat else onSelectCategory(cat.id)
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    val fg = if (selected) IptvDesignTokens.FocusFg else Color.White
                    if (cat.isSpecialFavorites) {
                        Icon(Icons.Rounded.Star, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
                    } else if (cat.isLocked) {
                        Icon(Icons.Rounded.Lock, contentDescription = null, tint = fg, modifier = Modifier.size(13.dp))
                    }
                    Text(cat.name, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = cat.count.toString(),
                        color = fg.copy(alpha = 0.65f),
                        fontSize = 11.sp,
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Filter chips + day switcher (in timeline mode)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IptvFilterChip.entries.forEach { chip ->
                val active = state.filterChip == chip
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (active) IptvDesignTokens.SurfaceChip else IptvDesignTokens.Surface1)
                        .clickable { onSetFilter(chip) }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = chip.label,
                        color = if (active) Color.White else IptvDesignTokens.TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (showTimelineGrid) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(IptvDesignTokens.Surface1)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                        contentDescription = "Previous day",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp).clickable { onShiftDay(-1) },
                    )
                    Text(
                        text = if (state.dayOffset == 0) "Today" else "${if (state.dayOffset > 0) "+" else ""}${state.dayOffset}d",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 4.dp).clickable(onClick = onJumpToNow),
                    )
                    Icon(
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = "Next day",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp).clickable { onShiftDay(1) },
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Sync or transient banner
        val banner = state.bannerMessage ?: state.syncStatus.statusMessage
        if (!banner.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(IptvDesignTokens.Surface2)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(banner, color = Color.White, fontSize = 12.sp)
            }
        }

        if (state.visibleChannels.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(bottom = bottomPadding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "No channels in this category.",
                    color = IptvDesignTokens.TextTertiary,
                    fontSize = 14.sp,
                )
            }
        } else if (showTimelineGrid) {
            PhoneEpgTimelineView(
                state = state,
                bottomPadding = bottomPadding,
                onWatchLive = onWatchLive,
                onStartOver = onStartOver,
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = bottomPadding + 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(
                    items = state.visibleChannels,
                    key = { "${it.accountId}|${it.channelKey}" },
                ) { ch ->
                    val progs = state.programsByChannelKey["${ch.accountId}|${ch.channelKey}"].orEmpty()
                    val liveProg = progs.firstOrNull { it.isLiveAt(state.nowMs) }
                    val nextProg = progs.firstOrNull { it.startUtcMs >= (liveProg?.endUtcMs ?: state.nowMs) }
                    val isFav = state.channelPrefs["${ch.accountId}|${ch.channelKey}"]?.isFavorite == true

                    PhoneChannelRowCard(
                        channel = ch,
                        liveProgram = liveProg,
                        nextProgram = nextProg,
                        nowMs = state.nowMs,
                        showLogo = state.settings.showChannelLogos,
                        isFavorite = isFav,
                        onWatch = { onWatchLive(ch, liveProg) },
                        onToggleFavorite = { onToggleFavorite(ch) },
                    )
                }
            }
        }
    }

    pendingLockedCategory?.let { locked ->
        var pin by remember { mutableStateOf("") }
        var wrong by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { pendingLockedCategory = null },
            title = { Text("Unlock ${locked.name}") },
            text = {
                Column {
                    OutlinedTextField(
                        value = pin,
                        onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) { pin = it; wrong = false } },
                        label = { Text("4-digit PIN") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    if (wrong) {
                        Spacer(Modifier.height(6.dp))
                        Text("Incorrect PIN", color = IptvDesignTokens.DestructiveRed, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onUnlockCategory(locked.id, pin) { ok ->
                        if (ok) pendingLockedCategory = null else wrong = true
                    }
                }) { Text("Unlock") }
            },
            dismissButton = {
                TextButton(onClick = { pendingLockedCategory = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun PhoneChannelRowCard(
    channel: IptvChannel,
    liveProgram: IptvProgram?,
    nextProgram: IptvProgram?,
    nowMs: Long,
    showLogo: Boolean,
    isFavorite: Boolean,
    onWatch: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(IptvDesignTokens.Surface1)
            .border(0.5.dp, IptvDesignTokens.BorderSubtle, RoundedCornerShape(12.dp))
            .clickable(onClick = onWatch)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Channel Logo
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(IptvDesignTokens.channelTint(channel.channelKey)),
            contentAlignment = Alignment.Center,
        ) {
            if (showLogo && !channel.logoUrl.isNullOrBlank()) {
                AsyncImage(
                    model = channel.logoUrl,
                    contentDescription = channel.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(38.dp),
                )
            } else {
                Text(
                    text = channel.name.take(3).uppercase(),
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "${channel.number}",
                    color = IptvDesignTokens.TextTertiary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = channel.name,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (channel.hasArchive) {
                    Icon(
                        Icons.Rounded.History,
                        contentDescription = "Catch-up available",
                        tint = IptvDesignTokens.TextTertiary,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }

            Spacer(Modifier.height(3.dp))

            if (liveProgram != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(IptvDesignTokens.LiveRed))
                    Text(
                        text = liveProgram.title,
                        color = IptvDesignTokens.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${IptvGuideTimeline.formatDurationHuman(liveProgram.endUtcMs - nowMs)} left",
                        color = IptvDesignTokens.TextTertiary,
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(5.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.16f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(liveProgram.progressAt(nowMs))
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(Color.White),
                    )
                }
                if (nextProgram != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Next ${IptvGuideTimeline.formatClockHm(nextProgram.startUtcMs)} · ${nextProgram.title}",
                        color = IptvDesignTokens.TextTertiary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Text("Live stream · No guide data", color = IptvDesignTokens.TextTertiary, fontSize = 12.sp)
            }
        }

        IconButton(onClick = onToggleFavorite) {
            Icon(
                imageVector = if (isFavorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                contentDescription = "Toggle favourite",
                tint = if (isFavorite) IptvDesignTokens.WarningYellow else IptvDesignTokens.TextTertiary,
            )
        }
    }
}

@Composable
private fun PhoneEpgTimelineView(
    state: IptvGuideUiState,
    bottomPadding: Dp,
    onWatchLive: (IptvChannel, IptvProgram?) -> Unit,
    onStartOver: (IptvChannel, IptvProgram) -> Unit,
    modifier: Modifier = Modifier,
) {
    val hScroll = rememberScrollState()
    val density = LocalDensity.current
    val dpPerMin = 3.2f
    val channelColW = 108.dp
    val windowMinutes = ((state.windowEndMs - state.windowStartMs) / 60_000L).toInt().coerceAtLeast(60)
    val slotCount = windowMinutes / 30
    val slotW = (30 * dpPerMin).dp
    val trackW = (windowMinutes * dpPerMin).dp
    val showNow = state.nowMs in state.windowStartMs..state.windowEndMs
    val nowX = (((state.nowMs - state.windowStartMs) / 60_000f) * dpPerMin).dp

    LaunchedEffect(state.dayOffset, state.windowStartMs) {
        if (state.dayOffset == 0) {
            val mins = ((state.nowMs - state.windowStartMs) / 60_000f).coerceAtLeast(0f)
            val px = with(density) { ((mins - 15f).coerceAtLeast(0f) * dpPerMin).dp.toPx() }
            hScroll.scrollTo(px.toInt())
        } else {
            hScroll.scrollTo(0)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        // Time ruler
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.width(channelColW + 6.dp))
            Box(modifier = Modifier.weight(1f).horizontalScroll(hScroll)) {
                Row(modifier = Modifier.width(trackW)) {
                    for (s in 0 until slotCount) {
                        val ms = state.windowStartMs + s * IptvGuideTimeline.HALF_HOUR_MS
                        Text(
                            text = IptvGuideTimeline.formatClockHm(ms),
                            color = IptvDesignTokens.TextTertiary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(slotW),
                        )
                    }
                }
                if (showNow) {
                    Box(
                        modifier = Modifier
                            .offset(x = (nowX - 18.dp).coerceAtLeast(0.dp))
                            .clip(CircleShape)
                            .background(IptvDesignTokens.LiveRed)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    ) {
                        Text(IptvGuideTimeline.formatClockHm(state.nowMs), color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Rows
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = bottomPadding + 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(state.visibleChannels, key = { "tl_${it.accountId}|${it.channelKey}" }) { ch ->
                    val progs = state.programsByChannelKey["${ch.accountId}|${ch.channelKey}"].orEmpty()
                    val liveProg = progs.firstOrNull { it.isLiveAt(state.nowMs) }
                    Row(
                        modifier = Modifier.fillMaxWidth().height(54.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .width(channelColW)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(8.dp))
                                .background(IptvDesignTokens.Surface1)
                                .clickable { onWatchLive(ch, liveProg) }
                                .padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(IptvDesignTokens.channelTint(ch.channelKey)),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (state.settings.showChannelLogos && !ch.logoUrl.isNullOrBlank()) {
                                    AsyncImage(model = ch.logoUrl, contentDescription = ch.name, contentScale = ContentScale.Fit, modifier = Modifier.size(22.dp))
                                } else {
                                    Text(ch.name.take(2).uppercase(), color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = ch.name,
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Box(modifier = Modifier.weight(1f).fillMaxHeight().horizontalScroll(hScroll)) {
                            Box(modifier = Modifier.width(trackW).fillMaxHeight()) {
                                if (progs.isEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .width(180.dp)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(IptvDesignTokens.Surface1)
                                            .clickable { onWatchLive(ch, null) }
                                            .padding(8.dp),
                                        contentAlignment = Alignment.CenterStart,
                                    ) {
                                        Text(ch.name, color = IptvDesignTokens.TextSecondary, fontSize = 12.sp, maxLines = 1)
                                    }
                                } else {
                                    for (prog in progs) {
                                        val s = maxOf(prog.startUtcMs, state.windowStartMs)
                                        val e = minOf(prog.endUtcMs, state.windowEndMs)
                                        if (e <= s) continue
                                        val x = (((s - state.windowStartMs) / 60_000f) * dpPerMin).dp
                                        val w = (((e - s) / 60_000f) * dpPerMin).dp - 4.dp
                                        if (w < 16.dp) continue
                                        val live = prog.isLiveAt(state.nowMs)
                                        val past = prog.isPastAt(state.nowMs)
                                        Box(
                                            modifier = Modifier
                                                .offset(x = x)
                                                .width(w)
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(
                                                    when {
                                                        live -> IptvDesignTokens.Surface2
                                                        past -> IptvDesignTokens.SurfacePast
                                                        else -> IptvDesignTokens.Surface1
                                                    },
                                                )
                                                .clickable {
                                                    if (past && ch.hasArchive) onStartOver(ch, prog) else onWatchLive(ch, prog)
                                                }
                                                .padding(horizontal = 8.dp, vertical = 6.dp),
                                        ) {
                                            Column(verticalArrangement = Arrangement.Center, modifier = Modifier.fillMaxSize()) {
                                                Text(
                                                    text = prog.title,
                                                    color = if (past) IptvDesignTokens.TextTertiary else Color.White,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Text(
                                                    text = "${IptvGuideTimeline.formatClockHm(prog.startUtcMs)} – ${IptvGuideTimeline.formatClockHm(prog.endUtcMs)}",
                                                    color = IptvDesignTokens.TextTertiary,
                                                    fontSize = 10.sp,
                                                    maxLines = 1,
                                                )
                                            }
                                            if (live) {
                                                Box(
                                                    modifier = Modifier
                                                        .align(Alignment.BottomStart)
                                                        .fillMaxWidth(prog.progressAt(state.nowMs))
                                                        .height(2.dp)
                                                        .background(Color.White),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (showNow) {
                val scrollDp = with(density) { hScroll.value.toDp() }
                val lineX = 8.dp + channelColW + 6.dp + nowX - scrollDp
                if (lineX > channelColW + 10.dp) {
                    Box(
                        modifier = Modifier
                            .offset(x = lineX)
                            .width(1.5.dp)
                            .fillMaxHeight()
                            .background(IptvDesignTokens.LiveRed),
                    )
                }
            }
        }
    }
}
