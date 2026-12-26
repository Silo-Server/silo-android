package org.siloserver.silo.iptv.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.iptv.IptvGuideTimeline
import org.siloserver.silo.iptv.IptvPlaybackStats
import java.util.Locale

/**
 * Frosted dark-glass Playback Stats HUD matching `silo-apple` (`05-stats-hud.png`).
 * Shared between Android TV and Phone apps.
 */
@Composable
fun IptvStatsHud(
    stats: IptvPlaybackStats,
    isLive: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    panelWidth: Dp = IptvDesignTokens.Tv.HudPanelWidth,
    compactWidth: Dp = IptvDesignTokens.Tv.HudCompactWidth,
) {
    var compact by remember { mutableStateOf(false) }
    val pulseTransition = rememberInfiniteTransition(label = "hudLivePulse")
    val liveDotAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
        label = "hudDotAlpha",
    )

    Column(
        modifier = modifier
            .width(if (compact) compactWidth else panelWidth)
            .animateContentSize(IptvDesignTokens.easeTween(280))
            .clip(RoundedCornerShape(IptvDesignTokens.Tv.HudRadius))
            .background(IptvDesignTokens.HudPanelBg)
            .border(0.5.dp, IptvDesignTokens.BorderSubtle, RoundedCornerShape(IptvDesignTokens.Tv.HudRadius))
            .padding(16.dp),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = "PLAYBACK STATS",
                style = TextStyle(
                    color = IptvDesignTokens.TextPrimary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.4.sp,
                ),
            )
            if (isLive) {
                Spacer(Modifier.width(8.dp))
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(IptvDesignTokens.LiveRed)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = liveDotAlpha)),
                    )
                    BasicText(
                        text = "LIVE",
                        style = TextStyle(
                            color = Color.White,
                            fontSize = 8.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                        ),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            HudCircleButton(
                icon = if (compact) Icons.Rounded.OpenInFull else Icons.Rounded.CloseFullscreen,
                onClick = { compact = !compact },
            )
            Spacer(Modifier.width(6.dp))
            HudCircleButton(
                icon = Icons.Rounded.Close,
                onClick = onClose,
            )
        }

        Spacer(Modifier.height(12.dp))

        // Bitrate header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
        ) {
            Column {
                HudCaption("VIDEO BITRATE")
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    BasicText(
                        text = stats.instantBitrateMbps?.let { String.format(Locale.US, "%.2f", it) } ?: "–",
                        style = TextStyle(
                            color = IptvDesignTokens.TextPrimary,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                    Spacer(Modifier.width(4.dp))
                    BasicText(
                        text = "Mbps",
                        style = TextStyle(
                            color = IptvDesignTokens.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            val avgStr = stats.avgBitrateMbps?.let { String.format(Locale.US, "%.1f", it) } ?: "–"
            val peakStr = stats.peakBitrateMbps?.let { String.format(Locale.US, "%.1f", it) } ?: "–"
            val lowStr = stats.lowBitrateMbps?.let { String.format(Locale.US, "%.1f", it) } ?: "–"
            BasicText(
                text = "Avg $avgStr  Peak $peakStr  Low $lowStr",
                style = TextStyle(
                    color = IptvDesignTokens.TextSecondary,
                    fontSize = 10.sp,
                    fontFeatureSettings = "tnum",
                ),
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }

        if (!compact) {
            Spacer(Modifier.height(8.dp))
            BitrateSparkline(
                samples = stats.bitrateHistoryMbps,
                average = stats.avgBitrateMbps,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            )
            Spacer(Modifier.height(4.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                BasicText("60s ago", style = TextStyle(color = IptvDesignTokens.TextMuted, fontSize = 8.sp))
                Spacer(Modifier.weight(1f))
                BasicText("dashed = average", style = TextStyle(color = IptvDesignTokens.TextMuted, fontSize = 8.sp))
                Spacer(Modifier.weight(1f))
                BasicText("Now", style = TextStyle(color = IptvDesignTokens.TextMuted, fontSize = 8.sp))
            }
        }

        Spacer(Modifier.height(12.dp))

        // 3 metric tiles (Buffer / Live Latency / Dropped Frames)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val buf = stats.forwardBufferSeconds
            HudMetricTile(
                title = "BUFFER",
                value = buf?.let { String.format(Locale.US, "%.1f s", it) } ?: "–",
                caption = when {
                    buf == null -> "–"
                    buf >= 4.0 -> "Healthy"
                    else -> "Low"
                },
                fraction = ((buf ?: 0.0) / 20.0).toFloat().coerceIn(0f, 1f),
                barColor = IptvDesignTokens.SuccessGreen,
                modifier = Modifier.weight(1f),
            )
            HudMetricTile(
                title = "LIVE LATENCY",
                value = String.format(Locale.US, "%.1f s", stats.liveLatencySeconds),
                caption = "Behind live edge",
                fraction = (stats.liveLatencySeconds / 15.0).toFloat().coerceIn(0f, 1f),
                barColor = IptvDesignTokens.WarningYellow,
                modifier = Modifier.weight(1f),
            )
            HudMetricTile(
                title = "DROPPED FRAMES",
                value = stats.droppedFrames.toString(),
                caption = "session total",
                fraction = if (stats.droppedFrames == 0) 0.04f else (stats.droppedFrames / 50f).coerceIn(0.1f, 1f),
                barColor = Color.White,
                modifier = Modifier.weight(1f),
            )
        }

        if (!compact) {
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    HudCaption("VIDEO")
                    Spacer(Modifier.height(4.dp))
                    HudRow("Codec", stats.videoCodec ?: "–")
                    HudRow("Resolution", stats.resolution ?: "–")
                    HudRow("Frame rate", stats.frameRate ?: "–")
                    HudRow("Colour", stats.colorInfo ?: "–")
                    HudRow("Decoder", stats.videoDecoder ?: "–")

                    Spacer(Modifier.height(10.dp))
                    HudCaption("AUDIO")
                    Spacer(Modifier.height(4.dp))
                    HudRow("Codec", stats.audioCodec ?: "–")
                    HudRow("Channels", stats.audioChannels ?: "–")
                    HudRow("Sample rate", stats.audioSampleRate ?: "–")
                    HudRow("Bitrate", stats.audioBitrate ?: "–")
                }
                Column(modifier = Modifier.weight(1f)) {
                    HudCaption("STREAM")
                    Spacer(Modifier.height(4.dp))
                    HudRow("Protocol", stats.protocol ?: "–")
                    HudRow("Container", stats.container ?: "–")
                    HudRow("Throughput", stats.throughputMbps?.let { String.format(Locale.US, "%.1f Mbps", it) } ?: "–")
                    HudRow("Errors", "${stats.errorCount} · ${stats.reconnectCount} reconn")

                    Spacer(Modifier.height(10.dp))
                    HudCaption("SOURCE")
                    Spacer(Modifier.height(4.dp))
                    HudRow("Provider", stats.providerLabel)
                    HudRow("Stream ID", stats.streamIdLabel)
                    HudRow("Uptime", IptvGuideTimeline.formatUptime(stats.uptimeSeconds))
                }
            }
        }
    }
}

@Composable
private fun HudCircleButton(
    icon: ImageVector,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(CircleShape)
            .background(if (focused) IptvDesignTokens.FocusBg else IptvDesignTokens.Surface2)
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.Image(
            imageVector = icon,
            contentDescription = null,
            colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                if (focused) IptvDesignTokens.FocusFg else Color.White,
            ),
            modifier = Modifier.size(13.dp),
        )
    }
}

