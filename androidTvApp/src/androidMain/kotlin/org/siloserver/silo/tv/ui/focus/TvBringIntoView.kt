package org.siloserver.silo.tv.ui.focus

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.BringIntoViewModifierNode

/**
 * For a page that always fills the screen: a card taking focus is brought into
 * view by the lists inside, and nothing outside has to move. Passed on, every
 * press would end in a call to the window manager, which the main thread waits
 * for just when it has to start on the next frame.
 */
internal fun Modifier.keepsBringIntoView(): Modifier = this then KeepsBringIntoViewElement

private data object KeepsBringIntoViewElement : ModifierNodeElement<KeepsBringIntoViewNode>() {
    override fun create() = KeepsBringIntoViewNode()

    override fun update(node: KeepsBringIntoViewNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "keepsBringIntoView"
    }
}

private class KeepsBringIntoViewNode : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) = Unit
}
