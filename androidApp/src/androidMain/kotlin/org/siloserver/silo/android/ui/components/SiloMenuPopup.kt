package org.siloserver.silo.android.ui.components

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import org.siloserver.silo.android.ui.theme.MenuDimens

/**
 * The panel every menu opens in: a sheet of glass over the app that grows out
 * of what opened it, as iOS menus do.
 *
 * It opens over a button, covering it. On something wider, such as a settings
 * row, it opens at [press] (window pixels) instead, so it stays near the finger.
 * [atPress] does so at any width, for a card held to open its menu.
 *
 * @param onClosed Called once a closed menu's window is gone. Whatever slides in next should wait for it: two windows
 *   of glass, and then one torn down mid-slide, drop frames. The menu closes a little faster for it.
 */
@Composable
internal fun SiloMenuPopup(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    press: IntOffset? = null,
    atPress: Boolean = false,
    scrollState: ScrollState = rememberScrollState(),
    onClosed: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Keeps the panel composed while it shrinks away.
    val visibility = remember { MutableTransitionState(false) }
    visibility.targetState = expanded
    val closed = !visibility.currentState && !visibility.targetState
    if (onClosed != null) {
        val currentOnClosed by rememberUpdatedState(onClosed)
        var opened by remember { mutableStateOf(false) }
        LaunchedEffect(closed) {
            if (closed && opened) {
                // One frame removes the window, and the next has drawn without it.
                repeat(2) { withFrameNanos {} }
                currentOnClosed()
            }
            opened = !closed
        }
    }
    if (closed) return
    val closeMs = if (onClosed != null) QuickCloseMs else CloseMs
    // The caller's press is gone once the menu closes; it shrinks back to where it opened.
    val openedAt = remember { arrayOf(press) }
    if (expanded) openedAt[0] = press

    val window = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing
    val margin = with(density) { ScreenMargin.roundToPx() }
    val bounds = IntRect(
        left = insets.getLeft(density, direction) + margin,
        top = insets.getTop(density),
        right = window.width - insets.getRight(density, direction) - margin,
        bottom = window.height - insets.getBottom(density) - margin,
    )
    if (bounds.isEmpty) return

    val hostWindow = LocalView.current.rootView
    val backdrop = LocalGlassBackdrop.current?.takeIf { it.window === hostWindow }?.content
    var origin by remember { mutableStateOf(TransformOrigin.Center) }
    val position = MenuPosition(
        press = openedAt[0],
        bounds = bounds,
        overhang = with(density) { Overhang.roundToPx() },
        bleed = with(density) { ShadowBleed.roundToPx() },
        widestButton = if (atPress) 0 else with(density) { WidestButton.roundToPx() },
        onPlaced = { origin = it },
    )
    val transition = rememberTransition(visibility, label = "menu")
    val scale by transition.animateFloat(
        transitionSpec = { if (targetState) spring(dampingRatio = 0.78f, stiffness = 520f) else tween(closeMs) },
        label = "menuScale",
    ) { if (it) 1f else 0.72f }
    val opacity by transition.animateFloat(
        transitionSpec = { tween(if (targetState) 120 else closeMs) },
        label = "menuOpacity",
    ) { if (it) 1f else 0f }

    Popup(popupPositionProvider = position, onDismissRequest = onDismissRequest, properties = MenuPopupProperties) {
        // The popup's window ends at its content, so leave room for the shadow.
        // A tap there is a tap outside the menu.
        Box(
            Modifier
                .pointerInput(onDismissRequest) { detectTapGestures { onDismissRequest() } }
                .padding(ShadowBleed),
        ) {
            Box(
                Modifier
                    .widthIn(max = with(density) { bounds.width.toDp() }.coerceAtMost(MaxWidth))
                    .heightIn(max = with(density) { bounds.height.toDp() })
                    .then(modifier)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        alpha = opacity
                        transformOrigin = origin
                    }
                    .shadow(18.dp, MenuShape, clip = false, ambientColor = Color.Black, spotColor = Color.Black)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .trackMenuPress(),
                propagateMinConstraints = true,
            ) {
                SiloGlassCapsule(
                    state = backdrop,
                    modifier = Modifier.matchParentSize(),
                    cornerRadius = MenuDimens.cornerRadius,
                )
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                    Column(
                        modifier = Modifier
                            .width(IntrinsicSize.Max)
                            .clip(MenuShape)
                            .verticalScroll(scrollState)
                            .padding(vertical = 8.dp),
                        content = content,
                    )
                }
            }
        }
    }
}

// Unclipped, because the shadow of a menu over the header reaches under the status bar.
private val MenuPopupProperties = PopupProperties(focusable = true, clippingEnabled = false)
private val MenuShape = RoundedCornerShape(MenuDimens.cornerRadius)
private const val CloseMs = 140
private const val QuickCloseMs = 90
private val MaxWidth = 320.dp
private val ScreenMargin = 10.dp
// How far a menu reaches past its button's outer edge.
private val Overhang = 6.dp
private val ShadowBleed = 24.dp
// Anything wider is a row, where the finger says more than the edge.
private val WidestButton = 200.dp

private class MenuPosition(
    private val press: IntOffset?,
    private val bounds: IntRect,
    private val overhang: Int,
    private val bleed: Int,
    private val widestButton: Int,
    private val onPlaced: (TransformOrigin) -> Unit,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val width = popupContentSize.width - bleed * 2
        val height = popupContentSize.height - bleed * 2
        // A resize can deliver the previous popup size before the new constraints take effect.
        val maxLeft = (bounds.right - width).coerceAtLeast(bounds.left)
        val maxTop = (bounds.bottom - height).coerceAtLeast(bounds.top)

        val finger = press?.takeIf { anchorBounds.width > widestButton }
        val from = finger?.let { IntRect(it, it) } ?: anchorBounds
        val left = when {
            finger != null -> finger.x - width / 2
            // Lined up with the outer edge of a button near the right, so it opens into the
            // screen. One in the middle opens rightwards, as on iOS.
            from.center.x > windowSize.width * 0.6f -> from.right + overhang - width
            else -> from.left - overhang
        }.coerceIn(bounds.left, maxLeft)
        val opensDown = from.top + height <= bounds.bottom || from.center.y <= bounds.center.y
        val top = (if (opensDown) from.top else from.bottom - height).coerceIn(bounds.top, maxTop)

        onPlaced(
            TransformOrigin(
                pivotFractionX = ((from.center.x - left).toFloat() / width.coerceAtLeast(1)).coerceIn(0f, 1f),
                pivotFractionY = if (opensDown) 0f else 1f,
            ),
        )
        return IntOffset(left - bleed, top - bleed)
    }
}
