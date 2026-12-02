package org.siloserver.silo.tv.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Typography
import org.siloserver.silo.common.plus.SiloPlusThemes
import org.siloserver.silo.tv.R

// Inter is an OFL-licensed, distributable approximation of the SF typography
// used by tvOS. Static faces keep weight selection consistent across Android TV
// devices and API levels.
private val InterBase = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
    Font(R.font.inter_black, FontWeight.Black),
)

// Retain the legacy name for existing hero consumers.
/** Inter, or the font picked in Silo+'s Themes & fonts. */
val InterFamily: FontFamily get() = SiloPlusThemes.family(InterBase)

val OutfitFamily: FontFamily get() = InterFamily

// Content direction: each paragraph takes its direction from its own text, so
// Arabic or Hebrew metadata reads right to left in the left-to-right TV layout.
// Unspecified would force the layout direction onto every paragraph. Left
// alignment: Start would follow that direction and push right-to-left text to
// the far end of its box, away from the icon or label beside it.
private fun buildTvTypography() = Typography(
    displayLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Black,
        fontSize = 44.sp,
        lineHeight = 48.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    displayMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Black,
        fontSize = 36.sp,
        lineHeight = 40.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    displaySmall = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Black,
        fontSize = 28.sp,
        lineHeight = 32.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    headlineLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    headlineMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    headlineSmall = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    titleLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    titleMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    titleSmall = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    bodyLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 20.sp,
        lineHeight = 28.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    bodyMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    bodySmall = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    labelLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    labelMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
    labelSmall = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
        textDirection = TextDirection.Content,
        textAlign = TextAlign.Left,
    ),
)

// Hero fallback title when no logo image is available — the tvOS detail hero
// caps at 92pt for series titles.
private val base_heroDisplay = TextStyle(
    fontFamily = InterFamily,
    fontWeight = FontWeight.Black,
    fontSize = 58.sp,
    lineHeight = 64.sp,
    letterSpacing = 0.sp,
)

// Hero metadata row — tvOS uses 22pt medium with positive tracking for the
// year • runtime • rating chips above the overview.
private val base_heroMeta = TextStyle(
    fontFamily = InterFamily,
    fontWeight = FontWeight.SemiBold,
    fontSize = 18.sp,
    lineHeight = 22.sp,
    letterSpacing = 0.sp,
)

// Top menu / nav button label.
private val base_navRailLabel = TextStyle(
    fontFamily = InterFamily,
    fontWeight = FontWeight.SemiBold,
    fontSize = 18.sp,
    lineHeight = 22.sp,
    letterSpacing = 0.sp,
)

// Eyebrow pill above hero copy — small caps with tracking, matches tvOS facts row.
private val base_sectionEyebrow = TextStyle(
    fontFamily = InterFamily,
    fontWeight = FontWeight.Black,
    fontSize = 16.sp,
    lineHeight = 20.sp,
    letterSpacing = 0.sp,
)

// Mono uppercase group header (e.g. the grouped-collections grid header).
// Wide tracking, monospace; smallest readable 10-foot size.
val monoGroupHeader = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Normal,
    fontSize = 16.sp,
    lineHeight = 20.sp,
    letterSpacing = 3.6.sp,
)

private var tvTypographyFont: String? = null
private var tvTypographyCache: Typography? = null

/** The TV type scale in the picked font (rebuilt only when it changes). */
val SiloTvTypography: Typography
    get() {
        val id = SiloPlusThemes.activeFont.id
        val cached = tvTypographyCache
        if (cached != null && tvTypographyFont == id) return cached
        return buildTvTypography().also {
            tvTypographyCache = it
            tvTypographyFont = id
        }
    }

private fun TextStyle.plusFont(): TextStyle = copy(fontFamily = InterFamily)

val heroDisplay: TextStyle get() = base_heroDisplay.plusFont()
val heroMeta: TextStyle get() = base_heroMeta.plusFont()
val navRailLabel: TextStyle get() = base_navRailLabel.plusFont()
val sectionEyebrow: TextStyle get() = base_sectionEyebrow.plusFont()
