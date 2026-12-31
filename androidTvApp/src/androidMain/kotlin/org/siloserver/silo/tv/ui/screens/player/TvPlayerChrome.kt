package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import org.siloserver.silo.tv.ui.theme.InterFamily
import org.siloserver.silo.tv.ui.theme.startTextAlign

/**
 * The TV player's visual language: tvOS's glass over the picture, Paper for
 * whatever has focus, Inter with tabular figures for anything that counts time.
 * Focus is an inversion to Paper with Ink content, never a scale, as on tvOS.
 *
 * The video is on a surface of its own that nothing in the app can sample, so
 * the glass here is a flat wash without the blur.
 */
internal object TvPlayerChrome {
    val Paper = Color(0xFFEDEDED)
    val Ink = Color(0xFF0B0B0C)
    val Graphite = Paper.copy(alpha = 0.60f)
    val Faint = Paper.copy(alpha = 0.38f)
    val InkMuted = Ink.copy(alpha = 0.58f)

    /** Panels and menus over the picture: the fill tvOS uses on an Apple TV that can't blur video. */
    val PanelGlass = Color(0xFF1A1A1A).copy(alpha = 0.88f)
    val GlassStroke = Color.White.copy(alpha = 0.14f)

    /** Pills with a few large words: tvOS's glass, a little denser so they read over a white frame. */
    val PillGlass = Color(0xFF2C2C2C).copy(alpha = 0.72f)

    /** tvOS's glass under the 35% black it tints its seek indicators with. */
    val SeekGlass = Color(0xFF181818).copy(alpha = 0.75f)

    /** Dialog and anchored-menu cards outside the player: fully opaque. */
    val Card = Color(0xFF17181B)
    val PanelStroke = Color.White.copy(alpha = 0.10f)

    /** Transport buttons at rest: a dark disc and a ring, so they read on letterbox bars. */
    val ButtonRest = Color.Black.copy(alpha = 0.42f)
    val ButtonRing = Color.White.copy(alpha = 0.20f)

    /** Behind a word over the picture, such as "Paused": tvOS `capsuleFill`. */
    val CapsuleFill = Color(0xFF141414).copy(alpha = 0.72f)

    /** A selected row that does not have focus. */
    val Selected = Color.White.copy(alpha = 0.075f)
    val Chip = Color.White.copy(alpha = 0.10f)

    /** Destructive: bright red text at rest, a red fill on focus. */
    val Stop = Color(0xFFFF453A)
    val StopText = Color(0xFFFF6961)
    val StopRest = Stop.copy(alpha = 0.12f)

    /** Lifts text off a bright picture where the shade behind it is light. */
    val TextShadow = Shadow(color = Color.Black.copy(alpha = 0.55f), offset = Offset(0f, 1f), blurRadius = 4f)

    /** tvOS `TVPlayerMetrics.margin`. */
    val SideInset = 40.dp
    val BottomInset = 26.dp
}

/**
 * Text that is read meets the TV app's 14sp floor. The two exceptions are
 * chrome at tvOS half scale, approved as is: the
 * uppercase eyebrow above titles and sections, and the SDH/FORCED chips.
 */
internal class TvPlayerTypeStyles(startAlign: TextAlign) {
    private val base = TextStyle(
        fontFamily = InterFamily,
        color = TvPlayerChrome.Paper,
        textDirection = TextDirection.Content,
        textAlign = startAlign,
    )

    val Eyebrow = base.copy(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.14.em,
        color = TvPlayerChrome.Graphite,
    )
    /**
     * The controls over the picture and their rows, at tvOS's own sizes. The
     * theme scales text by 0.86 and a dp is two of tvOS's points, so a size
     * here is the tvOS one divided by 1.72.
     */
    val HeaderTitle = base.copy(fontSize = 25.6.sp, lineHeight = 31.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.018).em)
    val HeaderLine = base.copy(fontSize = 15.7.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium)
    val Clock = base.copy(fontSize = 19.8.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
    val TimeRow = base.copy(fontSize = 15.7.sp, lineHeight = 18.6.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
    val ControlLabel = base.copy(fontSize = 14.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
    val ShelfTitle = base.copy(fontSize = 17.4.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
    val CardName = base.copy(fontSize = 15.1.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
    val CardTitle = base.copy(fontSize = 14.sp, lineHeight = 16.7.sp, fontWeight = FontWeight.SemiBold)
    val CardDetail = base.copy(fontSize = 12.2.sp, lineHeight = 14.6.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")

    val Title = base.copy(fontSize = 27.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.018).em)
    val Time = base.copy(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
    val ButtonLabel = base.copy(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
    val ButtonValue = ButtonLabel.copy(fontWeight = FontWeight.Medium)
    val Tab = base.copy(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
    val Row = base.copy(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
    val RowDetail = base.copy(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, color = TvPlayerChrome.Graphite)
    /** A row's value. Not tabular: Inter's tnum also widens hyphens ("X - Large"). */
    val Value = RowDetail

    /** Columns of times and counts that must line up, such as chapter starts. */
    val Figures = RowDetail.copy(fontFeatureSettings = "tnum")
    val Chip = base.copy(
        fontSize = 9.sp,
        lineHeight = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.07.em,
        color = TvPlayerChrome.Paper.copy(alpha = 0.78f),
    )
    val DialogTitle = base.copy(fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.01).em)
    val ConfirmTitle = base.copy(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.015).em)
    val Body = base.copy(fontSize = 15.sp, lineHeight = 22.sp, color = TvPlayerChrome.Graphite)
    val Button = base.copy(fontSize = 15.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
}

private val PlayerType = TvPlayerTypeStyles(LayoutDirection.Ltr.startTextAlign)
private val MirroredPlayerType = TvPlayerTypeStyles(LayoutDirection.Rtl.startTextAlign)

/** The player's text styles, aligned to the side the layout starts from. */
internal val TvPlayerType: TvPlayerTypeStyles
    @Composable
    @ReadOnlyComposable
    get() = if (LocalLayoutDirection.current == LayoutDirection.Rtl) MirroredPlayerType else PlayerType
