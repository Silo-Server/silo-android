package org.siloserver.silo.playback.theme

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.catalog.ThemeSelection
import org.siloserver.silo.model.catalog.ThemeTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ThemeMusicCoordinatorTest {

    private class Audio(var loop: Boolean) : ThemeAudio {
        override var volume = 0f
        var released = false
        override fun setLooping(loop: Boolean) { this.loop = loop }
        override fun play() = Unit
        override fun pause() = Unit
        override fun release() { released = true }
    }

    private class Harness(scope: TestScope) {
        val grants = mutableListOf<String>()
        val audios = mutableListOf<Audio>()
        var capabilityReads = 0
        var capabilityGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val coordinator = ThemeMusicCoordinator(
            scope = scope.backgroundScope,
            player = ThemeMusicPlayer(
                scope = scope.backgroundScope,
                grant = { owner, theme -> grants += "$owner/$theme"; ThemeGrant("https://server/$theme", converted = false) },
                createAudio = { _, loop, _ -> Audio(loop).also { audios += it } },
            ),
            capability = {
                capabilityReads += 1
                // A read that does not observe cancellation, as a blocking client might.
                capabilityGate?.let { gate -> kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() } }
                true
            },
            otherAudioActive = { false },
            timeSource = scope.testScheduler.timeSource,
        )
    }

    private val heat = ThemeSelection("movie:heat", listOf(ThemeTrack("7")))

    @Test
    fun playbackStartingEndsAPausedThemeSoReturningStartsOver() = runTest {
        val h = Harness(this)
        val page = Any()
        h.coordinator.setPreferences(enabled = true, loop = false)
        h.coordinator.show(page, heat)
        runCurrent()
        h.coordinator.hide(page) // the player route covers the page
        advanceTimeBy(500)
        h.coordinator.interrupt() // the video session starts
        assertTrue(h.audios.last().released)
        h.coordinator.show(page, heat) // back out of the player at once
        runCurrent()
        assertEquals(2, h.grants.size)
    }

    @Test
    fun aCapabilityAnswerForThePreviousIdentityIsDiscarded() = runTest {
        val h = Harness(this)
        h.capabilityGate = kotlinx.coroutines.CompletableDeferred()
        h.coordinator.setPreferences(enabled = true, loop = false)
        h.coordinator.show(Any(), heat)
        runCurrent()
        h.coordinator.reset() // the profile changed while the read was in flight
        h.capabilityGate!!.complete(Unit)
        h.capabilityGate = null
        runCurrent()
        assertTrue(h.grants.isEmpty(), "the previous identity's answer must not start a theme")
        h.coordinator.show(Any(), heat)
        runCurrent()
        assertEquals(2, h.capabilityReads, "the new identity asks again")
    }
}
