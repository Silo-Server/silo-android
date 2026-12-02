package org.siloserver.silo.android.ui.theme

import androidx.compose.ui.graphics.Color
import org.siloserver.silo.common.plus.SiloPlusThemes

// Plezy OLED Dark palette — mirrors iosApp/iosApp/Theme/Colors.swift exactly.
// Pure-black backgrounds, EDEDED primary text, white-at-opacity for everything else.

val SiloBackground: Color get() = SiloPlusThemes.p.background

/**
 * The signed-in page canvas. iOS paints `ContinuumPageBackdrop` (#111111) under
 * every signed-in phone surface instead of pure black (silo-apple PR #222);
 * `SiloBackground` stays black for the ink and player roles that mirror
 * `continuumBackground`. Settings keeps `SiloSettingsBackground`.
 */
val SiloPageBackground: Color get() = SiloPlusThemes.p.page
val SiloSurface: Color get() = SiloPlusThemes.p.surface
val SiloSurfaceVariant: Color get() = SiloPlusThemes.p.surfaceVariant
val SiloSurfaceElevated: Color get() = SiloPlusThemes.p.surfaceElevated
val SiloPrimary: Color get() = SiloPlusThemes.p.primary
val SiloOnSurface: Color get() = SiloPlusThemes.p.text
val SiloSecondaryText: Color get() = SiloPlusThemes.p.secondaryText
val SiloDisabled = Color(0xFF4B5563)

val SiloOutline: Color get() = SiloPlusThemes.p.outline
val SiloDivider: Color get() = SiloPlusThemes.p.outline
val SiloOverlay = Color.Black.copy(alpha = 0.60f)

// Restrained Android substitute for iOS Liquid Glass. These shared washes keep
// every migrated circle/capsule in one light material family without a live
// blur. They remain inexpensive on
// Android (no live backdrop blur), while allowing the title-derived surface
// underneath to tint them instead of reading as flat white plastic.
val SiloOpaqueControl = Color.White.copy(alpha = 0.58f)
val SiloOpaqueControlSelectionOverlay = Color.White.copy(alpha = 0.18f)
// PR #212 PhoneLabeledAction values. These read as the same adaptive material
// family as the Home tab bar over a dark detail surface without becoming the
// pale, nearly solid circles shown in the Android comparison screenshot.
val SiloDetailActionControl = Color.White.copy(alpha = 0.10f)
val SiloDetailActionControlActive = Color.White.copy(alpha = 0.30f)
val SiloOnOpaqueControl = Color(0xFF17171A)
val SiloOnOpaqueControlMuted = Color(0xFF4F4F55)
val SiloOpaqueControlBorder = Color.White.copy(alpha = 0.46f)

// --- Grouped-surface palette (Silo web client parity) ---
//
// The OLED values above are the app's chrome: pure black grounds with
// white-at-opacity on top. That reads well over artwork and badly over a long
// form, where a card has to separate from its page without a border and a
// hairline has to be visible without glowing. These are the web client's
// settings values, and they fill M3's `surfaceContainer*` ladder — which
// `darkColorScheme` otherwise leaves on its purple-tinted baseline.

/**
 * Settings page ground. Pure black, like the Apple apps' Settings backdrop
 * (`siloBackground`), so the grouped cells read as an inset list.
 */
val SiloSettingsBackground: Color get() = SiloPlusThemes.p.background

// --- Settings grouped list (Apple Settings parity) ---
//
// The Apple apps draw Settings as a native inset-grouped list in Apple's
// dark-mode grouped palette (silo-apple `Colors.swift`). Settings uses these
// rather than the web card values above so both phones show the same list;
// its text uses the chrome's `SiloOnSurface` / `SiloSecondaryText`, which are
// already Apple's `siloOnSurface` / `siloSecondaryText`.

/** Grouped row background. Apple `siloGroupedCell`. */
val SiloGroupedCell: Color get() = SiloPlusThemes.p.groupedCell

/** Graphite tile behind an overview row's glyph. Apple `siloIconTile`. */
val SiloIconTile: Color get() = SiloPlusThemes.p.iconTile

/** Switch track while on. Apple `siloSwitchOn`, the system dark-mode green. */
val SiloSwitchOn: Color get() = SiloPlusThemes.p.switchOn

/** Switch track while off, Apple's dark grouped-cell switch fill. */
val SiloSwitchOff = Color(0xFF39393D)

