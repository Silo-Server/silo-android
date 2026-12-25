package org.siloserver.silo.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The promises that matter: never leave a viewer paused, and never let one job's lines show for another. */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveSubtitleCoordinatorTest {
    private class Player(paused: Boolean = false) : LiveSubtitleCoordinator.Playback {
        val paused = MutableStateFlow(paused)
        private val intents = MutableStateFlow(0L)
        override val isPaused get() = paused.value
        override val mayPause = true
        override val positionSeconds = 100.0
        override val subtitleBurnedIn = MutableStateFlow(false)
        override val playIntent get() = intents.value

        /** What the coordinator, the viewer, a sleep timer and a cast all go through. */
        override fun setPaused(paused: Boolean) {
            intents.value++
            this.paused.value = paused
        }
        override suspend fun awaitPlayIntentAfter(intent: Long) {
            combine(paused, intents) { paused, now -> !paused || now != intent }.first { it }
        }
    }

    private fun TestScope.coordinator(player: Player) = LiveSubtitleCoordinator(backgroundScope, player)

    private fun event(name: String, json: String) =
        requireNotNull(decodePlaybackSubtitleTranslation(name, Json.parseToJsonElement(json).jsonObject))

    private fun cues(job: Int = 7, file: Int = 1, start: Int = 100, text: String = "Hola") = event(
        "subtitle_translation_cues",
        """{"file_id":$file,"job_id":$job,"cues":[{"start":$start.5,"end":${start + 2},"text":"$text"},{"start":5,"end":5,"text":"empty"}]}""",
    )

    private val LiveSubtitleCoordinator.lines get() = state.value.track?.cues?.map { it.text }

    @Test
    fun everyEndResumesOnlyWhatItPaused() = runTest {
        val ends = listOf<LiveSubtitleCoordinator.() -> Unit>(
            { onEvent(cues()) },
            { advanceTimeBy(LiveSubtitleCoordinator.FIRST_CUES_TIMEOUT_MS + 1) },
            { accepted(7, live = false) },
            { finished() },
            { ended() },
        )
        for (end in ends) {
            val player = Player()
            coordinator(player).run { begin(1); runCurrent(); assertTrue(player.isPaused); end(); runCurrent() }
            assertFalse(player.isPaused)

            val alreadyPaused = Player(paused = true)
            coordinator(alreadyPaused).run { begin(1); runCurrent(); end(); runCurrent() }
            assertTrue(alreadyPaused.isPaused)
        }
    }

    @Test
    fun aSleepTimerCastOrLostSoundWhileWaitingStaysPaused() = runTest {
        for (end in listOf<LiveSubtitleCoordinator.() -> Unit>({ onEvent(cues()) }, { ended() }, { finished() }, { dismiss() })) {
            val player = Player()
            val live = coordinator(player)
            live.begin(1); runCurrent()
            // Already paused, so only the request to pause tells the two apart.
            player.setPaused(true)
            live.end(); runCurrent()
            assertTrue(player.isPaused)

            val unplugged = Player()
            coordinator(unplugged).run { begin(1); runCurrent(); soundLost(); end(); runCurrent() }
            assertTrue(unplugged.isPaused, "nothing plays aloud after the headphones came out")
        }
    }

    @Test
    fun onlyTheLinesOfThisJobAndFileShow() = runTest {
        val live = coordinator(Player())
        live.begin(1)
        live.accepted(7, live = true)
        live.onEvent(cues(job = 8))
        live.onEvent(cues(file = 2))
        assertNull(live.lines)
        live.onEvent(cues())
        assertEquals(listOf("Hola"), live.lines)
    }

    @Test
    fun aChoiceBeforeOrAfterTheFirstLinesWins() = runTest {
        for (linesCameFirst in listOf(false, true)) {
            val player = Player()
            val live = coordinator(player)
            live.begin(1); runCurrent()
            live.accepted(7, live = true)
            if (linesCameFirst) live.onEvent(cues())
            live.dismiss()
            assertFalse(player.isPaused)
            assertNull(live.state.value.notice)
            live.onEvent(cues(start = 110, text = "Adiós"))
            assertNull(live.lines)
            advanceTimeBy(LiveSubtitleCoordinator.FIRST_CUES_TIMEOUT_MS + 1)
            assertNull(live.state.value.notice)
            assertFalse(live.finished(), "the finished subtitle is only listed")
        }
    }
}
