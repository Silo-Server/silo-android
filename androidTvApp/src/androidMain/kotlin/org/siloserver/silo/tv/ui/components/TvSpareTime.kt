package org.siloserver.silo.tv.ui.components

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalView

/**
 * The time between handing over one frame and having to start on the next.
 * Work done there never holds up a frame, as long as it fits.
 */
internal class TvSpareTime(private val view: View) {
    /**
     * Returns right after a frame that leaves [atLeastMillis] over, with the
     * [System.nanoTime] to stop at. Under constant load it settles for less
     * after a few frames, so the work still gets done.
     */
    suspend fun await(atLeastMillis: Long): Long {
        var end = 0L
        repeat(FramesToWait) {
            // Resumes once everything the frame had to do is done.
            end = withFrameNanos { it } + frameNanos() - NextFrameMarginNanos
            if (end - System.nanoTime() >= atLeastMillis * 1_000_000) return end
        }
        return end
    }

    private fun frameNanos(): Long = (1_000_000_000 / (view.display?.refreshRate ?: 60f)).toLong()

    private companion object {
        const val FramesToWait = 4
        const val NextFrameMarginNanos = 2_000_000L
    }
}

@Composable
internal fun rememberTvSpareTime(): TvSpareTime {
    val view = LocalView.current
    return remember(view) { TvSpareTime(view) }
}
