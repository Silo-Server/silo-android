package org.siloserver.silo.iptv.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Design tokens matching `silo-apple` (`LiveTV-Design/DESIGN_SPEC.md`).
 *
 * Apple TV 4K lays out on a 1920x1080 pt grid while Android TV 1080p lays out
 * on a 960x540 dp grid (exact 0.5x scale), so every TV dimension below maps
 * 1:1 to the reference visual proportions.
 */
object IptvDesignTokens {
    // --- Background gradient (#10232A 0% -> #0A161C 46% -> #070B10 100%) ---
    val BgTop = Color(0xFF10232A)
    val BgMid = Color(0xFF0A161C)
    val BgBottom = Color(0xFF070B10)

    val BackgroundBrush = Brush.verticalGradient(
        0.0f to BgTop,
        0.46f to BgMid,
        1.0f to BgBottom,
    )

    // --- Text hierarchy ---
    val TextPrimary = Color.White
    val TextSecondary = Color.White.copy(alpha = 0.72f)
    val TextTertiary = Color.White.copy(alpha = 0.58f)
    val TextMuted = Color.White.copy(alpha = 0.45f)

    // --- Surfaces ---
    val SurfacePast = Color.White.copy(alpha = 0.035f)
    val Surface1 = Color.White.copy(alpha = 0.06f)
    val Surface2 = Color.White.copy(alpha = 0.12f)
    val SurfaceChip = Color.White.copy(alpha = 0.16f)
    val BorderSubtle = Color.White.copy(alpha = 0.10f)

    // --- Focus highlight (white pill/tile + near-black foreground) ---
    val FocusBg = Color.White
    val FocusFg = Color(0xFF0B0D12)

    // --- Semantic accents ---
    val LiveRed = Color(0xFFFF453A)
    val SuccessGreen = Color(0xFF34C759)
    val ActiveBadgeGreen = Color(0xFF4ADE80)
    val WarningYellow = Color(0xFFFFD60A)
    val DestructiveRed = Color(0xFFFF6B61)

    // --- Player & HUD surfaces ---
    val PlayerScrimBrush = Brush.verticalGradient(
        0.0f to Color.Black.copy(alpha = 0.58f),
        0.22f to Color.Transparent,
        0.48f to Color.Transparent,
        1.0f to Color.Black.copy(alpha = 0.88f),
    )

    // Solid high-opacity dark glass (avoids live GPU blur overhead over video).
    val HudPanelBg = Color(0xFF101318).copy(alpha = 0.88f)
    val MenuPanelBg = Color(0xFF101318).copy(alpha = 0.92f)

    // --- Settings icon badge colours (screenshots 06–10) ---
    val IconAccountsBlue = Color(0xFF2F7CF6)
    val IconGuidePurple = Color(0xFF8B5CF6)
    val IconChannelsGreen = Color(0xFF22C55E)
    val IconPlaybackOrange = Color(0xFFF59E0B)
    val IconParentalRed = Color(0xFFEF4444)

    // --- Motion ---
    val Ease = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1.0f)
    fun <T> easeTween(durationMs: Int = 300) = tween<T>(durationMillis = durationMs, easing = Ease)

    // --- TV 10-ft layout dimensions (960x540dp canvas = 0.5x tvOS 1920x1080pt) ---
    object Tv {
        val PageMargin = 44.dp
        val SidebarWidth = 210.dp
        val ChannelColumnWidth = 148.dp
        val RowHeight = 46.dp
        val RowGap = 5.dp
        val CellGap = 4.dp
        val CellRadius = 8.dp
        val CategoryRowHeight = 34.dp
        val CategoryRadius = 9.dp
        val SettingsRowHeight = 44.dp
        val SettingsRadius = 10.dp
        val HeroPreviewWidth = 264.dp
        val HeroPreviewHeight = 148.dp
        val HeroPreviewRadius = 11.dp
        val HudPanelWidth = 380.dp
        val HudCompactWidth = 280.dp
        val HudRadius = 14.dp
        val MinutesPerSlot = 30
        val DpPerMinute = 4.4f // 30 min = 132 dp
    }

    /** Deterministic tint for a channel's hero glow / fallback logo badge. */
    fun channelTint(channelKey: String): Color {
        val palette = listOf(
            Color(0xFF1E4E79),
            Color(0xFF1E6B52),
            Color(0xFF5B3A82),
            Color(0xFF7A3B2E),
            Color(0xFF2B5B6C),
            Color(0xFF3E4C88),
            Color(0xFF6B4F1D),
        )
        val idx = (channelKey.hashCode() and 0x7FFFFFFF) % palette.size
        return palette[idx]
    }
}
