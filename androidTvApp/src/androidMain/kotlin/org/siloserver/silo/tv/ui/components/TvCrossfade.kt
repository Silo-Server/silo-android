package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.SubcomposeLayoutState
import androidx.compose.ui.layout.SubcomposeSlotReusePolicy
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.flow.collectLatest
import org.siloserver.silo.common.ui.plainLayer

/**
 * A crossfade for something that changes while the viewer is still browsing.
 *
 * Compose's own restarts every fade when the target changes again and drops
 * nothing until all of them settle, so moving along a row faster than the fade
 * stacks up one copy per card. Here each state runs its own fade and leaves
 * when it is done.
 *
 * [fading] says how a state is blended while translucent. A single image looks
 * the same faded as it is drawn ([CompositingStrategy.ModulateAlpha]); a block of
 * text is drawn once and its picture faded ([CompositingStrategy.Offscreen]). The
 * picture stays once the fade is over, for whatever moves over or below it next.
 */
@Composable
internal fun <T> TvCrossfade(
    targetState: T,
    millis: Int,
    fading: (T) -> CompositingStrategy,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable (T) -> Unit,
) {
    val slots = remember { TvCrossfadeSlots(targetState) }
    val shown = slots.show(targetState)
    val tweens = rememberTvTweens()
    LaunchedEffect(shown) { slots.fadeTo(shown, tweens, millis) }
    Box(contentAlignment = contentAlignment) {
        slots.all().forEach { slot ->
            key(slot) {
                Box(Modifier.plainLayer { fade(slot, fading) }) { content(slot.state) }
            }
        }
    }
}

/**
 * [TvCrossfade] for content that takes longer to build than a frame lasts.
 * [next] is what [target] is likely to become, null when nothing is coming. It
 * is built a piece at a time in what is left of each frame, so showing it takes
 * no more than drawing it. [target] is read outside composition for the same
 * reason: a new one composes nothing again. [millis] is asked at each change.
 */
@Composable
internal fun <T : Any> TvPreparedCrossfade(
    target: () -> T?,
    next: () -> T?,
    millis: () -> Int,
    fading: (T?) -> CompositingStrategy,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable (T) -> Unit,
) {
    val slots = remember { TvCrossfadeSlots(Snapshot.withoutReadObservation(target)) }
    val tweens = rememberTvTweens()
    val latestTarget by rememberUpdatedState(target)
    val latestMillis by rememberUpdatedState(millis)
    LaunchedEffect(slots, tweens) {
        snapshotFlow { latestTarget() }.collect { slots.fadeTo(slots.bring(it), tweens, latestMillis()) }
    }

    val latestNext by rememberUpdatedState(next)
    val latestContent by rememberUpdatedState(content)
    // One lambda per slot for its whole life: another would compose it again.
    fun body(slot: TvCrossfadeSlot<T?>): @Composable () -> Unit {
        slot.body?.let { return it }
        val body: @Composable () -> Unit = { Box { slot.state?.let { latestContent(it) } } }
        slot.body = body
        return body
    }

    // Keeps the last block's nodes for the next one.
    val host = remember { SubcomposeLayoutState(SubcomposeSlotReusePolicy(1)) }
    val room = remember { TvCrossfadeRoom() }
    SubcomposeLayout(host, modifier) { constraints ->
        val loose = constraints.copyMaxDimensions()
        room.constraints = loose
        val placeables = slots.all().map { slot -> slot to subcompose(slot, body(slot)).single().measure(loose) }
        val width = placeables.maxOf { it.second.width }.coerceAtLeast(constraints.minWidth)
        val height = placeables.maxOf { it.second.height }.coerceAtLeast(constraints.minHeight)
        layout(width, height) {
            placeables.forEach { (slot, placeable) ->
                val at = contentAlignment.align(IntSize(placeable.width, placeable.height), IntSize(width, height), layoutDirection)
                placeable.placeWithLayer(at) { fade(slot, fading) }
            }
        }
    }

    val spareTime = rememberTvSpareTime()
    LaunchedEffect(host) {
        var ahead: TvCrossfadeAhead? = null
        snapshotFlow { latestNext() }.collectLatest { state ->
            // Nothing is coming once it has come: what was built stays for the
            // composition about to show it.
            if (state == null || slots.has(state)) return@collectLatest
            ahead?.discard()
            val slot = slots.prepare(state)
            TvCrossfadeAhead(host.createPausedPrecomposition(slot, body(slot))).also { ahead = it }
                .build(spareTime, room)
        }
    }
}

