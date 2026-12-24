package org.siloserver.silo.common.remote

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Two simulated players on virtual time. Positions advance only while they really move. */
@OptIn(ExperimentalCoroutinesApi::class)
class LeaderCueTest {
    private inner class Screen(
        private val test: TestScope,
        private var at: Double,
        private var moving: Boolean,
        /** Seconds from Play to a moving picture, and from a seek to a picture. */
        private val release: Double = 0.2,
        private val seek: Double = 0.8,
        private val obeysSpeed: Boolean = true,
        /** What it claims to play at, whatever it does. */
        private val saysSpeed: Double? = null,
    ) {
        private var since = test.currentTime
        private var readyAt = 0L
        private var speed = 1.0
        val seeks = mutableListOf<Double>()
        val speeds = mutableSetOf<Double>()
        val position get() = at + if (moving) (test.currentTime - since).coerceAtLeast(0) / 1_000.0 * speed else 0.0
        private fun settle() { at = position; since = maxOf(since, test.currentTime) }

        fun play() { settle(); moving = true; since = test.currentTime + (release * 1_000).toLong() }
        fun pause() { settle(); moving = false }
        fun jump(to: Double) { settle(); at = to }
        val player = RemotePlayer(
            position = { position },
            ready = { test.currentTime >= readyAt },
            hold = { if (it) pause() else if (!moving) play() },
            speeds = { asked ->
                settle()
                speeds += asked ?: 1.0
                if (obeysSpeed) speed = asked ?: 1.0
            },
            speed = { saysSpeed ?: speed },
            play = { playing, _ -> if (playing) play() else pause() },
            seek = { to, _ -> seeks += to; jump(to); readyAt = test.currentTime + (seek * 1_000).toLong() },
            exit = {},
        )
    }

    private fun TestScope.cue(screen: Screen, leader: Screen, timings: SyncTimings, paused: () -> Boolean = { false }) =
        LeaderCue(screen.player, timings, { currentTime }) { LeaderSample(leader.position, paused()) }

    private fun assertBeside(leader: Screen, screen: Screen, within: Double = 0.15) =
        assertTrue(abs(leader.position - screen.position) <= within, "${screen.position} beside ${leader.position}")

    @Test fun aScreenThatOpenedAheadComesInBesideTheLeader() = runTest {
        val timings = SyncTimings()
        val leader = Screen(this, at = 100.0, moving = true)
        val screen = Screen(this, at = 101.5, moving = false)
        assertEquals(LeaderCue.End.Playing, cue(screen, leader, timings).release(1.0) { screen.play() })
        assertBeside(leader, screen)
        assertTrue(screen.seeks.isEmpty())
        // It learned how long this player needs to get going, and allows for it next time.
        assertTrue(timings.release > 0.1)
        screen.pause()
        screen.jump(leader.position + 2)
        cue(screen, leader, timings).release(1.0) { screen.play() }
        assertBeside(leader, screen, within = 0.06)
    }

    @Test fun aStartThatTookTooLongSeeksAheadAndWaitsAgain() = runTest {
        val leader = Screen(this, at = 100.0, moving = true)
        val screen = Screen(this, at = 97.0, moving = false)
        cue(screen, leader, SyncTimings()).release(1.0) { screen.play() }
        assertEquals(1, screen.seeks.size)
        assertTrue(screen.seeks.single() > 101.0, "it aims past the leader")
        assertBeside(leader, screen)
    }

    @Test fun aPlayerThatNeverLandsInTimeStopsTryingAfterTwoSeeks() = runTest {
        val leader = Screen(this, at = 100.0, moving = true)
        val screen = Screen(this, at = 90.0, moving = false, seek = 9.0)
        assertEquals(LeaderCue.End.Playing, cue(screen, leader, SyncTimings()).release(1.0) { screen.play() })
        assertEquals(2, screen.seeks.size)
    }

    @Test fun aLeaderThatJumpsOrPausesWhileTheScreenWaitsIsNoticed() = runTest {
        val leader = Screen(this, at = 100.0, moving = true)
        val screen = Screen(this, at = 104.0, moving = false)
        var paused = false
        var end: LeaderCue.End? = null
        val job = launch { end = cue(screen, leader, SyncTimings()) { paused }.release(1.0) { screen.play() } }
        advanceTimeBy(1_000)
        leader.jump(300.0)
        job.join()
        assertBeside(leader, screen)

        screen.pause()
        screen.jump(leader.position + 5)
        val waiting = launch { end = cue(screen, leader, SyncTimings()) { paused }.release(1.0) { screen.play() } }
        advanceTimeBy(1_000)
        paused = true
        waiting.join()
        assertEquals(LeaderCue.End.LeaderPaused, end)
        runCurrent()
    }

    @Test fun aSmallGapClosesBySpeedAloneAndEndsAtTheUsualSpeed() = runTest {
        for (gap in listOf(0.4, -0.4, 0.035)) {
            val leader = Screen(this, at = 100.0 + gap, moving = true)
            val screen = Screen(this, at = 100.0, moving = true)
            assertTrue(cue(screen, leader, SyncTimings()).nudge(gap))
            assertBeside(leader, screen, within = 0.015)
            assertEquals(1.0, screen.player.speed())
            assertTrue(screen.seeks.isEmpty())
            assertEquals(2, screen.speeds.size, "one speed to close the gap, then the usual one")
            assertTrue(screen.speeds.all { it in 0.96..1.04 })
        }
    }

    @Test fun aSoundPathThatKeepsItsSpeedIsFoundOut() = runTest {
        val leader = Screen(this, at = 100.4, moving = true)
        assertFalse(cue(Screen(this, at = 100.0, moving = true, obeysSpeed = false), leader, SyncTimings()).nudge(0.4))
        assertTrue(currentTime < 3_000)
    }

    @Test fun aSmallGapThatStaysAsItWasIsNotReportedAsClosed() = runTest {
        for (gap in listOf(0.1, -0.1)) {
            val leader = Screen(this, at = 100.0 + gap, moving = true)
            val screen = Screen(this, at = 100.0, moving = true, saysSpeed = 1.01, obeysSpeed = false)
            assertFalse(cue(screen, leader, SyncTimings()).nudge(gap), "it says it plays faster and does not")
            assertTrue(cue(Screen(this, at = leader.position - gap, moving = true), leader, SyncTimings()).nudge(gap))
        }
    }

    @Test fun aPlayerThatOnlySaysItChangedSpeedIsFoundOutByAGapThatStaysAndNotByNoise() = runTest {
        fun nudge(gap: Double, speed: Double) = LeaderCue(
            RemotePlayer(
                // Readings of a real player wander by some 20 ms.
                position = { 100.0 + currentTime / 1_000.0 * speed + currentTime / 100 % 3 * 0.01 },
                speeds = {}, speed = { 1.01 }, play = { _, _ -> }, seek = { _, _ -> }, exit = {},
            ),
            SyncTimings(), { currentTime },
        ) { LeaderSample(100.0 + gap + currentTime / 1_000.0, paused = false) }
        var works = true
        val stuck = launch { works = nudge(0.3, speed = 1.0).nudge(0.3) }
        stuck.join()
        assertFalse(works)
        assertTrue(currentTime in 3_000..20_000, "judged after $currentTime ms")
        val slowly = launch { works = nudge(0.05 + currentTime * 0.00001, speed = 1.01).nudge(0.05) }
        slowly.join()
        assertTrue(works, "a small gap that closes slowly is no proof")
    }
}
