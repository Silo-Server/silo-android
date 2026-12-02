package org.siloserver.silo.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import org.siloserver.silo.common.plus.SiloPlusThemes

// iOS pins .preferredColorScheme(.dark) in ContentView.swift, so Android matches by
// always emitting the Plezy OLED scheme regardless of system or preference toggles.
// Silo+: built from the active theme (SiloPlusThemes), so a theme recolours
// everything that reads the Material scheme as well as the Silo constants.
private fun siloDarkColorScheme(palette: SiloPlusThemes.Palette) = darkColorScheme(
    primary = SiloPrimary,
    onPrimary = palette.onPrimary,
    primaryContainer = SiloSurfaceElevated,
    onPrimaryContainer = SiloOnSurface,
    secondary = SiloOnSurface,
    onSecondary = SiloBackground,
    secondaryContainer = SiloSurfaceVariant,
    onSecondaryContainer = SiloOnSurface,
    tertiary = SiloSecondaryText,
    onTertiary = SiloBackground,
    tertiaryContainer = SiloSurfaceVariant,
    onTertiaryContainer = SiloSecondaryText,
    error = SiloError,
    onError = SiloOnError,
    errorContainer = ErrorRedContainer,
    onErrorContainer = OnErrorContainer,
    background = SiloPageBackground,
    onBackground = SiloOnSurface,
    surface = SiloSurface,
    onSurface = SiloOnSurface,
    surfaceVariant = SiloSurfaceVariant,
    onSurfaceVariant = SiloSecondaryText,
    // `darkColorScheme` leaves the container ladder on M3's purple-tinted
    // baseline, so anything reaching for `surfaceContainer*` used to land off
    // the Silo palette entirely (the cast bars did, and the settings cards
    // avoided the roles by borrowing `primaryContainer`). Populated so the
    // roles mean what they say.
    surfaceContainerLowest = SiloSurfaceContainerLowest,
    surfaceContainerLow = SiloSurfaceContainerLow,
    surfaceContainer = SiloSurfaceContainer,
    surfaceContainerHigh = SiloSurfaceContainerHigh,
    surfaceContainerHighest = SiloSurfaceContainerHighest,
    surfaceDim = SiloSurfaceDim,
    surfaceBright = SiloSurfaceBright,
    outline = SiloOutline,
    outlineVariant = SiloOutline,
    inverseSurface = SiloOnSurface,
    inverseOnSurface = SiloBackground,
    inversePrimary = SiloBackground,
    scrim = SiloOverlay,
    surfaceTint = Color.Transparent,
)

@Composable
fun SiloTheme(
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? android.app.Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = false
        }
    }

    SiloPlusThemes.ensureLoaded(LocalContext.current)
    val palette = SiloPlusThemes.p
    val colorScheme = remember(palette) { siloDarkColorScheme(palette) }
    MaterialTheme(
        colorScheme = colorScheme,
        typography = SiloTypography,
        shapes = SiloShapes,
        content = content,
    )
}
