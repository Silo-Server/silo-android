@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.android.iptv

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Forward30
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import org.siloserver.silo.iptv.IptvChannel
import org.siloserver.silo.iptv.IptvGuideTimeline
import org.siloserver.silo.iptv.player.IptvPlaybackPhase
import org.siloserver.silo.iptv.player.IptvPlayerController
import org.siloserver.silo.iptv.player.IptvSleepTimerMode
import org.siloserver.silo.iptv.ui.IptvDesignTokens
import org.siloserver.silo.iptv.ui.IptvStatsHud

private enum class PhonePlayerSheet { NONE, CHANNELS, MENU }

/**
 * Full-screen touch Live TV player for Phone & Tablet.
 */
@Composable
fun IptvPhonePlayerScreen(
    controller: IptvPlayerController,
    isFavorite: Boolean,
    showStatsByDefault: Boolean,
    onToggleFavorite: (IptvChannel) -> Unit,
    onClose: () -> Unit,
) {
    val state by controller.state.collectAsState()
    var controlsVisible by remember { mutableStateOf(true) }
    var activeSheet by remember { mutableStateOf(PhonePlayerSheet.NONE) }
    var showStats by remember { mutableStateOf(showStatsByDefault) }
    var lastTapMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(controlsVisible, lastTapMs, state.isPlaying, activeSheet) {
        if (controlsVisible && state.isPlaying && activeSheet == PhonePlayerSheet.NONE) {
            delay(5_000L)
            controlsVisible = false
        }
    }

    DisposableEffect(Unit) {
        onDispose { controller.stopAndRelease() }
    }

    BackHandler {
        when {
            activeSheet != PhonePlayerSheet.NONE -> activeSheet = PhonePlayerSheet.NONE
            showStats -> showStats = false
            else -> onClose()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                if (activeSheet != PhonePlayerSheet.NONE) {
                    activeSheet = PhonePlayerSheet.NONE
                } else {
                    controlsVisible = !controlsVisible
                    lastTapMs = System.currentTimeMillis()
                }
            },
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    keepScreenOn = true
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    player = controller.player
                }
            },
            update = { view ->
                if (view.player !== controller.player) view.player = controller.player
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Buffering / Error overlay
        if (state.phase == IptvPlaybackPhase.CONNECTING ||
            state.phase == IptvPlaybackPhase.BUFFERING ||
            state.phase == IptvPlaybackPhase.RECONNECTING ||
            state.phase == IptvPlaybackPhase.ERROR
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(14.dp))
                    .background(IptvDesignTokens.HudPanelBg)
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val msg = when (state.phase) {
                    IptvPlaybackPhase.CONNECTING -> "Tuning ${state.channel?.name ?: "channel"}…"
                    IptvPlaybackPhase.BUFFERING -> "Buffering…"
                    IptvPlaybackPhase.RECONNECTING -> state.errorMessage ?: "Reconnecting…"
                    IptvPlaybackPhase.ERROR -> state.errorMessage ?: "Playback error"
                    else -> ""
                }
                Text(msg, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                if (state.phase == IptvPlaybackPhase.ERROR) {
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = { controller.retryNow() }) {
                        Text("Retry")
                    }
                }
            }
        }

        // Touch controls overlay
        AnimatedVisibility(
            visible = controlsVisible && activeSheet == PhonePlayerSheet.NONE,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(IptvDesignTokens.PlayerScrimBrush)
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(16.dp),
            ) {
                // Top bar: Close + Channel Info + Favourite + Stats/Menu
                Row(
                    modifier = Modifier.align(Alignment.TopStart).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "CH ${state.channel?.number ?: "–"} · ${state.channel?.name ?: ""}",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        state.currentProgram?.let { prog ->
                            Text(
                                text = "${prog.title} · ${IptvGuideTimeline.formatClockHm(prog.startUtcMs)}–${IptvGuideTimeline.formatClockHm(prog.endUtcMs)}",
                                color = IptvDesignTokens.TextSecondary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    state.channel?.let { ch ->
                        IconButton(onClick = { onToggleFavorite(ch) }) {
                            Icon(
                                imageVector = if (isFavorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                contentDescription = "Favourite",
                                tint = if (isFavorite) IptvDesignTokens.WarningYellow else Color.White,
                            )
                        }
                    }
                    IconButton(onClick = { activeSheet = PhonePlayerSheet.CHANNELS }) {
                        Icon(Icons.Rounded.GridView, contentDescription = "Channels", tint = Color.White)
                    }
                    IconButton(onClick = { activeSheet = PhonePlayerSheet.MENU }) {
                        Icon(Icons.Rounded.Tune, contentDescription = "Playback menu", tint = Color.White)
                    }
                }

                // Center Transport & Channel Zapping
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { controller.zapPrevious(); lastTapMs = System.currentTimeMillis() }) {
                        Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Previous channel", tint = Color.White, modifier = Modifier.size(30.dp))
                    }
                    IconButton(onClick = { controller.seekRelative(-10_000L); lastTapMs = System.currentTimeMillis() }) {
                        Icon(Icons.Rounded.Replay10, contentDescription = "Rewind 10s", tint = Color.White, modifier = Modifier.size(32.dp))
                    }
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                            .clickable { controller.togglePlayPause(); lastTapMs = System.currentTimeMillis() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = "Play/Pause",
                            tint = IptvDesignTokens.FocusFg,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    val forwardEnabled = !state.isLiveMode || !state.isAtLiveEdge
                    IconButton(
                        enabled = forwardEnabled,
                        onClick = { controller.seekRelative(30_000L); lastTapMs = System.currentTimeMillis() },
                        modifier = Modifier.alpha(if (forwardEnabled) 1f else 0.35f),
                    ) {
                        Icon(Icons.Rounded.Forward30, contentDescription = "Forward 30s", tint = Color.White, modifier = Modifier.size(32.dp))
                    }
                    IconButton(onClick = { controller.zapNext(); lastTapMs = System.currentTimeMillis() }) {
                        Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "Next channel", tint = Color.White, modifier = Modifier.size(30.dp))
                    }
                }

                // Bottom live bar
                Column(modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val atEdge = state.isLiveMode && state.isAtLiveEdge
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (atEdge) IptvDesignTokens.LiveRed else IptvDesignTokens.Surface2)
                                .clickable { controller.goLive(); lastTapMs = System.currentTimeMillis() }
                                .padding(horizontal = 12.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(if (atEdge) Color.White else IptvDesignTokens.LiveRed))
                            Text(if (atEdge) "LIVE" else "Go Live", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        state.stats.formatBadge?.let {
                            Text(it, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                        state.stats.fpsBadge?.let {
                            Text(it, color = IptvDesignTokens.TextSecondary, fontSize = 11.sp)
                        }
                        Spacer(Modifier.weight(1f))
                        state.nextProgram?.let { upNext ->
                            Text(
                                text = "Up Next: ${upNext.title}",
                                color = IptvDesignTokens.TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        // Toggleable Playback Stats HUD
        if (showStats && activeSheet == PhonePlayerSheet.NONE) {
            IptvStatsHud(
                stats = state.stats,
                isLive = state.isLiveMode,
                onClose = { showStats = false },
                panelWidth = 310.dp,
                compactWidth = 240.dp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 56.dp, end = 12.dp),
            )
        }

        // Mini-Guide / Playback Menu overlay sheet
        if (activeSheet != PhonePlayerSheet.NONE) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                    .background(IptvDesignTokens.MenuPanelBg)
                    .border(0.5.dp, IptvDesignTokens.BorderSubtle, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                    .navigationBarsPadding()
                    .padding(16.dp),
            ) {
                when (activeSheet) {
                    PhonePlayerSheet.CHANNELS -> {
                        Column {
                            Text("Channels", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(10.dp))
                            LazyColumn(modifier = Modifier.height(280.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                items(state.categoryChannels, key = { "${it.accountId}|${it.channelKey}" }) { ch ->
                                    val active = ch.channelKey == state.channel?.channelKey && ch.accountId == state.channel?.accountId
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (active) IptvDesignTokens.Surface2 else Color.Transparent)
                                            .clickable {
                                                controller.openLive(ch, state.categoryChannels)
                                                activeSheet = PhonePlayerSheet.NONE
                                            }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text("${ch.number}", color = IptvDesignTokens.TextTertiary, fontSize = 12.sp, modifier = Modifier.width(34.dp))
                                        Text(ch.name, color = Color.White, fontSize = 14.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.weight(1f))
                                        if (active) Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }

                    PhonePlayerSheet.MENU -> {
                        LazyColumn(modifier = Modifier.height(300.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            item {
                                Text("Playback Menu", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(IptvDesignTokens.Surface1)
                                        .clickable {
                                            showStats = !showStats
                                            activeSheet = PhonePlayerSheet.NONE
                                        }
                                        .padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text("Playback Stats HUD", color = Color.White, fontSize = 14.sp)
                                    Text(if (showStats) "ON" else "OFF", color = IptvDesignTokens.ActiveBadgeGreen, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            if (state.audioTracks.isNotEmpty()) {
                                item { Text("AUDIO", color = IptvDesignTokens.TextTertiary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp)) }
                                items(state.audioTracks, key = { it.id }) { tr ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { controller.selectAudioTrack(tr); activeSheet = PhonePlayerSheet.NONE }
                                            .padding(vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(tr.label, color = Color.White, fontSize = 14.sp)
                                        if (tr.isSelected) Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                            if (state.subtitleTracks.isNotEmpty()) {
                                item { Text("SUBTITLES", color = IptvDesignTokens.TextTertiary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp)) }
                                item {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { controller.selectSubtitleTrack(null); activeSheet = PhonePlayerSheet.NONE }
                                            .padding(vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("Off", color = Color.White, fontSize = 14.sp)
                                        if (state.subtitleTracks.none { it.isSelected }) Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                    }
                                }
                                items(state.subtitleTracks, key = { it.id }) { sub ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { controller.selectSubtitleTrack(sub); activeSheet = PhonePlayerSheet.NONE }
                                            .padding(vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(sub.label, color = Color.White, fontSize = 14.sp)
                                        if (sub.isSelected) Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                            item { Text("SLEEP TIMER", color = IptvDesignTokens.TextTertiary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp)) }
                            items(IptvSleepTimerMode.entries) { mode ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { controller.setSleepTimer(mode); activeSheet = PhonePlayerSheet.NONE }
                                        .padding(vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(mode.label, color = Color.White, fontSize = 14.sp)
                                    if (state.sleepTimerMode == mode) Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }

                    PhonePlayerSheet.NONE -> {}
                }
            }
        }
    }
}