/** Hairline between grouped rows, Apple's dark-mode separator. */
val SiloGroupedSeparator: Color get() = SiloPlusThemes.p.separator

/** Grouped card surface. Web `--card`. */
val SiloSurfaceContainer: Color get() = SiloPlusThemes.p.container

val SiloSurfaceContainerLowest: Color get() = SiloPlusThemes.p.containerLowest
val SiloSurfaceContainerLow: Color get() = SiloPlusThemes.p.containerLow
val SiloSurfaceContainerHigh: Color get() = SiloPlusThemes.p.containerHigh
val SiloSurfaceContainerHighest: Color get() = SiloPlusThemes.p.containerHighest
val SiloSurfaceDim: Color get() = SiloPlusThemes.p.background
val SiloSurfaceBright: Color get() = SiloPlusThemes.p.containerHighest

/** Hairline between rows and around inset controls. Web `--border`. */
val SiloBorder: Color get() = SiloPlusThemes.p.border

/** Secondary copy on a grouped surface. Web `--muted-foreground`. */
val SiloMutedText: Color get() = SiloPlusThemes.p.muted

/** Primary copy on a grouped surface. Web `--foreground`. */
val SiloForeground: Color get() = SiloPlusThemes.p.text

/**
 * The single destructive tint.
 *
 * Settings previously carried two: `colorScheme.error` (0xFFB00020, an M3
 * *light*-theme red that fails contrast on a dark card) for Sign Out and Reset
 * Playback Overrides, and an iOS system red (0xFFFF453A) for Remove All
 * Downloads. Web `--destructive`.
 */
val SiloDestructive = Color(0xFFEF4444)

val SiloError = Color(0xFFB00020)
val SiloOnError = Color(0xFFFFFFFF)
val SiloSuccess = Color(0xFF34C759) // SwiftUI .green on dark
val SiloWarning = Color(0xFFFFC107)

// Backwards-compatible aliases preserved so downstream code keeps compiling.
// They now resolve to the iOS Plezy values rather than the legacy cream palette.
val SiloWhite: Color get() = SiloOnSurface
val SiloWhiteSoft: Color get() = SiloOnSurface
val SiloWhiteMuted: Color get() = SiloSecondaryText
val SiloBlack: Color get() = SiloBackground

val DarkBackground: Color get() = SiloPageBackground
val DarkSurface: Color get() = SiloSurface
val DarkSurfaceVariant: Color get() = SiloSurfaceVariant
val DarkSurfaceHigh: Color get() = SiloSurfaceElevated

val DarkOnBackground: Color get() = SiloOnSurface
val DarkOnSurface: Color get() = SiloOnSurface
val DarkOnSurfaceVariant: Color get() = SiloSecondaryText
val DarkOnPrimary: Color get() = SiloBackground

val ErrorRed = SiloError
val ErrorRedDark = Color(0xFF93000A)
val ErrorRedContainer = Color(0xFF8C1D18)
val OnErrorContainer = Color(0xFFFFDAD6)
val SuccessGreen = SiloSuccess
val WarningAmber = SiloWarning

val DarkOutline: Color get() = SiloOutline
val DarkOutlineVariant: Color get() = SiloOutline

val DarkInverseSurface: Color get() = SiloOnSurface
val DarkInverseOnSurface: Color get() = SiloBackground
val DarkInversePrimary: Color get() = SiloBackground

val Scrim = SiloOverlay

// Bottom navigation capsule. Deliberately opaque rather than a translucent
// wash: Compose has no live backdrop blur, so iOS's glass tab bar cannot be
// reproduced by tinting alone. The previous 30%-white fill just lightened
// whatever poster art scrolled underneath and swallowed the labels over bright
// covers. The selected tab inverts to a light chip instead of a brighter wash.
val SiloNavPillSurface: Color get() = SiloPlusThemes.p.navPill
val SiloNavPillBorder = Color.White.copy(alpha = 0.10f)
val SiloNavPillSelected: Color get() = SiloPlusThemes.p.primary
val SiloNavPillSelectedContent = Color(0xFF0B0B0C)
val SiloNavPillContent = Color.White.copy(alpha = 0.58f)

/**
 * Detail-page overlay buttons (close, remote). The bottom-nav pill made
 * translucent: hero artwork still reads through, but a dark disc holds a white
 * glyph over a pale poster, which the old white-on-white wash did not.
 */
val SiloOverlayPillSurface: Color get() = SiloNavPillSurface.copy(alpha = 0.62f)
