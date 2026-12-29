package org.siloserver.silo.tv.ui.components

import androidx.compose.animation.core.Easing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A number that [TvTweens] moves from one value to another. */
@Stable
internal class TvTween(initial: Float) {
    var value by mutableFloatStateOf(initial)
        private set

    /** Where it is or is going. */
    var target = initial
        private set

    private var from = initial
    private var durationNanos = 0L
    private var easing: Easing? = null
    private var startNanos: Long? = null
    private var shownShare = 0f
    private var onEnd: () -> Unit = {}

    fun head(target: Float, durationNanos: Long, easing: Easing, onEnd: () -> Unit) {
        from = value
        this.target = target
        this.durationNanos = durationNanos
        this.easing = easing
        this.onEnd = onEnd
        startNanos = null
        shownShare = 0f
    }

    /** How far along it is at [frameNanos]. The first frame already shows movement. */
    private fun shareAt(frameNanos: Long): Float {
        val start = startNanos ?: (frameNanos - FrameNanos).also { startNanos = it }
        val passed = frameNanos - start
        val share = if (passed < durationNanos) easing?.transform(passed.toFloat() / durationNanos) ?: 1f else 1f
        return if (share < 1f - VisibleShare) share else 1f
    }

    /**
     * Whether [advance] would change anything to be seen. Easing in and out,
     * one frame differs from the next by less than that, and leaving it out
     * lets the screen rest instead of drawing all of it again.
     */
    fun isDue(frameNanos: Long): Boolean = shareAt(frameNanos) - shownShare >= VisibleShare

    /** Moves to where it should be at [frameNanos], and says whether it has further to go. */
    fun advance(frameNanos: Long): Boolean {
        val share = shareAt(frameNanos)
        shownShare = share
        value = if (share < 1f) from + (target - from) * share else target
        return share < 1f
    }

    fun end() = onEnd()

    fun restart() {
        value = 0f
        target = 0f
    }

    private companion object {
        /** The smallest part of a move worth a frame. */
        const val VisibleShare = 0.04f
        const val FrameNanos = 1_000_000_000L / 60
    }
}

/**
 * Moves everything that fades or grows while the viewer browses, in one step
 * per frame. Compose's own animations each wake up by themselves in every
 * frame, and a single press sets off eight of them.
 */
@Stable
internal class TvTweens(private val scope: CoroutineScope) {
    private val moving = mutableListOf<TvTween>()
    private var isRunning = false

    /** Starts [tween] towards [target] from where it is now. Nothing is called for a move this one replaces. */
    fun move(tween: TvTween, target: Float, millis: Int, easing: Easing, onEnd: () -> Unit = {}) {
        val scale = scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        tween.head(target, (millis * scale * 1_000_000).toLong(), easing, onEnd)
        if (millis == 0 || scale == 0f) {
            moving -= tween
            tween.advance(0L)
            tween.end()
            return
        }
        if (tween !in moving) moving += tween
        if (!isRunning) {
            isRunning = true
            scope.launch { run() }
        }
    }

    private suspend fun run() {
        try {
            while (moving.isNotEmpty()) {
                withFrameNanos { now ->
                    // All of them or none, so they share the frames left out too.
                    if (moving.none { it.isDue(now) }) return@withFrameNanos
                    val ended = moving.filterNot { it.advance(now) }
                    moving -= ended.toSet()
                    // Still in this frame: what an end changes would otherwise need one of its own.
                    ended.forEach { it.end() }
                }
            }
        } finally {
            isRunning = false
        }
    }
}

/** The app's [TvTweens]. Without one, each user keeps its own. */
internal val LocalTvTweens = staticCompositionLocalOf<TvTweens?> { null }

@Composable
internal fun rememberTvTweens(): TvTweens {
    LocalTvTweens.current?.let { return it }
    val scope = rememberCoroutineScope()
    return remember(scope) { TvTweens(scope) }
}

/**
 * A colour that follows [target], taking [millis] over each change. A new
 * target composes nothing again. Read the result while drawing.
 */
@Composable
internal fun rememberTvColorTween(easing: Easing, target: () -> Color, millis: () -> Int): () -> Color {
    val tweens = rememberTvTweens()
    val latestTarget by rememberUpdatedState(target)
    val latestMillis by rememberUpdatedState(millis)
    val fade = remember { TvColorFade(target()) }
    LaunchedEffect(fade) {
        snapshotFlow { latestTarget() }.collect { next ->
            if (fade.to == next) return@collect
            fade.head(next)
            tweens.move(fade.progress, 1f, latestMillis(), easing)
        }
    }
    return fade.current
}

private class TvColorFade(initial: Color) {
    // Observed: a change that takes no time leaves the progress as it was.
    private var from by mutableStateOf(initial)
    var to by mutableStateOf(initial)
        private set
    val progress = TvTween(1f)

    // A colour this large and dim is costly to draw and changes little from one
    // frame to the next, so what reads it is drawn again only at every step.
    private val shown by derivedStateOf {
        val step = (progress.value * ColorSteps).toInt()
        lerp(from, to, step.toFloat() / ColorSteps)
    }
    val current: () -> Color = { shown }

    fun head(target: Color) {
        from = shown
        to = target
        progress.restart()
    }

    private companion object {
        const val ColorSteps = 16
    }
}
