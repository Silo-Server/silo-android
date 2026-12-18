package org.siloserver.silo.common.player.subtitle

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@UnstableApi
class SubtitleSyncReprepareCoordinatorTest {

    private fun format(mimeType: String, codecs: String? = null): Format =
        Format.Builder()
            .setSampleMimeType(mimeType)
            .setCodecs(codecs)
            .build()

    @Test
    fun `policy skips reprepare when subtitles are off or rendered live by libass`() {
        val srt = format(MimeTypes.APPLICATION_SUBRIP)
        val rawAss = format(MimeTypes.TEXT_SSA)
        val cuesWrappedAss = format(MimeTypes.APPLICATION_MEDIA3_CUES, codecs = MimeTypes.TEXT_SSA)
        val pgs = format(MimeTypes.APPLICATION_PGS)

        assertFalse(
            shouldReprepareForSubtitleSync(
                textDisabled = true,
                selectedTextFormats = listOf(srt),
                libassRenderingSelectedTrack = false,
            ),
        )
        assertFalse(
            shouldReprepareForSubtitleSync(
                textDisabled = false,
                selectedTextFormats = emptyList(),
                libassRenderingSelectedTrack = false,
            ),
        )
        assertFalse(
            shouldReprepareForSubtitleSync(
                textDisabled = false,
                selectedTextFormats = listOf(rawAss),
                libassRenderingSelectedTrack = true,
            ),
        )
        assertFalse(
            shouldReprepareForSubtitleSync(
                textDisabled = false,
                selectedTextFormats = listOf(cuesWrappedAss),
                libassRenderingSelectedTrack = true,
            ),
        )

        // Plain-text ASS fallback (libass not rendering), SRT, and PGS still need a cue reparse.
        assertTrue(
            shouldReprepareForSubtitleSync(
                textDisabled = false,
                selectedTextFormats = listOf(rawAss),
                libassRenderingSelectedTrack = false,
            ),
        )
        assertTrue(
            shouldReprepareForSubtitleSync(
                textDisabled = false,
                selectedTextFormats = listOf(srt),
                libassRenderingSelectedTrack = false,
            ),
        )
        assertTrue(
            shouldReprepareForSubtitleSync(
                textDisabled = false,
                selectedTextFormats = listOf(pgs),
                libassRenderingSelectedTrack = false,
            ),
        )
    }

    @Test
    fun `rapid sync steps debounce into a single reprepare with the final offset`() = runTest {
        val reprepares = mutableListOf<Int>()
        val coordinator = SubtitleSyncReprepareCoordinator(
            scope = backgroundScope,
            debounceMs = 350L,
            isPlayerActive = { true },
            needsCueReparseNow = { true },
            onReprepare = reprepares::add,
        )

        coordinator.onOffsetChanged(100)
        advanceTimeBy(150)
        coordinator.onOffsetChanged(200)
        advanceTimeBy(150)
        coordinator.onOffsetChanged(300)
        runCurrent()
        assertEquals(emptyList(), reprepares)

        advanceTimeBy(349)
        runCurrent()
        assertEquals(emptyList(), reprepares)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(300), reprepares)
    }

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
    fun `returning offset to parsed value while off avoids any reload when track turns on`() = runTest {
        var cueTrackSelected = false
        val reprepares = mutableListOf<Int>()
        val coordinator = SubtitleSyncReprepareCoordinator(
            scope = backgroundScope,
            debounceMs = 350L,
            isPlayerActive = { true },
            needsCueReparseNow = { cueTrackSelected },
            onReprepare = reprepares::add,
        )

        coordinator.onOffsetChanged(250)
        coordinator.onOffsetChanged(0)
        cueTrackSelected = true
        coordinator.onTracksChanged()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(emptyList(), reprepares)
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

    @Test
    fun `turning subtitles off mid-debounce suppresses reload until a cue track is re-enabled`() = runTest {
        var cueTrackSelected = true
        val reprepares = mutableListOf<Int>()
        val coordinator = SubtitleSyncReprepareCoordinator(
            scope = backgroundScope,
            debounceMs = 350L,
            isPlayerActive = { true },
            needsCueReparseNow = { cueTrackSelected },
            onReprepare = reprepares::add,
        )

        coordinator.onOffsetChanged(-200)
        advanceTimeBy(100)
        cueTrackSelected = false
        coordinator.onTracksChanged()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(emptyList(), reprepares)

        // Later re-enabling a cue track on the same item still picks up -200ms.
        cueTrackSelected = true
        coordinator.onTracksChanged()
        runCurrent()
        assertEquals(listOf(-200), reprepares)
    }

    @Test
    fun `offset change in STATE_ENDED keeps item dirty and reparses once when replayed`() = runTest {
        var playerActive = false
        var mountedMedia = true
        val reprepares = mutableListOf<Int>()
        val coordinator = SubtitleSyncReprepareCoordinator(
            scope = backgroundScope,
            debounceMs = 350L,
            isPlayerActive = { playerActive },
            hasMountedMedia = { mountedMedia },
            needsCueReparseNow = { true },
            onReprepare = reprepares::add,
        )

        // Offset changes while ended do not reload immediately, but keep the mounted item dirty.
        coordinator.onOffsetChanged(400)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(emptyList(), reprepares)

        // Replaying the same mounted item triggers one reparse with 400ms.
        playerActive = true
        coordinator.onPlaybackStateChanged()
        runCurrent()
        assertEquals(listOf(400), reprepares)

        // Subsequent state callbacks at the same offset do not reparse again.
        coordinator.onPlaybackStateChanged()
        runCurrent()
        assertEquals(listOf(400), reprepares)

        // When media is cleared/idle, offset changes reset parsedOffsetMs with no reload.
        playerActive = false
        mountedMedia = false
        coordinator.onOffsetChanged(600)
        mountedMedia = true
        playerActive = true
        coordinator.onPlaybackStateChanged()
        runCurrent()
        assertEquals(listOf(400), reprepares)
    }
}
