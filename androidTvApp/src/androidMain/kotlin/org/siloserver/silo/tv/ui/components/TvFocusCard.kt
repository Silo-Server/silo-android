package org.siloserver.silo.tv.ui.components

import android.graphics.Paint
import android.os.Build
import android.view.KeyEvent.KEYCODE_DPAD_CENTER
import android.view.KeyEvent.KEYCODE_ENTER
import android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.FocusTargetModifierNode
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.PinnableContainer
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.bringIntoView
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.requestFocus
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.contentColorFor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.siloserver.silo.common.ui.LabelText
import org.siloserver.silo.common.ui.LocalDescribedAsWhole
import org.siloserver.silo.common.ui.plainLayer
import org.siloserver.silo.tv.ui.focus.quietSemantics
import org.siloserver.silo.tv.ui.theme.CardOutline
import org.siloserver.silo.tv.ui.theme.cardFocusedScale

/**
 * Whether a [TvFocusCard] has focus. Read it while drawing where possible: a
 * read in composition rebuilds that part of the card on every move.
 */
@Stable
internal class TvCardFocus {
    var isFocused by mutableStateOf(false)
        internal set

    /** Select is held down. The card sits back at its resting size meanwhile. */
    internal var isPressed by mutableStateOf(false)

    /** 0 at rest, 1 fully lifted. */
    internal val lift = TvTween(0f)

    /** Neither in focus nor still on its way down. */
    internal var isResting by mutableStateOf(true)
        private set

    /** Call after a change to [isFocused] or [lift]. */
    internal fun settle() {
        isResting = !isFocused && lift.target == 0f && lift.value == 0f
    }

    internal var target: FocusTargetModifierNode? = null

    internal fun request(): Boolean = target?.requestFocus() == true
}

/**
 * The focusable face of a poster, episode or collection card: it lifts, gains
 * the [CardOutline] and drops a shadow on focus, as on tvOS.
 *
 * It behaves as tv-material's Card with the same styling, timing and keys. That
 * one reads its lift while composing, so both cards of a move are rebuilt on
 * every frame of it, for half a second a press. Here focus only ever redraws.
 */
@Composable
internal fun TvFocusCard(
    onClick: () -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    focus: TvCardFocus = remember { TvCardFocus() },
    focusedScale: Float = CardOutline.FocusedScale,
    /** Outlines the card at rest too, such as the item being viewed in its row. */
    outlined: Boolean = false,
    containerColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    contentColor: Color = contentColorFor(containerColor),
    focusedContainerColor: Color = containerColor,
    /** What the card says as a whole, from [cardDescription]. Its content is then only drawn; see [LocalDescribedAsWhole]. */
    description: (SemanticsPropertyReceiver.() -> Unit)? = null,
    /** Drawn under the card, and grows with it. */
    behind: Modifier = Modifier,
    /** False where [restingPicture] keeps the card and its caption as one picture. */
    keepsPicture: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val scale = cardFocusedScale(focusedScale)
    // Neither may draw past the card's own edges, where a layer would cut it off.
    val keepsOwnPicture = keepsPicture && !outlined && behind === Modifier
    Box(
        modifier = modifier
            .then(TvCardInputElement(focus, onClick, onLongClick))
            .then(TvCardFocusTargetElement(focus))
            .quietSemantics(mergeDescendants = true, clearsDescendants = description != null) {
                description?.invoke(this)
                focused = focus.isFocused
                requestFocus { focus.request() }
                onClick {
                    onClick()
                    true
                }
                if (onLongClick != null) {
                    onLongClick {
                        onLongClick()
                        true
                    }
                }
            }
            .then(if (keepsOwnPicture) Modifier.restingPicture(focus) else Modifier)
            .then(TvCardLiftElement(focus, scale))
            .then(behind)
            .cardFace(focus, shape, containerColor, focusedContainerColor, outlined)
            .then(if (CutsSmoothly) Modifier else Modifier.clip(shape)),
        propagateMinConstraints = true,
    ) {
        CompositionLocalProvider(
            LocalContentColor provides contentColor,
            LocalDescribedAsWhole provides (description != null),
        ) { content() }
    }
}

/**
 * Keeps a card and the caption under it as one picture at rest, so a moving
 * row draws one per card and not a dozen shapes and texts. The lifted card is
 * drawn live: scaling a picture would soften its badges.
 */
