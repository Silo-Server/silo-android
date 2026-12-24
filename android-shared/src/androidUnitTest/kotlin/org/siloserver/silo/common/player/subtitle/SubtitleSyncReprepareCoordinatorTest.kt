package org.siloserver.silo.common.player.subtitle

import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
@UnstableApi
class SubtitleSyncReprepareCoordinatorTest {

    @Test
    fun `adjustment while off skips reload and triggers one deferred reparse when cue track turns on`() = runTest {
        var cueTrackSelected = false
        val reprepares = mutableListOf<Int>()
        val coordinator = SubtitleSyncReprepareCoordinator(
            scope = backgroundScope,
            debounceMs = 350L,
            isPlayerActive = { true },
            needsCueReparseNow = { cueTrackSelected },
            onReprepare = reprepares::add,
        )

        // Adjust while Off (or libass-rendered): zero reloads.
        coordinator.onOffsetChanged(500)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(emptyList(), reprepares)

        // User turns on SRT on the same mounted item: cues parsed earlier had offset 0, so reparse once.
        cueTrackSelected = true
        coordinator.onTracksChanged()
        runCurrent()
        assertEquals(listOf(500), reprepares)

        // Subsequent track notifications at the same offset do not reparse again.
        coordinator.onTracksChanged()
        runCurrent()
        assertEquals(listOf(500), reprepares)
    }

    @Test
    fun `media transition cancels pending debounce and clears deferred reparse state`() = runTest {
        var cueTrackSelected = true
        val reprepares = mutableListOf<Int>()
        val coordinator = SubtitleSyncReprepareCoordinator(
            scope = backgroundScope,
            debounceMs = 350L,
            isPlayerActive = { true },
            needsCueReparseNow = { cueTrackSelected },
            onReprepare = reprepares::add,
        )

        // Pending debounce on item 1 is cancelled when item 2 loads.
        coordinator.onOffsetChanged(400)
        advanceTimeBy(200)
        coordinator.onMediaItemTransition()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(emptyList(), reprepares)

        // Deferred reparse from item 1 (adjusted while Off) does not reload item 2.
        cueTrackSelected = false
        coordinator.onOffsetChanged(700)
        coordinator.onMediaItemTransition()
        cueTrackSelected = true
        coordinator.onTracksChanged()
        runCurrent()
        assertEquals(emptyList(), reprepares)
    }
}
