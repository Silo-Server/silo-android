package org.siloserver.silo.tv.ui.focus

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.platform.InspectorInfo

/**
 * The card a row was left on, by its lazy key, so entering the row again
 * returns to it. It outlives the row's scrolling out of the feed and back.
 *
 * Compose's `focusRestorer` can't be relied on for that. It recognises a card by
 * a composition hash, and in a row that has been away the hash can match another
 * card: moving up through Home landed on a row's ninth card.
 *
 * Like the restorer, it answers every entry into the row from outside, so a
 * request for one card must be made after the row itself has focus, or after
 * [moveTo] names that card.
 */
internal class TvRowPlace(private var key: String? = null) {
    private val requesters = mutableMapOf<String, FocusRequester>()

    /**
     * For the row. Where the remembered card is gone, or nobody has been in the
     * row yet, it is entered at [returning], the card a caller is bringing
     * someone back to, or else at [first].
     */
    fun row(returning: () -> FocusRequester?, first: FocusRequester?): Modifier = Modifier.focusProperties {
        onEnter = { sequenceOf(requesters[key], returning(), first).any { it?.requestFocus() == true } }
    }

    /** For each card. Nothing here is state: moving between cards recomposes none of them. */
    fun card(cardKey: String): Modifier =
        Modifier.focusRequester(requesters.getOrPut(cardKey) { FocusRequester() })
            .onFocusChanged { if (it.isFocused) key = cardKey }

    /** Whether the row was left on this card. */
    fun isAt(cardKey: String): Boolean = key == cardKey

    /** Enters the row at this card from now on, for a caller about to send focus to it. */
    fun moveTo(cardKey: String?) {
        key = cardKey
    }

    companion object {
        val Saver = Saver<TvRowPlace, String>(save = { it.key }, restore = { TvRowPlace(it) })
    }
}

@Composable
internal fun rememberTvRowPlace(): TvRowPlace = rememberSaveable(saver = TvRowPlace.Saver) { TvRowPlace() }

/**
 * Which slot of a row its caller means, for [TvFocusTarget]. That changes with
 * every press. The row finds out once, and only the cards it moves between hear
 * of it: asked by each card, every card of every row was looked at again.
 */
internal class TvTargetSlot {
    private val slots = mutableMapOf<Int, Slot>()
    private var target = -1

    /** For the row: [index] is the slot meant now, or -1. */
    fun follow(index: () -> Int): Modifier = TvTargetSlotElement(this, index)

    /** For each slot. */
    fun isAt(index: Int): () -> Boolean = slots.getOrPut(index) { Slot(index == target) }.isTarget

    fun moveTo(index: Int) {
        if (index == target) return
        slots[target]?.held = false
        target = index
        slots[index]?.held = true
    }

    private class Slot(isTarget: Boolean) {
        var held by mutableStateOf(isTarget)
        val isTarget = { held }
    }
}

private data class TvTargetSlotElement(val slot: TvTargetSlot, val index: () -> Int) : ModifierNodeElement<TvTargetSlotNode>() {
    override fun create() = TvTargetSlotNode(slot, index)

    override fun update(node: TvTargetSlotNode) = node.follow(slot, index)

    override fun InspectorInfo.inspectableProperties() {
        name = "tvTargetSlot"
    }
}

private class TvTargetSlotNode(private var slot: TvTargetSlot, private var index: () -> Int) :
    Modifier.Node(), ObserverModifierNode {
    override fun onAttach() = onObservedReadsChanged()

    fun follow(slot: TvTargetSlot, index: () -> Int) {
        this.slot = slot
        this.index = index
        onObservedReadsChanged()
    }

    override fun onObservedReadsChanged() {
        var target = -1
        observeReads { target = index() }
        slot.moveTo(target)
    }
}

/**
 * Attaches [requester] to whatever in [content] can take focus, while [isTarget]
 * holds. The card a detail page returns to changes with every press, and a
 * modifier on the card itself would recompose the card each time.
 */
@Composable
internal fun TvFocusTarget(
    requester: FocusRequester?,
    isTarget: () -> Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val attached by remember(isTarget) { derivedStateOf(isTarget) }
    Box(
        modifier = if (requester != null && attached) modifier.focusRequester(requester) else modifier,
        propagateMinConstraints = true,
    ) {
        content()
    }
}
