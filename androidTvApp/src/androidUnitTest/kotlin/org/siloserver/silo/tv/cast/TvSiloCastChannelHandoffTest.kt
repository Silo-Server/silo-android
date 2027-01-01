package org.siloserver.silo.tv.cast

import android.app.Application
import java.io.Closeable
import kotlin.test.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.siloserver.silo.cast.SiloCastChannelError
import org.siloserver.silo.cast.SiloCastChannelLaunchRequest
import org.siloserver.silo.cast.SiloCastChannelState
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.cast.SiloCastFeature
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastMessage
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.model.livetv.TvChannel

/** A phone and a TV that shows a channel, over the real connection. The phone is on another profile, so it needs a handoff. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
class TvSiloCastChannelHandoffTest {
    private val timeline = mutableListOf<String>()
    private val tv: ReceiverOverTheWire = ReceiverOverTheWire(awaitPlaybackTeardown = { note("answered") })
    private val knowsChannels = listOf(SiloCastFeature.ReplaceConfirmation, SiloCastFeature.LiveTv)

    @BeforeTest fun start() {
        for (id in listOf("ch-5", "ch-6")) tv.channels[id] = TvChannel(id, "News", mode = "live")
        tv.receiver.start()
    }

    @AfterTest fun stop() = tv.close()

    /** With the login in use at that moment. */
    private fun note(what: String) {
        timeline += "$what ${if (runBlocking { tv.tokens.hasTemporaryScope() }) "phone" else "tv"}"
    }

    /** What the Live TV screen registers. */
    private inner class Channel(var id: String, var viewing: String, var request: String? = null, var film: TvSiloCastPlayer? = null) :
        TvSiloCastPlayer, Closeable {
        private var registration: Closeable? = null
        val handled = mutableListOf<String>()

        fun open(launchId: String? = null) = apply { registration = tv.receiver.registerPlayer(this, launchId) }

        override fun handle(command: SiloCastControlCommand): Boolean {
            handled += command.name
            if (command.name == SiloCastControlCommand.Stop) {
                note("stopped")
                close()
            }
            return true
        }

        override fun state() = state(
            title = "News", sessionId = viewing, channel = SiloCastChannelState(id, "live", canPause = true, requestId = request),
        )

        override val isChannel get() = true

        override var isLaunching = false

        override fun withoutChannel() = film

        override fun close() {
            registration?.close()
        }
    }

    private inner class Film : TvSiloCastPlayer {
        private val registration = tv.receiver.registerPlayer(this)

        override fun handle(command: SiloCastControlCommand): Boolean {
            if (command.name == SiloCastControlCommand.Stop) {
                note("film stopped")
                registration.close()
            }
            return true
        }

        override fun state() = state(title = "Film", sessionId = "session", contentId = "movie-1")
    }

    private fun state(title: String, sessionId: String?, contentId: String? = null, channel: SiloCastChannelState? = null) = SiloCastPlaybackState(
        contentId = contentId, sessionId = sessionId, title = title, isPlaying = true, isLoading = false, isBuffering = false,
        currentTime = 0.0, duration = 0.0, audioTracks = emptyList(), subtitleTracks = emptyList(), qualityOptions = emptyList(),
        activeQualityId = "auto", isQualitySwitching = false, playbackSpeed = 1.0, videoGravity = "fit", hdrEnabled = false,
        supportsVideoGravity = false, supportsHDRToggle = false, volume = 1.0, isMuted = false, hasNextEpisode = false, channel = channel,
    )

    private fun ReceiverOverTheWire.Phone.handOff() {
        offer()
        await<SiloCastMessage.HandoffReady>()
    }

    private fun ReceiverOverTheWire.Phone.asksFor(channel: String, request: String) =
        say(SiloCastMessage.LaunchChannel(SiloCastChannelLaunchRequest(ReceiverOverTheWire.SERVER_ID, channel, request)))

    /** Navigation takes the launch and hands back its ID. */
    private fun ReceiverOverTheWire.Phone.launch(channel: String, request: String): String {
        asksFor(channel, request)
        val launch = runBlocking { withTimeout(15_000) { tv.receiver.launchRequests.first() } }
        assertEquals(channel, assertIs<TvSiloCastReceiver.Launch.Target.Channel>(launch.target).request.channelId)
        return launch.id
    }

    private fun ReceiverOverTheWire.Phone.awaitState(wanted: (SiloCastPlaybackState) -> Boolean): SiloCastPlaybackState {
        while (true) await<SiloCastMessage.State>().state.takeIf(wanted)?.let { return it }
    }

    @Test fun aChannelIsReplacedOnlyWithConsentAndStopsUnderTheLoginThatOpenedIt() {
        Channel("ch-5", "viewing").open()
        tv.Phone(features = knowsChannels).use { phone ->
            phone.offer()
            val asked = phone.await<SiloCastMessage.HandoffCancel>().handoffCancel
            assertEquals("replace_confirmation_required", asked.reason)
            assertEquals("ch-5", asked.nowPlaying?.contentId)
            assertEquals("News", asked.nowPlaying?.title)
            assertEquals(emptyList(), timeline)

            phone.offer { it.copy(replaceConfirmed = true, replacingContentId = "ch-5") }
            phone.await<SiloCastMessage.HandoffReady>()
        }
        assertEquals(listOf("stopped tv", "answered tv"), timeline)
        assertTrue(runBlocking { tv.tokens.hasTemporaryScope() })
    }

    @Test fun anOpenChannelTakesTheNextLaunchWithoutRegisteringAgain() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.handOff()
            val channel = Channel("ch-5", "viewing-1", request = "first").open(phone.launch("ch-5", "first"))
            assertEquals("viewing-1", phone.awaitState { it.channel?.requestId == "first" }.sessionId)

            // Channel up: the login is the phone's already, and the first launch holds nothing up.
            phone.handOff()
            val second = phone.launch("ch-6", "second")
            assertTrue(tv.receiver.continueWithLaunch(channel, second))
            channel.id = "ch-6"; channel.viewing = "viewing-2"; channel.request = "second"
            assertEquals("ch-6", phone.awaitState { it.channel?.requestId == "second" }.channel?.id)

            // A command for the channel before comes too late.
            phone.say(SiloCastMessage.Control(SiloCastControlCommand.pause().copy(sessionId = "viewing-1")))
            phone.say(SiloCastMessage.Control(SiloCastControlCommand.goLive().copy(sessionId = "viewing-2")))
            phone.awaitState { channel.handled.isNotEmpty() }
            assertEquals(listOf("go_live"), channel.handled)
            assertTrue(timeline.none { it.startsWith("stopped") })
        }
    }

    @Test fun aLaunchThatComesToNothingTellsThePhoneAndMakesRoomForTheNext() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.handOff()
            tv.receiver.channelLaunchFailed(phone.launch("ch-5", "first"), SiloCastChannelError.StreamLimit, "No stream is free.")
            assertEquals("stream_limit", phone.await<SiloCastMessage.Error>().error.code)

            // The viewer picks something else before the picture is there.
            phone.offer { it.copy(requestId = "offer-2") }
            phone.await<SiloCastMessage.HandoffReady>()
            tv.receiver.channelLaunchCancelled(phone.launch("ch-6", "second"))
            val cancelled = phone.await<SiloCastMessage.HandoffCancel>().handoffCancel
            assertEquals("offer-2" to "controller_cancelled", cancelled.requestId to cancelled.reason)

            phone.handOff()
            phone.launch("ch-6", "third")
        }
    }

    @Test fun whileAChannelOpensOnlyItsOwnPhoneChangesItAndHearsOfTheNewestAlone() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.handOff()
            // Channel up twice, before the TV has done anything about the first.
            phone.asksFor("ch-5", "first")
            phone.handOff()
            phone.asksFor("ch-6", "second")
            val second = runBlocking { withTimeout(15_000) { tv.receiver.launchRequests.first { it.requestId == "second" } } }.id
            val channel = Channel("ch-6", "viewing", request = "second").open(second).apply { isLaunching = true }

            // It is on the screen now, still without a picture.
            tv.Phone(features = knowsChannels, deviceId = "other").use { other ->
                other.offer()
                assertEquals("launch_pending", other.await<SiloCastMessage.HandoffCancel>().handoffCancel.reason)
            }
            phone.handOff()
            val film = SiloCastLaunchRequest(ReceiverOverTheWire.SERVER_ID, SiloCastPlaybackRequest("movie-1", startFromBeginning = true))
            phone.say(SiloCastMessage.Launch(film))
            assertEquals("launch_pending", phone.await<SiloCastMessage.Error>().error.code)

            phone.handOff()
            val third = phone.launch("ch-5", "third")
            tv.receiver.channelLaunchFailed(second, SiloCastChannelError.Unavailable, "Too late to matter.")
            assertTrue(tv.receiver.continueWithLaunch(channel, third))
            tv.receiver.channelLaunchFailed(third, SiloCastChannelError.StreamLimit, "No stream is free.")
            assertEquals("stream_limit", phone.await<SiloCastMessage.Error>().error.code)
        }
    }

    private val TvSiloCastReceiver.Launch.requestId get() = (target as? TvSiloCastReceiver.Launch.Target.Channel)?.request?.requestId

    @Test fun aFilmStopsOnlyForAChannelThatCanBePlayedAndBeforeThatStarts() {
        tv.channels["ch-7"] = TvChannel("ch-7", "Odd", mode = "live", unplayable = TvChannel.UNPLAYABLE_UNSUPPORTED)
        tv.Phone(features = knowsChannels).use { phone ->
            phone.handOff()
            timeline.clear()
            Film()
            for (id in listOf("ch-7", "hidden")) {
                phone.handOff()
                phone.asksFor(id, "request")
                assertEquals("channel_unavailable", phone.await<SiloCastMessage.Error>().error.code)
            }
            assertEquals(emptyList(), timeline)

            phone.handOff()
            phone.launch("ch-5", "request")
            assertEquals(listOf("film stopped phone", "answered phone"), timeline)
        }
    }

    @Test fun aPhoneThatDoesNotKnowChannelsSeesTheFilmOrAnIdleTv() {
        val film = object : TvSiloCastPlayer {
            val handled = mutableListOf<String>()
            override fun handle(command: SiloCastControlCommand) = handled.add(command.name)
            override fun state() = state(title = "Film", sessionId = "session", contentId = "movie-1")
        }
        tv.Phone(features = listOf(SiloCastFeature.ReplaceConfirmation)).use { phone ->
            val own = Channel("ch-1", "viewing", film = film).open()
            phone.offer()
            assertEquals("movie-1", phone.await<SiloCastMessage.HandoffCancel>().handoffCancel.nowPlaying?.contentId)
            own.close()

            phone.handOff()
            val channel = Channel("ch-1", "viewing", film = film).open()
            val shown = phone.awaitState { it.contentId == "movie-1" }
            assertNull(shown.channel)
            assertEquals("session", shown.sessionId)
            phone.say(SiloCastMessage.Control(SiloCastControlCommand.pause().copy(sessionId = "session")))
            phone.awaitState { film.handled.isNotEmpty() }
            assertEquals(emptyList(), channel.handled)

            // A source channel, or the time between two programs.
            channel.film = null
            val idle = phone.awaitState { it.contentId == null }
            assertEquals("Ready", idle.title)
            assertNull(idle.channel)
            phone.say(SiloCastMessage.Control(SiloCastControlCommand.pause()))
            assertEquals("player_not_ready", phone.await<SiloCastMessage.Error>().error.code)
        }
    }
}