internal fun Modifier.restingPicture(focus: TvCardFocus): Modifier = plainLayer {
    compositingStrategy = restingStrategy(focus.isResting)
}

private fun restingStrategy(isPicture: Boolean) =
    if (isPicture) CompositingStrategy.Offscreen else CompositingStrategy.Auto

/** The title under a card: brighter while the card has focus. */
@Composable
internal fun TvCardTitle(text: String, focus: TvCardFocus, modifier: Modifier = Modifier) {
    LabelText(
        text = text,
        style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.5.sp, lineHeight = 18.5.sp),
        color = { if (focus.isFocused) Color.White else RestingTitleColor },
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.fillMaxWidth(),
    )
}

/** Before Android 9, cutting a drawing to a path leaves jagged corners. A layer's own corners are smooth. */
private val CutsSmoothly = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

/** The card's background and corners, and on focus its shadow and outline. */
private fun Modifier.cardFace(
    focus: TvCardFocus,
    shape: Shape,
    containerColor: Color,
    focusedContainerColor: Color,
    outlined: Boolean,
): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val corners = Path().apply { addOutline(outline) }
    val stroke = Stroke(width = CardOutline.width.toPx(), cap = StrokeCap.Round)
    // A blurred shadow of a shape that is itself invisible. Older devices can't draw one.
    val shadow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = CardOutline.shadowColor.copy(alpha = 0f).toArgb()
            setShadowLayer(CardOutline.shadowElevation.toPx(), 0f, 0f, CardOutline.shadowColor.toArgb())
        }
    } else {
        null
    }
    onDrawWithContent {
        val focused = focus.isFocused
        if (shadow != null && focused && !focus.isPressed) {
            val corner = (outline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius ?: CornerRadius.Zero
            drawContext.canvas.nativeCanvas.drawRoundRect(0f, 0f, size.width, size.height, corner.x, corner.y, shadow)
        }
        drawOutline(outline, if (focused) focusedContainerColor else containerColor)
        if (CutsSmoothly) {
            clipPath(corners) { this@onDrawWithContent.drawContent() }
        } else {
            drawContent()
        }
        if (focused || outlined) drawOutline(outline, CardOutline.color, style = stroke)
    }
}

/**
 * Grows a card to [scale] as it lifts, in a layer it has only for that. Android
 * goes through every layer in every frame, and most cards on screen are at rest.
 */
private data class TvCardLiftElement(val focus: TvCardFocus, val scale: Float) : ModifierNodeElement<TvCardLiftNode>() {
    override fun create() = TvCardLiftNode(focus, scale)

    override fun update(node: TvCardLiftNode) = node.follow(focus, scale)

    override fun InspectorInfo.inspectableProperties() {
        name = "tvCardLift"
    }
}

private class TvCardLiftNode(private var focus: TvCardFocus, private var scale: Float) : Modifier.Node(), LayoutModifierNode {
    // Only the placement depends on either.
    override val shouldAutoInvalidate get() = false

    private val lifted: GraphicsLayerScope.() -> Unit = {
        scaleX = 1f + (scale - 1f) * focus.lift.value
        scaleY = scaleX
    }

    fun follow(focus: TvCardFocus, scale: Float) {
        this.focus = focus
        this.scale = scale
        invalidatePlacement()
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            if (focus.isResting) placeable.place(0, 0) else placeable.placeWithLayer(0, 0, layerBlock = lifted)
        }
    }
}

/**
 * [androidx.compose.foundation.focusable] without its own accessibility
 * element, which stays while the rest go quiet; see [quietSemantics].
 */
private data class TvCardFocusTargetElement(val focus: TvCardFocus) : ModifierNodeElement<TvCardFocusTargetNode>() {
    override fun create() = TvCardFocusTargetNode(focus)

    override fun update(node: TvCardFocusTargetNode) = node.follow(focus)

    override fun InspectorInfo.inspectableProperties() {
        name = "tvCardFocusTarget"
    }
}

