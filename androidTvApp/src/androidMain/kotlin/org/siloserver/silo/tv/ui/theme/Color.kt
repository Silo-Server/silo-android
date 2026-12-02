package org.siloserver.silo.tv.ui.theme

import androidx.compose.ui.graphics.Color
import org.siloserver.silo.common.plus.SiloPlusThemes

// Silo+: the colours below follow the theme picked in Themes & fonts. With
// Silo's own theme every value is exactly what Silo ships.
private val plus get() = SiloPlusThemes.p
private val themed get() = SiloPlusThemes.p.id != SiloPlusThemes.Default.id

// tvOS monochrome palette — mirrors iOS Plezy OLED Dark with white-at-opacity for
// every accent. Token names from the legacy lavender palette are kept so existing
// consumers compile unchanged; values now resolve to tvOS-faithful tones.

val SiloPrimary: Color get() = if (themed) plus.text else Color(0xFFEDEDED)
val SiloOnSurface: Color get() = if (themed) plus.text else Color(0xFFEDEDED)
// 0.75 (was 0.60): 10-ft legibility floor for supporting text — audit 2026-07-20.
val SiloSecondaryText: Color get() = SiloOnSurface.copy(alpha = 0.75f)

val DarkBackground: Color get() = if (themed) plus.background else Color(0xFF000000)
val DarkSurface: Color get() = if (themed) plus.page else Color(0xFF0A0A0A)
val DarkSurfaceVariant: Color get() = if (themed) plus.surfaceVariant else Color(0xFF0E0F12)
val DarkSurfaceElevated: Color get() = if (themed) plus.surfaceElevated else Color(0xFF15171C)

val DarkOnBackground: Color get() = SiloOnSurface
val DarkOnSurface: Color get() = SiloOnSurface
val DarkOnSurfaceVariant: Color get() = SiloSecondaryText
val DarkOnPrimary: Color get() = DarkBackground

val ErrorRed = Color(0xFFB00020)
val SuccessGreen = Color(0xFF34C759)

val DarkOutline = Color.White.copy(alpha = 0.12f)
val DarkOutlineVariant = Color.White.copy(alpha = 0.08f)
val Scrim = Color(0xFF000000)

// Focus signature — tvOS uses a white-on-white card style with a soft shadow.
// Themed: focus fills with the theme's accent.
val FocusedContainer: Color get() = if (themed) plus.primary else SiloOnSurface
val FocusedContent: Color get() = if (themed) plus.onPrimary else DarkBackground
val SelectedContainer = Color.White.copy(alpha = 0.12f)
val SubtleSurface = Color.White.copy(alpha = 0.08f)
val ElevatedSurface: Color get() = DarkSurfaceElevated.copy(alpha = 0.80f)

val HeroIndicatorInactive = Color.White.copy(alpha = 0.32f)

// Skyline top-bar capsule chrome — mirrors `siloChromeSelectedFill` /
// `siloChromeSelectedBorder` in iOS `Theme/Colors.swift`. The focused
// capsule inverts to a solid `SiloOnSurface` fill (white-on-background);
// a selected-but-unfocused tab carries only this low-alpha chrome.
val ChromeSelectedFill: Color get() = if (themed) plus.primary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.14f)
val ChromeSelectedBorder = Color.White.copy(alpha = 0.10f)

// Legacy lavender accent collapses to monochrome white-at-opacity. tvOS does not
// use a chromatic accent — focus state is the lift+glow, progress is white-on-white.
val AccentLavender: Color get() = if (themed) plus.primary else SiloOnSurface
val AccentLavenderSoft = Color.White.copy(alpha = 0.40f)
val AccentLavenderMuted = Color.White.copy(alpha = 0.15f)

// 0.28 (was 0.08, invisible on OLED black): focus glow must read at 10 ft.
val SiloBlueGlow: Color get() = if (themed) plus.primary.copy(alpha = 0.40f) else Color.White.copy(alpha = 0.28f)
val SiloBlueBorderIdle = Color.White.copy(alpha = 0.16f)

// Hero scrim — tvOS detail hero uses a 4-stop horizontal-then-vertical fade.
val HeroScrimTop = Color(0x00000000)
val HeroScrimMid = Color.Black.copy(alpha = 0.40f)
val HeroScrimLower = Color.Black.copy(alpha = 0.75f)
val HeroScrimBottom = Color.Black.copy(alpha = 0.95f)

val RailGradientStart = Color.Black.copy(alpha = 0.90f)
val RailGradientEnd = Color(0x00000000)

val CardShadowColor = Color.Black.copy(alpha = 0.55f)

val StageLightStrong = Color.White.copy(alpha = 0.15f)
val StageLightSoft = Color.White.copy(alpha = 0.08f)

// Backwards-compatible aliases — name retained, value remapped to tvOS tones.
val SiloBlue: Color get() = SiloOnSurface
val SiloBlueLight: Color get() = SiloOnSurface
val SiloBlueDark: Color get() = SiloSecondaryText

/**
 * A box set card's sleeves, from the web's `surface-raised`, `surface-hover`
 * and `border`; the TV theme has no surface tokens that close to them.
 */
val BoxSetSleeves = org.siloserver.silo.common.ui.components.BoxSetSleeveColors(
    back = Color(0xFF28282E),
    front = Color(0xFF232328),
    border = Color(0xFF28282E),
)
