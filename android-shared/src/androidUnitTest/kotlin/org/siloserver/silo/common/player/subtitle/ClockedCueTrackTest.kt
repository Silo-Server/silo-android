package org.siloserver.silo.common.player.subtitle

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.playback.LiveSubtitleCoordinator.State
import org.siloserver.silo.playback.LiveSubtitleCoordinator.Track
import org.siloserver.silo.playback.LiveSubtitleCue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ClockedCueTrackTest {
    private fun line(start: Int, end: Int, text: String = "$start-$end") =
        LiveSubtitleCue(start.toDouble(), end.toDouble(), text)

    private fun state(vararg lines: LiveSubtitleCue) = State(track = Track("Spanish (AI)", "es", lines.toList()))

    private fun ClockedCueTrack.at(seconds: Int) = cuesAt(seconds * 1_000_000L).map { it.text.toString() }

    @Test
    fun `finds overlapping lines at any position`() = runTest {
        val tracks = mutableListOf<ClockedCueTrack?>()
        val lines = MutableStateFlow(state(line(20, 25), line(0, 60), line(10, 12), line(10, 15)))
        backgroundScope.launch { lines.liveCueTracks(StandardTestDispatcher(testScheduler)).toList(tracks) }
        runCurrent()
        val track = tracks.last()!!
        assertEquals(listOf("0-60", "20-25"), track.at(20))
        assertEquals(listOf("0-60", "10-12", "10-15"), track.at(10))
        assertEquals(listOf("0-60", "10-15"), track.at(12))
        assertEquals(listOf("0-60"), track.at(59))
        assertEquals(emptyList<String>(), track.at(60))
        assertEquals(emptyList<String>(), track.at(-1))
    }
}
