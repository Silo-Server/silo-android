package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.layer.CompositingStrategy as LayerCompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.SubcomposeLayoutState
import androidx.compose.ui.layout.SubcomposeSlotReusePolicy
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import org.siloserver.silo.common.ui.plainLayer
import org.siloserver.silo.tv.ui.focus.isReadByAService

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
 * is built a piece at a time in what is left of each frame, and drawn too where
 * it fades as one picture, so showing it takes next to nothing. [target] is read
 * outside composition for the same reason: a new one composes nothing again.
 * [millis] is asked at each change.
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
    val spareTime = rememberTvSpareTime()
    val spareLayers = rememberSpareLayers(spareTime, room) { latestTarget()?.let(fading) == CompositingStrategy.Offscreen }
    SubcomposeLayout(host, modifier.drawBehind { spareLayers.forEach { drawLayer(it) } }) { constraints ->
        val loose = constraints.copyMaxDimensions()
        room.constraints = loose
        val placeables = slots.all().map { slot -> slot to subcompose(slot, body(slot)).single().measure(loose) }
        val width = placeables.maxOf { it.second.width }.coerceAtLeast(constraints.minWidth)
        val height = placeables.maxOf { it.second.height }.coerceAtLeast(constraints.minHeight)
        room.taken = placeables.last().second.run { IntSize(this.width, this.height) }
        layout(width, height) {
            placeables.forEach { (slot, placeable) ->
                val at = contentAlignment.align(IntSize(placeable.width, placeable.height), IntSize(width, height), layoutDirection)
                placeable.placeWithLayer(at) { fade(slot, fading) }
            }
        }
    }

    val view = LocalView.current
    LaunchedEffect(host) {
        var ahead: TvCrossfadeAhead? = null
        snapshotFlow { latestNext() }.collectLatest { state ->
            // Nothing is coming once it has come: what was built stays for the
            // composition about to show it. If that isn't what happened, the
            // viewer turned back, and may come again right away.
            if (state == null || slots.has(state)) {
                delay(KeepPreparedMillis)
                if (slots.dropPrepared()) {
                    ahead?.discard()
                    ahead = null
                }
                return@collectLatest
            }
            // The viewer may have turned back and come again: then it goes on where it stopped.
            val slot = slots.preparing(state) ?: slots.prepare(state).also { slot ->
                ahead?.discard()
                ahead = TvCrossfadeAhead(host.createPausedPrecomposition(slot, body(slot)))
            }
            ahead?.build(spareTime, room)
            if (fading(state) == CompositingStrategy.Offscreen) {
                spareTime.await(atLeastMillis = 6)
                // A service that reads the page would be told of the state while
                // it is invisible, and not again when it fades in.
                if (!view.isReadByAService()) slots.drawAhead(slot)
            }
        }
    }
}

/** The room a crossfade's states were last measured in, and what the last of them took. */
private class TvCrossfadeRoom(var constraints: Constraints? = null, var taken: IntSize = IntSize.Zero)

/**
 * Empty layers to draw for a moment once the first state is up, so the first
 * changes find theirs set up. Android keeps the memory of a layer that is gone
 * for the next one of its size, but setting up a new one takes the graphics
 * driver 6 ms, and now and then over 20.
 */
@Composable
private fun rememberSpareLayers(spareTime: TvSpareTime, room: TvCrossfadeRoom, areNeeded: () -> Boolean): List<GraphicsLayer> {
    val graphics = LocalGraphicsContext.current
    val density = LocalDensity.current
    val latestAreNeeded by rememberUpdatedState(areNeeded)
    val layers = remember { mutableStateListOf<GraphicsLayer>() }
    LaunchedEffect(graphics) {
        snapshotFlow { latestAreNeeded() }.first { it }
        delay(SettleMillis)
        try {
            repeat(SpareLayers) {
                spareTime.await(atLeastMillis = 8)
                layers += graphics.createGraphicsLayer().apply {
                    alpha = 0f
                    compositingStrategy = LayerCompositingStrategy.Offscreen
                    record(density, LayoutDirection.Ltr, room.taken) { drawRect(Color.Black) }
                }
            }
            // The last one is drawn in the first of these.
            repeat(2) { withFrameNanos {} }
        } finally {
            val done = layers.toList()
            layers.clear()
            done.forEach(graphics::releaseGraphicsLayer)
        }
    }
    return layers
}

/** As many states as can be fading out when one more comes in. */
private const val SpareLayers = 2

/** By then a page that just opened has stopped moving. */
private const val SettleMillis = 500L

/** How long a state built ahead waits for a viewer who turned back. It holds pictures, and may go on loading them. */
private const val KeepPreparedMillis = 2_000L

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
        val ready = handle ?: composition.apply().also { handle = it }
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

    /** Whether [prepared] is among [all] already, invisible. */
    private var isDrawnAhead = false

    fun has(state: T): Boolean = slots.any { it.state == state }

    fun preparing(state: T): TvCrossfadeSlot<T>? = prepared?.takeIf { it.state == state }

    fun prepare(state: T): TvCrossfadeSlot<T> {
        if (isDrawnAhead) changes++
        isDrawnAhead = false
        return TvCrossfadeSlot(state, alpha = 0f).also { prepared = it }
    }

    /** Whether there was one that never came on screen. */
    fun dropPrepared(): Boolean {
        if (prepared == null) return false
        if (isDrawnAhead) changes++
        prepared = null
        isDrawnAhead = false
        return true
    }

    fun drawAhead(slot: TvCrossfadeSlot<T>) {
        if (slot !== prepared || isDrawnAhead) return
        isDrawnAhead = true
        changes++
    }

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
        preparing(state)?.also {
            prepared = null
            isDrawnAhead = false
        }

    fun all(): List<TvCrossfadeSlot<T>> {
        changes
        return prepared?.takeIf { isDrawnAhead }?.let { slots + it } ?: slots
    }

    /** Fades [shown] in and the others out, dropping each once it is gone. */
    fun fadeTo(shown: TvCrossfadeSlot<T>, tweens: TvTweens, millis: Int) {
        slots.toList().forEach { slot ->
            val alpha = if (slot === shown) 1f else 0f
            if (slot.alpha.target == alpha) {
                // It was replaced before it began to show.
                if (slot !== shown && slot.alpha.value == 0f) remove(slot)
                return@forEach
            }
            tweens.move(slot.alpha, alpha, millis, TvMarqueeEasing) { if (slot !== shown) remove(slot) }
        }
    }

    private fun remove(slot: TvCrossfadeSlot<T>) {
        slots.remove(slot)
        changes++
    }
}
