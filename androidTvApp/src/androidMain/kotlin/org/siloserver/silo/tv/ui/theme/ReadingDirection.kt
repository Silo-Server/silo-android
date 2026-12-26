package org.siloserver.silo.tv.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection

// Compose mirrors rows, paddings and alignments in Arabic and Hebrew by itself.
// These cover what it leaves physical: remote keys, drawings and text alignment.

/**
 * Lays [content] out left to right in every language, as the phone app's
 * `LeftToRight` does. Media timelines and transport controls don't mirror:
 * time runs left to right and rewind stays on the left. The rest of the
 * player does. Codes and PINs don't mirror either.
 */
@Composable
fun LeftToRight(content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, content = content)

/**
 * The key as the layout reads it. Presses are physical, so in a mirrored layout
 * Right moves toward the start: Left and Right swap.
 */
fun Key.inLayout(layoutDirection: LayoutDirection): Key = when {
    layoutDirection == LayoutDirection.Ltr -> this
    this == Key.DirectionLeft -> Key.DirectionRight
    this == Key.DirectionRight -> Key.DirectionLeft
    else -> this
}

/** The focus move as the layout reads it; see [Key.inLayout]. */
fun FocusDirection.inLayout(layoutDirection: LayoutDirection): FocusDirection = when {
    layoutDirection == LayoutDirection.Ltr -> this
    this == FocusDirection.Left -> FocusDirection.Right
    this == FocusDirection.Right -> FocusDirection.Left
    else -> this
}

/**
 * Sends focus entering this group to [first]. Left to itself, Compose picks the
 * group's top left item in every language (b/244528858). That is the first one
 * in a left-to-right layout, which needs no help, and the last of its row in a
 * mirrored one.
 *
 * It also catches a request for one particular item, which looks the same from
 * here. Return false from [steers] while such a request is pending.
 */
@Composable
fun Modifier.mirroredEntry(first: FocusRequester, steers: () -> Boolean = { true }): Modifier =
    if (LocalLayoutDirection.current == LayoutDirection.Rtl) {
        focusProperties { onEnter = { if (steers()) first.requestFocus() } }
    } else {
        this
    }

/** Draws [picture] flipped in a mirrored layout, so a fade or wash keeps to the side its text is on. */
fun DrawScope.mirrored(picture: DrawScope.() -> Unit) =
    if (layoutDirection == LayoutDirection.Rtl) scale(scaleX = -1f, scaleY = 1f, block = picture) else picture()

/**
 * The side the layout starts from. Not [TextAlign.Start]: under
 * `TextDirection.Content` that follows each text's own direction, so an English
 * title on an Arabic page would leave the icon or label beside it.
 */
val LayoutDirection.startTextAlign: TextAlign
    get() = if (this == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left

/** The side the layout ends at; see [startTextAlign]. */
val LayoutDirection.endTextAlign: TextAlign
    get() = if (this == LayoutDirection.Rtl) TextAlign.Left else TextAlign.Right

/** Aligns to the side the layout starts from; see [startTextAlign]. */
@Composable
@ReadOnlyComposable
fun TextStyle.fromLayoutStart(): TextStyle = copy(textAlign = LocalLayoutDirection.current.startTextAlign)
