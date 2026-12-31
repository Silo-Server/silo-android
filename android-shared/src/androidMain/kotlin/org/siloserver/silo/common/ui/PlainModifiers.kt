package org.siloserver.silo.common.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints

// Compose's own background, clip and graphicsLayer each report their shape to
// accessibility services, which makes whatever they are on an element of its
// own. These look the same and don't. They are for decoration on screens with
// hundreds of elements, for the reason given in [LabelText].

/** Fills the element with [color], cut to [shape]. */
fun Modifier.plainBackground(color: Color, shape: Shape): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    onDrawBehind { drawOutline(outline, color) }
}

/** Fills the element with [brush]. */
fun Modifier.plainBackground(brush: Brush): Modifier = drawBehind { drawRect(brush) }

/** Cuts the element's content to [shape]. */
fun Modifier.plainClip(shape: Shape): Modifier = this then PlainClipElement(shape)

/** Cuts the element's content to its bounds, without a layer. */
fun Modifier.plainClipToBounds(): Modifier = drawWithContent {
    clipRect { this@drawWithContent.drawContent() }
}

/** Draws the element in a layer of its own, set up by [block] whenever a state read there changes. */
fun Modifier.plainLayer(block: GraphicsLayerScope.() -> Unit): Modifier = this then PlainLayerElement(block)

private data class PlainClipElement(val shape: Shape) : ModifierNodeElement<PlainLayerNode>() {
    private fun clip(): GraphicsLayerScope.() -> Unit = {
        this.shape = this@PlainClipElement.shape
        clip = true
    }

    override fun create() = PlainLayerNode(clip())

    override fun update(node: PlainLayerNode) = node.update(clip())

    override fun InspectorInfo.inspectableProperties() {
        name = "plainClip"
        properties["shape"] = shape
    }
}

private data class PlainLayerElement(val block: GraphicsLayerScope.() -> Unit) : ModifierNodeElement<PlainLayerNode>() {
    override fun create() = PlainLayerNode(block)

    override fun update(node: PlainLayerNode) = node.update(block)

    override fun InspectorInfo.inspectableProperties() {
        name = "plainLayer"
    }
}

private class PlainLayerNode(private var block: GraphicsLayerScope.() -> Unit) : Modifier.Node(), LayoutModifierNode {
    // Only the placement carries the layer.
    override val shouldAutoInvalidate get() = false

    fun update(new: GraphicsLayerScope.() -> Unit) {
        block = new
        invalidatePlacement()
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) { placeable.placeWithLayer(0, 0, layerBlock = block) }
    }
}
