package org.siloserver.silo.tv.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Shapes
import androidx.tv.material3.darkColorScheme
import org.siloserver.silo.common.plus.SiloPlusThemes
import org.siloserver.silo.common.ui.components.LocalDefaultArtworkMarkMaxSize

/** Built from the colour tokens, so it follows the Silo+ theme. */
private fun siloTvDarkColorScheme() = darkColorScheme(
    primary = SiloPrimary,
    onPrimary = DarkOnPrimary,
    primaryContainer = DarkSurfaceElevated,
    onPrimaryContainer = SiloOnSurface,
    secondary = SiloOnSurface,
    onSecondary = DarkOnPrimary,
    secondaryContainer = DarkSurfaceVariant,
    onSecondaryContainer = SiloOnSurface,
    tertiary = SiloSecondaryText,
    onTertiary = DarkOnPrimary,
    tertiaryContainer = DarkSurfaceVariant,
    onTertiaryContainer = SiloSecondaryText,
    error = ErrorRed,
    onError = DarkOnSurface,
    errorContainer = ErrorRed,
    onErrorContainer = DarkOnSurface,
    background = DarkBackground,
    onBackground = DarkOnBackground,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    border = DarkOutline,
    borderVariant = DarkOutlineVariant,
    scrim = Scrim,
)

/**
 * Dedicated radius for the squared control kit (pills + toggles). Mirrors the
 * Apple tvOS `SiloTheme.smallCornerRadius` (8pt) mapped to the 960x540 DP
 * canvas (× 0.5 = 4dp). Intentionally distinct from the [Shapes.small] (12.dp)
 * token — these controls render tighter corners.
 */
val TvControlCorner = 4.dp

// tvOS corner radii: 8 / 12 / 18.
private val SiloTvShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private const val TvUiFontScale = 0.86f

/** Missing-artwork marks may grow larger on TV posters than on phone. */
private val TvDefaultArtworkMarkMaxSize = 64.dp

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun SiloTvTheme(
    content: @Composable () -> Unit,
) {
    SiloPlusThemes.ensureLoaded(LocalContext.current)
    val deviceDensity = LocalDensity.current
    // Skyline geometry tokens are already mapped from the 1920x1080 tvOS
    // canvas to Android TV's 960x540dp layout. Keep dp geometry at the device
    // density and apply the tvOS calibration only to text.
    val tvDensity = Density(
        density = deviceDensity.density,
        fontScale = deviceDensity.fontScale * TvUiFontScale,
    )

    MaterialTheme(
        colorScheme = siloTvDarkColorScheme(),
        typography = SiloTvTypography,
        shapes = SiloTvShapes,
    ) {
        CompositionLocalProvider(
            LocalDensity provides tvDensity,
            LocalDefaultArtworkMarkMaxSize provides TvDefaultArtworkMarkMaxSize,
        ) {
            // Silo+ screen fit: keep everything inside the part of the
            // screen the TV shows (Themes & fonts → Screen fit).
            val inset = SiloPlusThemes.insetFraction
            if (inset <= 0f) {
                content()
            } else {
                BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
                    Box(Modifier.fillMaxSize().padding(horizontal = maxWidth * inset, vertical = maxHeight * inset)) {
                        content()
                    }
                }
            }
        }
    }
}