private class TvCardFocusTargetNode(private var focus: TvCardFocus) :
    DelegatingNode(), CompositionLocalConsumerModifierNode, ObserverModifierNode {
    private val target = delegate(FocusTargetModifierNode(onFocusChange = ::onFocusChange))
    private var pinned: PinnableContainer.PinnedHandle? = null

    override fun onAttach() {
        focus.target = target
    }

    override fun onDetach() {
        if (focus.target === target) focus.target = null
    }

    fun follow(next: TvCardFocus) {
        if (focus === next) return
        if (focus.target === target) focus.target = null
        focus = next
        next.target = target
    }

    private fun onFocusChange(previous: FocusState, current: FocusState) {
        if (!isAttached || previous.isFocused == current.isFocused) return
        if (current.isFocused) {
            val card = focus
            val rest = currentValueOf(LocalTvPageRest)
            rest?.begin(card)
            coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                bringIntoView()
                rest?.inView(card)
            }
            pin()
        } else {
            unpin()
        }
    }

    /** Keeps the row from dropping the card while it has focus. */
    private fun pin() {
        var container: PinnableContainer? = null
        observeReads { container = currentValueOf(LocalPinnableContainer) }
        pinned = container?.pin()
    }

    private fun unpin() {
        pinned?.release()
        pinned = null
    }

    override fun onObservedReadsChanged() {
        if (!target.focusState.isFocused) return
        unpin()
        pin()
    }

    override fun onReset() = unpin()
}

private data class TvCardInputElement(
    val focus: TvCardFocus,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)?,
) : ModifierNodeElement<TvCardInputNode>() {
    override fun create() = TvCardInputNode(focus, onClick, onLongClick)

    override fun update(node: TvCardInputNode) {
        node.focus = focus
        node.onClick = onClick
        node.onLongClick = onLongClick
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "tvCardInput"
    }
}

private class TvCardInputNode(
    var focus: TvCardFocus,
    var onClick: () -> Unit,
    var onLongClick: (() -> Unit)?,
) : Modifier.Node(), FocusEventModifierNode, KeyInputModifierNode, CompositionLocalConsumerModifierNode {
    private var longClicked = false
    private var ownTweens: TvTweens? = null

    override fun onFocusEvent(focusState: FocusState) {
        // Compose may report the same focus again, such as when the card changes. That mustn't end a press.
        if (focus.isFocused == focusState.isFocused) return
        focus.isFocused = focusState.isFocused
        focus.isPressed = false
        lift(if (focusState.isFocused) FocusMillis else UnfocusMillis)
        focus.settle()
    }

    override fun onPreKeyEvent(event: KeyEvent): Boolean = false

    /** Holding Select opens the menu on its first repeat; letting go then does nothing more. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        val key = event.nativeKeyEvent
        if (key.keyCode !in SelectKeys) return false
        if (event.type == KeyEventType.KeyDown) {
            val longClick = onLongClick
            if (key.repeatCount == 0) {
                press(true)
            } else if (key.repeatCount == 1 && longClick != null) {
                longClicked = true
                press(false)
                longClick()
            }
        } else if (event.type == KeyEventType.KeyUp) {
            if (longClicked) {
                longClicked = false
            } else {
                press(false)
                onClick()
            }
        }
        return true
    }

    private fun press(pressed: Boolean) {
        if (focus.isPressed == pressed) return
        focus.isPressed = pressed
        lift(if (pressed) PressMillis else FocusMillis)
    }

    private fun lift(millis: Int) {
        val lift = focus.lift
        val target = if (focus.isFocused && !focus.isPressed) 1f else 0f
        if (lift.target == target) return
        val card = focus
        // Read now: the card may have left the screen by the end of the move.
        val rest = currentValueOf(LocalTvPageRest)
        val tweens = currentValueOf(LocalTvTweens) ?: ownTweens ?: TvTweens(coroutineScope).also { ownTweens = it }
        tweens.move(lift, target, millis, LiftEasing) {
            card.settle()
            if (target == 1f) rest?.lifted(card)
        }
    }

    override fun onDetach() {
        focus.isFocused = false
        focus.isPressed = false
        longClicked = false
        // Its scope ends here.
        ownTweens = null
    }
}

private val SelectKeys = intArrayOf(KEYCODE_DPAD_CENTER, KEYCODE_ENTER, KEYCODE_NUMPAD_ENTER)

// tv-material's SurfaceScaleTokens.
private const val FocusMillis = 300
private const val UnfocusMillis = 500
private const val PressMillis = 120
private val LiftEasing = CubicBezierEasing(0f, 0f, 0.2f, 1f)

private val RestingTitleColor = Color.White.copy(alpha = 0.78f)
