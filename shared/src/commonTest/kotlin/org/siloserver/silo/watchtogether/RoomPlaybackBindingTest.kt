package org.siloserver.silo.watchtogether

import org.siloserver.silo.model.watchtogether.PartyTransition
import org.siloserver.silo.util.formatEpochMillisRfc3339
import org.siloserver.silo.model.watchtogether.MemberRole
import org.siloserver.silo.model.watchtogether.RoomMember
import org.siloserver.silo.model.watchtogether.RoomPhase
import org.siloserver.silo.model.watchtogether.RoomPlaybackState
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.model.watchtogether.TransportAction
import org.siloserver.silo.model.watchtogether.TransportCommand
import org.siloserver.silo.repository.RoomTransportAuthorization
import org.siloserver.silo.repository.ScheduledTransportCommand
import org.siloserver.silo.repository.WatchTogetherConnectionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoomPlaybackBindingTest {

    private val connection = WatchTogetherConnectionState(generation = 1, epoch = 1, writable = true)

    private fun playing(
        state: RoomPlaybackState = RoomPlaybackState.Playing,
        revision: Long = 3,
        role: MemberRole = MemberRole.Guest,
        selfReady: Boolean = false,
        ignoreWait: Boolean = false,
        paused: Boolean = false,
        anchor: Double = 100.0,
    ) = RoomSnapshot(
        roomId = "room-1",
        phase = RoomPhase.Playing,
        playbackState = state,
        selectionRevision = revision,
        selfRole = role,
        isPaused = paused,
        anchorPositionSeconds = anchor,
        selfIgnoreWait = ignoreWait,
        selfCanControlTransport = role == MemberRole.Host,
        members = listOf(RoomMember(userId = "1", isSelf = true, isReady = selfReady)),
    )

    private class Sent(val kind: String, val position: Double, val paused: Boolean, val commandId: String? = null, val ready: Boolean = false)

    private inner class FakeRoom : RoomPlaybackRoom {
        override val roomSnapshot = MutableStateFlow<RoomSnapshot?>(playing())
        override val connectionState = MutableStateFlow(connection)
        override val roomDeliveryEcho = MutableStateFlow<RoomDeliveryEcho?>(null)
        override val latestTransportCommand = MutableStateFlow<ScheduledTransportCommand?>(null)
        override val clock = MutableStateFlow(RoomClockEstimate(offsetMs = 0L, rttMs = 20L, generation = 0))
        val attaches = mutableListOf<String>()
        val starts = mutableListOf<String>()
        var startDelivered = true
        override suspend fun partyStarted(sessionId: String): Boolean = startDelivered.also { starts += sessionId }
        val sent = mutableListOf<Sent>()
        val requests = mutableListOf<Pair<String, Double?>>()
        var echoAttaches = true

        override suspend fun attachSession(sessionId: String): Boolean {
            attaches += sessionId
            if (echoAttaches) {
                val c = connectionState.value
                roomDeliveryEcho.value = RoomDeliveryEcho(c.generation, c.epoch, sessionId)
            }
            return true
        }
        override suspend fun stateReport(sessionId: String, positionSeconds: Double, isPaused: Boolean, commandId: String?, isReady: Boolean) =
            true.also { sent += Sent(if (isReady) "report_ready" else "report", positionSeconds, isPaused, commandId, isReady) }
        override suspend fun ready(sessionId: String, positionSeconds: Double, isPaused: Boolean, commandId: String?) =
            true.also { sent += Sent("ready", positionSeconds, isPaused, commandId) }
        override suspend fun buffering(sessionId: String, positionSeconds: Double, isPaused: Boolean) =
            true.also { sent += Sent("buffering", positionSeconds, isPaused) }
        override suspend fun checkClockContinuity() = clock.value
        override fun currentTransportAuthorization(): RoomTransportAuthorization? =
            roomSnapshot.value?.let { RoomTransportAuthorization("room-1", 1, 1, 1, it) }
        override suspend fun transportRequestForAuthorization(
            authorization: RoomTransportAuthorization,
            intent: RoomTransportIntent,
            action: String,
            positionSeconds: Double?,
            isPaused: Boolean,
        ) = true.also { requests += action to positionSeconds }
    }

    private class FakePlayer : RoomPlayerPort {
        override val observations = MutableStateFlow(
            RoomPlayerObservation(
                sessionId = "ps-1",
                selectionRevision = 3,
                sourcePositionSeconds = 100.0,
                durationSeconds = 3_000.0,
                playWhenReady = true,
                isPlaying = true,
                state = RoomPlayerState.Ready,
            ),
        )
        val seeks = mutableListOf<Double>()
        val playing = mutableListOf<Boolean>()
        val rates = mutableListOf<Double?>()
        var buffered: (Double) -> Boolean = { true }
        var confirmPlayback: suspend (String) -> Boolean = { true }
        override suspend fun confirmPartyPlayback(sessionId: String) = confirmPlayback(sessionId)

        override fun seekTo(sourceSeconds: Double) {
            seeks += sourceSeconds
        }
        override fun setPlaying(playing: Boolean) {
            this.playing += playing
        }
        override fun setCorrectionRate(rate: Double?) {
            rates += rate
        }
        override fun isBuffered(sourceSeconds: Double) = buffered(sourceSeconds)

        fun update(block: RoomPlayerObservation.() -> RoomPlayerObservation) {
            observations.value = observations.value.block()
        }
    }

    private fun TestScope.bind(room: FakeRoom, player: FakePlayer): RoomPlaybackBinding =
        RoomPlaybackBinding(
            room = room,
            player = player,
            parentScope = backgroundScope,
            monotonicNowMs = { testScheduler.currentTime },
            wallNowMs = { WALL_ORIGIN + testScheduler.currentTime },
        ).also {
            it.start()
            runCurrent()
        }

    private fun TestScope.command(
        room: FakeRoom,
        id: String,
        action: TransportAction,
        position: Double,
        state: RoomPlaybackState,
        executeInMs: Long = 0L,
        revision: Long = 3,
        sessionId: String = "",
    ) {
        room.latestTransportCommand.value = ScheduledTransportCommand(
            command = TransportCommand(
                commandId = id,
                sessionId = sessionId,
                selectionRevision = revision,
                action = action,
                positionSeconds = position,
                executeAt = "",
                playbackState = state,
            ),
            executeAtMs = WALL_ORIGIN + testScheduler.currentTime + executeInMs,
            connection = room.connectionState.value,
        )
    }

    // ---- attach and reports ------------------------------------------------------

    @Test
    fun `reports start only after the server echoes the attached session`() = runTest {
        val room = FakeRoom().apply { echoAttaches = false }
        val player = FakePlayer()
        bind(room, player)
        advanceTimeBy(4_600)
        assertEquals(listOf("ps-1"), room.attaches.distinct())
        assertTrue(room.attaches.size >= 2, "a missing echo never resent the attach")
        assertTrue(room.sent.isEmpty())

        room.roomDeliveryEcho.value = RoomDeliveryEcho(1, 1, "ps-1")
        advanceTimeBy(300)
        assertEquals("report", room.sent.single().kind)
        assertEquals(100.0, room.sent.single().position)
    }

    @Test
    fun `no reports while stalled, seeking, or suspended`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        room.sent.clear()
        for (change in listOf<RoomPlayerObservation.() -> RoomPlayerObservation>(
            { copy(state = RoomPlayerState.Buffering) },
            { copy(state = RoomPlayerState.Ready, seekPending = true) },
            { copy(seekPending = false, suspended = true) },
        )) {
            player.update(change)
            advanceTimeBy(1_600)
            assertTrue(room.sent.none { it.kind == "report" }, "reported during $change")
            room.sent.clear()
        }
    }

    // ---- commands and readiness --------------------------------------------------------

    @Test
    fun `preparation buffers while paused and activates once on an advancing frame`() = runTest {
        val room = FakeRoom()
        room.roomSnapshot.value = playing(state = RoomPlaybackState.Waiting, paused = true, anchor = 0.0).copy(
            upNext = PartyTransition("advance-1", formatEpochMillisRfc3339(WALL_ORIGIN + 10_000)),
        )
        val player = FakePlayer()
        player.update { copy(
            playWhenReady = false, isPlaying = false, sourcePositionSeconds = 0.0, sampledAtMs = 0L,
            preparingParty = true, bufferedAheadSeconds = 0.5,
        ) }
        bind(room, player)
        command(room, "prepare", TransportAction.Pause, 0.0, RoomPlaybackState.Waiting)
        advanceTimeBy(2_000)
        assertTrue(room.sent.isEmpty())
        player.update { copy(bufferedAheadSeconds = 3.1) }
        advanceTimeBy(500)
        assertTrue(room.sent.any { it.kind == "ready" && it.commandId == "prepare" })
        advanceTimeBy(8_000)
        assertTrue(room.sent.none { it.kind == "report" })
        assertFalse(true in player.playing)
        assertTrue(room.starts.isEmpty())

        room.roomSnapshot.value = playing(anchor = 0.0)
        command(room, "release", TransportAction.Play, 0.0, RoomPlaybackState.Playing, executeInMs = 500)
        advanceTimeBy(600)
        assertTrue(player.playing.last())
        assertTrue(room.starts.isEmpty())
        // Play intent can precede the first frame by longer than the normal report hold.
        player.update { copy(playWhenReady = true) }
        advanceTimeBy(4_000)
        assertTrue(room.sent.none { it.kind == "report" })
        // An old player sample cannot prove this command has started the prepared item.
        player.update { copy(isPlaying = true, sourcePositionSeconds = 0.15) }
        advanceTimeBy(250)
        assertTrue(room.starts.isEmpty())
        player.update { copy(sampledAtMs = testScheduler.currentTime, sourcePositionSeconds = 0.4) }
        advanceTimeBy(2_000)
        assertEquals(listOf("ps-1"), room.starts)
        assertTrue(room.sent.any { it.kind == "report" && it.commandId == "release" })
    }

    @Test
    fun `a new mount must advance before a suspended confirmation can report the same session`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        val confirming = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        player.update { copy(preparingParty = true, sampledAtMs = 0L, mountGeneration = 1) }
        player.confirmPlayback = {
            confirming.complete(Unit)
            release.await()
            true
        }
        bind(room, player)
        command(room, "release", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        confirming.await()
        player.update { copy(mountGeneration = 2, isPlaying = false, seekPending = true) }
        release.complete(Unit)
        advanceTimeBy(1_000)
        assertTrue(room.starts.isEmpty())
        player.update { copy(isPlaying = true, seekPending = false, sampledAtMs = testScheduler.currentTime) }
        advanceTimeBy(1_000)
        assertEquals(listOf("ps-1"), room.starts)
    }

    @Test
    fun `confirmed playback notifies each reattached socket once and never crosses membership`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        player.update { copy(preparingParty = true, sampledAtMs = 0L, mountGeneration = 1) }
        var confirmations = 0
        player.confirmPlayback = {
            confirmations++
            player.update { copy(preparingParty = false) }
            true
        }
        bind(room, player)
        command(room, "release", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(1_000)
        assertEquals(listOf("ps-1"), room.starts)

        // A locally accepted write can be lost with the old socket.
        room.echoAttaches = false
        room.connectionState.value = connection.copy(epoch = 2)
        advanceTimeBy(1_000)
        assertEquals(1, room.starts.size)
        room.startDelivered = false
        room.roomDeliveryEcho.value = RoomDeliveryEcho(1, 2, "ps-1")
        runCurrent()
        assertEquals(2, room.starts.size)

        // A transient missing snapshot must preserve the confirmed mount too.
        room.connectionState.value = connection.copy(epoch = 2, writable = false)
        room.roomSnapshot.value = null
        runCurrent()
        room.echoAttaches = true
        room.startDelivered = true
        room.roomSnapshot.value = playing()
        room.connectionState.value = connection.copy(epoch = 3)
        advanceTimeBy(2_000)
        assertEquals(listOf("ps-1", "ps-1", "ps-1"), room.starts)
        assertEquals(1, confirmations)
        room.connectionState.value = connection.copy(generation = 2, epoch = 1)
        advanceTimeBy(1_000)
        assertEquals(3, room.starts.size)
    }

    @Test
    fun `a paused buffer cap relaxes near the deadline only for the current playable mount`() {
        val room = playing(state = RoomPlaybackState.Waiting).copy(
            upNext = PartyTransition("t", formatEpochMillisRfc3339(WALL_ORIGIN + 10_000)),
        )
        val sample = RoomPlayerObservation(state = RoomPlayerState.Ready, sampledAtMs = 5L, bufferedAheadSeconds = 1.0)
        assertFalse(preparationReady(room, sample, WALL_ORIGIN))
        assertTrue(preparationReady(room, sample, WALL_ORIGIN + 9_000))
        assertFalse(preparationReady(room, sample.copy(seekPending = true), WALL_ORIGIN + 10_000))
        assertFalse(preparationReady(room, sample.copy(suspended = true), WALL_ORIGIN + 10_000))
        assertFalse(preparationReady(room, sample.copy(sampledAtMs = null), WALL_ORIGIN + 10_000))
    }

    @Test
    fun `a waiting seek is applied at its execute time and acknowledged once landed`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        room.roomSnapshot.value = playing(state = RoomPlaybackState.Waiting)
        command(room, "cmd-1", TransportAction.Seek, 500.0, RoomPlaybackState.Waiting, executeInMs = 400)
        advanceTimeBy(300)
        assertTrue(player.seeks.isEmpty())

        advanceTimeBy(200)
        assertEquals(listOf(500.0), player.seeks)
        assertEquals(false, player.playing.last())

        // Still landing: no acknowledgement for the old position.
        player.update { copy(seekPending = true) }
        advanceTimeBy(600)
        assertTrue(room.sent.none { it.kind == "ready" })

        player.update { copy(seekPending = false, sourcePositionSeconds = 499.6, playWhenReady = false) }
        advanceTimeBy(300)
        val ready = room.sent.first { it.kind == "ready" }
        assertEquals("cmd-1", ready.commandId)
        assertEquals(499.6, ready.position)
        assertTrue(room.sent.any { it.kind == "report_ready" && it.commandId == "cmd-1" })
    }

    @Test
    fun `readiness retries until a fresh snapshot confirms it`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        // The snapshot current when the command arrives still says ready from an earlier cycle.
        room.roomSnapshot.value = playing(state = RoomPlaybackState.Waiting, selfReady = true)
        command(room, "cmd-2", TransportAction.Pause, 100.0, RoomPlaybackState.Waiting)
        player.update { copy(playWhenReady = false) }
        advanceTimeBy(1_600)
        assertTrue(room.sent.count { it.kind == "ready" } >= 3)

        // The server's acknowledgement arrives as a new snapshot.
        room.roomSnapshot.value = playing(state = RoomPlaybackState.Waiting, selfReady = true, anchor = 100.5)
        advanceTimeBy(300)
        room.sent.clear()
        advanceTimeBy(1_000)
        assertTrue(room.sent.none { it.kind == "ready" })
    }

    @Test
    fun `a guest acknowledges a waiting seek within five seconds and a host within fifteen`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        room.roomSnapshot.value = playing(state = RoomPlaybackState.Waiting)
        command(room, "cmd-g", TransportAction.Seek, 300.0, RoomPlaybackState.Waiting)
        player.update { copy(sourcePositionSeconds = 294.9) }
        advanceTimeBy(1_000)
        assertTrue(room.sent.none { it.kind == "ready" }, "a guest 5.1 s off acknowledged")

        // A rebuilt stream that lands 4.9 s short still acknowledges, naming the seek.
        player.update { copy(sourcePositionSeconds = 295.1) }
        advanceTimeBy(600)
        assertEquals("cmd-g", room.sent.first { it.kind == "ready" }.commandId)
        assertTrue(room.sent.any { it.kind == "report_ready" && it.commandId == "cmd-g" })

        // Beyond the guest gate only the host acknowledges.
        room.sent.clear()
        command(room, "cmd-h", TransportAction.Seek, 400.0, RoomPlaybackState.Waiting)
        player.update { copy(sourcePositionSeconds = 386.0) }
        advanceTimeBy(1_000)
        assertTrue(room.sent.none { it.kind == "ready" })

        room.roomSnapshot.value = playing(state = RoomPlaybackState.Waiting, role = MemberRole.Host)
        advanceTimeBy(300)
        assertEquals("cmd-h", room.sent.first { it.kind == "ready" }.commandId)
    }

    @Test
    fun `a superseded delayed command never executes`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        command(room, "old", TransportAction.Seek, 50.0, RoomPlaybackState.Playing, executeInMs = 2_000)
        advanceTimeBy(100)
        command(room, "new", TransportAction.Seek, 70.0, RoomPlaybackState.Playing, executeInMs = 100)
        advanceTimeBy(3_000)
        assertEquals(listOf(70.0), player.seeks)
    }

    @Test
    fun `commands for another session, revision, or epoch are ignored`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        command(room, "c1", TransportAction.Seek, 10.0, RoomPlaybackState.Playing, sessionId = "someone-else")
        advanceTimeBy(100)
        command(room, "c2", TransportAction.Seek, 20.0, RoomPlaybackState.Playing, revision = 2)
        advanceTimeBy(100)
        room.latestTransportCommand.value = room.latestTransportCommand.value!!.copy(
            command = room.latestTransportCommand.value!!.command.copy(commandId = "c3", selectionRevision = 3),
            connection = connection.copy(epoch = 9),
        )
        advanceTimeBy(100)
        assertTrue(player.seeks.isEmpty())
    }

    @Test
    fun `a waiting command replayed after reconnect executes on the new socket`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        room.roomSnapshot.value = playing(state = RoomPlaybackState.Waiting)
        command(room, "replayed", TransportAction.Seek, 250.0, RoomPlaybackState.Waiting, executeInMs = 400)
        advanceTimeBy(100)
        room.connectionState.value = connection.copy(epoch = 2)
        advanceTimeBy(500)
        assertTrue(player.seeks.isEmpty())

        command(room, "replayed", TransportAction.Seek, 250.0, RoomPlaybackState.Waiting)
        advanceTimeBy(100)
        assertEquals(listOf(250.0), player.seeks)
        player.update { copy(sourcePositionSeconds = 250.0, playWhenReady = false) }
        advanceTimeBy(600)
        assertTrue(room.sent.any { it.kind == "ready" && it.commandId == "replayed" })
    }

    @Test
    fun `a command waits for clock synchronization without using device clock skew`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        val binding = bind(room, player)
        val notices = mutableListOf<RoomPlaybackNotice>()
        backgroundScope.launch { binding.notices.toList(notices) }
        runCurrent()
        room.clock.value = RoomClockEstimate(offsetMs = null, rttMs = null, generation = 1)
        command(room, "no-clock", TransportAction.Play, 200.0, RoomPlaybackState.Playing, executeInMs = -60_000)
        advanceTimeBy(4_000)
        assertTrue(player.seeks.isEmpty(), "a command without a clock sample must not seek using the device time")
        assertTrue(player.playing.none { it }, "playback must wait for a clock sample")
        assertEquals("no-clock", binding.debug.value.pendingCommandId)
        assertEquals(listOf<RoomPlaybackNotice>(RoomPlaybackNotice.ClockUnavailable), notices)

        room.clock.value = RoomClockEstimate(offsetMs = -60_000, rttMs = 20, generation = 1)
        advanceTimeBy(300)
        assertEquals(204.0, player.seeks.single(), 0.4)
        assertEquals(true, player.playing.last())
    }

    // ---- corrections -----------------------------------------------------------------

    /**
     * Keep the playing member [drift] seconds behind a room that started at
     * 100 s at time zero, publishing the position every 50 ms for [forMs].
     */
    private fun TestScope.follow(player: FakePlayer, drift: Double, forMs: Long) {
        repeat((forMs / 50).toInt()) {
            player.update { copy(sourcePositionSeconds = 100.0 + testScheduler.currentTime / 1000.0 - drift) }
            advanceTimeBy(50)
        }
    }

    @Test
    fun `a playing member's drift is nudged without a seek, even when buffered, and settles at exactly 1x`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        player.update { copy(sourcePositionSeconds = 99.0) }
        command(room, "drift", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(50)
        assertEquals(1.04, player.rates.last()!!, 0.0001)
        assertTrue(player.seeks.isEmpty())

        follow(player, drift = 0.0, forMs = 1_500)
        assertNull(player.rates.last())
        assertTrue(player.seeks.isEmpty())
    }

    @Test
    fun `a playing sample is projected forward by its age before deciding`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        advanceTimeBy(1_000)
        // Read 800 ms ago at 99.5: the player is at about 100.3 now, inside the deadband.
        player.update { copy(sourcePositionSeconds = 99.5, sampledAtMs = testScheduler.currentTime - 800) }
        command(room, "play", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(50)
        assertTrue(player.rates.isEmpty(), "nudged from a stale position: ${player.rates}")
        assertTrue(player.seeks.isEmpty())
    }

    @Test
    fun `the drift loop stays frozen while a command is pending, even after the snapshot flips`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        player.update { copy(sourcePositionSeconds = 99.0) }
        command(room, "drift", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(50)
        assertEquals(1.04, player.rates.last()!!, 0.0001)

        command(room, "pause", TransportAction.Pause, 101.5, RoomPlaybackState.Paused, executeInMs = 1_500)
        room.roomSnapshot.value = playing(state = RoomPlaybackState.Paused, paused = true)
        advanceTimeBy(1_000)
        assertEquals(1.04, player.rates.last()!!, 0.0001)

        advanceTimeBy(600)
        assertNull(player.rates.last())
        assertEquals(false, player.playing.last())
    }

    @Test
    fun `a reload that never lands stops blocking the drift loop after thirty seconds`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer().apply { buffered = { false } }
        bind(room, player)
        player.update { copy(sourcePositionSeconds = 50.0) }
        command(room, "r1", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(100)
        assertEquals(1, player.seeks.size)

        advanceTimeBy(29_000)
        assertTrue(player.rates.isEmpty())
        advanceTimeBy(2_000)
        assertEquals(1.04, player.rates.last()!!, 0.0001)

        // The expired reload adds no backoff: the next large correction reloads at once.
        command(room, "r2", TransportAction.Play, 140.0, RoomPlaybackState.Playing)
        advanceTimeBy(100)
        assertEquals(2, player.seeks.size)
    }

    @Test
    fun `a mount that ignores the rate falls back to spaced, backed-off in-place seeks`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        // The engine keeps reporting 1x whatever is asked (tunneling, passthrough).
        player.update { copy(sourcePositionSeconds = 99.0, playbackSpeed = 1.0) }
        command(room, "drift", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(50)
        assertEquals(1.04, player.rates.last()!!, 0.0001)

        follow(player, drift = 2.0, forMs = 1_200)
        assertNull(player.rates.last())
        assertEquals(1, player.seeks.size)
        val firstSeek = player.seeks.single()
        assertTrue(firstSeek in 100.9..101.3, "seeked to $firstSeek")

        // The seek (at about 1 s) left the member as far behind as before: a
        // miss, so the next waits two seconds and aims ahead by the shortfall.
        follow(player, drift = 2.0, forMs = 1_700)
        assertEquals(1, player.seeks.size)
        follow(player, drift = 2.0, forMs = 200)
        assertEquals(2, player.seeks.size)
        assertEquals(100.0 + 3.0 + 2.0, player.seeks.last(), 0.15)
        assertNull(player.rates.last(), "nudged again on a mount without rate support")

        // A command's nudge becomes an in-place seek too.
        follow(player, drift = 0.0, forMs = 100)
        player.update { copy(sourcePositionSeconds = sourcePositionSeconds - 2.0) }
        command(room, "again", TransportAction.Play, 100.0 + testScheduler.currentTime / 1000.0, RoomPlaybackState.Playing)
        advanceTimeBy(50)
        assertEquals(3, player.seeks.size)
        assertNull(player.rates.last())
    }

    /**
     * Advance the playhead at [speed] for [forMs], sampling the engine every
     * 200 ms with its timestamp, as the TV sampler does. The engine reports
     * whatever correction rate was last asked for.
     */
    private fun TestScope.advance(player: FakePlayer, speed: Double, forMs: Long) {
        repeat((forMs / 200).toInt()) {
            advanceTimeBy(200)
            player.update {
                copy(
                    sourcePositionSeconds = sourcePositionSeconds + 0.2 * speed,
                    sampledAtMs = testScheduler.currentTime,
                    playbackSpeed = player.rates.lastOrNull() ?: 1.0,
                )
            }
        }
    }

    @Test
    fun `a nudge the playhead follows keeps nudging`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        player.update { copy(sourcePositionSeconds = 98.0, sampledAtMs = testScheduler.currentTime, playbackSpeed = 1.0) }
        command(room, "drift", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(50)
        assertEquals(1.04, player.rates.last()!!, 0.0001)

        // Twelve seconds at the asked rate: the drift closes as it should.
        advance(player, speed = 1.04, forMs = 12_000)
        assertEquals(1.04, player.rates.last()!!, 0.0001)
        assertTrue(player.seeks.isEmpty(), "a healthy player fell back to seeks: ${player.seeks}")
    }

    @Test
    fun `a player that reports the rate but cannot keep up falls back to in-place seeks`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        player.update { copy(sourcePositionSeconds = 98.0, sampledAtMs = testScheduler.currentTime, playbackSpeed = 1.0) }
        command(room, "drift", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(50)
        assertEquals(1.04, player.rates.last()!!, 0.0001)

        // The engine says 1.04x but the playhead advances at 1.01x: too slow
        // a device. Not judged before five seconds of samples.
        advance(player, speed = 1.01, forMs = 4_800)
        assertEquals(1.04, player.rates.last()!!, 0.0001)
        assertTrue(player.seeks.isEmpty())

        advance(player, speed = 1.01, forMs = 2_400)
        assertNull(player.rates.last())
        assertEquals(1, player.seeks.size, "the drift was never corrected")
    }

    @Test
    fun `a member buffering toward play reloads a large gap through the budget`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer().apply { buffered = { false } }
        bind(room, player)
        player.update { copy(sourcePositionSeconds = 50.0, isPlaying = false, state = RoomPlayerState.Buffering) }
        command(room, "r1", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(100)
        assertEquals(1, player.seeks.size)

        command(room, "r2", TransportAction.Play, 110.0, RoomPlaybackState.Playing)
        advanceTimeBy(100)
        assertEquals(1, player.seeks.size, "an unpaced rebuild while buffering toward play")

        // Still buffering when the superseded reload's ten-second backoff
        // ends: the held correction runs, aimed at where the room is now.
        advanceTimeBy(9_000)
        assertEquals(1, player.seeks.size)
        advanceTimeBy(1_500)
        assertEquals(2, player.seeks.size, "the held correction never ran while buffering")
        assertTrue(player.seeks.last() >= 119.0, "aimed at ${player.seeks.last()}")

        // An explicit seek is never delayed by the budget.
        command(room, "s", TransportAction.Seek, 400.0, RoomPlaybackState.Playing)
        advanceTimeBy(100)
        assertEquals(400.0, player.seeks.last())
    }

    @Test
    fun `a host's stale sample after its own pause never reports the pause as playing`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        room.roomSnapshot.value = playing(role = MemberRole.Host)
        advanceTimeBy(100)
        command(room, "pause", TransportAction.Pause, 100.0, RoomPlaybackState.Paused)
        // The engine sample still says playing.
        advanceTimeBy(2_000)
        assertTrue(
            room.sent.none { it.kind == "report" && it.commandId == "pause" && !it.paused },
            "a report named the pause with the old play state",
        )

        player.update { copy(playWhenReady = false, isPlaying = false) }
        advanceTimeBy(1_600)
        val named = room.sent.filter { it.kind == "report" && it.commandId == "pause" }
        assertTrue(named.isNotEmpty())
        assertTrue(named.all { it.paused })
    }

    @Test
    fun `a player that never shows the command's state reports again without naming it`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        command(room, "pause", TransportAction.Pause, 100.0, RoomPlaybackState.Paused)
        advanceTimeBy(4_000)
        val reports = room.sent.filter { it.kind == "report" }
        assertTrue(reports.isNotEmpty(), "reports never resumed")
        assertTrue(reports.none { it.commandId == "pause" })
    }

    // ---- buffering and catching up ------------------------------------------------------

    @Test
    fun `a stall under two seconds stays local and a longer one is reported once`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        player.update { copy(state = RoomPlayerState.Buffering) }
        advanceTimeBy(1_500)
        player.update { copy(state = RoomPlayerState.Ready) }
        advanceTimeBy(300)
        assertTrue(room.sent.none { it.kind == "buffering" })

        player.update { copy(state = RoomPlayerState.Buffering) }
        advanceTimeBy(5_000)
        assertEquals(1, room.sent.count { it.kind == "buffering" })
    }

    @Test
    fun `a viewer the room left behind acknowledges recovery until it is ready`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        val binding = bind(room, player)
        room.roomSnapshot.value = playing(ignoreWait = true)
        player.update { copy(state = RoomPlayerState.Buffering) }
        advanceTimeBy(600)
        assertTrue(binding.catchingUp.value)
        assertTrue(room.sent.none { it.kind == "ready" })

        player.update { copy(state = RoomPlayerState.Ready) }
        advanceTimeBy(1_100)
        assertTrue(room.sent.count { it.kind == "ready" } >= 2)

        room.roomSnapshot.value = playing(selfReady = true)
        advanceTimeBy(300)
        room.sent.clear()
        advanceTimeBy(1_000)
        assertTrue(room.sent.none { it.kind == "ready" })
        assertFalse(binding.catchingUp.value)
    }

    @Test
    fun `ending a local suspension re-attaches so the room resends its position`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        player.update { copy(suspended = true, playWhenReady = false) }
        advanceTimeBy(600)
        player.update { copy(suspended = false) }
        advanceTimeBy(600)
        assertEquals(2, room.attaches.size)
    }

    // ---- user intents -----------------------------------------------------------------

    @Test
    fun `a guest seek is denied locally and never sent`() = runTest {
        val room = FakeRoom()
        val binding = bind(room, FakePlayer())
        val notices = mutableListOf<RoomPlaybackNotice>()
        backgroundScope.launch { binding.notices.toList(notices) }
        runCurrent()

        assertEquals(RoomTransportResult.Denied, binding.requestSeek(20.0))
        runCurrent()
        assertTrue(room.requests.isEmpty())
        assertEquals(listOf<RoomPlaybackNotice>(RoomPlaybackNotice.Denied(RoomTransportIntent.Seek)), notices)
    }

    @Test
    fun `permitted requests go to the room and never touch the player`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        val binding = bind(room, player)
        room.roomSnapshot.value = playing(role = MemberRole.Host)
        assertEquals(RoomTransportResult.Sent, binding.requestSeek(250.0))
        assertEquals(RoomTransportResult.Sent, binding.requestPlayPause(pause = true))
        runCurrent()
        assertEquals(listOf<Pair<String, Double?>>("seek" to 250.0, "pause" to 100.0), room.requests)
        assertTrue(player.seeks.isEmpty())
        assertTrue(player.playing.isEmpty())
    }

    @Test
    fun `an earlier skip's seek landing leaves the newer target pending`() = runTest {
        val room = FakeRoom()
        val binding = bind(room, FakePlayer())
        room.roomSnapshot.value = playing(role = MemberRole.Host)
        binding.requestSeek(binding.relativeSeekOrigin(100.0) + 10.0)
        binding.requestSeek(binding.relativeSeekOrigin(100.0) + 10.0)
        runCurrent()
        // The room's seek for the first skip arrives after the second request.
        command(room, "first", TransportAction.Seek, 110.0, RoomPlaybackState.Waiting, executeInMs = 200)
        advanceTimeBy(300)
        assertEquals(120.0, binding.pendingSeekSeconds.value)
        binding.requestSeek(binding.relativeSeekOrigin(110.0) + 10.0)
        runCurrent()
        assertEquals(listOf<Pair<String, Double?>>("seek" to 110.0, "seek" to 120.0, "seek" to 130.0), room.requests)

        command(room, "second", TransportAction.Seek, 120.0, RoomPlaybackState.Waiting, executeInMs = 200)
        advanceTimeBy(300)
        assertEquals(130.0, binding.pendingSeekSeconds.value)
        command(room, "third", TransportAction.Seek, 130.0, RoomPlaybackState.Waiting, executeInMs = 200)
        advanceTimeBy(300)
        assertNull(binding.pendingSeekSeconds.value)
    }

    @Test
    fun `an unanswered pending seek expires after five seconds and a disconnect clears it`() = runTest {
        val room = FakeRoom()
        val binding = bind(room, FakePlayer())
        room.roomSnapshot.value = playing(role = MemberRole.Host)
        binding.requestSeek(130.0)
        advanceTimeBy(4_800)
        assertEquals(130.0, binding.pendingSeekSeconds.value)
        advanceTimeBy(500)
        assertNull(binding.pendingSeekSeconds.value)

        binding.requestSeek(140.0)
        room.connectionState.value = connection.copy(writable = false)
        advanceTimeBy(300)
        assertNull(binding.pendingSeekSeconds.value)
    }

    @Test
    fun `leaving the playing phase stops corrections at 1x`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer().apply { buffered = { false } }
        bind(room, player)
        player.update { copy(sourcePositionSeconds = 99.0) }
        command(room, "d", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(50)
        room.roomSnapshot.value = playing().copy(phase = RoomPhase.Lobby)
        advanceTimeBy(300)
        assertNull(player.rates.last())
    }

    @Test
    fun `a room play never resumes a locally suspended player`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        player.update { copy(suspended = true, playWhenReady = false) }
        command(room, "play", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(100)
        assertTrue(player.playing.none { it })
    }

    @Test
    fun `a command during a mount waits for it and still advances a late play`() = runTest {
        val room = FakeRoom()
        val player = FakePlayer()
        bind(room, player)
        player.update { copy(seekPending = true, sourcePositionSeconds = 20.0) }
        command(room, "after-mount", TransportAction.Play, 100.0, RoomPlaybackState.Playing)
        advanceTimeBy(1_000)
        assertTrue(player.seeks.isEmpty())

        player.update { copy(seekPending = false) }
        advanceTimeBy(300)
        assertEquals(101.0, player.seeks.single(), 0.4)
        assertEquals(true, player.playing.last())
    }

    private companion object {
        const val WALL_ORIGIN = 1_790_000_000_000L
    }
}