/** The room a crossfade's states were last measured in. */
private class TvCrossfadeRoom(var constraints: Constraints? = null)

/** A state being built before it is shown. */
private class TvCrossfadeAhead(private val composition: SubcomposeLayoutState.PausedPrecomposition) {
    private var handle: SubcomposeLayoutState.PrecomposedSlotHandle? = null

    // Each step is safe once the state is on screen, where it finds nothing left to do.
    suspend fun build(spareTime: TvSpareTime, room: TvCrossfadeRoom) {
        do {
            while (!composition.isComplete) {
                val end = spareTime.await(atLeastMillis = 2)
                composition.resume { System.nanoTime() >= end }
            }
            spareTime.await(atLeastMillis = 3)
            // Something it read may have changed meanwhile, which leaves more to do.
        } while (!composition.isComplete)
        val ready = composition.apply().also { handle = it }
        spareTime.await(atLeastMillis = 5)
        val constraints = room.constraints ?: return
        if (ready.placeablesCount > 0) ready.premeasure(0, constraints)
    }

    fun discard() {
        composition.cancel()
        handle?.dispose()
    }
}

private fun <T> GraphicsLayerScope.fade(slot: TvCrossfadeSlot<T>, fading: (T) -> CompositingStrategy) {
    alpha = slot.alpha.value
    compositingStrategy = fading(slot.state)
}

/** One state on screen and how far it has faded in. */
private class TvCrossfadeSlot<T>(val state: T, alpha: Float) {
    val alpha = TvTween(alpha)
    var body: (@Composable () -> Unit)? = null
}

/** The states on screen, oldest first. */
private class TvCrossfadeSlots<T>(first: T) {
    private val slots = mutableListOf(TvCrossfadeSlot(first, alpha = 1f))

    /** Read by whatever shows the slots. */
    private var changes by mutableIntStateOf(0)

    /** Built but not on screen. */
    private var prepared: TvCrossfadeSlot<T>? = null

    fun has(state: T): Boolean = slots.any { it.state == state } || prepared?.state == state

    fun prepare(state: T): TvCrossfadeSlot<T> = TvCrossfadeSlot(state, alpha = 0f).also { prepared = it }

    /** For a composition, which goes on to show the slot. */
    fun show(state: T): TvCrossfadeSlot<T> =
        slots.lastOrNull { it.state == state }
            ?: (takePrepared(state) ?: TvCrossfadeSlot(state, alpha = 0f)).also(slots::add)

    /** For a change seen outside composition. */
    fun bring(state: T): TvCrossfadeSlot<T> {
        val before = slots.size
        return show(state).also { if (slots.size != before) changes++ }
    }

    private fun takePrepared(state: T): TvCrossfadeSlot<T>? =
        prepared?.takeIf { it.state == state }?.also { prepared = null }

    fun all(): List<TvCrossfadeSlot<T>> {
        changes
        return slots
    }

    /** Fades [shown] in and the others out, dropping each once it is gone. */
    fun fadeTo(shown: TvCrossfadeSlot<T>, tweens: TvTweens, millis: Int) {
        slots.toList().forEach { slot ->
            val alpha = if (slot === shown) 1f else 0f
            if (slot.alpha.target == alpha) return@forEach
            tweens.move(slot.alpha, alpha, millis, TvMarqueeEasing) { if (slot !== shown) remove(slot) }
        }
    }

    private fun remove(slot: TvCrossfadeSlot<T>) {
        slots.remove(slot)
        changes++
    }
}
