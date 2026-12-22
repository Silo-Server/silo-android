package org.siloserver.silo.common.remote

import android.os.SystemClock
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.time.Duration
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.siloserver.silo.common.player.AudioOutput
import org.siloserver.silo.common.player.AudioOutputPath
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.StartParams
import org.siloserver.silo.common.player.testSequencedPlayback
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.model.playback.PlaybackSessionResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.SiloDeviceMetadata
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.RemoteCommand
import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemoteOperation
import org.siloserver.silo.network.apiv2.RemotePresence
import org.siloserver.silo.network.apiv2.RemoteReceipt
import org.siloserver.silo.network.apiv2.RemoteResponse
import org.siloserver.silo.network.apiv2.RemoteSnapshot
import org.siloserver.silo.network.apiv2.RemoteStart
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PlaybackRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The server's clock runs like this device's, from another start. */
private fun serverNow() = 1_800_000_000_000 + SystemClock.elapsedRealtime()

/** Drives [RemoteDevices] against an in-memory server, on virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RemoteDevicesTest {
    private val self = RemoteDevice("me", "Bedroom", "android_tv", "mine", "e1", "7", 100.0, groupId = "g")
    private val leader = RemoteDevice("lead", "Living Room", "android_tv", "theirs", "e1", "7", 100.0, groupId = "g", leader = true)
    private val idle = RemoteDevice("idle", "Kitchen", "android_tv")

    @Test fun aFollowerThatPausesFirstIsNotResumedByTheLeadersOldState() = remote {
        val command = command("pause", session = "mine", paused = true)
        server.publish(commands = listOf(command))
        settle()
        assertEquals("applied", server.replies.single().result)
        // The leader has not answered yet, so its old state is still what this server knows.
        server.publish(commands = emptyList())
        settle()
        assertTrue(player.frame.value.paused, "a stale sample undid the group's pause")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        server.publish()
        settle()
        assertFalse(player.frame.value.paused, "a lasting difference is still corrected")
    }

    @Test fun aSleepTimerSilencesThisPlayerWhenTheGroupCannotPause() = remote {
        server.operationError = "conflict"
        val slept = async { devices.pauseForSleep() }
        advanceTimeBy(12_000)
        assertTrue(slept.isCompleted, "the timer waits only briefly for the group")
        assertFalse(slept.await())
        assertEquals(3, server.operations.count { it.action == "pause" })
        player.play(false)
        repeat(3) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            server.publish(devices = listOf(self.copy(paused = true), leader.copy(position = 100.0 + it)))
            settle()
        }
        assertTrue(player.frame.value.paused, "the leader resumed a sleeping screen")
        assertTrue(player.seeks.isEmpty())
        // A lost connection restarts the player where it was, still paused, on a new session.
        player.show { it.copy(session = null, presented = false) }
        player.show { it.copy(session = "mine-2", presented = true) }
        val restarted = self.copy(sessionId = "mine-2")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        server.publish(devices = listOf(restarted.copy(paused = true), leader.copy(position = 150.0)))
        settle()
        assertTrue(player.frame.value.paused, "a restart woke a sleeping screen")
        // The viewer wakes up and presses Play.
        player.play(true)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        server.publish(devices = listOf(restarted, leader.copy(position = 200.0)))
        settle()
        assertEquals(1, player.seeks.size, "it catches up with the group again")
    }

    @Test fun onlyAPersonsPlayPauseOrSeekCountsAsSomeoneWatching() = remote {
        fun activity() = player.byViewer.toList().also { player.byViewer.clear() }
        server.publish(devices = listOf(self, leader.copy(position = 200.0, paused = true)))
        settle()
        assertEquals(listOf("pause" to false, "seek" to false), activity(), "catching up with the leader")
        server.publish(commands = listOf(command("play", session = "mine")))
        settle()
        server.publish(commands = listOf(command("seek", session = "mine")))
        settle()
        assertEquals(listOf("play" to true, "seek" to true), activity(), "pressed on any screen of the group")

        server.publish(devices = listOf(self.idleCopy(), leader))
        player.close()
        settle()
        activity()
        // The server matches a late screen to the group as it takes the answer to its start.
        server.afterReply = listOf(command("pause", session = "new", paused = true))
        server.publish(commands = listOf(command("start", operationAction = "add")))
        settle()
        player.show { it.copy(presented = true) }
        advanceTimeBy(8_000)
        assertEquals(listOf("play" to false, "pause" to false), activity())
        server.publish(commands = listOf(command("play", session = "new")))
        settle()
        assertEquals(listOf("play" to true), activity())
    }

    @Test fun loadingTheNextEpisodeInPlaceNeverLooksLikeLeavingTheGroup() = remote {
        server.synced.clear()
        val yield = command("yield", session = "mine", operationAction = "next")
        player.show { it.copy(advancing = true) }
        server.publish(commands = listOf(yield))
        settle()
        player.show { it.copy(session = null, presented = false) }
        advanceTimeBy(8_000)
        assertTrue(server.synced.none { it.sessionId == null }, "the server would drop this screen from the group")
        assertTrue(server.replies.isEmpty(), "the yield names an episode this player already left")
        assertEquals(0, player.exits)
        player.show { it.copy(content = "e2", file = 8, session = "mine-2", presented = true, position = 0.0) }
        player.show { it.copy(advancing = false) }
        settle()
        assertEquals("mine-2", server.synced.last().sessionId)
    }

    @Test fun aScreenThatAsksWhetherSomebodyStillWatchesStaysThereWhenTheOthersGoOn() = remote {
        player.asksIfWatching = true
        server.publish(commands = listOf(command("yield", session = "mine", operationAction = "next")))
        settle()
        assertEquals("failed", server.replies.single().result)
        assertEquals(0, player.exits, "the question stays on screen")
        assertTrue(opened.isEmpty())
        server.publish(devices = listOf(self, leader.copy(contentId = "e2", fileId = "8", position = 0.0)))
        server.synced.clear()
        advanceTimeBy(12_000)
        assertTrue(server.synced.isNotEmpty())
        assertTrue(server.synced.all { it.sessionId == null }, "it has left the group")
        // Somebody answers it.
        player.asksIfWatching = false
        player.show { it.copy(content = "e2", file = 8, session = "mine-2", position = 0.0) }
        settle()
        assertEquals("mine-2", server.synced.last().sessionId)
    }

    @Test fun aSleepTimerHoldsAPlayerThatRestartsAtThatMoment() = remote {
        // Its new session is not in the roster yet, so the group cannot be asked to pause.
        player.show { it.copy(session = "mine-2") }
        val slept = async { devices.pauseForSleep() }
        advanceTimeBy(1)
        assertFalse(slept.await())
        player.play(false)
        server.publish(devices = listOf(self.copy(sessionId = "mine-2", paused = true), leader.copy(position = leaderNow())))
        advanceTimeBy(10_000)
        assertTrue(player.frame.value.paused, "the leader resumed a sleeping screen")
    }

    @Test fun aJoiningScreenNeverComesInBesideAnotherGroupOnTheSameEpisode() {
        val source = RemoteDevice("office", "Office", "android_tv", "o", "e1", "7", 100.0)
        val others = leader.copy(position = 2_000.0)
        val namesake = others.copy(name = "Office")
        for (roster in listOf(listOf(source, others), listOf(namesake, source), listOf(others), listOf(namesake))) remote {
            server.publish(devices = listOf(self.idleCopy()) + roster)
            player.close()
            settle()
            server.publish(commands = listOf(command("start", operationAction = "add").copy(sourceName = "Office")))
            advanceTimeBy(200)
            assertTrue(opened.single().position in 100.0..115.0, "opened at ${opened.single().position} with ${roster.map { it.name to it.position }}")
        }
    }

    @Test fun nextPressedTwiceOpensTheNewestEpisodeOnThePermissionTheYieldGave() = remote(tv = false) {
        val operation = UUID.randomUUID().toString()
        lifecycle.adoptActiveSession(params, session("mine"))
        player.autoAdvances = 2
        fun restore(content: String, file: String) =
            command("restore", content = content, file = file, operationAction = "next", operation = operation)
        server.afterReply = listOf(restore("e2", "8"))
        server.publish(commands = listOf(command("yield", session = "mine", operationAction = "next", operation = operation)))
        settle()
        assertEquals("ended", server.replies.single().result)
        assertEquals("e2", opened.single().contentId)
        assertNull(devices.state.value.status(), "the player that opens shows its own progress")
        server.publish(commands = listOf(restore("e3", "9")))
        settle()
        assertEquals(listOf("e2", "e3"), opened.map { it.contentId })
        assertEquals(listOf(3, 3), opened.map { it.autoAdvances }, "nobody touched this screen in between")
        assertEquals(2, player.exits, "the old episode and the unfinished one both closed")
        assertEquals(1, server.replies.size, "nothing is said about a command that was replaced")
    }

    @Test fun aPlayerThatNeverStartsClosesInTimeForTheSourceToBeRestored() = remote {
        server.publish(devices = listOf(self.idleCopy(), leader))
        player.close()
        settle()
        val began = currentTime
        server.publish(commands = listOf(command("start", operationAction = "move")))
        server.replied.first { it > 0 }
        assertEquals("failed", server.replies.single().result)
        assertEquals(1, opened.size)
        assertEquals(1, player.exits)
        val waited = currentTime - began
        assertTrue(waited in 60_000..86_000, "reported after $waited ms of 90 seconds")
    }

    @Test fun aStartTheServerDoesNotAcceptIsReportedAsFailedSoTheSourceComesBack() = remote {
        server.publish(devices = listOf(self.idleCopy(), leader))
        player.close()
        settle()
        // The player restarted before its first frame, so it plays another attempt than the assigned one.
        server.refuses = "started"
        server.publish(commands = listOf(command("start", operationAction = "move")))
        settle()
        player.show { it.copy(presented = true) }
        advanceTimeBy(5_000)
        assertEquals(listOf("started", "failed"), server.replies.map { it.result })
        assertEquals(1, player.exits)
    }

    @Test fun aStartTakenBackWhileThePlayerLoadsEndsItProperlyWhenItHasAStream() = remote {
        server.publish(devices = listOf(self.idleCopy(), leader))
        player.close()
        settle()
        server.publish(commands = listOf(command("start", operationAction = "add")))
        settle()
        lifecycle.adoptActiveSession(params, session("new"))
        // The room was switched off again. The server knows this screen took a stream.
        server.publish(commands = listOf(command("stop", session = "new", operationAction = "remove")))
        settle()
        assertEquals(listOf("ended" to "new"), server.replies.map { it.result to it.sessionId })
        assertEquals(1, player.exits)

        // Taken back before that, there is nothing to say.
        server.replies.clear()
        server.publish(commands = listOf(command("start", operationAction = "add")))
        settle()
        server.publish(commands = emptyList())
        settle()
        assertEquals(2, opened.size)
        assertEquals(2, player.exits)
        assertTrue(server.replies.isEmpty())
        assertNull(devices.state.value.failure)
    }

    @Test fun aLeaderThatIsSwitchedOffDoesNotPauseTheOthersOnItsWayOut() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        lifecycle.adoptActiveSession(params, session("mine"))
        server.synced.clear()
        stopTakesMs = 400
        server.publish(commands = listOf(command("stop", session = "mine", operationAction = "remove")))
        settle()
        assertEquals("ended", server.replies.single().result)
        assertTrue(server.synced.none { it.paused == true }, "the others would follow it")
        assertTrue(server.synced.any { it.sessionId == null })
    }

    @Test fun switchingTheLeaderOffHereIgnoresWhatItReportsLast() = remote {
        server.holdOperations = true
        devices.control(leader)
        devices.turn(leader.id, false)
        settle()
        // Another app's TV does report the pause.
        server.publish(devices = listOf(self, leader.copy(paused = true)))
        settle()
        server.publish(devices = listOf(self.copy(groupId = null)))
        server.finish("remove", "completed")
        settle()
        assertFalse(player.frame.value.paused)
    }

    @Test fun aSourceThatCouldNotStopSaysWhyItsPlayerClosed() = remote {
        // The lifecycle owns no session here, so the stop has no receipt.
        server.publish(commands = listOf(command("yield", session = "mine", operationAction = "move")))
        settle()
        assertEquals("failed", server.replies.single().result)
        assertEquals(1, player.exits)
        assertEquals(RemoteStatus.Failed(RemoteFailure("failed", everywhere = true)), devices.state.value.status())
    }

    @Test fun controlsStayUsableWhileAScreenJoinsAndStopEverywhereEndsTheWait() = remote {
        server.holdOperations = true
        devices.control(leader)
        devices.turn(idle.id, true)
        settle()
        assertEquals(RemoteStatus.Joining, devices.state.value.status())
        devices.toggle(leader)
        assertTrue(devices.state.value.isPaused(leader), "the tap shows at once")
        settle()
        assertEquals(listOf("add", "pause"), server.operations.map { it.action })
        devices.stopEverywhere()
        settle()
        assertEquals("stop_all", server.operations.last().action)
        server.finish("stop_all", "completed")
        server.finish("add", "failed", reason = "cancelled")
        settle()
        assertNull(devices.state.value.stopping)
        assertTrue(devices.state.value.rooms.joining.isEmpty())
        assertNull(devices.state.value.failure, "the viewer asked for this")

        // A screen that is still leaving makes the server refuse for a moment.
        server.holdOperations = false
        server.operationError = "conflict"
        devices.stopEverywhere()
        settle()
        assertNull(devices.state.value.failure)
        server.operationError = null
        settle()
        assertEquals("stop_all", server.operations.last().action)
        assertNull(devices.state.value.stopping)
        assertNull(devices.state.value.failure)
    }

    @Test fun aSkippedScreenIsNamedOnceAndForgotten() = remote {
        server.holdOperations = true
        devices.control(leader)
        devices.turn(idle.id, true)
        settle()
        server.finish("add", "completed", skipped = listOf("Kitchen"))
        settle()
        val failure = assertNotNull(devices.state.value.failure)
        assertEquals(listOf("Kitchen"), failure.skipped)
        assertTrue(failure.everywhere)
        advanceTimeBy(9_000)
        assertNull(devices.state.value.failure, "an old error must not greet the next picker")
    }

    @Test fun aMoveBetweenOtherScreensReportsWhereTheSessionWent() = remote {
        server.holdOperations = true
        val moved = async { devices.moves.first() }
        val source = RemoteDevice("tv", "Office", "tvos", "office", "m", "1", 5.0)
        server.publish(devices = listOf(self.idleCopy(), source, idle))
        settle()
        devices.control(source)
        devices.playOnly(idle.id)
        settle()
        val playing = idle.copy(sessionId = "kitchen", contentId = "m", fileId = "1")
        server.publish(devices = listOf(self.idleCopy(), source.idleCopy(), playing))
        server.finish("move", "completed")
        settle()
        assertEquals(RemoteMove("office", playing), moved.await())
    }

    @Test fun aServerThatTurnsRemoteOffIsLeftAloneUntilCapabilitiesAreReadAgain() = remote {
        server.syncError = "capability_disabled"
        server.publish()
        advanceTimeBy(60_000)
        assertNull(devices.state.value.roster)
        val asked = server.synced.size
        player.show { it.copy(paused = true) }
        advanceTimeBy(120_000)
        assertEquals(asked, server.synced.size)
        assertNull(devices.routeGroupToggle("mine", paused = true), "the player controls itself again")
    }

    @Test fun anAddedTvStartsAheadOfTheOthersAndPlaysWhenTheyReachIt() = remote {
        assertEquals(listOf("direct_start"), server.synced.last().features)
        server.publish(devices = listOf(self.idleCopy(), leader))
        player.close()
        settle()
        val start = command("start", operationAction = "add")
        server.publish(commands = listOf(start))
        settle()
        val opening = opened.single()
        assertTrue(opening.paused, "it stands still until the others arrive")
        val behindAtOpen = opening.position - leaderNow()
        assertTrue(behindAtOpen in 3.0..5.5, "opened $behindAtOpen s ahead after 1.6 s")
        player.show { it.copy(presented = true) }
        advanceTimeBy(500)
        assertTrue(player.frame.value.paused)
        assertTrue(server.replies.isEmpty(), "nothing plays yet, so nothing has started")
        assertTrue(devices.state.value.isCueing(start.playbackAttemptId), "the joining screen stays up")
        server.replied.first { it > 0 }
        assertEquals("started", server.replies.single().result)
        assertFalse(player.frame.value.paused)
        val gap = player.position() - leaderNow()
        assertTrue(abs(gap) < 0.15, "$gap s apart")
        assertFalse(devices.state.value.isCueing(start.playbackAttemptId))
        assertTrue(player.seeks.isEmpty())
    }

    @Test fun aTvThatIsBusyRefusesADirectStartAtOnceButStillFailsAMove() = remote {
        server.publish(commands = listOf(command("start", operationAction = "add")))
        settle()
        assertEquals("declined", server.replies.single().result)
        assertEquals(0, player.exits)
        server.publish(commands = listOf(command("start", operationAction = "move")))
        settle()
        assertEquals("failed", server.replies.last().result)
        assertTrue(opened.isEmpty())
    }

    @Test fun aTvThatIsAheadStandsStillWithoutPausingAndIsFreedWhenItBecomesTheLeader() = remote {
        player.show { it.copy(position = leaderNow() + 1.3) }
        advanceTimeBy(800)
        assertTrue(player.held)
        assertFalse(player.frame.value.paused, "nobody paused it")
        assertTrue(player.seeks.isEmpty())
        server.synced.clear()
        advanceTimeBy(2_000)
        assertFalse(player.held)
        assertTrue(abs(player.position() - leaderNow()) < 0.15)
        assertTrue(abs(server.synced.last().position!! - leaderNow()) < 2, "the server hears at once that it caught up")

        advanceTimeBy(20_000)
        // Nothing new from the server: it notices by itself.
        player.drift(1.2)
        advanceTimeBy(900)
        assertTrue(player.held)
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        advanceTimeBy(100)
        assertFalse(player.held, "it leads now, and nobody else would free it")
    }

    @Test fun aScreenThatLostItsSoundIsLeftAloneAndCatchesUpOnceItPlaysAgain() = remote {
        player.interrupted = true
        val stood = player.position()
        advanceTimeBy(20_000)
        assertEquals(stood, player.position(), "nothing may start it again")
        assertTrue(player.seeks.isEmpty())
        assertEquals(0, player.holds)
        // The others go by what this screen says, and nobody paused.
        server.publish(devices = listOf(self, leader.copy(position = leaderNow())))
        settle()
        assertTrue(server.synced.none { it.paused == true })
        val said = server.synced.last()
        assertTrue(abs(said.position!! + (serverNow() - said.sampledAtMs!!) / 1_000.0 - leaderNow()) < 0.1, "it reports where its group is")

        player.interrupted = false
        advanceTimeBy(6_000)
        assertTrue(abs(player.position() - leaderNow()) < 0.15)
    }

    @Test fun aPlayerWithNobodyElseOnlyEverSaysWhereItReallyIs() = remote {
        lifecycle.adoptActiveSession(params, session("mine"))
        val alone = self.copy(groupId = null)
        val elsewhere = leader.copy(groupId = null, contentId = "other")
        // It loses its sound while it watches alone.
        server.publish(devices = listOf(alone, elsewhere, idle))
        settle()
        player.interrupted = true
        val stood = player.position()
        server.synced.clear()
        advanceTimeBy(30_000)
        server.publish()
        settle()
        assertTrue(server.synced.isNotEmpty())
        assertTrue(server.synced.all { it.position == stood }, "${server.synced.map { it.position }} but it stands at $stood")
        // Moving the title takes it from where it stands, and that is what the viewer has seen.
        server.publish(commands = listOf(command("yield", session = "mine", operationAction = "move")))
        settle()
        assertEquals(stood, server.replies.single().position)
        assertEquals(stood, saved.last())
    }

    @Test fun aPlayerThatLeavesItsGroupWithoutSoundSaysWhereItReallyIsAgain() = remote {
        player.interrupted = true
        val stood = player.position()
        advanceTimeBy(20_000)
        server.publish(devices = listOf(self.copy(groupId = null), leader.copy(groupId = null), idle))
        settle()
        server.synced.clear()
        server.publish()
        advanceTimeBy(5_000)
        assertTrue(server.synced.isNotEmpty())
        assertTrue(server.synced.all { it.position == stood }, "${server.synced.map { it.position }} but it stands at $stood")
    }

    @Test fun aLeaderWithoutSoundThatIsPausedStopsWhereTheOthersAre() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        settle()
        player.interrupted = true
        advanceTimeBy(20_000)
        server.publish(commands = listOf(command("pause", session = "mine", paused = true).copy(position = 124.0)))
        advanceTimeBy(1_000)
        assertTrue(player.frame.value.paused)
        assertEquals(124.0, player.position(), "the others would come back to where it lost its sound")
        assertEquals(124.0, server.synced.last().position)
    }

    @Test fun aLeaderThatLostItsSoundGoesBackToWhereTheOthersAre() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        settle()
        val began = player.position()
        player.interrupted = true
        advanceTimeBy(30_000)
        player.interrupted = false
        advanceTimeBy(1_500)
        assertTrue(abs(player.position() - began - 31.5) < 2.5, "${player.position()} after $began")
        assertEquals(1, player.seeks.size)

        // Somebody jumps back while it is silent. That is where the others are then.
        player.interrupted = true
        advanceTimeBy(5_000)
        server.publish(commands = listOf(command("seek", session = "mine").copy(position = 20.0)))
        advanceTimeBy(5_000)
        player.interrupted = false
        advanceTimeBy(1_500)
        assertTrue(player.position() in 22.0..30.0, "${player.position()}")
    }

    @Test fun aFollowerWaitsBehindASharedSeekUntilItsLeaderHasLanded() = remote {
        val at = SystemClock.elapsedRealtime()
        server.holdOperations = true
        assertTrue(devices.transport("mine", "seek", 500.0))
        advanceTimeBy(50)
        server.publish(commands = listOf(command("seek", session = "mine").copy(position = 500.0)))
        // The roster still has the leader where it was before.
        advanceTimeBy(700)
        assertEquals("applied", server.replies.single().result)
        assertTrue(player.held)
        assertFalse(player.frame.value.paused, "nobody paused it")
        server.finish("seek", "completed")
        advanceTimeBy(100)
        assertEquals(500.0, devices.relativeSeekOrigin("mine", player.position()), "another skip counts from where the group jumped")
        // It landed 0.6 s late.
        server.publish(devices = listOf(self.copy(position = 500.0), leader.copy(position = 500.1)), commands = emptyList())
        advanceTimeBy(2_000)
        assertFalse(player.held)
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
        assertEquals(1, player.seeks.size, "it stood ahead and waited, ${SystemClock.elapsedRealtime() - at} ms after the seek")
    }

    @Test fun aFollowerDoesNotTakeWhereItsLeaderShouldBeForWhereItIs() = remote {
        // As soon as the leader answers, the server shows it where it would be with no time lost.
        server.publish(
            devices = listOf(self, leader.copy(position = 500.0)),
            commands = listOf(command("seek", session = "mine").copy(position = 500.0, executeAtMs = serverNow())),
        )
        advanceTimeBy(1_200)
        assertTrue(player.held, "the leader still loads")
        server.publish(devices = listOf(self, leader.copy(position = 500.1)), quietly = true)
        advanceTimeBy(1_500)
        assertFalse(player.held)
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
        assertEquals(1, player.seeks.size)
    }

    @Test fun aLeaderThatLandsAtOnceIsNotWaitedForAnyLonger() = remote {
        val at = serverNow()
        server.publish(
            devices = listOf(self, leader.copy(position = 500.0)),
            commands = listOf(command("seek", session = "mine").copy(position = 500.0, executeAtMs = at)),
        )
        advanceTimeBy(300)
        // It lost 30 ms, and says so.
        server.publish(devices = listOf(self, leader.copy(position = 500.27)), quietly = true)
        advanceTimeBy(1_200)
        assertFalse(player.held)
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
        assertEquals(1, player.seeks.size)
    }

    @Test fun aShortStopNeverTurnsIntoASeek() = remote(timings = SyncTimings().apply { learnRelease(0.46) }) {
        advanceTimeBy(12_000)
        player.drift(0.19)
        advanceTimeBy(4_000)
        assertEquals(1, player.holds)
        assertTrue(player.seeks.isEmpty(), "a seek freezes the picture for longer than the gap was")
    }

    @Test fun aPlayerWhoseClockNeverSettlesIsStillBroughtBack() = remote {
        advanceTimeBy(12_000)
        player.jitter = 0.06
        player.drift(-0.7)
        advanceTimeBy(12_000)
        player.jitter = 0.0
        assertTrue(abs(player.position() - leaderNow()) < 0.25, "${player.position()} beside ${leaderNow()}")
    }

    @Test fun oneChangeOfSpeedThatDidNothingDoesNotEndThemForGood() = remote(tv = false) {
        advanceTimeBy(12_000)
        // A busy phone can take seconds to change its speed.
        player.obeysSpeed = false
        player.drift(-0.2)
        advanceTimeBy(3_000)
        player.obeysSpeed = true
        advanceTimeBy(15_000)
        assertTrue(abs(player.position() - leaderNow()) < 0.03, "${player.position()} beside ${leaderNow()}")
        assertTrue(player.seeks.isEmpty() && player.holds == 0)
    }

    @Test fun aPhoneThatNeverChangesItsSpeedIsBroughtBackLikeATv() = remote(tv = false) {
        advanceTimeBy(12_000)
        player.obeysSpeed = false
        player.drift(-0.3)
        advanceTimeBy(25_000)
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
    }

    @Test fun soundThatKeepsItsSpeedIsNeverAskedToChangeIt() {
        val fixed = listOf(
            AudioOutput(AudioOutputPath.Passthrough, tunneled = false),
            AudioOutput(AudioOutputPath.Offload, tunneled = false),
            AudioOutput(AudioOutputPath.Pcm, tunneled = true),
        )
        for (audio in fixed) remote(tv = false) {
            advanceTimeBy(12_000)
            player.audio = audio
            player.obeysSpeed = false
            player.drift(-0.3)
            advanceTimeBy(4_000)
            assertEquals(0, player.speedChanges, "$audio cannot")
            assertTrue(abs(player.position() - leaderNow()) < 0.15, "it is brought back at once instead, ${player.position()} beside ${leaderNow()}")
        }
    }

    @Test fun aTvThatChangesItsDisplayModeIsPutRightOnceWhenThatIsOver() = remote {
        advanceTimeBy(12_000)
        player.displaySettles = true
        // The picture is black, and the sound comes and goes.
        repeat(3) {
            player.drift(-0.5)
            advanceTimeBy(1_000)
        }
        assertEquals(0, player.holds, "nothing can be measured yet")
        assertTrue(player.seeks.isEmpty())
        player.displaySettles = false
        advanceTimeBy(8_000)
        assertEquals(1, player.seeks.size)
        assertEquals(1, player.holds)
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
    }

    @Test fun aLeaderSaysWhereItIsOnceItsDisplayHasChanged() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        settle()
        player.displaySettles = true
        advanceTimeBy(1_500)
        player.drift(-0.8)
        server.synced.clear()
        player.displaySettles = false
        advanceTimeBy(1_500)
        assertTrue(server.synced.isNotEmpty(), "the others still follow where it would have been")
    }

    @Test fun aFastPlayerDoesNotAskTheServerAgainAndAgain() = remote {
        server.publish(devices = listOf(self.copy(groupId = null), idle))
        player.speed = 3.0
        settle()
        server.synced.clear()
        repeat(20) {
            advanceTimeBy(600)
            player.show { it }
        }
        assertTrue(server.synced.size <= 4, "${server.synced.size} requests in 12 seconds")
    }

    @Test fun aFollowerHearsThatItsLeaderLandedElsewhereAlthoughTheServerDoesNotSayIt() = remote {
        advanceTimeBy(11_000)
        server.publish(devices = listOf(self, leader.copy(position = leaderNow())), commands = listOf(command("play", session = "mine")))
        advanceTimeBy(300)
        val expected = leaderNow() - 0.4
        server.publish(devices = listOf(self, leader.copy(position = expected)), quietly = true)
        val began = SystemClock.elapsedRealtime()
        advanceTimeBy(4_000)
        val there = expected + (SystemClock.elapsedRealtime() - began) / 1_000.0
        assertTrue(abs(player.position() - there) < 0.15, "${player.position()} beside $there")
    }

    @Test fun aFollowerThatPausedALittleElsewhereResumesBesideItsLeader() {
        for (behind in listOf(0.12, -0.12)) remote {
            player.startsAfterMs = 100
            player.play(false)
            player.show { it.copy(position = 100.0 - behind) }
            server.publish(devices = listOf(self.copy(paused = true), leader.copy(position = 100.0, paused = true)))
            advanceTimeBy(6_000)
            assertTrue(player.seeks.isEmpty(), "a seek would make it start later than the gap is long")
            val at = serverNow() + 500
            // The server already shows both as they will be, and where they will start from.
            server.shown = listOf(self.copy(position = 100.0), leader.copy(position = 100.0))
            server.publish(commands = listOf(command("play", session = "mine").copy(position = 100.0, executeAtMs = at)))
            advanceTimeBy(500)
            server.shown = null
            server.publish(devices = listOf(self, leader.copy(position = 100.0)), commands = emptyList())
            advanceTimeBy(300)
            assertTrue(abs(player.position() - leaderNow()) < 0.03, "${player.position()} beside ${leaderNow()}")
            advanceTimeBy(5_000)
            assertEquals(0, player.holds)
        }
    }

    @Test fun aLeaderThatIsWhereItWasMeantToBeIsBelievedSoonEnough() = remote {
        val at = serverNow()
        server.publish(
            devices = listOf(self, leader.copy(position = 200.0)),
            commands = listOf(command("play", session = "mine").copy(position = 200.0, executeAtMs = at)),
        )
        player.show { it.copy(position = 200.2) }
        advanceTimeBy(4_000)
        assertEquals(1, player.holds)
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
    }

    @Test fun aFollowerDoesNotStopForWhereItsLeaderWasMeantToBe() = remote {
        val at = serverNow()
        server.publish(
            devices = listOf(self, leader.copy(position = 200.0)),
            commands = listOf(command("play", session = "mine").copy(position = 200.0, executeAtMs = at)),
        )
        player.show { it.copy(position = 200.09) }
        advanceTimeBy(1_600)
        assertEquals(0, player.holds, "the leader has not said yet when it really started")
        // It started at the same moment as this screen.
        server.publish(devices = listOf(self, leader.copy(position = player.position())), quietly = true)
        advanceTimeBy(6_000)
        assertEquals(0, player.holds)
    }

    @Test fun aLeaderSaysWhereItLandedAsSoonAsItMovesAgain() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        settle()
        player.landsAfterMs = 700
        server.synced.clear()
        server.publish(commands = listOf(command("seek", session = "mine").copy(position = 500.0)))
        advanceTimeBy(1_500)
        val said = server.synced.last { it.position != null }
        val meant = player.position() - (serverNow() - said.sampledAtMs!!) / 1_000.0
        assertTrue(abs(said.position!! - meant) < 0.05, "it says ${said.position}, and was at $meant")
    }

    @Test fun aRoomSwitchedOnAgainWhileItsPlayerFadesOutStillStarts() = remote {
        lifecycle.adoptActiveSession(params, session("mine"))
        player.closesAfterMs = 500
        server.afterReply = listOf(command("start", operationAction = "add"))
        server.publish(commands = listOf(command("stop", session = "mine", operationAction = "remove")))
        advanceTimeBy(3_000)
        assertEquals(1, opened.size)
        assertEquals(listOf("ended"), server.replies.map { it.result })
    }

    @Test fun aPhoneSwitchedOnAgainWhileItsPlayerFadesOutIsReady() = remote(tv = false) {
        lifecycle.adoptActiveSession(params, session("mine"))
        player.closesAfterMs = 500
        server.holdOperations = true
        devices.control(leader)
        devices.turn("me", false)
        settle()
        server.publish(commands = listOf(command("stop", session = "mine", operationAction = "remove")))
        advanceTimeBy(100)
        devices.turn("me", true)
        server.afterReply = emptyList()
        server.publish(devices = listOf(self.idleCopy(), leader, idle), commands = emptyList())
        server.finish("remove", "completed")
        advanceTimeBy(100)
        val add = server.operations.last { it.action == "add" }
        server.publish(commands = listOf(command("offer", operationAction = "add", operation = add.id)))
        advanceTimeBy(1_500)
        assertEquals("ready", server.replies.last().result)
    }

    /** A move that keeps the server from stopping the title, until it settles. */
    private suspend fun Fixture.stopWhileItMoves(source: RemoteDevice) {
        server.publish(devices = listOf(self.idleCopy(), source, idle))
        player.close()
        settle()
        server.holdOperations = true
        devices.control(source)
        devices.playOnly(idle.id)
        settle()
        server.refusesStops = true
        devices.stopEverywhere()
        settle()
        assertNotNull(devices.state.value.stopping)
    }

    @Test fun aStopThatWaitsNeverStopsAnotherTitle() = remote {
        val source = RemoteDevice("tv", "Office", "tvos", "office", "m", "1", 5.0)
        stopWhileItMoves(source)
        server.operations.clear()
        // Somebody starts something else there meanwhile.
        server.refusesStops = false
        server.publish(devices = listOf(self.idleCopy(), source.copy(sessionId = "next", contentId = "n", position = 0.0), idle))
        advanceTimeBy(5_000)
        assertTrue(server.operations.none { it.action == "stop_all" }, "${server.operations}")
        assertNull(devices.state.value.stopping)
        assertNull(devices.state.value.failure)
    }

    @Test fun aStopThatWaitsIsForgottenOnceTheViewerControlsSomethingElse() = remote {
        val source = RemoteDevice("tv", "Office", "tvos", "office", "m", "1", 5.0)
        val other = RemoteDevice("den", "Den", "tvos", "den", "o", "2", 50.0)
        stopWhileItMoves(source)
        server.publish(devices = listOf(self.idleCopy(), source, idle, other))
        settle()
        server.operations.clear()
        devices.control(other)
        devices.toggle(other)
        settle()
        assertEquals(listOf("pause" to "den"), server.operations.map { it.action to it.sourceId }, "nothing holds it back")
        server.refusesStops = false
        advanceTimeBy(5_000)
        assertTrue(server.operations.none { it.action == "stop_all" })
    }

    @Test fun aRoomSwitchedOnAfterStopEverywhereTakesTheStopBack() = remote {
        val source = RemoteDevice("tv", "Office", "tvos", "office", "m", "1", 5.0)
        stopWhileItMoves(source)
        devices.turn(idle.id, true)
        assertNull(devices.state.value.stopping)
        server.operations.clear()
        server.refusesStops = false
        advanceTimeBy(5_000)
        assertTrue(server.operations.none { it.action == "stop_all" }, "the viewer wants to go on watching")
    }

    @Test fun stopEverywhereDuringAMoveStopsTheScreenItArrivesOn() = remote {
        val source = RemoteDevice("tv", "Office", "tvos", "office", "m", "1", 5.0)
        server.publish(devices = listOf(self.idleCopy(), source, idle))
        player.close()
        settle()
        server.holdOperations = true
        devices.control(source)
        devices.playOnly(idle.id)
        settle()
        server.refusesStops = true
        devices.stopEverywhere()
        advanceTimeBy(20_000)
        assertNull(devices.state.value.failure, "it is still on its way")
        server.refusesStops = false
        val playing = idle.copy(sessionId = "kitchen", contentId = "m", fileId = "1")
        server.publish(devices = listOf(self.idleCopy(), source.idleCopy(), playing))
        server.finish("move", "completed")
        advanceTimeBy(3_000)
        val stop = server.operations.last()
        assertEquals(listOf("stop_all", "idle", "kitchen"), listOf(stop.action, stop.sourceId, stop.sessionId))
        server.publish(devices = listOf(self.idleCopy(), source.idleCopy(), idle))
        server.finish("stop_all", "completed")
        settle()
        assertNull(devices.state.value.stopping)
        assertNull(devices.state.value.failure)
    }

    @Test fun aClockThatIsSetDoesNotStopTheReportsFromSayingWhenTheyWereRead() = remote {
        advanceTimeBy(12_000)
        // Wall clocks are set by people and by the network. Only the uptime clock can be trusted.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        server.publish()
        settle()
        server.synced.clear()
        advanceTimeBy(25_000)
        val reports = server.synced.filter { it.position != null }
        assertTrue(reports.isNotEmpty())
        assertTrue(reports.all { it.sampledAtMs != null })
    }

    @Test fun aPositionSaysWhenItWasReadOnlyToAServerThatAsks() {
        for (offered in listOf(true, false)) remote(sampleTime = offered) {
            lifecycle.adoptActiveSession(params, session("mine"))
            server.synced.clear()
            player.show { it.copy(position = 400.0) }
            settle()
            server.publish(commands = listOf(command("yield", session = "mine", operationAction = "move")))
            settle()
            val playing = server.synced.filter { it.position != null }
            assertTrue(playing.isNotEmpty())
            assertTrue(playing.all { (it.sampledAtMs != null) == offered })
            assertTrue(server.synced.filter { it.position == null }.none { it.sampledAtMs != null })
            assertEquals(offered, server.replies.single().sampledAtMs != null)
        }
    }

    @Test fun theLengthOfAnotherVersionIsNotTheOneThatPlaysThere() = remote {
        assertEquals(3_600.0, devices.durationHere(leader))
        assertNull(devices.durationHere(leader.copy(fileId = "8")))
    }

    @Test fun aRoomSwitchedOnAndOffAgainIsTakenBackWhileItJoins() = remote {
        server.holdOperations = true
        devices.control(leader)
        assertTrue(devices.turn(idle.id, true))
        assertEquals(setOf(idle.id), devices.state.value.rooms.joining, "the check fills before the server answers")
        settle()
        devices.turn(idle.id, false)
        settle()
        assertEquals(listOf("add", "remove"), server.operations.map { it.action })
        assertTrue(server.operations.all { it.targetIds == listOf(idle.id) })
        assertTrue(devices.state.value.rooms.joining.isEmpty())
    }

    private fun RemoteDevice.idleCopy() = RemoteDevice(id, name, platform)

    private val params = StartParams(
        contentId = "e1", fileId = 7, capabilities = ClientCodecCapabilities(),
        clientPlaybackContext = ClientPlaybackContext(formFactor = "phone", appVersion = "test"),
        audioTrackIndex = null, qualityPreference = null, startPosition = null,
    )
    private fun session(id: String) = PlaybackSessionResponse(
        sessionId = id, userId = 1, profileId = "p1", mediaFileId = 7, playMethod = PlayMethod.DIRECT,
        position = 0.0, isPaused = false, streamUrl = "/api/stream/$id",
    )

    private fun command(
        action: String,
        session: String? = null,
        content: String = "e1",
        file: String = "7",
        paused: Boolean = false,
        operationAction: String = action,
        operation: String = UUID.randomUUID().toString(),
    ) = RemoteCommand(
        id = UUID.randomUUID().toString(), operationId = operation, operationAction = operationAction, action = action,
        sessionId = session, contentId = content, fileId = file, position = 100.0, paused = paused,
        playbackAttemptId = if (session == null) UUID.randomUUID().toString() else null,
        expiresAtMs = serverNow() + 90_000,
    )

    private inner class Fixture(val test: TestScope, tv: Boolean, sampleTime: Boolean, timings: SyncTimings) {
        /** What the viewer's watch progress was set to. */
        val saved = mutableListOf<Double>()
        val server = Server(test)
        val scope = AuthScopeSnapshot("server", "p1", "https://fixture.example", null)
        val tokens = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = scope
        }
        var stopTakesMs = 0L
        val lifecycle = PlaybackSessionLifecycle(
            sessionManager = object : PlaybackSessionManager(
                PlaybackRepository(testSequencedPlayback(HttpClient(), tokens)), tokens,
            ) {
                override fun isSequenced(sessionId: String) = true
                override suspend fun reportProgress(sessionId: String, position: Double, isPaused: Boolean): ApiResult<Unit> {
                    saved += position
                    return ApiResult.Success(Unit)
                }
                override suspend fun stopSession(sessionId: String, finalPosition: Double?, finalIsPaused: Boolean?): ApiResult<Unit> {
                    finalPosition?.let(saved::add)
                    delay(stopTakesMs)
                    return ApiResult.Success(Unit)
                }
            },
            healthApi = HealthApi(HttpClient()),
            personalDataRepository = PersonalDataRepository(PersonalDataApi(HttpClient())),
            scope = test.backgroundScope,
        )
        val devices = RemoteDevices(
            PlaybackV2Api(server.client, ApiV2Gate.Unrestricted), tokens, DefaultIdentityTransitionBarrier(),
            object : DeviceMetadataProvider {
                override suspend fun current() = SiloDeviceMetadata("me", "Bedroom", "android-tv")
            },
            lifecycle, timings,
        )
        val player = Player(devices, test, changesSpeed = !tv)
        val opened = mutableListOf<RemoteStart>()

        /** The roster's leader, as it plays on. */
        fun leaderNow(): Double = devices.state.value.let { now ->
            now.roster!!.devices.first { it.leader }.jumpPosition(0, SystemClock.elapsedRealtime() - now.observedAtMs)
        }

        init {
            // The players and the roster read the device's clock. It has to pass with the test's.
            test.backgroundScope.launch {
                while (true) {
                    delay(10)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(10))
                }
            }
            if (!sampleTime) server.features -= "remote_sample_time_v1"
            server.platform = if (tv) "android_tv" else "android"
            test.backgroundScope.launch {
                devices.foreground(tv, canOpen = { true }) { start ->
                    opened += start
                    // Mounted, but its first frame never comes.
                    player.open(Frame(
                        start.contentId, start.fileId, "new", start.attempt, start.position, start.paused, presented = false,
                    ))
                }
            }
        }

        fun settle() { test.advanceTimeBy(1_600); test.runCurrent() }
        fun advanceTimeBy(ms: Long) { test.advanceTimeBy(ms); test.runCurrent() }
        val currentTime get() = test.currentTime
        fun <T> async(block: suspend () -> T) = test.backgroundScope.async { block() }
    }

    private fun remote(
        tv: Boolean = true, sampleTime: Boolean = true, timings: SyncTimings = SyncTimings(), body: suspend Fixture.() -> Unit,
    ) = runTest {
        // A correction clock at zero must not look like a recent one.
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        val fixture = Fixture(this, tv, sampleTime, timings)
        fixture.server.publish(devices = listOf(self, leader, idle))
        fixture.player.open(Frame("e1", 7, "mine", attempt = null))
        fixture.settle()
        assertEquals("g", fixture.devices.state.value.roster?.self?.groupId)
        fixture.server.replies.clear()
        fixture.body()
    }

    private data class Frame(
        val content: String, val file: Int, val session: String?, val attempt: String?,
        val position: Double = 100.0, val paused: Boolean = false, val presented: Boolean = true,
        val advancing: Boolean = false,
    )

    private class Player(private val devices: RemoteDevices, private val test: TestScope, changesSpeed: Boolean) {
        var obeysSpeed = true
        var speedChanges = 0
        var audio: AudioOutput? = null
        var displaySettles = false
        val frame = MutableStateFlow(Frame("", 0, null, null))
        val seeks = mutableListOf<Double>()
        val byViewer = mutableListOf<Pair<String, Boolean>>()
        var autoAdvances = 0
        var asksIfWatching = false
        var exits = 0
        var held = false
        var holds = 0
        var closesAfterMs = 0L
        /** A seek stands still this long before the picture moves on. */
        var landsAfterMs = 0L
        /** Play shows this much later. */
        var startsAfterMs = 0L
        var interrupted = false
            set(value) { frame.value = frame.value.copy(position = position()); field = value; since = SystemClock.elapsedRealtime() }
        var speed = 1.0
            set(value) { frame.value = frame.value.copy(position = position()); field = value; since = SystemClock.elapsedRealtime() }
        /** Its clock reads this much too early and too late in turns. */
        var jitter = 0.0
        private var since = 0L
        private val moving get() = !frame.value.paused && frame.value.presented && !held && !interrupted
        fun position() = frame.value.position + if (moving) (SystemClock.elapsedRealtime() - since).coerceAtLeast(0) / 1_000.0 * speed else 0.0
        private val owner = RemotePlayer(
            position = { position() + if (SystemClock.elapsedRealtime() / 100 % 2 == 0L) jitter else -jitter },
            speed = { speed },
            speeds = if (changesSpeed) {
                { asked ->
                    if (asked != null) speedChanges++
                    if (obeysSpeed) speed = asked ?: 1.0
                }
            } else null,
            audio = { audio },
            displaySettles = { displaySettles },
            interrupted = { interrupted },
            hold = { if (it) holds++; if (it != held) { frame.value = frame.value.copy(position = position()); held = it; since = SystemClock.elapsedRealtime() } },
            play = { playing, viewer -> byViewer += (if (playing) "play" else "pause") to viewer; play(playing); if (playing) since += startsAfterMs },
            seek = { at, viewer -> byViewer += "seek" to viewer; seeks += at; show { it.copy(position = at) }; since += landsAfterMs },
            exit = {
                exits++
                if (closesAfterMs == 0L) close() else test.backgroundScope.launch { delay(closesAfterMs); close() }
            },
            autoAdvances = { autoAdvances },
            asksIfWatching = { asksIfWatching },
        )

        fun open(first: Frame) { devices.attach(owner); show { first } }
        fun close() { devices.detach(owner) }
        /** Falls out of step without anything the player would report. */
        fun drift(seconds: Double) { frame.value = frame.value.copy(position = position() + seconds); since = SystemClock.elapsedRealtime() }
        fun play(playing: Boolean) { show { it.copy(paused = !playing) } }
        fun show(change: (Frame) -> Frame) {
            frame.value = change(frame.value.copy(position = position()))
            since = SystemClock.elapsedRealtime()
            val now = frame.value
            devices.report(owner, RemoteOutput(
                now.content, now.file, now.session, now.position, 3_600.0, now.paused, null, null,
                now.presented, failed = false, now.attempt, eligible = true, advancing = now.advancing,
            ))
        }
    }

    private class Server(private val test: TestScope) {
        val synced = mutableListOf<RemotePresence>()
        val operations = mutableListOf<RemoteOperation>()
        val replies = mutableListOf<RemoteResponse>()
        val replied = MutableStateFlow(0)
        var platform = "android_tv"
        var features = listOf("remote_devices_v1", "playback_move_v1", "playback_group_v1", "remote_sample_time_v1")
        var syncError: String? = null
        var operationError: String? = null
        var holdOperations = false
        var refusesStops = false
        /** A result the server answers with a conflict, leaving the command open. */
        var refuses: String? = null
        /** What the server asks for in the transaction that takes the next reply. */
        var afterReply = emptyList<RemoteCommand>()
        private val receipts = linkedMapOf<String, RemoteReceipt>()
        private val roster = MutableStateFlow(RemoteSnapshot("me", 1, serverNow(), emptyList()))
        private var writtenAt = 0L
        /** What it says of its devices whatever they do, until they carry out a command. */
        var shown: List<RemoteDevice>? = null

        /** Screens play on between two reports, as the real server projects them. */
        private fun playedOn() = roster.value.devices.map {
            if (it.sessionId == null) it else it.copy(position = it.jumpPosition(0, test.currentTime - writtenAt))
        }
        // Stamped as it leaves. A slow machine must not look like a slow network.
        private fun answer() = SiloJson.encodeToString(roster.value.copy(serverMs = serverNow(), devices = shown ?: playedOn()))

        /** [quietly] changes the roster like the server does for a small jump: whoever waits is not told. */
        fun publish(
            devices: List<RemoteDevice> = playedOn(),
            commands: List<RemoteCommand> = roster.value.commands,
            quietly: Boolean = false,
        ) {
            writtenAt = test.currentTime
            roster.value = roster.value.copy(
                revision = roster.value.revision + if (quietly) 0 else 1, serverMs = serverNow(), devices = devices,
                commands = commands, operations = receipts.values.toList(),
            )
        }

        fun finish(action: String, status: String, reason: String? = null, skipped: List<String>? = null) {
            val id = operations.last { it.action == action }.id
            receipts[id] = RemoteReceipt(id, action, status, reason, skipped)
            publish()
        }

        val client: HttpClient = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(test.testScheduler)
            addHandler { request ->
                val body = request.body.toByteArray().decodeToString()
                fun json(text: String, status: HttpStatusCode = HttpStatusCode.OK): HttpResponseData =
                    respond(text, status, headersOf(HttpHeaders.ContentType,
                        if (status == HttpStatusCode.OK) "application/json" else "application/problem+json"))
                fun problem(code: String): HttpResponseData = json(
                    """{"type":"https://siloserver.org/docs/api/v2/problems/$code","title":"No","status":409,"detail":"No."}""",
                    HttpStatusCode.Conflict,
                )
                when (request.url.encodedPath.substringAfterLast('/')) {
                    "capabilities" -> json("""{"installation_id":"i","state":"available","allowed":true,
                        "protocol_versions":[3],"features":[${features.joinToString { "\"$it\"" }}]}""")
                    "sync" -> {
                        val presence = SiloJson.decodeFromString<RemotePresence>(body).also(synced::add)
                        check(presence.platform == platform)
                        if (presence.waitMs > 0 && roster.value.commands.isEmpty()) {
                            withTimeoutOrNull(presence.waitMs.toLong()) { roster.first { it.revision != presence.revision } }
                        }
                        syncError?.let(::problem) ?: json(answer())
                    }
                    "operations" -> {
                        val operation = SiloJson.decodeFromString<RemoteOperation>(body).also(operations::add)
                        if (refusesStops && operation.action == "stop_all") return@addHandler problem("conflict")
                        operationError?.let(::problem) ?: run {
                            receipts[operation.id] = RemoteReceipt(
                                operation.id, operation.action, if (holdOperations) "pending" else "completed",
                            )
                            publish()
                            json(answer())
                        }
                    }
                    else -> {
                        val reply = SiloJson.decodeFromString<RemoteResponse>(body).also(replies::add)
                        if (reply.result == refuses) return@addHandler problem("conflict")
                        publish(commands = roster.value.commands.filter { it.id != reply.commandId } + afterReply)
                        afterReply = emptyList()
                        replied.value++
                        json(answer())
                    }
                }
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
    }
}