@Composable
private fun HudCaption(text: String) {
    BasicText(
        text = text,
        style = TextStyle(
            color = IptvDesignTokens.TextTertiary,
            fontSize = 8.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.2.sp,
        ),
    )
}

@Composable
private fun HudMetricTile(
    title: String,
    value: String,
    caption: String,
    fraction: Float,
    barColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(IptvDesignTokens.Surface1)
            .padding(8.dp),
    ) {
        HudCaption(title)
        Spacer(Modifier.height(3.dp))
        BasicText(
            text = value,
            style = TextStyle(
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
            ),
        )
        BasicText(
            text = caption,
            style = TextStyle(color = IptvDesignTokens.TextTertiary, fontSize = 8.sp),
        )
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.12f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(barColor),
            )
        }
    }
}

@Composable
private fun HudRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    ) {
        BasicText(
            text = label,
            style = TextStyle(color = IptvDesignTokens.TextTertiary, fontSize = 9.sp),
        )
        Spacer(Modifier.weight(1f))
        BasicText(
            text = value,
            style = TextStyle(
                color = Color.White,
                fontSize = 9.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun BitrateSparkline(
    samples: List<Double>,
    average: Double?,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        // Subtle horizontal gridlines
        val gridColor = Color.White.copy(alpha = 0.08f)
        drawLine(gridColor, Offset(0f, h * 0.25f), Offset(w, h * 0.25f), strokeWidth = 1f)
        drawLine(gridColor, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), strokeWidth = 1f)
        drawLine(gridColor, Offset(0f, h * 0.75f), Offset(w, h * 0.75f), strokeWidth = 1f)

        if (samples.size < 2) return@Canvas
        val maxVal = maxOf(samples.maxOrNull() ?: 10.0, 10.0) * 1.15

        // Dashed average line
        if (average != null) {
            val avgY = (h - (average / maxVal) * h).toFloat().coerceIn(0f, h)
            drawLine(
                color = Color.White.copy(alpha = 0.35f),
                start = Offset(0f, avgY),
                end = Offset(w, avgY),
                strokeWidth = 1.2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
            )
        }

        val linePath = Path()
        val fillPath = Path()
        val stepX = w / (samples.size - 1).coerceAtLeast(1)

        samples.forEachIndexed { idx, value ->
            val x = idx * stepX
            val y = (h - (value / maxVal) * h).toFloat().coerceIn(2f, h - 2f)
            if (idx == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo((samples.size - 1) * stepX, h)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                listOf(Color.White.copy(alpha = 0.22f), Color.Transparent),
            ),
        )
        drawPath(
            path = linePath,
            color = Color.White,
            style = Stroke(width = 2f, cap = StrokeCap.Round),
        )
    }
}
