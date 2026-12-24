package org.siloserver.silo.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.cards.LocalCardPresentation

/** Card widths at the standard card size for one window; the card-size preference scales them. */
data class CardWidths(
    /** A poster in a row. */
    val poster: Dp,
    /** A landscape still in a row, such as Continue Watching. */
    val still: Dp,
    /** The narrowest poster in a grid at Normal density, which sets its column count. */
    val gridMinimum: Dp,
) {
    companion object {
        val Phone = CardWidths(poster = 140.dp, still = 280.dp, gridMinimum = 104.dp)

        /**
         * The widths for a [width] by [height] window, as on iPhone, the open
         * iPhone Duo and iPad. It is the app's window that counts, so a narrow
         * split-screen pane on a tablet gets phone cards, and so does a phone
         * turned sideways, which is wide but not tall.
         */
        fun forWindow(width: Dp, height: Dp): CardWidths = when {
            width < 600.dp || height < 480.dp -> Phone
            width < 740.dp -> CardWidths(poster = 152.dp, still = 280.dp, gridMinimum = 136.dp)
            else -> CardWidths(poster = 158.dp, still = 288.dp, gridMinimum = if (width < 840.dp) 136.dp else 140.dp)
        }
    }
}

@Composable
private fun currentCardWidths(): CardWidths {
    val window = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) { CardWidths.forWindow(window.width.toDp(), window.height.toDp()) }
}

@Composable
private fun Dp.cardScaled(): Dp = this * LocalCardPresentation.current.posterSize.posterScale

/** A poster's width in a row, for this window and the card-size preference. */
@Composable
fun posterRowCardWidth(): Dp = currentCardWidths().poster.cardScaled()

/** A landscape still's width in a row, for this window and the card-size preference. */
@Composable
fun stillRowCardWidth(): Dp = currentCardWidths().still.cardScaled()

/**
 * The narrowest poster a grid may have, for this window and the card-size
 * preference. [phoneMinimum] is the grid's own minimum on a phone; a larger
 * window widens it in proportion, so a denser grid stays denser.
 */
@Composable
fun posterGridMinWidth(phoneMinimum: Dp = CardWidths.Phone.gridMinimum): Dp =
    (phoneMinimum * (currentCardWidths().gridMinimum / CardWidths.Phone.gridMinimum)).cardScaled()
