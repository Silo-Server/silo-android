package org.siloserver.silo.common.remote

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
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
import java.io.IOException
import java.time.Duration
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.common.player.AudioOutput
import org.siloserver.silo.common.player.AudioOutputPath
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.StartParams
import org.siloserver.silo.common.player.testSequencedPlayback
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.model.playback.PlaybackSessionResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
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

    @Test fun aButtonWorksOnThisScreenWhenTheServerIsOutOfReach() {
        for (hangs in listOf(false, true)) remote {
            server.offline = !hangs
            server.hangs = hangs
            assertTrue(devices.transport("mine", "pause"))
            advanceTimeBy(3_000)
            assertTrue(player.frame.value.paused, "Pause did nothing")
            // The others never heard of it.
            server.offline = false
            server.hangs = false
            advanceTimeBy(60_000)
            repeat(3) {
                server.publish(devices = listOf(self.copy(paused = true), leader.copy(position = 100.0 + it)))
                advanceTimeBy(5_000)
            }
            assertTrue(player.frame.value.paused, "the group ended a Pause that somebody pressed here")
            server.publish(commands = listOf(command("play", session = "mine")))
            settle()
            assertFalse(player.frame.value.paused, "somebody pressed Play for the group")

            server.offline = true
            player.byViewer.clear()
            devices.transport("mine", "seek", 400.0)
            devices.transport("mine", "pause")
            devices.transport("mine", "play")
            advanceTimeBy(200)
            assertEquals(listOf("seek", "play"), player.byViewer.map { it.first })
            assertTrue(player.position() in 400.0..401.0)
            player.byViewer.clear()
            assertTrue(devices.transport("mine", "pause"))
            assertTrue(devices.transport("mine", "play"))
            advanceTimeBy(3_000)
            assertEquals(listOf("play"), player.byViewer.map { it.first }, "Pause would stop the player, and Play comes too soon to start it again")
        }
    }

    @Test fun aButtonWorksWhenTheServerIsGoneAfterItTookTheLastOne() = remote {
        server.holdOperations = true
        assertTrue(devices.transport("mine", "seek", 300.0))
        settle()
        server.hangs = true
        assertTrue(devices.transport("mine", "pause"))
        advanceTimeBy(3_000)
        assertTrue(player.frame.value.paused, "Pause only waits in line")
        assertTrue(player.seeks.isEmpty(), "the server has that one")
        // One that is only slow to finish the last control is still there.
        server.hangs = false
        advanceTimeBy(90_000)
        player.byViewer.clear()
        assertTrue(devices.transport("mine", "seek", 500.0))
        settle()
        assertTrue(devices.transport("mine", "play"))
        advanceTimeBy(3_000)
        assertTrue(player.byViewer.isEmpty(), "${player.byViewer}")
    }

    @Test fun aControlThatFailsAfterThisScreenLeftItsGroupBlocksNoLaterOne() = remote {
        server.operationsHang = true
        assertTrue(devices.transport("mine", "pause"))
        advanceTimeBy(500)
        server.publish(devices = listOf(self.copy(groupId = null), leader))
        advanceTimeBy(3_000)
        assertFalse(player.frame.value.paused, "it was for the group")
        assertNull(devices.state.value.transport)
        assertNull(devices.state.value.intent)
    }

    @Test fun aPlayPressedHereAsksForTheSoundOfThisScreen() = remote {
        val here = self.copy(paused = true)
        player.play(false)
        server.publish(devices = listOf(here, leader.copy(paused = true), idle.copy(sessionId = "k", contentId = "x", fileId = "3", paused = true)))
        settle()
        server.holdOperations = true
        devices.toggle(devices.state.value.roster!!.devices.first { it.id == "idle" })
        assertEquals(0, player.regains, "that is another film")
        devices.toggle(leader.copy(paused = true))
        assertEquals(1, player.regains)
    }

    @Test fun aRefusedControlChangesNothingOnThisScreen() = remote {
        server.operationError = "conflict"
        assertTrue(devices.transport("mine", "pause"))
        advanceTimeBy(3_000)
        assertFalse(player.frame.value.paused)
        // Nor does one for a playback this screen is not part of.
        server.operationError = null
        server.offline = true
        server.publish(devices = listOf(self, leader, idle.copy(sessionId = "k", contentId = "x", fileId = "3")))
        devices.toggle(idle.copy(sessionId = "k", contentId = "x", fileId = "3"))
        advanceTimeBy(3_000)
        assertFalse(player.frame.value.paused)
    }

    @Test fun aRefusedControlTakesOnlyThoseForItsOwnPlaybackWithIt() = remote {
        val other = idle.copy(sessionId = "k", contentId = "x", fileId = "3")
        server.publish(devices = listOf(self, leader, other))
        settle()
        server.networkMs = 1_000
        server.operationError = "conflict"
        assertTrue(devices.transport("mine", "pause"))
        advanceTimeBy(100)
        assertTrue(devices.transport("mine", "seek", 300.0))
        devices.toggle(other)
        advanceTimeBy(600)
        server.operationError = null
        advanceTimeBy(3_000)
        assertEquals(listOf("pause" to leader.id, "pause" to other.id), server.operations.map { it.action to it.sourceId })
        assertNull(devices.state.value.transport)
    }

    @Test fun aServerThatVanishesDropsNothingAskedOfAnotherPlayback() = remote {
        val other = idle.copy(sessionId = "k", contentId = "x", fileId = "3")
        server.publish(devices = listOf(self, leader, other))
        settle()
        server.holdOperations = true
        assertTrue(devices.transport("mine", "seek", 300.0))
        settle()
        server.hangs = true
        devices.seek(other, 40.0)
        assertTrue(devices.transport("mine", "pause"))
        advanceTimeBy(3_000)
        assertTrue(player.frame.value.paused, "the viewer stands in front of this one")
        assertEquals(listOf("seek"), server.operations.map { it.action })
        server.hangs = false
        advanceTimeBy(90_000)
        assertEquals(listOf(leader.id, other.id), server.operations.map { it.sourceId })
        assertEquals(40.0, server.operations.last().position)

        server.finish("seek", "completed")
        settle()
        server.hangs = true
        devices.toggle(other)
        assertTrue(devices.transport("mine", "play"))
        advanceTimeBy(3_000)
        assertFalse(player.frame.value.paused)
        assertEquals("pause" to other.id, devices.state.value.transport?.let { it.action to it.sourceId }, "that one is still on its way")
    }

    @Test fun aButtonWorksHereWhileOneForAnotherRoomIsStuck() = remote {
        val other = idle.copy(sessionId = "k", contentId = "x", fileId = "3")
        server.publish(devices = listOf(self, leader, other))
        settle()
        server.holdOperations = true
        assertTrue(devices.transport("mine", "seek", 300.0))
        settle()
        server.hangs = true
        devices.seek(other, 40.0)
        assertTrue(devices.transport("mine", "pause"))
        advanceTimeBy(3_000)
        assertTrue(player.frame.value.paused)
        assertTrue(devices.transport("mine", "play"))
        advanceTimeBy(3_000)
        assertFalse(player.frame.value.paused, "the older seek for the other room goes first")
        assertEquals(other.id, devices.state.value.transport?.sourceId)
    }

    @Test fun aPhoneThatIsPutAwayIsNeitherStartedNorMoved() = remote(tv = false) {
        player.play(false)
        server.publish(devices = listOf(self.copy(paused = true), leader.copy(paused = true)))
        settle()
        player.visible = false
        player.seeks.clear()
        server.replies.clear()
        server.publish(commands = listOf(command("play", session = "mine")))
        settle()
        assertEquals("failed", server.replies.single().result, "it did not play, so it must not say so")
        server.publish(devices = listOf(self.copy(paused = true), leader), commands = emptyList())
        advanceTimeBy(20_000)
        assertTrue(player.frame.value.paused)
        assertEquals(0, player.holds + player.seeks.size + player.speedChanges)
        // Back in the hand it joins in.
        advanceTimeBy(3_000)
        player.visible = true
        advanceTimeBy(1_500)
        assertFalse(player.frame.value.paused, "it asks at once")
        advanceTimeBy(6_000)
        assertTrue(abs(player.position() - leaderNow()) < 0.15)

        // One that plays goes on, a Pause still reaches it, and a Play pressed on its lock screen too.
        player.visible = false
        player.holds = 0
        player.seeks.clear()
        player.speedChanges = 0
        player.drift(-0.3)
        advanceTimeBy(20_000)
        assertEquals(listOf(0, 0, 0), listOf(player.holds, player.seeks.size, player.speedChanges), "nobody hears whether it is in step")
        server.publish(commands = listOf(command("seek", session = "mine").copy(position = 500.0)))
        advanceTimeBy(1_000)
        assertFalse(player.held)
        assertTrue(player.position() in 500.0..501.0, "${player.position()}")
        server.publish(commands = listOf(command("pause", session = "mine", paused = true)))
        settle()
        assertTrue(player.frame.value.paused)
        server.replies.clear()
        server.holdOperations = true
        assertTrue(devices.transport("mine", "play"))
        advanceTimeBy(100)
        server.publish(commands = listOf(command("play", session = "mine", operation = server.operations.last().id)))
        settle()
        assertEquals("applied", server.replies.single().result)
        assertFalse(player.frame.value.paused)
        assertTrue(player.started)
    }

    @Test fun aPhoneThatIsPutAwayWhileItOpensDoesNotStartToPlay() = remote(tv = false) {
        server.publish(devices = listOf(self.idleCopy(), leader))
        player.close()
        settle()
        val offer = command("offer", operationAction = "add")
        server.publish(commands = listOf(offer))
        settle()
        devices.confirm(offer.id, RemoteAnswer.Once)
        settle()
        server.publish(commands = listOf(command("start", operationAction = "add", operation = offer.operationId)))
        advanceTimeBy(500)
        assertEquals(1, opened.size)
        player.visible = false
        player.show { it.copy(presented = true) }
        advanceTimeBy(10_000)
        assertEquals("failed", server.replies.last().result)
        assertEquals(1, player.exits)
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
        // Somebody seeks back in this episode and watches on.
        player.asksIfWatching = false
        player.show { it.copy(position = 50.0) }
        advanceTimeBy(300)
        assertEquals("mine", server.synced.last().sessionId, "the other screens can see it again")
        // Then they go on to the next one.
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
        for (roster in listOf(listOf(source, others), listOf(namesake, source))) remote {
            server.publish(devices = listOf(self.idleCopy()) + roster)
            player.close()
            settle()
            server.publish(commands = listOf(command("start", operationAction = "add").copy(sourceName = "Office")))
            advanceTimeBy(200)
            assertTrue(opened.single().position in 100.0..115.0, "opened at ${opened.single().position} with ${roster.map { it.name to it.position }}")
        }
    }

    /** Everywhere, from a phone: [meanwhile] is what the others do while this TV, the slower one, still loads. */
    private fun joinsLast(late: Double = 0.0, meanwhile: suspend Fixture.(phone: RemoteDevice, tv: RemoteDevice) -> Unit) = remote {
        val phone = RemoteDevice("phone", "Phone", "android", "p", "e1", "7", 100.0 + late)
        server.publish(devices = listOf(self.idleCopy(), phone, idle))
        player.close()
        settle()
        server.publish(
            devices = listOf(self.idleCopy(), phone, idle),
            commands = listOf(command("start", operationAction = "add").copy(sourceName = "Phone")),
        )
        advanceTimeBy(300)
        assertTrue(opened.single().position > 100.0 + late, "opened at ${opened.single().position}")
        // The server prefers the TV that is there first.
        val at = 100.0 + late + 0.3
        meanwhile(
            phone.copy(position = at, groupId = "g"),
            idle.copy(sessionId = "k", contentId = "e1", fileId = "7", position = at, groupId = "g", leader = true),
        )
        player.show { it.copy(presented = true) }
        val from = player.position()
        while (server.replies.isEmpty()) {
            if (player.frame.value.paused) assertTrue(player.position() == from || player.seeks.isNotEmpty(), "it moved before its time")
            advanceTimeBy(20)
        }
        assertEquals("started", server.replies.single().result)
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
        // As the server does once it is in.
        server.publish(devices = server.shows().map { if (it.id == "me") self.copy(position = player.position(), paused = player.frame.value.paused) else it })
        val seeks = player.seeks.size
        advanceTimeBy(8_000)
        assertEquals(0 to seeks, player.holds to player.seeks.size, "it stopped again")
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
        assertEquals(if (player.frame.value.paused) 0 else 1, player.byViewer.count { it.first == "play" })
    }

    @Test fun aScreenThatJoinsLastComesInBesideItsGroupWhoeverLeadsIt() {
        joinsLast { phone, tv -> server.publish(devices = listOf(self.idleCopy(), phone, tv)); advanceTimeBy(1_000) }
        // The phone is switched off, in the next snapshot or in the same one.
        joinsLast { phone, tv ->
            server.publish(devices = listOf(self.idleCopy(), phone, tv))
            advanceTimeBy(1_000)
            server.publish(devices = listOf(self.idleCopy(), phone.idleCopy(), tv.copy(position = tv.position + 1)))
            advanceTimeBy(1_000)
        }
        joinsLast { phone, tv -> server.publish(devices = listOf(self.idleCopy(), phone.idleCopy(), tv)); advanceTimeBy(1_000) }
        // Somebody seeks, or pauses, once the phone is gone.
        joinsLast { phone, tv ->
            server.publish(devices = listOf(self.idleCopy(), phone, tv))
            advanceTimeBy(500)
            server.publish(devices = listOf(self.idleCopy(), phone.idleCopy(), tv.copy(position = 500.0)))
            leaderPlaysOn()
        }
        joinsLast { phone, tv ->
            server.publish(devices = listOf(self.idleCopy(), phone, tv))
            advanceTimeBy(500)
            server.publish(devices = listOf(self.idleCopy(), phone.idleCopy(), tv.copy(position = 101.5, paused = true)))
            advanceTimeBy(500)
        }
        // Another screen plays the same episode where the group was before.
        joinsLast { phone, tv ->
            val other = RemoteDevice("den", "Den", "tvos", "d", "e1", "7", 100.4)
            server.publish(devices = listOf(self.idleCopy(), other, phone, tv))
            advanceTimeBy(500)
            server.publish(devices = listOf(self.idleCopy(), other.copy(position = 100.9), phone.idleCopy(), tv.copy(position = 500.0)))
            leaderPlaysOn()
        }
        // The group is gone for a moment. The other one is no substitute.
        joinsLast { phone, tv ->
            val other = RemoteDevice("den", "Den", "tvos", "d", "e1", "7", 130.0)
            server.publish(devices = listOf(self.idleCopy(), other, phone, tv))
            advanceTimeBy(500)
            server.publish(devices = listOf(self.idleCopy(), other, phone.idleCopy(), tv.idleCopy()))
            player.show { it.copy(presented = true) }
            advanceTimeBy(500)
            server.publish(devices = listOf(self.idleCopy(), other, phone.idleCopy(), tv.copy(position = 101.5)))
            leaderPlaysOn()
        }
        // The command took its time to get here.
        joinsLast(late = 8.0) { phone, tv -> server.publish(devices = listOf(self.idleCopy(), phone, tv)); advanceTimeBy(1_000) }
    }

    @Test fun aJoiningScreenFollowsTheCommandWhenItsSourceIsGone() {
        val other = RemoteDevice("den", "Den", "android_tv", "d", "e1", "7", 100.0)
        for (unrelated in listOf(other.copy(position = 130.0, paused = true), other.copy(position = 700.0))) remote {
            server.publish(devices = listOf(self.idleCopy(), unrelated))
            player.close()
            settle()
            server.publish(devices = listOf(self.idleCopy(), unrelated), commands = listOf(command("start", operationAction = "add")))
            advanceTimeBy(200)
            assertTrue(opened.single().position in 100.5..115.0, "opened at ${opened.single().position} because of $unrelated")
            assertTrue(opened.single().paused, "it still stands ahead first")
        }
    }

    @Test fun aJoiningScreenComesInBesideTheGroupThatPlaysOrStandsStillLikeTheCommand() {
        val plays = RemoteDevice("a", "Office", "android_tv", "a", "e1", "7", 100.0)
        val stands = RemoteDevice("b", "Den", "android_tv", "b", "e1", "7", 100.0, paused = true)
        for (roster in listOf(listOf(plays, stands), listOf(stands, plays))) for (paused in listOf(false, true)) remote {
            server.publish(devices = listOf(self.idleCopy()) + roster)
            player.close()
            settle()
            server.publish(devices = listOf(self.idleCopy()) + roster)
            server.publish(commands = listOf(command("start", operationAction = "add", paused = paused)))
            advanceTimeBy(200)
            assertEquals(paused, opened.single().position == 100.0, "opened at ${opened.single().position}, paused $paused")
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

    /** The sender reads "declined" as somebody here saying no. */
    @Test fun aPhoneSaysDeclinedOnlyWhenItsViewerDoes() {
        fun offered(result: String, busy: Boolean = false, then: Fixture.(offer: String) -> Unit = {}) = remote(tv = false) {
            if (!busy) {
                server.publish(devices = listOf(self.idleCopy(), leader))
                player.close()
                settle()
            }
            val offer = command("offer", operationAction = "add")
            server.publish(commands = listOf(offer))
            settle()
            assertEquals(!busy, devices.state.value.invite != null)
            then(offer.id)
            settle()
            assertEquals(listOf(result), server.replies.map { it.result })
        }
        offered("declined") { devices.confirm(it, RemoteAnswer.Decline) }
        offered("ready") { devices.confirm(it, RemoteAnswer.Once) }
        offered("failed") { advanceTimeBy(30_000) }
        offered("failed", busy = true)
    }

    @Test fun aPhoneAsksUntilItsViewerDecidesForGood() = remote(tv = false) {
        server.publish(devices = listOf(self.idleCopy(), leader))
        player.close()
        settle()
        /** What the phone said, and whether it asked its viewer first. */
        fun offered(from: String, reply: RemoteAnswer? = null): Pair<String, Boolean> {
            val offer = command("offer", operationAction = "launch").copy(requestedBy = from, requestedByName = "Tablet $from")
            server.publish(commands = listOf(offer))
            settle()
            val asked = devices.state.value.invite != null
            reply?.let { devices.confirm(offer.id, it) }
            settle()
            return server.replies.last { it.commandId == offer.id }.result to asked
        }
        assertEquals("ready" to true, offered("a", RemoteAnswer.Once))
        assertEquals("declined" to true, offered("a", RemoteAnswer.Decline))
        assertEquals("ready" to true, offered("a", RemoteAnswer.Always), "neither answer was for good")
        assertEquals("ready" to false, offered("a"))
        assertEquals("declined" to true, offered("b", RemoteAnswer.Never), "that was another device")
        assertEquals("declined" to false, offered("b"))
        assertEquals(listOf("Tablet a" to true, "Tablet b" to false), devices.permissions.value.map { it.name to it.allowed })
        devices.askAgain("a")
        assertEquals("ready" to true, offered("a", RemoteAnswer.Once))
    }

    @Test fun aNewerRequestIsAskedAtOnce() = remote(tv = false) {
        server.publish(devices = listOf(self.idleCopy(), leader))
        player.close()
        settle()
        val first = command("offer", operationAction = "launch", content = "a")
        val second = command("offer", operationAction = "launch", content = "b")
        server.publish(commands = listOf(first))
        settle()
        server.publish(commands = listOf(second))
        settle()
        assertEquals("b", devices.state.value.invite?.contentId, "the old question stays, and its answer goes nowhere")
        devices.confirm(second.id, RemoteAnswer.Once)
        settle()
        assertEquals(listOf(second.id to "ready"), server.replies.map { it.commandId to it.result })
    }

    @Test fun rememberedAnswersOutliveTheAppAndStayWithTheirProfile() {
        val saved = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("answers", Context.MODE_PRIVATE)
        val mine = AuthScopeSnapshot("server", "p1", "https://fixture.example", null)
        RemotePermissions(saved).remember(mine, RemotePermission("a", "Tablet", allowed = true))
        assertEquals(listOf(RemotePermission("a", "Tablet", true)), RemotePermissions(saved).of(mine))
        assertTrue(RemotePermissions(saved).of(mine.copy(profileId = "p2")).isEmpty())
        assertTrue(RemotePermissions(saved).of(mine.copy(serverId = "other")).isEmpty())
        assertTrue(RemotePermissions(saved).of(mine.copy(accountId = "somebody else")).isEmpty())
    }

    @Test fun aTitleStartsOnAPhoneThatOnlyHasTheAppOpen() = remote(tv = false) {
        val phone = RemoteDevice("phone", "Tablet", "ios")
        val title = SiloCastPlaybackRequest(
            "movie", fileId = 12, audioTrackIndex = 1, subtitleTrackIndex = -1, startFromBeginning = false, resumePosition = 61.5,
        )
        player.close()
        server.publish(devices = listOf(self.idleCopy(), phone, idle))
        settle()
        assertEquals(listOf(phone), devices.state.value.launchTargets(), "neither this phone nor a TV")
        server.holdOperations = true
        devices.launch(phone, title)
        settle()
        val sent = server.operations.single()
        assertEquals(
            RemoteOperation(
                sent.id, "launch", targetIds = listOf("phone"), position = 61.5,
                contentId = "movie", fileId = "12", audioTrackId = "file:12:audio:1", subtitlesOff = true,
            ),
            sent,
        )
        assertEquals(RemoteStatus.Asking("Tablet"), devices.state.value.status())
        assertTrue(devices.state.value.unfinished)
        server.publish(devices = listOf(self.idleCopy(), phone.copy(sessionId = "s", contentId = "movie", fileId = "12"), idle))
        server.finish("launch", "completed")
        settle()
        assertNull(devices.state.value.status())
        assertTrue(devices.picker.value, "nothing here controls what now plays there")
    }

    @Test fun aLaunchThatFailsNamesThePhone() = remote(tv = false) {
        val phone = RemoteDevice("phone", "Tablet", "ios")
        player.close()
        server.publish(devices = listOf(self.idleCopy(), phone))
        settle()
        val title = SiloCastPlaybackRequest("movie", fileId = 12, startFromBeginning = true, resumePosition = 61.5)
        server.holdOperations = true
        devices.launch(phone, title)
        settle()
        assertEquals(0.0, server.operations.single().position)
        server.finish("launch", "failed", "declined", listOf("Tablet"))
        settle()
        val declined = RemoteStatus.Failed(RemoteFailure("declined", listOf("Tablet"), everywhere = true))
        assertEquals(declined, devices.state.value.status())
        server.operationError = "conflict"
        devices.launch(phone, title)
        settle()
        assertEquals("conflict", (devices.state.value.status() as RemoteStatus.Failed).failure.reason)
        assertFalse(devices.state.value.unfinished)
    }

    @Test fun aLaunchWhoseAnswerIsLostIsNotCalledAFailure() = remote(tv = false) {
        val phone = RemoteDevice("phone", "Tablet", "ios")
        player.close()
        server.publish(devices = listOf(self.idleCopy(), phone))
        settle()
        val title = SiloCastPlaybackRequest("movie", fileId = 12, startFromBeginning = true)
        server.holdOperations = true
        server.losesAnswers = 2
        devices.launch(phone, title)
        settle()
        assertEquals(RemoteStatus.Asking("Tablet"), devices.state.value.status(), "the server has it")
        advanceTimeBy(3_000)
        assertEquals(1, server.operations.map { it.id }.distinct().size)
        // The other phone plays it, and its viewer has already gone on to something else.
        server.publish(devices = listOf(self.idleCopy(), phone.copy(sessionId = "s", contentId = "another", fileId = "3")))
        server.finish("launch", "completed")
        settle()
        assertNull(devices.state.value.status())
        assertFalse(devices.picker.value, "nobody here started what plays there now")

        server.offline = true
        devices.launch(phone, title)
        advanceTimeBy(20_000)
        assertEquals(RemoteStatus.Asking("Tablet"), devices.state.value.status())
        advanceTimeBy(15_000)
        assertEquals(listOf("Tablet"), (devices.state.value.status() as RemoteStatus.Failed).failure.skipped)
    }

    @Test fun aButtonNamesTheRoomsOfItsPlayback() {
        val alone = RemoteDevice("den", "Den", "tvos", sessionId = "other", contentId = "e2")
        val state = RemoteState(roster = RemoteSnapshot("me", 1, 0, listOf(self, leader, idle, alone)), group = true)
        val group = state.activeRooms(self.sessionId).single()
        assertEquals(leader.sessionId, group.session)
        assertEquals(listOf(null, leader.name), group.rooms, "null is this device")
        assertEquals(listOf(leader.sessionId, "other"), state.activeRooms(null).map { it.session })
        assertEquals(emptyList(), state.activeRooms("gone"))
        assertEquals(emptyList(), state.copy(group = false).activeRooms(null), "the server has no rooms")
        assertEquals(emptyList(), state.copy(roster = RemoteSnapshot("den", 1, 0, listOf(alone))).activeRooms(null), "nowhere else to play")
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

    @Test fun aSilentLeaderNeverSaysItsOldPlaceWhileAnotherStreamComes() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        settle()
        player.interrupted = true
        advanceTimeBy(20_000)
        player.landsAfterMs = 2_000
        player.changesStream = true
        server.heard.clear()
        val target = leaderNow() + 0.5
        val at = serverNow() + 500
        server.publish(commands = listOf(command("pause", session = "mine", paused = true).copy(position = target, executeAtMs = at)))
        advanceTimeBy(5_000)
        val paused = server.heard.filter { it.readMs >= at }
        assertTrue(paused.isNotEmpty())
        assertTrue(paused.all { abs(it.position - target) < 0.1 }, "${paused.map { it.position }} instead of $target")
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
        leaderPlaysOn()
        advanceTimeBy(1_550)
        assertFalse(player.held)
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
        assertEquals(1, player.seeks.size, "it stood ahead and waited, ${SystemClock.elapsedRealtime() - at} ms after the seek")
    }

    @Test fun aPauseWhileThePictureWaitsNeverLetsItPlayFirst() = remote {
        server.publish(
            devices = listOf(self, leader.copy(position = 500.0)),
            commands = listOf(command("seek", session = "mine").copy(position = 500.0, executeAtMs = serverNow())),
        )
        advanceTimeBy(700)
        assertTrue(player.held)
        val stood = player.position()
        server.publish(commands = listOf(command("pause", session = "mine", paused = true).copy(position = 500.6, executeAtMs = serverNow() + 500)))
        repeat(60) {
            advanceTimeBy(20)
            assertEquals(stood, player.position(), "it played a moment before it stopped")
        }
        assertTrue(player.frame.value.paused)
        assertFalse(player.held)

        // One that is taken back leaves nobody standing.
        server.publish(
            devices = listOf(self, leader.copy(position = 700.0)),
            commands = listOf(command("play", session = "mine").copy(position = 700.0, executeAtMs = serverNow())),
        )
        advanceTimeBy(25_000)
        player.drift(1.2)
        while (!player.held) advanceTimeBy(20)
        server.publish(commands = listOf(command("pause", session = "mine", paused = true).copy(executeAtMs = serverNow() + 5_000)))
        advanceTimeBy(300)
        server.publish(commands = emptyList())
        advanceTimeBy(500)
        assertFalse(player.held)
        advanceTimeBy(25_000)
        assertTrue(abs(player.position() - leaderNow()) < 0.15)
    }

    @Test fun aPauseTakenBackBeforeItsTurnLeavesNobodyStanding() = remote {
        server.repliesTakeMs = 3_000
        server.publish(
            devices = listOf(self, leader.copy(position = 500.0)),
            commands = listOf(command("seek", session = "mine").copy(position = 500.0, executeAtMs = serverNow())),
        )
        advanceTimeBy(1_000)
        assertTrue(player.held)
        server.publish(commands = listOf(command("pause", session = "mine", paused = true).copy(executeAtMs = serverNow() + 5_000)))
        advanceTimeBy(300)
        server.publish(commands = emptyList())
        advanceTimeBy(8_000)
        assertFalse(player.held)
        assertFalse(player.frame.value.paused)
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
        leaderPlaysOn()
        advanceTimeBy(1_050)
        assertFalse(player.held)
        assertTrue(abs(player.position() - leaderNow()) < 0.15, "${player.position()} beside ${leaderNow()}")
        assertEquals(1, player.seeks.size)
    }

    /** The leader needs three seconds for a seek to 500. [reports] are when it looked, and when the server heard. */
    private fun followsALeaderThatLoads(
        reports: List<Pair<Long, Long>>, networkMs: Long = 0, dated: Boolean = true, playsOn: Boolean = false, loadsMs: Long = 3_000,
    ) = remote {
        player.landsAfterMs = 400
        server.networkMs = networkMs
        val at = currentTime + 500
        fun leaderAt(ms: Long) = if (playsOn && ms < loadsMs) 100 + ms / 1_000.0 else 500 + (ms - loadsMs).coerceAtLeast(0) / 1_000.0
        // Until it says something the server shows it where it should be.
        server.publish(
            devices = listOf(self, leader.copy(position = 499.5)),
            commands = listOf(command("seek", session = "mine").copy(position = 500.0, executeAtMs = serverNow() + 500)),
        )
        test.backgroundScope.launch {
            for ((read, heard) in reports.sortedBy { it.second }) {
                delay(at + heard - currentTime)
                val since = if (dated) (heard - read) / 1_000.0 else 0.0
                server.publish(devices = listOf(self, leader.copy(position = leaderAt(read) + since)), quietly = true)
            }
        }
        advanceTimeBy(500 + 450)
        while (currentTime < at + loadsMs) {
            assertEquals(500.9, player.position(), "it started ${at + loadsMs - currentTime} ms before its leader")
            advanceTimeBy(20)
        }
        advanceTimeBy(6_000)
        val there = leaderAt(currentTime - at)
        // The finest corrections are for the first ten seconds after a seek.
        assertTrue(abs(player.position() - there) < if (loadsMs > 9_000) 0.15 else 0.06, "${player.position()} beside $there")
        assertFalse(player.held)
    }

    @Test fun aFollowerNeverStartsBeforeALeaderThatStillLoads() {
        followsALeaderThatLoads((60L..7_000L step 250).map { it to it + 20 })
        // Every report is late, and so is everything this screen hears.
        followsALeaderThatLoads((60L..7_000L step 450).map { it to it + 700 }, networkMs = 700)
        // They arrive four at a time.
        followsALeaderThatLoads((60L..7_000L step 200).map { it to (it / 800 + 1) * 800 })
        // An older server or client does not say when it looked.
        followsALeaderThatLoads((60L..7_000L step 300).map { it to it + 40 }, dated = false)
        // It plays on at its old place while the server prepares another stream.
        followsALeaderThatLoads((60L..7_000L step 250).map { it to it + 20 }, playsOn = true)
        // A very slow one is waited for as long as it says that it loads.
        followsALeaderThatLoads((60L..23_000L step 950).map { it to it + 20 }, loadsMs = 17_000)
    }

    @Test fun aLeaderThatLoadsNeverLooksLikeOneThatPlaysAndNeverGoesQuiet() {
        for (networkMs in listOf(0L, 300L, 1_000L)) remote {
            server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
            settle()
            player.landsAfterMs = 3_000
            server.networkMs = networkMs
            advanceTimeBy(1_500)
            server.heard.clear()
            val at = serverNow() + networkMs + 500
            server.publish(commands = listOf(command("seek", session = "mine").copy(position = 500.0, executeAtMs = at)))
            advanceTimeBy(networkMs + 500 + 6_000)

            val applied = server.replies.single()
            assertEquals(500.0, applied.position, "it says where it really is from the start")
            assertTrue(applied.sampledAtMs!! in at..at + 100)
            val loading = server.heard.filter { it.readMs in at until at + 3_000 }
            assertTrue(loading.all { it.position == 500.0 }, "${loading.map { it.position }}")
            loading.map { it.readMs }.distinct().zipWithNext { a, b -> assertTrue(b - a in 200..500, "read $a and $b") }
            loading.zipWithNext { a, b -> assertTrue(b.atMs - a.atMs <= 520, "quiet for ${b.atMs - a.atMs} ms with $networkMs") }

            // Another screen looks five times a second, at whatever moment that is.
            for (phase in 0L until 200L step 20) {
                val line = LeaderLine()
                var steadyAt: Long? = null
                for (now in at + phase..at + 5_900 step 200) {
                    line.add(server.heard.lastOrNull { it.atMs <= now }?.line ?: (500 - at / 1_000.0), now)
                    if (line.steady && steadyAt == null) steadyAt = now - at
                }
                assertTrue(steadyAt!! in 3_000L..3_800L + networkMs, "taken for playing after $steadyAt ms with $networkMs")
            }
        }
    }

    @Test fun everySeekGivesASlowLeaderItsFullTimeToLoad() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        settle()
        player.landsAfterMs = 600_000
        for (target in listOf(500.0, 700.0, 900.0)) {
            advanceTimeBy(12_000)
            server.publish(commands = listOf(command("seek", session = "mine").copy(position = target)))
        }
        advanceTimeBy(20_000)
        fun lately() = server.heard.count { it.atMs > serverNow() - 5_000 }
        assertTrue(lately() >= 10, "${lately()} reports in five seconds while it loads")
        advanceTimeBy(15_000)
        assertTrue(lately() <= 2, "but not for ever")
    }

    @Test fun aLeaderThatLoadsItsStreamAgainKeepsSayingWhereItStands() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        advanceTimeBy(5_000)
        val at = player.position()
        server.heard.clear()
        server.synced.clear()
        // No picture and no position, for as long as the server needs.
        player.show { it.copy(presented = false) }
        player.mounting = true
        advanceTimeBy(6_000)
        assertTrue(server.synced.all { it.sessionId == "mine" }, "it is still in its group")
        assertTrue(server.heard.all { abs(it.position - at) < 0.001 }, "${server.heard.map { it.position }}")
        assertTrue(server.heard.zipWithNext { a, b -> b.atMs - a.atMs }.all { it <= 500 } && serverNow() - server.heard.last().atMs <= 500, "it never goes quiet")
        val line = LeaderLine()
        for (now in server.heard.first().atMs..serverNow() step 200) {
            line.add(server.heard.last { it.atMs <= now }.line, now)
            assertFalse(line.steady)
        }
        // The server closes the old session before the new one is there.
        server.closed = "mine"
        advanceTimeBy(1_000)
        assertNull(server.synced.last().sessionId)
        player.mounting = false
        player.show { it.copy(session = "mine-2", presented = true) }
        advanceTimeBy(300)
        assertEquals("mine-2", server.synced.last().sessionId)
    }

    @Test fun aFollowerThatLoadsItsStreamAgainStaysInItsGroupUntilItsSessionCloses() = remote {
        advanceTimeBy(5_000)
        server.synced.clear()
        player.show { it.copy(presented = false) }
        player.mounting = true
        advanceTimeBy(6_000)
        assertTrue(server.synced.isNotEmpty() && server.synced.all { it.sessionId == "mine" })
        server.closed = "mine"
        advanceTimeBy(6_000)
        assertNull(server.synced.last().sessionId)
    }

    @Test fun aLeaderThatStallsSaysSoWithoutAnyCommand() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        advanceTimeBy(5_000)
        server.synced.clear()
        // Nothing the player reports by itself.
        player.drift(-0.3)
        advanceTimeBy(500)
        val said = server.synced.last { it.position != null }
        assertTrue(abs(said.position!! + (serverNow() - said.sampledAtMs!!) / 1_000.0 - player.position()) < 0.05)
        advanceTimeBy(2_000)
        server.synced.clear()
        advanceTimeBy(5_000)
        assertTrue(server.synced.size <= 1, "and is quiet again, ${server.synced.size} reports")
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
        leaderPlaysOn()
        advanceTimeBy(750)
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

    @Test fun changesOfSpeedThatFailedBeforeDoNotCountForTheNextSession() = remote(tv = false) {
        advanceTimeBy(12_000)
        player.obeysSpeed = false
        player.drift(-0.2)
        while (player.speedChanges < 2) advanceTimeBy(100)
        advanceTimeBy(2_200)
        player.show { it.copy(session = "mine-2") }
        server.publish(devices = listOf(self.copy(sessionId = "mine-2"), leader.copy(position = leaderNow())))
        while (player.speedChanges < 3) advanceTimeBy(100)
        advanceTimeBy(2_200)
        player.obeysSpeed = true
        advanceTimeBy(20_000)
        assertEquals(0, player.holds + player.seeks.size, "one busy moment in this session")
        assertTrue(abs(player.position() - leaderNow()) < 0.03)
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

    /** Requests in five minutes, once [then] has settled. The usual poll makes 30, and 60 for a follower. */
    private fun requestsWhile(name: String, devices: List<RemoteDevice>, usual: Int, extra: Int = 25, then: Fixture.() -> Unit) = remote {
        server.publish(devices = devices)
        advanceTimeBy(5_000)
        server.synced.clear()
        then()
        repeat(270) {
            advanceTimeBy(1_110)
            // A countdown or a clock on the screen, with nothing new about the picture.
            player.show { it }
        }
        assertTrue(server.synced.size <= usual + extra, "$name: ${server.synced.size} requests in five minutes")
        assertTrue(server.synced.size >= usual - 5, "$name: ${server.synced.size} requests in five minutes")
    }

    @Test fun aPlayerThatStandsStillHardlyAsksTheServerAnything() {
        val alone = listOf(self.copy(groupId = null), idle)
        val leads = listOf(self.copy(leader = true), leader.copy(leader = false), idle)
        val follows = listOf(self, leader, idle)
        requestsWhile("end screen alone", alone, 30) { player.ended = true }
        requestsWhile("end screen as leader", leads, 30) { player.ended = true }
        requestsWhile("end screen as follower", follows, 60) { player.ended = true }
        requestsWhile("no sound, alone", alone, 30) { player.interrupted = true }
        requestsWhile("no sound, as leader", leads, 30) { player.interrupted = true }
        requestsWhile("no sound, as follower", follows, 60) { player.interrupted = true }
        // Whatever the reason is, and also when the player says that it loads.
        requestsWhile("stands still for no reason", leads, 30) { player.speed = 0.0 }
        requestsWhile("loads for ever", leads, 30, extra = 100) { player.landsAfterMs = 600_000; player.show { it }; player.seekHere() }
        requestsWhile("an unsteady clock", leads, 30) { player.jitter = 0.04 }
    }

    @Test fun aFollowerDoesNotAskForEverAboutALeaderThatNeverPlaysOn() = remote {
        advanceTimeBy(5_000)
        server.synced.clear()
        // It stands still and says so again and again, as an older app does.
        repeat(600) {
            server.publish(devices = listOf(self, leader.copy(position = 200.0)), quietly = true)
            advanceTimeBy(500)
        }
        assertTrue(server.synced.size < 60 + 150, "${server.synced.size} requests in five minutes")
    }

    @Test fun aFilmThatIsOverStandsStillAndNobodyIsPausedShortOfItsEnd() = remote {
        server.publish(devices = listOf(self.copy(leader = true), leader.copy(leader = false)))
        settle()
        player.ended = true
        advanceTimeBy(500)
        assertEquals(true, server.synced.last().paused)
        assertFalse(player.frame.value.paused)
        // Watching it again is news at once.
        player.ended = false
        advanceTimeBy(500)
        assertEquals(false, server.synced.last().paused)

        // One without sound is not over, in a group or alone. A TV it is sent to has to play it.
        player.interrupted = true
        advanceTimeBy(12_000)
        assertEquals(false, server.synced.last().paused)
        server.publish(devices = listOf(self.copy(groupId = null), idle))
        advanceTimeBy(12_000)
        assertEquals(false, server.synced.last().paused)
        assertTrue(abs(server.synced.last().position!! - player.position()) < 0.001)
        player.interrupted = false

        // Some streams end before the length they promise. For the others the film is over all the same.
        player.show { it.copy(position = 3_590.0) }
        player.ended = true
        advanceTimeBy(1_000)
        assertEquals(3_600.0, server.synced.last().position)
        player.ended = false

        // The other way round this screen is a little behind, and still plays its last moments.
        player.show { it.copy(position = 3_599.0) }
        server.publish(devices = listOf(self.copy(position = 3_599.0), leader.copy(position = 3_599.9, paused = true)))
        advanceTimeBy(900)
        assertFalse(player.frame.value.paused)
        assertTrue(player.seeks.isEmpty())
    }

    @Test fun aLeaderThatStallsForLessThanASecondIsStillFollowedSoon() = remote {
        advanceTimeBy(20_000)
        server.synced.clear()
        while (server.synced.isEmpty()) advanceTimeBy(100)
        server.publish(devices = listOf(self, leader.copy(position = leaderNow() - 0.9)), quietly = true)
        advanceTimeBy(8_000)
        val there = server.shows().first { it.leader }.position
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
        // Somebody starts something else there meanwhile, which ends the move.
        server.refusesStops = false
        server.finish("move", "failed")
        server.publish(devices = listOf(self.idleCopy(), source.copy(sessionId = "next", contentId = "n", position = 0.0), idle))
        server.operations.clear()
        advanceTimeBy(5_000)
        assertTrue(server.operations.none { it.action == "stop_all" }, "${server.operations}")
        assertNull(devices.state.value.stopping)
        assertNull(devices.state.value.failure)
    }

    @Test fun aStopThatWaitsStillReachesItsTitleWhenTheViewerControlsSomethingElse() = remote {
        val source = RemoteDevice("tv", "Office", "tvos", "office", "m", "1", 5.0)
        val other = RemoteDevice("den", "Den", "tvos", "den", "o", "2", 50.0)
        stopWhileItMoves(source)
        server.publish(devices = listOf(self.idleCopy(), source, idle, other))
        settle()
        server.operations.clear()
        devices.control(other)
        devices.toggle(other)
        settle()
        assertEquals(listOf("pause" to "den"), server.operations.filter { it.action != "stop_all" }.map { it.action to it.sourceId }, "nothing holds it back")
        // Between the two screens nothing plays it.
        server.publish(devices = listOf(self.idleCopy(), source.idleCopy(), idle, other))
        advanceTimeBy(3_000)
        assertNotNull(devices.state.value.stopping)
        server.operations.clear()
        server.refusesStops = false
        val arrived = idle.copy(sessionId = "kitchen", contentId = "m", fileId = "1")
        server.publish(devices = listOf(self.idleCopy(), source.idleCopy(), arrived, other))
        advanceTimeBy(2_000)
        assertEquals(listOf("stop_all" to "kitchen"), server.operations.map { it.action to it.sessionId })
        server.finish("stop_all", "completed")
        settle()
        assertNull(devices.state.value.stopping)
        assertEquals("den", devices.state.value.rooms.source?.id, "the picker stays with the new title")
    }

    @Test fun aStopThatWaitsEndsOnlyWhatPlayedWhenItWasPressed() {
        val source = RemoteDevice("tv", "Office", "tvos", "office", "m", "1", 5.0)
        val arrived = idle.copy(sessionId = "kitchen", contentId = "m", fileId = "1")
        fun Fixture.stops() = server.operations.filter { it.action == "stop_all" }.map { it.sessionId }.distinct()
        // Somebody starts the same film there once more.
        remote {
            stopWhileItMoves(source)
            server.refusesStops = false
            server.operations.removeAll { it.action == "stop_all" }
            server.publish(devices = listOf(self.idleCopy(), source.copy(sessionId = "again", position = 0.0), idle))
            server.finish("move", "failed", "source_changed")
            advanceTimeBy(5_000)
            assertEquals(emptyList(), stops())
            assertNull(devices.state.value.stopping)
        }
        // They do so after the first screen has given it up.
        remote {
            server.publish(devices = listOf(self.idleCopy(), source, idle))
            player.close()
            settle()
            server.holdOperations = true
            devices.control(source)
            devices.playOnly(idle.id)
            settle()
            server.publish(devices = listOf(self.idleCopy(), source.idleCopy(), idle))
            settle()
            server.refusesStops = true
            devices.stopEverywhere()
            settle()
            server.refusesStops = false
            server.operations.removeAll { it.action == "stop_all" }
            server.publish(devices = listOf(self.idleCopy(), source.copy(sessionId = "again", position = 0.0), idle))
            server.finish("move", "failed", "source_changed")
            advanceTimeBy(5_000)
            assertEquals(emptyList(), stops())
            assertNull(devices.state.value.stopping)
        }
        // The move came to nothing, and the server started the source again.
        for (reason in listOf("restored", "version_unsupported")) remote {
            stopWhileItMoves(source)
            server.refusesStops = false
            server.operations.removeAll { it.action == "stop_all" }
            server.publish(devices = listOf(self.idleCopy(), source.copy(sessionId = "restored"), idle))
            server.finish("move", "failed", reason)
            advanceTimeBy(2_000)
            assertEquals(listOf<String?>("restored"), stops())
        }
        // It plays on both.
        remote {
            stopWhileItMoves(source)
            server.refusesStops = false
            server.operations.removeAll { it.action == "stop_all" }
            server.publish(devices = listOf(self.idleCopy(), source, arrived))
            server.finish("move", "completed")
            advanceTimeBy(2_000)
            assertEquals(1, stops().size)
            val left = if (stops().single() == "office") listOf(source.idleCopy(), arrived) else listOf(source, idle)
            server.publish(devices = listOf(self.idleCopy()) + left)
            server.finish("stop_all", "completed")
            advanceTimeBy(2_000)
            assertEquals(setOf<String?>("office", "kitchen"), stops().toSet())
            server.publish(devices = listOf(self.idleCopy(), source.idleCopy(), idle))
            server.finish("stop_all", "completed")
            settle()
            assertNull(devices.state.value.stopping)
        }
    }

    @Test fun aScreenThatJustStartedItsStreamAgainIsNotSilentlyLeftPlaying() = remote {
        val source = RemoteDevice("tv", "Office", "tvos", "office", "m", "1", 5.0)
        server.publish(devices = listOf(self.idleCopy(), source, idle))
        player.close()
        settle()
        devices.control(source)
        server.refusesStops = true
        devices.stopEverywhere()
        advanceTimeBy(200)
        assertNull(devices.state.value.failure)
        server.publish(devices = listOf(self.idleCopy(), source.copy(sessionId = "restarted"), idle))
        advanceTimeBy(2_000)
        assertNull(devices.state.value.stopping)
        assertEquals(true, devices.state.value.failure?.everywhere, "the viewer has to press once more")
        assertEquals(setOf<String?>("office"), server.operations.filter { it.action == "stop_all" }.map { it.sessionId }.toSet())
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

    @Test fun aChannelIsReportedByItsViewingAndNothingOfATitle() = withChannels {
        assertEquals(listOf("direct_start", "channels"), server.synced.last().features)
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = true))
        settle()
        val told = server.synced.last()
        assertEquals(listOf(viewing(1), "ch-5", true), listOf(told.sessionId, told.channelId, told.paused))
        assertEquals(listOf(null, null, null, null, null), listOf(told.contentId, told.position, told.sampledAtMs, told.audioTrackId, told.subtitleTrackId))
        live.watch(null)
        settle()
        assertEquals(listOf(null, null), server.synced.last().let { listOf(it.sessionId, it.channelId) }, "the server answered its stop")
    }

    @Test fun aServerThatDoesNotKnowChannelsHearsNothingOfThem() = remote {
        player.close()
        devices.attach(live)
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        assertTrue(server.synced.none { it.channelId != null || it.sessionId == viewing(1) || "channels" in it.features.orEmpty() })
    }

    @Test fun aChannelStartsUnderTheIdOfItsCommandOnceItsPictureShows() = withChannels {
        server.publish(commands = listOf(channelCommand("start", "ch-5", opens = viewing(1), operationAction = "launch")))
        advanceTimeBy(500)
        assertEquals(1, live.shows, "Live TV comes to the screen")
        assertTrue(server.replies.isEmpty(), "there is no picture yet")
        settle()
        assertEquals("started" to viewing(1), server.replies.single().let { it.result to it.sessionId })

        live.watch(null)
        settle()
        live.refuses = "stream_limit_reached"
        server.publish(commands = listOf(channelCommand("start", "ch-6", opens = viewing(2), operationAction = "launch")))
        settle()
        assertEquals(listOf("failed", null, "stream_limit_reached"), server.replies.last().let { listOf(it.result, it.sessionId, it.reason) })
    }

    @Test fun aChannelThatNeverStartsIsGivenUpBeforeTheServerDoes() = withChannels {
        live.picturesAfterMs = null
        server.publish(commands = listOf(channelCommand("start", "ch-5", opens = viewing(1), operationAction = "move")))
        advanceTimeBy(95_000)
        assertEquals("failed", server.replies.single().result)
        assertNull(live.viewing, "it must not come up later by itself")
    }

    @Test fun aRefusedChannelChangeSaysWhatStillPlays() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        live.refuses = "channel_unavailable"
        server.publish(commands = listOf(channelCommand("tune", "ch-6", session = viewing(1), opens = viewing(2))))
        settle()
        assertEquals(listOf("failed", viewing(1), "channel_unavailable"), server.replies.single().let { listOf(it.result, it.sessionId, it.reason) })

        live.refuses = null
        server.publish(commands = listOf(channelCommand("tune", "ch-7", session = viewing(1), opens = viewing(3))))
        settle()
        assertEquals("started" to viewing(3), server.replies.last().let { it.result to it.sessionId })
        server.publish(commands = listOf(channelCommand("tune", "ch-8", session = "somebody-else", opens = viewing(4))))
        settle()
        assertEquals("failed" to viewing(3), server.replies.last().let { it.result to it.sessionId }, "that is not what plays here")
        assertEquals(listOf("ch-6", "ch-7"), live.opened)
    }

    /** Both commands still name the first viewing, because the server heard of no other. */
    @Test fun aNewerChannelChangeTakesThePlaceOfOneThatIsNotAnswered() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        live.picturesAfterMs = null
        server.publish(commands = listOf(channelCommand("tune", "ch-6", session = viewing(1), opens = viewing(2))))
        settle()
        live.picturesAfterMs = 1_000
        server.publish(commands = listOf(channelCommand("tune", "ch-7", session = viewing(1), opens = viewing(3))))
        settle()
        settle()
        assertEquals(listOf("started" to viewing(3)), server.replies.map { it.result to it.sessionId })

        live.picturesAfterMs = null
        server.publish(commands = listOf(channelCommand("tune", "ch-8", session = viewing(3), opens = viewing(4))))
        settle()
        server.publish(commands = listOf(channelCommand("stop", "ch-5", session = viewing(3), operationAction = "stop_all")))
        settle()
        assertEquals("ended" to viewing(3), server.replies.last().let { it.result to it.sessionId })
        assertNull(live.viewing)
    }

    @Test fun aStopNobodyConfirmedIsNotCalledAnEnd() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        live.confirmsStops = false
        server.publish(commands = listOf(channelCommand("stop", "ch-5", session = viewing(1), operationAction = "stop_all")))
        settle()
        assertTrue(server.replies.isEmpty(), "its stream may still be taken")
    }

    @Test fun playBringsARoomOfAGroupToLiveAndResumesOneAlone() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = true))
        val here = self.idleCopy().copy(channels = true, sessionId = viewing(1), channelId = "ch-5", paused = true)
        server.publish(devices = listOf(here, idle))
        settle()
        server.publish(commands = listOf(channelCommand("play", "ch-5", session = viewing(1))))
        settle()
        assertEquals(0 to false, live.goneLive to live.now?.paused)
        live.setPlaying(false)
        server.publish(devices = listOf(here.copy(groupId = "g"), leader.copy(contentId = null, fileId = null, channelId = "ch-5")))
        settle()
        server.publish(commands = listOf(channelCommand("play", "ch-5", session = viewing(1))))
        settle()
        assertEquals(1 to false, live.goneLive to live.now?.paused)
    }

    /** The server frees a stream when it hears that a viewing is over, so it must not hear it too early. */
    @Test fun aViewingIsToldUntilItsOwnStopIsAnsweredAndNoLongerThanThat() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        live.confirmsStops = false
        live.watch(RemoteChannel(viewing(2), "ch-6", paused = false))
        settle()
        assertEquals(viewing(1), server.synced.last().sessionId, "its session still lives")
        server.publish(commands = listOf(channelCommand("stop", "ch-5", session = viewing(1))))
        advanceTimeBy(13_000)
        assertTrue(server.replies.isEmpty(), "nobody knows that it ended, whatever shows by now")
        live.confirmsStops = true
        advanceTimeBy(4_500)
        assertEquals("ended" to viewing(1), server.replies.single().let { it.result to it.sessionId })
        assertEquals(0 to viewing(2), live.stops to server.synced.last().sessionId, "what the viewer went on to plays")

        live.confirmsStops = false
        live.watch(null)
        advanceTimeBy(20_000)
        assertEquals(viewing(2), server.synced.last().sessionId)
        live.watch(RemoteChannel(viewing(3), "ch-7", paused = false))
        settle()
        assertEquals(viewing(3), server.synced.last().sessionId, "a picture is not kept from the others that long")
    }

    @Test fun theNextProfileHearsNothingOfTheChannelThatWasOpenedBefore() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        devices.opens(viewing(2))
        identity.changing(IdentityTransitionKind.PROFILE_SWITCH) { }
        settle()
        val before = server.synced.size
        // Live TV is still there for a moment: a pause, and the picture of the next channel.
        live.setPlaying(false)
        live.watch(RemoteChannel(viewing(2), "ch-6", paused = false))
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        server.publish()
        settle()
        assertTrue(server.synced.size > before)
        assertEquals(emptyList(), server.synced.drop(before).mapNotNull { it.channelId })

        live.watch(RemoteChannel(viewing(3), "ch-7", paused = false))
        settle()
        assertEquals("ch-7", server.synced.last().channelId, "what this profile picked")
    }

    @Test fun aChannelChangeIsDoneOnceItsPictureShowsAlsoWhenNobodyAnswersForTheOneBefore() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        live.confirmsStops = false
        server.publish(commands = listOf(channelCommand("tune", "ch-6", session = viewing(1), opens = viewing(2))))
        advanceTimeBy(8_000)
        assertTrue(server.replies.isEmpty())
        advanceTimeBy(5_000)
        assertEquals("started" to viewing(2), server.replies.single().let { it.result to it.sessionId })
        assertEquals(viewing(2), server.synced.last().sessionId)
    }

    /** A start that was answered can be on its way for a minute. The stop that follows is given up after fifteen seconds. */
    @Test fun aStopIsCarriedOutWhileTheAnswerBeforeItIsStillOnItsWay() = withChannels {
        server.repliesTakeMs = 60_000
        server.publish(commands = listOf(channelCommand("start", "ch-5", opens = viewing(1), operationAction = "launch")))
        settle()
        server.publish(commands = listOf(channelCommand("stop", "ch-5", session = viewing(1))))
        settle()
        assertEquals(1, live.stops)
        assertEquals(listOf("started", "ended"), server.replies.map { it.result })
    }

    @Test fun aChannelDoesNotChangeBehindTheViewersBack() = withChannels(tv = false) {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        visible = false
        server.publish(commands = listOf(channelCommand("tune", "ch-6", session = viewing(1), opens = viewing(2))))
        settle()
        assertEquals("failed", server.replies.single().result)
        assertTrue(live.opened.isEmpty(), "it would open when they come back")
    }

    /** The server ignores a report older than an answer it took, and asks again for an answer it never got. */
    @Test fun aShortBreakForgetsNothingTheServerCountsOn() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        live.confirmsStops = false
        live.watch(null)
        settle()
        val before = server.synced.last()
        leave()
        settle()
        enter()
        settle()
        assertEquals(before.revision to viewing(1), server.synced.last().let { it.revision to it.sessionId }, "its stream may still be taken")
        live.confirmsStops = true
        advanceTimeBy(4_500)
        assertNull(server.synced.last().sessionId)

        live.watch(RemoteChannel(viewing(2), "ch-6", paused = false))
        settle()
        server.replies.clear()
        server.repliesTakeMs = 60_000
        server.publish(commands = listOf(channelCommand("stop", "ch-6", session = viewing(2))))
        settle()
        live.watch(RemoteChannel(viewing(3), "ch-7", paused = false))
        leave()
        settle()
        server.repliesTakeMs = 0
        enter()
        settle()
        assertEquals(listOf("ended" to viewing(2), "ended" to viewing(2)), server.replies.map { it.result to it.sessionId })
        assertEquals(viewing(3), live.viewing, "what the viewer picked since plays on")
    }

    /** The server never got the first answer. It must not get another one for the same command. */
    @Test fun anAppThatGoesRepeatsWhatItHasAnswered() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        server.repliesTakeMs = 60_000
        server.publish(commands = listOf(channelCommand("stop", "ch-5", session = viewing(1))))
        settle()
        leave()
        server.repliesTakeMs = 0
        settle()
        assertEquals(listOf("ended", "ended"), server.replies.map { it.result })

        enter()
        settle()
        server.replies.clear()
        server.repliesTakeMs = 60_000
        server.publish(commands = listOf(channelCommand("offer", "ch-6", operationAction = "add")))
        settle()
        leave()
        server.repliesTakeMs = 0
        settle()
        assertEquals(listOf("ready", "failed"), server.replies.map { it.result }, "it can't start any more")
    }

    /** Its viewer agreed, and an activity made anew doesn't ask them again. */
    @Test fun whatAPhoneAgreedToHoldsWhenItsScreenIsMadeAnew() = withChannels(tv = false) {
        val offer = channelCommand("offer", "ch-5", operationAction = "launch", operation = "o")
        server.publish(commands = listOf(offer))
        settle()
        devices.confirm(offer.id, RemoteAnswer.Once)
        settle()
        leave()
        enter()
        settle()
        server.publish(commands = listOf(channelCommand("start", "ch-5", opens = viewing(1), operationAction = "launch", operation = "o")))
        settle()
        settle()
        assertEquals(listOf("ready", "started"), server.replies.map { it.result })
    }

    /** The screen goes off between the `stop` and the `start` of a change that another device made. */
    @Test fun anAppThatGoesDuringAChannelChangeSaysSoAndOpensNothingLater() {
        fun changed(reached: Boolean) = withChannels(tv = false) {
            live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
            settle()
            server.publish(commands = listOf(channelCommand("stop", "ch-5", session = viewing(1), operationAction = "tune")))
            settle()
            leave()
            server.offline = !reached
            val start = channelCommand("start", "ch-6", opens = viewing(2), operationAction = "tune")
            server.publish(commands = listOf(start))
            advanceTimeBy(8_000)
            assertEquals(if (reached) listOf("ended", "failed") else listOf("ended"), server.replies.map { it.result })
            advanceTimeBy(20_000)
            server.offline = false
            // Without an answer the server still waits for one.
            if (reached) server.publish(commands = listOf(start.copy(id = "later")))
            val before = server.replies.size
            enter()
            settle()
            settle()
            assertEquals(listOf("failed"), server.replies.drop(before).map { it.result })
            assertEquals(emptyList(), live.opened)
        }
        changed(reached = true)
        changed(reached = false)
    }

    /** A rotation is no reason to leave the other rooms. */
    @Test fun aScreenMadeAnewDuringAChannelChangeGoesOn() = withChannels(tv = false) {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        server.publish(commands = listOf(channelCommand("stop", "ch-5", session = viewing(1), operationAction = "tune")))
        settle()
        // It is back soon, and the server takes longer than that to answer.
        server.networkMs = 3_000
        leave()
        advanceTimeBy(1_000)
        enter()
        server.publish(commands = listOf(channelCommand("start", "ch-6", opens = viewing(2), operationAction = "tune")))
        repeat(10) { settle() }
        assertEquals(listOf("ended", "started"), server.replies.map { it.result })
    }

    /** The server would count on this screen until its lease runs out, and the other rooms would wait as long. */
    @Test fun anAppThatGoesSaysSoOnceItsStreamIsFree() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        live.picturesAfterMs = null
        server.publish(commands = listOf(channelCommand("tune", "ch-6", session = viewing(1), opens = viewing(2))))
        settle()
        live.confirmsStops = false
        val before = server.synced.size
        leave()
        live.watch(null)
        settle()
        assertEquals(0 to before, server.replies.size to server.synced.size)
        live.confirmsStops = true
        advanceTimeBy(4_500)
        assertEquals("failed" to null, server.replies.single().let { it.result to it.sessionId })
        val last = server.synced.drop(before).single()
        assertEquals(listOf(null, null), listOf(last.sessionId, last.channelId))
        assertTrue(last.revision > server.synced[before - 1].revision)
    }

    @Test fun aChannelEndsAndTheServerKnowsBeforeItsLoginGoes() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        live.confirmsStops = false
        val ended = async { devices.endChannel() }
        settle()
        assertEquals(1 to false, live.stops to ended.isCompleted)
        assertEquals(viewing(1), server.synced.last().sessionId)
        live.confirmsStops = true
        advanceTimeBy(4_500)
        assertTrue(ended.isCompleted)
        assertNull(server.synced.last().sessionId)
    }

    @Test fun anotherProfileDoesNotKeepTheChannelOfTheOneBefore() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        val before = server.synced.size
        identity.changing(IdentityTransitionKind.PROFILE_SWITCH) { scope = scope.copy(profileId = "p2") }
        live.watch(null)
        settle()
        val said = (server.syncedBy zip server.synced).drop(before)
        assertEquals("p1" to null, said.last { it.first == "p1" }.let { it.first to it.second.sessionId })
        assertTrue(said.none { it.first == "p2" && it.second.sessionId != null })
    }

    /** The rooms can take a while to come back before it is clear that none does, and then the picker goes. */
    @Test fun whyNothingPlaysIsStillSaidAfterThePickerHasGone() = withChannels(tv = false) {
        val tv = idle.copy(sessionId = "k", channelId = "ch-5", channels = true)
        server.publish(devices = listOf(self.idleCopy(), tv))
        settle()
        devices.openPicker("k")
        server.holdOperations = true
        devices.tune(tv, channel("ch-6"))
        settle()
        server.finish("tune", "failed", "stream_limit_reached")
        advanceTimeBy(9_000)
        assertNull(devices.state.value.failure)
        devices.closeEmptyPicker()
        assertEquals("stream_limit_reached", devices.state.value.failure?.reason)
        // The channel on this screen says it in its own place.
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        devices.closeEmptyPicker()
        assertNull(devices.state.value.failure)
        live.watch(null)

        devices.tune(tv, channel("ch-6"))
        settle()
        server.finish("tune", "failed", "stream_limit_reached")
        settle()
        identity.changing(IdentityTransitionKind.PROFILE_SWITCH) { }
        settle()
        devices.closeEmptyPicker()
        assertNull(devices.state.value.failure, "it is none of the next viewer's business")
    }

    @Test fun aChannelChangeElsewhereLeavesThePickerAlone() = withChannels(tv = false) {
        val film = leader.copy(groupId = null)
        val tv = idle.copy(sessionId = "k", channelId = "ch-5", channels = true)
        server.publish(devices = listOf(self.idleCopy(), film, tv))
        settle()
        devices.openPicker(film.sessionId)
        server.holdOperations = true
        devices.tune(tv, channel("ch-6"))
        // Its film ends meanwhile.
        server.publish(devices = listOf(self.idleCopy(), film.idleCopy(), tv))
        settle()
        assertEquals("ch-6", devices.state.value.tuning?.channel?.id)
        assertTrue(devices.state.value.rooms.playing.isEmpty())
    }

    @Test fun aChannelChangeDoesNotOutliveItsCommandOrThisDevicesConnection() = withChannels {
        fun tunes(number: Int) = server.publish(
            commands = listOf(channelCommand("tune", "ch-6", session = viewing(1), opens = viewing(number))),
        )
        live.picturesAfterMs = null
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        tunes(2)
        settle()
        assertEquals(viewing(2), live.viewing)
        server.publish(commands = emptyList())
        settle()
        assertEquals(viewing(1) to 0, live.viewing to server.replies.size, "the server took it back")
        tunes(3)
        settle()
        assertEquals(viewing(3), live.viewing)
        leave()
        settle()
        assertEquals(viewing(1), live.viewing, "nobody would hear of the new one")
    }

    @Test fun aCommandForAnEarlierChannelDoesNotReachWhatTheViewerPickedSince() = withChannels {
        live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
        settle()
        server.publish(commands = listOf(channelCommand("tune", "ch-6", session = viewing(1), opens = viewing(2))))
        settle()
        settle()
        live.watch(RemoteChannel(viewing(3), "ch-7", paused = false))
        settle()
        server.replies.clear()
        server.publish(commands = listOf(channelCommand("stop", "ch-6", session = viewing(1))))
        settle()
        assertEquals("failed", server.replies.single().result)
        assertEquals(viewing(3) to 0, live.viewing to live.stops)
    }

    /** The rooms of a group stop and start for a channel change. Their viewers agreed to the playback before. */
    @Test fun aPhoneComesBackAfterAChannelChangeWithoutAQuestionOnlyIfItPlayed() {
        fun changed(played: Boolean) {
            withChannels(tv = false) {
                if (played) live.watch(RemoteChannel(viewing(1), "ch-5", paused = false))
                settle()
                server.publish(commands = listOf(channelCommand("stop", "ch-5", session = viewing(1), operationAction = "tune")))
                settle()
                // After a second quick change the start belongs to another operation.
                server.publish(commands = listOf(channelCommand("start", "ch-6", opens = viewing(2), operationAction = "tune")))
                settle()
                settle()
                assertEquals(listOf("ended", if (played) "started" else "failed"), server.replies.map { it.result })
            }
        }
        changed(played = true)
        changed(played = false)
    }

    @Test fun aChannelChangeForAllRoomsFollowsASourceThatJustChanged() = withChannels(tv = false) {
        val tv = leader.copy(contentId = null, fileId = null, channelId = "ch-5", channels = true)
        val other = idle.copy(sessionId = "k", channelId = "ch-5", groupId = "g", channels = true)
        server.publish(devices = listOf(self.idleCopy(), tv, other))
        settle()
        assertFalse(devices.tuneRooms("unknown", "ch-5", channel("ch-6")))
        server.operationError = "conflict"
        assertTrue(devices.tuneRooms("k", "ch-5", channel("ch-6")))
        advanceTimeBy(200)
        server.operationError = null
        server.publish(devices = listOf(self.idleCopy(), tv, other.copy(sessionId = "k2")))
        settle()
        settle()
        assertEquals(listOf("k" to "ch-6", "k2" to "ch-6"), server.operations.map { it.sessionId to it.channelId }.distinct())
        assertTrue(server.operations.all { it.action == "tune" && it.sourceId == other.id })
        assertNull(devices.state.value.tuning)

        server.publish(devices = listOf(self.idleCopy(), tv.copy(groupId = null, sessionId = "alone")))
        settle()
        assertFalse(devices.tuneRooms("alone", "ch-5", channel("ch-6")), "one screen is its own matter")

        server.publish(devices = listOf(self.idleCopy(), tv, other))
        settle()
        server.holdOperations = true
        devices.tuneRooms("k", "ch-5", channel("ch-7"))
        settle()
        assertEquals("ch-7", devices.tuningTo("k"))
        // The remote of that screen is at the next channel already, whose viewing the server has yet to hear of.
        assertTrue(devices.tuneRooms("opens there", "ch-7", channel("ch-8")))
        assertFalse(devices.tuneRooms("another screen", "ch-1", channel("ch-8")))
        settle()
        assertEquals(listOf(other.id, "k", "ch-8"), server.operations.last().let { listOf(it.sourceId, it.sessionId, it.channelId) })
        // Its viewer picked something else there meanwhile.
        server.publish(devices = listOf(self.idleCopy(), tv, other.copy(sessionId = "k3", channelId = "ch-9", groupId = null)))
        settle()
        assertNull(devices.state.value.tuning)
    }

    @Test fun aPickerForAChannelLeavesOutScreensThatCannotPlayOne() {
        val tv = leader.copy(contentId = null, fileId = null, channelId = "ch-5", channelName = "News", channelNumber = "5", groupId = null)
        val able = idle.copy(id = "able", channels = true)
        val roster = RemoteSnapshot("me", 1, 0, listOf(tv, idle, able))
        val state = RemoteState(roster, group = true, launch = true, channels = true, rooms = RoomsState(tv, setOf(tv.id), setOf(tv.id)))
        val picker = assertNotNull(state.picker(state.roomOrder()))
        assertEquals(listOf(tv.id, "able"), picker.rooms.map { it.device.id })
        assertEquals(RoomsChannel("ch-5", "5 News"), picker.channel)
        val phone = able.copy(id = "phone", platform = "android")
        val launches = state.copy(roster = roster.copy(devices = listOf(tv, phone, phone.copy(id = "older", channels = false))))
        assertEquals(listOf("phone", "older"), launches.launchTargets().map { it.id })
        assertEquals(listOf("phone"), launches.launchTargets(channel = true).map { it.id })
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
        opens: String? = if (session == null) UUID.randomUUID().toString() else null,
    ) = RemoteCommand(
        id = UUID.randomUUID().toString(), operationId = operation, operationAction = operationAction, action = action,
        sessionId = session, contentId = content, fileId = file, position = 100.0, paused = paused,
        playbackAttemptId = opens,
        expiresAtMs = serverNow() + 90_000,
    )

    private fun channelCommand(
        action: String, channel: String, session: String? = null, opens: String? = null, operationAction: String = action,
        operation: String = UUID.randomUUID().toString(),
    ) = command(action, session, operationAction = operationAction, operation = operation, opens = opens)
        .copy(contentId = null, fileId = null, position = null, channelId = channel)

    private fun viewing(number: Int) = "00000000-0000-4000-8000-00000000000$number"

    private fun channel(id: String) = TvChannel(id = id, number = id.removePrefix("ch-"), name = "Channel", mode = "live")

    private inner class Fixture(val test: TestScope, tv: Boolean, sampleTime: Boolean, timings: SyncTimings, channels: Boolean = false) {
        /** What the viewer's watch progress was set to. */
        val saved = mutableListOf<Double>()
        val server = Server(test)
        var scope = AuthScopeSnapshot("server", "p1", "https://fixture.example", null)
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
        val identity = DefaultIdentityTransitionBarrier()
        private val streams = Streams()
        val devices = RemoteDevices(
            PlaybackV2Api(server.client, ApiV2Gate.Unrestricted), tokens, identity,
            object : DeviceMetadataProvider {
                override suspend fun current() = SiloDeviceMetadata("me", "Bedroom", "android-tv")
            },
            lifecycle, timings, releases = streams, lasting = test.backgroundScope,
        )
        val player = Player(devices, test, changesSpeed = !tv)
        val opened = mutableListOf<RemoteStart>()
        val live = LiveTv(devices, streams, test)
        var visible = true
        private var foreground: Job? = null

        /** A leader that has landed says so a few times. */
        fun leaderPlaysOn() = repeat(2) { again ->
            advanceTimeBy(225)
            server.publish(devices = server.shows().map { if (it.leader) it.copy(position = it.position + 0.001 * (1 - 2 * again)) else it }, quietly = true)
        }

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
            if (channels) server.features += "remote_channels_v1"
            test.backgroundScope.launch { devices.channelStart.collect { if (it != null) live.take(it) } }
            enter()
        }

        private val isTv = tv

        /** The app comes to the front. */
        fun enter() {
            foreground = test.backgroundScope.launch {
                devices.foreground(isTv, canOpen = { true }, isVisible = { visible }, openChannels = { live.shows++ }) { start ->
                    opened += start
                    // Mounted, but its first frame never comes.
                    player.open(Frame(
                        start.contentId, start.fileId, "new", start.attempt, start.position, start.paused, presented = false,
                    ))
                }
            }
        }

        /** The app goes to the background. */
        fun leave() { foreground?.cancel() }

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

    /** A screen of a server that knows channels. Nothing plays yet. */
    private fun withChannels(tv: Boolean = true, body: suspend Fixture.() -> Unit) = runTest {
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        val fixture = Fixture(this, tv, sampleTime = true, SyncTimings(), channels = true)
        fixture.server.publish(devices = listOf(self.idleCopy().copy(channels = true), idle.copy(channels = true)))
        fixture.devices.attach(fixture.live)
        fixture.settle()
        fixture.server.replies.clear()
        fixture.body()
    }

    /** The streams the server still counts. One whose channel has gone is freed once the server answers. */
    private class Streams : RemoteChannelReleases {
        var answers = true
        var inUse: String? = null
            set(value) {
                value?.let(taken::add)
                field = value
            }
        private val taken = mutableSetOf<String>()
        override fun isOpen(viewing: String) = viewing in taken
        override suspend fun released(viewing: String): Boolean {
            if (answers && viewing != inUse) taken -= viewing
            return viewing !in taken
        }
    }

    /**
     * Live TV, whose picture comes [picturesAfterMs] later, or not at all. What the real one does between two channels
     * is for LiveRoomsTest.
     */
    private class LiveTv(private val devices: RemoteDevices, private val streams: Streams, private val test: TestScope) : RemoteChannelPlayer {
        var shows = 0
        var picturesAfterMs: Long? = 1_000
        var refuses: String? = null
        var confirmsStops by streams::answers
        val opened = mutableListOf<String>()
        var stops = 0
        var goneLive = 0
        private var opening: RemoteChannelStart? = null
        var now: RemoteChannel? = null
            private set

        override val viewing get() = opening?.viewing ?: now?.viewing

        fun take(start: RemoteChannelStart) {
            devices.takeChannelStart(start)
            open(start)
        }

        /** The viewer's own pick. */
        fun watch(channel: RemoteChannel?) {
            opening = null
            now = channel
            streams.inUse = channel?.viewing
            devices.report(this, channel)
        }

        override fun open(start: RemoteChannelStart) {
            opening?.end(RemoteChannelStart.End.Refused(null))
            opening = start
            opened += start.channelId
            test.backgroundScope.launch {
                delay(picturesAfterMs ?: return@launch)
                if (opening !== start || !start.isWanted()) return@launch
                opening = null
                refuses?.let { return@launch start.end(RemoteChannelStart.End.Refused(it)) }
                now = RemoteChannel(start.viewing, start.channelId, paused = false)
                streams.inUse = start.viewing
                devices.report(this@LiveTv, now)
                start.end(RemoteChannelStart.End.Shown)
            }
        }

        override fun giveUp(start: RemoteChannelStart) {
            if (opening === start) opening = null
            start.end(RemoteChannelStart.End.Refused(null))
        }

        override fun setPlaying(playing: Boolean) { watch(now?.copy(paused = !playing)) }
        override fun goLive() { goneLive++; setPlaying(true) }
        override suspend fun stop() {
            stops++
            opening?.end(RemoteChannelStart.End.Refused(null))
            watch(null)
        }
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
        var started = false
        var closesAfterMs = 0L
        /** A seek stands still this long before the picture moves on. */
        var landsAfterMs = 0L
        /** The old picture stays until then, because the server prepares another stream. */
        var changesStream = false
        /** The next stream is not there yet, so the player cannot say where it is. */
        var mounting = false
        var visible = true
        private var landsAt = 0L
        private var before = 0.0
        private val landing get() = SystemClock.elapsedRealtime() < landsAt
        /** Play shows this much later. */
        var startsAfterMs = 0L
        /** The film is over. The screen still says that it plays. */
        var ended = false
            set(value) { frame.value = frame.value.copy(position = position()); field = value; since = SystemClock.elapsedRealtime() }
        /** Presses of Play on this device that asked for the sound. */
        var regains = 0
        var interrupted = false
            set(value) { frame.value = frame.value.copy(position = position()); field = value; since = SystemClock.elapsedRealtime() }
        var speed = 1.0
            set(value) { frame.value = frame.value.copy(position = position()); field = value; since = SystemClock.elapsedRealtime() }
        /** Its clock reads this much too early and too late in turns. */
        var jitter = 0.0
        private var since = 0L
        private val moving get() = !frame.value.paused && frame.value.presented && !held && !interrupted && !ended && !landing
        fun position() = if (landing && changesStream) before else frame.value.position + if (moving) (SystemClock.elapsedRealtime() - since).coerceAtLeast(0) / 1_000.0 * speed else 0.0
        private val owner = RemotePlayer(
            position = { if (mounting) null else position() + if (SystemClock.elapsedRealtime() / 100 % 2 == 0L) jitter else -jitter },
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
            visible = { visible },
            start = { started = true },
            ready = { !landing && !ended },
            ended = { ended },
            regain = { regains++; false },
            seeking = { landing },
            unsettledSeek = { frame.value.position.takeIf { landing } },
            hold = { if (it) holds++; if (it != held) { frame.value = frame.value.copy(position = position()); held = it; since = SystemClock.elapsedRealtime() } },
            play = { playing, viewer -> byViewer += (if (playing) "play" else "pause") to viewer; play(playing); if (playing) since += startsAfterMs },
            seek = { at, viewer -> byViewer += "seek" to viewer; seeks += at; jump(at) },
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
        fun seekHere() = jump(position())
        private fun jump(at: Double) {
            before = position()
            landsAt = 0
            show { it.copy(position = at) }
            since += landsAfterMs
            landsAt = SystemClock.elapsedRealtime() + landsAfterMs
        }
        fun show(change: (Frame) -> Frame) {
            frame.value = change(if (landing) frame.value else frame.value.copy(position = position()))
            since = SystemClock.elapsedRealtime()
            val now = frame.value
            devices.report(owner, RemoteOutput(
                now.content, now.file, now.session, now.position, 3_600.0, now.paused, null, null,
                now.presented, failed = false, now.attempt, eligible = true, advancing = now.advancing,
            ))
        }
    }

    /** The server shows this screen on [line] from [atMs] on. */
    private class Heard(val atMs: Long, val position: Double, val readMs: Long) {
        val line get() = position - readMs / 1_000.0
    }

    private class Server(private val test: TestScope) {
        val synced = mutableListOf<RemotePresence>()
        /** Whose each of [synced] was. */
        val syncedBy = mutableListOf<String?>()
        val operations = mutableListOf<RemoteOperation>()
        val replies = mutableListOf<RemoteResponse>()
        val replied = MutableStateFlow(0)
        var platform = "android_tv"
        var features = listOf("remote_devices_v1", "playback_move_v1", "playback_group_v1", "remote_sample_time_v1", "playback_launch_v1")
        /** The server has closed this session. */
        var closed: String? = null
        /** There and back. */
        var networkMs = 0L
        var offline = false
        var operationsHang = false
        /** Answers to a command take this long. */
        var repliesTakeMs = 0L
        var hangs = false
        /** What a screen said of itself, and when the server heard it. */
        val heard = mutableListOf<Heard>()
        var syncError: String? = null
        var operationError: String? = null
        var holdOperations = false
        /** So many requests are taken without their sender hearing of it. */
        var losesAnswers = 0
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
        fun shows() = playedOn()
        private fun playedOn() = roster.value.devices.map {
            if (it.sessionId == null) it else it.copy(position = it.jumpPosition(0, SystemClock.elapsedRealtime() - writtenAt))
        }
        // Stamped as it leaves. A slow machine must not look like a slow network.
        private fun answer() = SiloJson.encodeToString(roster.value.copy(serverMs = serverNow(), devices = shown ?: playedOn()))

        /** [quietly] changes the roster like the server does for a small jump: whoever waits is not told. */
        fun publish(
            devices: List<RemoteDevice> = playedOn(),
            commands: List<RemoteCommand> = roster.value.commands,
            quietly: Boolean = false,
        ) {
            writtenAt = SystemClock.elapsedRealtime()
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
                if (offline) throw IOException("no route")
                if (hangs) delay(60_000)
                delay(networkMs / 2)
                val body = request.body.toByteArray().decodeToString()
                suspend fun json(text: String, status: HttpStatusCode = HttpStatusCode.OK): HttpResponseData {
                    delay(networkMs / 2)
                    return respond(text, status, headersOf(HttpHeaders.ContentType,
                        if (status == HttpStatusCode.OK) "application/json" else "application/problem+json"))
                }
                suspend fun problem(code: String): HttpResponseData = json(
                    """{"type":"https://siloserver.org/docs/api/v2/problems/$code","title":"No","status":409,"detail":"No."}""",
                    HttpStatusCode.Conflict,
                )
                when (request.url.encodedPath.substringAfterLast('/')) {
                    "capabilities" -> json("""{"installation_id":"i","state":"available","allowed":true,
                        "protocol_versions":[3],"features":[${features.joinToString { "\"$it\"" }}]}""")
                    "sync" -> {
                        val presence = SiloJson.decodeFromString<RemotePresence>(body).also(synced::add)
                        syncedBy += request.attributes[AuthScopeAttributeKey].profileId
                        check(presence.platform == platform)
                        if (presence.sessionId != null && presence.sessionId == closed) return@addHandler problem("conflict")
                        if (presence.position != null) heard += Heard(serverNow(), presence.position!!, presence.sampledAtMs ?: serverNow())
                        if (presence.waitMs > 0 && roster.value.commands.isEmpty()) {
                            withTimeoutOrNull(presence.waitMs.toLong()) { roster.first { it.revision != presence.revision } }
                        }
                        syncError?.let { problem(it) } ?: json(answer())
                    }
                    "operations" -> {
                        if (operationsHang) delay(60_000)
                        val operation = SiloJson.decodeFromString<RemoteOperation>(body).also(operations::add)
                        if (refusesStops && operation.action == "stop_all") return@addHandler problem("conflict")
                        operationError?.let { problem(it) } ?: run {
                            if (operation.id !in receipts) receipts[operation.id] = RemoteReceipt(
                                operation.id, operation.action, if (holdOperations) "pending" else "completed",
                            )
                            if (losesAnswers > 0) {
                                losesAnswers--
                                throw IOException("gone")
                            }
                            publish()
                            json(answer())
                        }
                    }
                    else -> {
                        val reply = SiloJson.decodeFromString<RemoteResponse>(body).also(replies::add)
                        delay(repliesTakeMs)
                        if (reply.result == refuses) return@addHandler problem("conflict")
                        if (reply.position != null) heard += Heard(serverNow(), reply.position!!, reply.sampledAtMs ?: serverNow())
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
