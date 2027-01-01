package org.siloserver.silo.android.cast

import android.content.Context
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.GuideUiState
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.remote.RemoteFailure
import org.siloserver.silo.common.remote.RemoteState
import org.siloserver.silo.common.remote.RemoteTune
import org.siloserver.silo.common.livetv.LiveStreamPlayer
import org.siloserver.silo.android.ui.screens.cast.RemoteChannelSteps
import org.siloserver.silo.android.ui.screens.livetv.ChannelHandover
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.job
import org.robolectric.Shadows.shadowOf
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.Flow
import kotlin.test.assertIs
import androidx.media3.datasource.DefaultHttpDataSource
import android.os.Looper
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.Json
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.siloserver.silo.cast.SiloCastChannelLaunchRequest
import org.siloserver.silo.cast.SiloCastChannelState
import org.siloserver.silo.cast.SiloCastCloseReason
import org.siloserver.silo.cast.SiloCastContextAction
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.cast.SiloCastError
import org.siloserver.silo.cast.SiloCastFeature
import org.siloserver.silo.cast.SiloCastHandoffCancel
import org.siloserver.silo.cast.SiloCastHandoffCancelReason
import org.siloserver.silo.cast.SiloCastHandoffChallenge
import org.siloserver.silo.cast.SiloCastHandoffOffer
import org.siloserver.silo.cast.SiloCastHandoffReady
import org.siloserver.silo.cast.SiloCastHello
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastMessage
import org.siloserver.silo.cast.SiloCastPeerRole
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cast.SiloCastFrame
import org.siloserver.silo.common.cast.SiloCastFrameBuffer
import org.siloserver.silo.common.cast.SiloCastNsdBrowser
import org.siloserver.silo.common.cast.SiloCastTarget
import org.siloserver.silo.common.cast.SiloCastTransport
import org.siloserver.silo.common.lan.SiloCastSealed
import org.siloserver.silo.common.lan.SiloCastTls
import org.siloserver.silo.common.remote.RemoteMove
import org.siloserver.silo.model.auth.DeviceLoginDecisionResponse
import org.siloserver.silo.model.auth.DeviceLoginLookupResponse
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.apiv2.RemoteOperation
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultDeviceLoginApi
import org.siloserver.silo.network.api.DeviceLoginApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.repository.CatalogRepository

/** A TV that the Remote reached by itself may be controlled, but never gets a sign-in. TVs answer over loopback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SiloCastFollowedTvTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val store = SharedPrefsSiloCastLastTargetStore(context)
    private val tvs = mutableListOf<Tv>()
    private val phones = mutableListOf<Phone>()

    @AfterTest fun closeAll() {
        phones.forEach { it.controller.close() }
        tvs.forEach(Tv::close)
    }

    private val office = Tv("office", "Office", session = "before")
    private val bedroom = Tv("bedroom", "Bedroom", session = "after")

    @Test fun aTvThatWasFollowedNeverGetsASignIn() {
        val phone = Phone().follows(office, bedroom)
        phone.plays("next")
        phone.wasRefusedBy(bedroom)
    }

    @Test fun norDoesItAfterTheConnectionDropped() {
        val phone = Phone().follows(office, bedroom)
        bedroom.drop()
        phone.eventually("it connects again") { bedroom.hellos == 3 && phone.controller.state.value.isConnected }
        phone.plays("next")
        phone.wasRefusedBy(bedroom)
    }

    @Test fun norDoesItAfterTheAppStartsAgain() {
        Phone().follows(office, bedroom).controller.close()
        val phone = Phone()
        phone.controller.onAppForeground()
        phone.eventually("it finds the TV again") { phone.controller.state.value.destination?.deviceId == "bedroom" }
        phone.plays("next")
        phone.wasRefusedBy(bedroom)
    }

    @Test fun aFollowedTvThatIsSignedInPlaysAtOnceAndLearnsLittle() {
        bedroom.signedIn = true
        val phone = Phone().follows(office, bedroom)
        phone.plays("next")
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        phone.eventually("the remote shows it") { phone.controller.state.value.launch == null }
        assertNull(phone.controller.state.value.error)
        // Its token is worth nothing, and what it is offered is only what the protocol needs.
        phone.plays("another")
        phone.eventually("that one starts too") { bedroom.launches == listOf("next", "another") }
        for (offer in bedroom.offers) {
            assertEquals(listOf(null, null, null, null), listOf(offer.resumeToken, offer.title, offer.profileName, offer.serverName))
        }
        assertTrue(phone.approved.isEmpty())
        assertEquals(true, store.load()?.followed, "playing there is no pick")
        assertEquals(2, bedroom.hellos, "a Play uses the connection there is")
        phone.controller.connect(bedroom.target)
        phone.eventually("the pick is remembered") { store.load()?.followed == false }
        phone.plays("third")
        phone.eventually("the third one starts") { bedroom.launches.size == 3 }
        assertNull(bedroom.offers.last().resumeToken, "nothing it said before the pick counts")
    }

    @Test fun theSameTvPickedByTheViewerWorksAsBefore() {
        val phone = Phone().follows(office, bedroom)
        phone.plays("next")
        phone.wasRefusedBy(bedroom)
        phone.controller.connect(bedroom.target)
        phone.eventually("the viewer's pick connects") { phone.controller.state.value.destination?.deviceId == "bedroom" }
        phone.plays("next")
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        assertEquals(listOf("bedroom"), phone.approved)
        phone.plays("another")
        phone.eventually("that one starts too") { bedroom.launches == listOf("next", "another") }
        assertEquals("token-bedroom", bedroom.offers.last().resumeToken)
        assertEquals("Anna", bedroom.offers.last().profileName)
        assertEquals(false, store.load()?.followed)
    }

    @Test fun aPickCountsWhileTheRemoteIsThereAlreadyAndLasts() {
        val first = Phone().follows(office, bedroom)
        assertEquals(true, store.load()?.followed)
        first.controller.connect(bedroom.target)
        first.eventually("the pick is remembered") { store.load()?.followed == false }
        first.controller.close()

        val phone = Phone()
        phone.controller.onAppForeground()
        phone.eventually("it finds the TV again") { phone.controller.state.value.destination?.deviceId == "bedroom" }
        phone.plays("next")
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        assertEquals(listOf("bedroom"), phone.approved)
    }

    @Test fun aPickOfTheTvItFollowedToConnectsAnew() {
        val phone = Phone().follows(office, bedroom)
        phone.controller.connect(bedroom.target)
        phone.eventually("it dials again") { bedroom.hellos == 3 && phone.controller.state.value.isConnected }
        phone.plays("next")
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        assertEquals(listOf("bedroom"), phone.approved)
        assertEquals(3, bedroom.hellos, "once is enough")
    }

    @Test fun aPickGoesToThePickedAddressAndNotToTheOneItFollowedTo() {
        val real = Tv("bedroom", "Bedroom", session = "after")
        val phone = Phone()
        phone.finds(real)
        phone.controller.launchOnTarget(real.target, SiloCastPlay.Title(SiloCastLaunchRequest("server", film("first"))))
        phone.eventually("the picked TV gets its sign-in") { real.launches == listOf("first") }
        phone.finds(bedroom)
        phone.follows(office, bedroom)
        phone.approved.clear()
        phone.looked.clear()

        phone.finds(real)
        phone.controller.launchOnTarget(real.target, SiloCastPlay.Title(SiloCastLaunchRequest("server", film("next"))))
        phone.eventually("the film starts on the picked TV") { real.launches == listOf("first", "next") }
        assertTrue(phone.isAt(real))
        assertEquals("token-bedroom", real.offers.last().resumeToken)
        assertTrue(bedroom.offers.isEmpty(), "the other one hears nothing")
        assertTrue(phone.looked.isEmpty())
        assertEquals(false, store.load()?.followed)
    }

    @Test fun aPickWithoutAFilmGoesToTheNewAddressToo() {
        val phone = Phone().follows(office, bedroom)
        val moved = Tv("bedroom", "Bedroom", session = "after")
        phone.finds(moved)
        phone.controller.connect(moved.target)
        phone.eventually("it is connected there") { phone.isAt(moved) }
        phone.plays("next")
        phone.eventually("the film starts") { moved.launches == listOf("next") }
        assertTrue(bedroom.offers.isEmpty())
    }

    @Test fun aPickOfATvThatStartedAgainFindsItsNewPort() {
        val phone = Phone()
        // Nothing listens there any more. The list still showed it when the viewer tapped.
        val before = office.target.copy(port = ServerSocket(0).use { it.localPort })
        phone.controller.connect(before)
        phone.eventually("it goes to the new port") { phone.isAt(office) }
        assertNull(phone.controller.state.value.error)
    }

    @Test fun thePageOfWhatTheTvPlaysKnowsIt() {
        val phone = Phone()
        assertNull(phone.controller.state.value.playing("film"), "no TV is connected")
        phone.controller.connect(office.target)
        phone.eventually("the TV says what it plays") { phone.controller.state.value.playbackState?.contentId == "film" }
        assertEquals(office.id, phone.controller.state.value.playing("film")?.deviceId)
        assertNull(phone.controller.state.value.playing("another film"))
        assertNull(phone.controller.state.value.playing(null))
    }

    @Test fun aChannelStartsWhenTheTvNamesItsRequestAndOnlyAFilmIsAskedAbout() {
        office.signedIn = true
        val phone = Phone()
        val state = phone.controller.state
        phone.controller.connect(office.target)
        phone.eventually("the TV says what it plays") { state.value.playbackState?.contentId == "film" && state.value.playsChannels == true }

        assertNotNull(phone.controller.launchChannelOnConnectedTarget(TvChannel("ch-5", "News", number = "5")))
        assertEquals("film", state.value.pendingReplace?.consent?.contentId)
        phone.controller.confirmReplace()
        phone.eventually("the TV is asked for the channel") { office.channels.size == 1 }
        assertEquals("ch-5", state.value.channelId)
        office.shows("ch-5", request = "another phone's")
        office.shows("ch-5", office.channels[0].requestId, isLoading = true)
        phone.eventually("it loads") { state.value.launch?.sawLoading == true }
        office.shows("ch-5", office.channels[0].requestId)
        phone.eventually("the channel is on") { state.value.launch == null }
        assertEquals("ch-5", state.value.channelId)

        phone.controller.launchChannelOnConnectedTarget(TvChannel("ch-6", "Sports"))
        assertNull(state.value.pendingReplace, "one channel takes the place of another")
        phone.eventually("the TV is asked for that one") { office.channels.size == 2 }
        office.refuses("stream_limit")
        phone.eventually("the phone says why") { state.value.launch == null }
        assertEquals(SiloCastText.Res(CommonR.string.tv_live_refused_limit_title), state.value.error)
    }

    @Test fun whatBecameOfAChannelIsKnownByItsRequest() {
        office.signedIn = true
        val phone = Phone().onAChannel()
        fun sent() = office.channels.size.let { before ->
            phone.sends("ch-5").also { phone.eventually("the TV is asked") { office.channels.size > before } }
        }
        val broken = sent()
        office.shows("ch-5", broken.requestId, error = "Nothing comes from its source.")
        assertEquals(SiloCastChannelOutcome.Refused(SiloCastText.Verbatim("Nothing comes from its source.")), phone.endOf(broken))

        val first = sent()
        val second = sent()
        assertEquals(SiloCastChannelOutcome.Replaced(second), phone.endOf(first))
        office.shows("ch-5", second.requestId)
        assertEquals(SiloCastChannelOutcome.Playing, phone.endOf(second))

        // Only a TV that had been asked can be playing the channel.
        val asked = sent()
        val connections = office.hellos
        office.drop()
        val lost = SiloCastText.Res(CommonR.string.cast_remote_error_lostTv)
        assertEquals(SiloCastChannelOutcome.Lost(lost), phone.endOf(asked))
        phone.eventually("it is connected again") { office.hellos > connections && phone.controller.state.value.let { it.isConnected && it.playsChannels == true } }
        val waits = CompletableDeferred<Unit>()
        phone.controller.freeStreamHere += { _ -> waits.complete(Unit); delay(60_000) }
        val unasked = phone.sends("ch-5")
        phone.eventually("the TV is ready") { waits.isCompleted }
        office.drop()
        assertEquals(SiloCastChannelOutcome.Refused(lost), phone.endOf(unasked))
    }

    @Test fun nothingStopsHereForAnotherViewerAndATvThatChangesItsMindIsHeard() {
        office.signedIn = true
        val holds = HoldingDispatcher()
        val phone = Phone(dispatcher = holds).onAChannel()
        var stopped = 0
        phone.controller.freeStreamHere += { _ -> stopped++ }
        office.beforeReady = { phone.scope = phone.scope.copy(profileId = "p2", identityGeneration = 1) }
        assertIs<SiloCastChannelOutcome.Refused>(phone.endOf(phone.sends("ch-5")))
        assertEquals(0 to 0, stopped to office.channels.size)
        phone.scope = phone.scope.copy(profileId = "p1", identityGeneration = 0)
        office.regrets = true
        // The phone has yet to take in that the TV is ready, or asks who uses it, when it reads the rest.
        for (waits in listOf(holds::isHolding, phone::identityWaits)) {
            office.beforeReady = {
                waits.set(true)
                // By then the phone has sent its offer and waits for the answer.
                Thread.sleep(200)
            }
            val regretted = phone.sends("ch-5")
            phone.eventually("the phone reads that") { phone.controller.state.value.launch == null }
            assertEquals(cancelledOnTv, assertIs<SiloCastChannelOutcome.Refused>(phone.endOf(regretted)).why)
            waits.set(false)
            Thread.sleep(200)
            assertEquals(0 to 0, stopped to office.channels.size)
        }
        // So is one about a film.
        office.beforeReady = { holds.isHolding = true }
        assertTrue(phone.controller.launchOnConnectedTarget(film("first")))
        phone.eventually("the phone reads that") { phone.controller.state.value.launch == null }
        holds.isHolding = false
        Thread.sleep(200)
        assertTrue(office.launches.isEmpty())
        assertTrue(phone.controller.state.value.isConnected)
    }

    /** While it holds, what one coroutine wakes up waits, and only what comes from outside goes on. */
    private class HoldingDispatcher : CoroutineDispatcher() {
        private val isInside = ThreadLocal<Boolean>()
        private val held = ConcurrentLinkedQueue<Runnable>()

        @Volatile var isHolding = false
            set(value) {
                field = value
                if (!value) generateSequence(held::poll).forEach(::run)
            }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (isHolding && isInside.get() == true) held += block else run(block)
        }

        private fun run(block: Runnable) = Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            isInside.set(true)
            try { block.run() } finally { isInside.remove() }
        }
    }

    /** What stopped here for the TV has to come back, or nothing ever starts it again. */
    @Test fun aChannelTheTvWasNotAskedForEndsWhateverEndsTheConnection() {
        office.signedIn = true
        val phone = Phone().onAChannel()
        var waits = CompletableDeferred<Unit>()
        phone.controller.freeStreamHere += { _ -> waits.complete(Unit); delay(60_000) }
        val lost = SiloCastText.Res(CommonR.string.cast_remote_error_lostTv)
        val left = phone.sends("ch-5")
        phone.eventually("the TV is ready") { waits.isCompleted }
        office.disconnects()
        assertEquals(SiloCastChannelOutcome.Refused(lost), phone.endOf(left))

        // The one before it went out, and may be on the TV by now.
        phone.controller.freeStreamHere.clear()
        phone.onAChannel()
        val asked = phone.sends("ch-5")
        phone.eventually("the TV is asked") { office.channels.size == 1 }
        waits = CompletableDeferred()
        phone.controller.freeStreamHere += { _ -> waits.complete(Unit); delay(60_000) }
        val next = phone.sends("ch-6")
        phone.eventually("the TV is ready for the next") { waits.isCompleted }
        office.drop()
        assertEquals(SiloCastChannelOutcome.Replaced(next), phone.endOf(asked))
        assertEquals(SiloCastChannelOutcome.Lost(lost), phone.endOf(next))
    }

    @Test fun aChannelForATvTheViewerDidNotPickEndsToo() {
        val phone = Phone().follows(bedroom, office)
        office.takesTokens = false
        office.shows("ch-1", request = null)
        phone.eventually("a channel is on") { phone.controller.state.value.channelId == "ch-1" }
        assertEquals(SiloCastChannelOutcome.Refused(SiloCastText.Res(CommonR.string.cast_remote_error_codeUnverified)), phone.endOf(phone.sends("ch-5")))
    }

    @Test fun quickPressesAddUpWhileTheChannelsAreLookedUp() {
        office.signedIn = true
        val phone = Phone().onAChannel()
        runBlocking {
            val steps = RemoteChannelSteps(this, { from, by ->
                val to = from.removePrefix("ch-").toInt() + by
                // Longer than the presses have to rest.
                if (to == 3) delay(700)
                TvChannel("ch-$to", "Channel")
            }, phone.controller::press, phone.controller::stands, { phone.controller.state.value.channelId }) { channel, press ->
                phone.controller.launchChannelOnConnectedTarget(channel, press)
            }
            steps.step(1)
            steps.step(1)
        }
        phone.eventually("the TV is asked") { office.channels.isNotEmpty() }
        assertEquals(listOf("ch-3"), office.channels.map { it.channelId })
    }

    @Test fun aPressIsForTheTvAndTheViewerOfThatMoment() {
        office.signedIn = true
        office.busy = true
        val phone = Phone()
        assertNull(phone.controller.press())
        phone.controller.connect(office.target)
        val early = assertNotNull(phone.controller.press(), "the TV is chosen, if not connected yet")
        office.busy = false
        assertEquals(true, runBlocking { phone.controller.takesChannels(early) })
        assertTrue(runBlocking { phone.controller.stands(early) })
        phone.controller.stopPlayback()
        assertFalse(runBlocking { phone.controller.stands(early) }, "Stop ends what was pressed before it")
        val late = assertNotNull(phone.controller.press())
        assertTrue(runBlocking { phone.controller.stands(late) })
        phone.scope = phone.scope.copy(profileId = "p2", identityGeneration = 1)
        assertFalse(runBlocking { phone.controller.stands(late) }, "another viewer did not press it")
    }

    /** All of it without a screen, as while the activity is built anew. */
    @Test fun theChannelHereComesBackOrStaysOffByWhatBecameOfTheOneOnTheTv() {
        office.signedIn = true
        val phone = Phone().onAChannel()
        val viewer = LiveViewer()
        val store = LiveTvStore(unreachable(), unreachable(), CoroutineScope(Dispatchers.Main), { 0L }, { emptyFlow() })
        val rooms = MutableStateFlow(RemoteState())
        var several = false
        val handover = ChannelHandover(
            phone.controller, viewer, rooms, tuneRooms = { several }, giveWay = { viewer.giveWay(LiveStreamPlayer(DefaultHttpDataSource.Factory()), LiveTvChannelViewModel(store)) }, settled = { true },
        )
        fun eventually(what: String, condition: () -> Boolean) = phone.eventually(what) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        fun sends() {
            val before = office.channels.size
            viewer.watch(TvChannel("ch-2", "Here"), GuideUiState()) { it() }
            handover.send(TvChannel("ch-5", "News"), checkNotNull(phone.controller.press())) { error("The TV plays channels.") }
            eventually("the TV is asked") { office.channels.size > before }
            assertTrue(viewer.gaveWay, "the one here has stopped by then")
        }
        sends()
        office.refuses("stream_limit")
        eventually("the phone says why") { handover.next == ChannelHandover.Next.Say(SiloCastText.Res(CommonR.string.tv_live_refused_limit_title)) }
        assertEquals("ch-2" to false, viewer.channel?.id to viewer.gaveWay, "it is back")

        sends()
        val first = phone.scope
        phone.scope = first.copy(profileId = "p2", identityGeneration = 1)
        office.refuses("stream_limit")
        eventually("it does not come back for somebody else") { viewer.channel == null }
        assertNull(handover.next, "who did not pick it")
        phone.scope = first

        sends()
        office.shows("ch-5", office.channels.last().requestId)
        eventually("the remote opens") { handover.next == ChannelHandover.Next.Remote }
        assertNull(viewer.channel)

        sends()
        office.busy = true
        office.drop()
        eventually("the phone says that the TV is gone") { handover.next == ChannelHandover.Next.Say(SiloCastText.Res(CommonR.string.cast_remote_error_lostTv)) }
        assertNull(viewer.channel, "the TV may be playing")

        // Stop, before the TV is back and can say whether it plays channels.
        handover.taken(checkNotNull(handover.next))
        val asked = office.channels.size
        viewer.watch(TvChannel("ch-2", "Here"), GuideUiState()) { it() }
        handover.send(TvChannel("ch-5", "News"), checkNotNull(phone.controller.press())) { error("The TV plays channels.") }
        phone.controller.stopPlayback()
        office.busy = false
        eventually("the pick is over") { handover.viewModelScope.coroutineContext.job.children.none() }
        assertEquals(true, phone.controller.state.value.playsChannels)
        assertEquals(asked to null, office.channels.size to handover.next)
        assertEquals("ch-2" to false, viewer.channel?.id to viewer.gaveWay)

        // The TV plays with other rooms, and they change channel together. This phone's own channel plays on until then.
        several = true
        viewer.watch(TvChannel("ch-2", "Here"), GuideUiState()) { it() }
        val tune = RemoteTune(RemoteOperation("tune", "tune"), TvChannel("ch-5", "News"))
        rooms.value = RemoteState(tuning = tune)
        handover.send(tune.channel, checkNotNull(phone.controller.press())) { error("The TV plays channels.") }
        Thread.sleep(100)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("ch-2" to null, viewer.channel?.id to handover.next)
        rooms.value = RemoteState(failure = RemoteFailure("failed", everywhere = true))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("ch-2" to null, viewer.channel?.id to handover.next, "the app says why, and nothing stops here")
        rooms.value = RemoteState(tuning = tune)
        handover.send(tune.channel, checkNotNull(phone.controller.press())) { error("The TV plays channels.") }
        Thread.sleep(100)
        shadowOf(Looper.getMainLooper()).idle()
        rooms.value = RemoteState()
        eventually("the remote opens") { handover.next == ChannelHandover.Next.Remote }
        assertEquals(asked to null, office.channels.size to viewer.channel)
    }

    @Test fun theChannelHereStopsOnceTheTvIsReadyAndBeforeTheTvOpensItsOwn() {
        office.signedIn = true
        val phone = Phone().onAChannel()
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        val frees: suspend (SiloCastPlay.Channel) -> Unit = {
            asked.complete(Unit)
            answered.await()
        }
        phone.controller.freeStreamHere += frees
        val first = phone.sends("ch-5")
        phone.eventually("the stream here ends") { asked.isCompleted }
        assertEquals(1, office.offers.size, "the TV has agreed by then")
        assertEquals(0, office.channels.size, "and has yet to be asked for the channel")
        answered.complete(Unit)
        phone.eventually("the TV is asked") { office.channels.size == 1 }
        office.refuses("stream_limit")
        assertIs<SiloCastChannelOutcome.Refused>(phone.endOf(first))

        phone.controller.freeStreamHere -= frees
        val fails: suspend (SiloCastPlay.Channel) -> Unit = { throw SiloCastFailure(CommonR.string.cast_remote_error_unableToCast) }
        phone.controller.freeStreamHere += fails
        assertIs<SiloCastChannelOutcome.Refused>(phone.endOf(phone.sends("ch-5")))
        assertEquals(1, office.channels.size, "no stream is free for it")

        phone.controller.freeStreamHere -= fails
        phone.controller.freeStreamHere += { _ -> phone.scope = phone.scope.copy(profileId = "p2", identityGeneration = 1) }
        val changed = SiloCastText.Res(CommonR.string.cast_remote_error_serverChanged)
        assertEquals(SiloCastChannelOutcome.Refused(changed), phone.endOf(phone.sends("ch-5")))
        phone.eventually("the remote says why") { phone.controller.state.value.error == changed }
        assertEquals(1, office.channels.size, "another profile did not pick it")
    }

    @Test fun aChannelLeftOnTheTvBeforeItsPictureIsNotWaitedFor() {
        office.signedIn = true
        val phone = Phone().onAChannel()
        phone.controller.launchChannelOnConnectedTarget(TvChannel("ch-5", "News"))
        phone.eventually("the TV is asked") { office.channels.size == 1 }
        office.takesBack(office.offers.last().requestId)
        phone.eventually("nothing is starting") { phone.controller.state.value.launch == null }
        assertEquals("ch-1", phone.controller.state.value.channelId)
    }

    @Test fun aChannelOnItsWayIsStoppedAndOneThatPlaysIsSeekedOnlyWithinWhatItKeeps() {
        office.signedIn = true
        val phone = Phone().onAChannel()
        val state = phone.controller.state
        phone.controller.seek(40.0)
        phone.controller.launchChannelOnConnectedTarget(TvChannel("ch-5", "News"))
        phone.eventually("the TV is asked") { office.channels.size == 1 }
        phone.controller.stopPlayback()
        assertNull(state.value.launch)
        phone.eventually("the TV hears it") { office.controls.isNotEmpty() }
        assertEquals(listOf("stop" to null), office.controls.map { it.name to it.sessionId }, "no seek, and no viewing named")

        office.shows("ch-1", request = null, keeps = 30.0..60.0)
        phone.eventually("it can be rewound") { state.value.playbackState?.channel?.livePosition == 60.0 }
        phone.controller.seek(5.0)
        phone.eventually("the TV seeks") { office.controls.size == 2 }
        assertEquals(30.0, office.controls[1].seconds)
    }

    @Test fun whatATvCanPlayIsKnownAnewOnEveryConnection() {
        office.signedIn = true
        val phone = Phone()
        val state = phone.controller.state
        phone.controller.connect(office.target)
        phone.eventually("it is connected") { state.value.playsChannels == true }
        office.busy = true
        office.drop()
        phone.eventually("the connection is lost") { state.value.isReconnecting }
        assertNull(state.value.playsChannels)
        office.busy = false
        assertEquals(true, runBlocking { phone.controller.takesChannels(checkNotNull(phone.controller.press())) })
    }

    @Test fun aPickedTvIsPickedAgainAtItsNewAddress() {
        val phone = Phone()
        phone.controller.connect(bedroom.target)
        phone.eventually("it connects") { phone.isAt(bedroom) }
        val moved = Tv("bedroom", "Bedroom", session = "after")
        phone.finds(moved)
        phone.controller.connect(moved.target)
        phone.eventually("it is connected there") { phone.isAt(moved) }
    }

    @Test fun aPlayTheTvHasNotAnsweredGoesAlongWithThePick() {
        bedroom.thinks = true
        val phone = Phone().follows(office, bedroom)
        phone.plays("next")
        phone.eventually("the TV is asked") { bedroom.offers.size == 1 }
        phone.controller.connect(bedroom.target)
        phone.eventually("it is asked again") { bedroom.offers.size == 2 }
        assertEquals("Anna", bedroom.offers.last().profileName, "it is the viewer's TV now")
        bedroom.thinks = false
        phone.eventually("the film starts") { bedroom.launches.isNotEmpty() && phone.controller.state.value.launch == null }
        assertEquals(listOf("next"), bedroom.launches)
        assertEquals(listOf("bedroom"), phone.approved)
        assertNull(phone.controller.state.value.error)
    }

    @Test fun aPlayWaitsOnWhenThePickChangesNothing() {
        bedroom.thinks = true
        val phone = Phone()
        phone.controller.launchOnTarget(bedroom.target, SiloCastPlay.Title(SiloCastLaunchRequest("server", film("next"))))
        phone.eventually("the TV is asked") { bedroom.offers.size == 1 }
        phone.controller.connect(bedroom.target)
        Thread.sleep(300)
        bedroom.thinks = false
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        assertEquals(1, bedroom.offers.size)
        assertEquals(1, bedroom.hellos)
    }

    @Test fun aWaitingPlayGoesToNoOtherTv() {
        bedroom.thinks = true
        val phone = Phone().follows(office, bedroom)
        phone.plays("next")
        phone.eventually("the TV is asked") { bedroom.offers.size == 1 }
        phone.controller.connect(office.target)
        phone.eventually("the Remote is there") { phone.isAt(office) }
        Thread.sleep(300)
        assertTrue(office.offers.isEmpty())
        assertNull(phone.controller.state.value.launch)
    }

    @Test fun aPlayThatFailedDoesNotStartWithALaterPick() {
        val phone = Phone().follows(office, bedroom)
        phone.plays("next")
        phone.wasRefusedBy(bedroom)
        phone.controller.connect(bedroom.target)
        phone.eventually("the pick connects") { phone.isAt(bedroom) }
        Thread.sleep(300)
        assertEquals(1, bedroom.offers.size)
    }

    @Test fun aPlayTheTvHasTakenIsNotSentAgain() {
        bedroom.signedIn = true
        val phone = Phone().follows(office, bedroom)
        bedroom.reports = false
        phone.plays("next")
        phone.eventually("the TV has it") { bedroom.launches == listOf("next") }
        phone.controller.connect(bedroom.target)
        phone.eventually("it dials again") { bedroom.hellos == 3 && phone.controller.state.value.isConnected }
        Thread.sleep(300)
        assertEquals(listOf("next"), bedroom.launches)
        assertNull(phone.controller.state.value.error)
    }

    @Test fun aPickForAFilmDialsAnewWithoutAComplaint() {
        val phone = Phone().follows(office, bedroom)
        val heard = CopyOnWriteArrayList<SiloCastLaunchFeedback>()
        val listening = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) {
            phone.controller.launchFeedback.collect(heard::add)
        }
        phone.controller.launchOnTarget(bedroom.target, SiloCastPlay.Title(SiloCastLaunchRequest("server", film("next"))))
        phone.eventually("the remote says it started") { SiloCastLaunchFeedback.Started in heard }
        listening.cancel()
        assertEquals(listOf("next"), bedroom.launches)
        assertEquals(3, bedroom.hellos)
        assertFalse(SiloCastLaunchFeedback.Failed in heard, "$heard")
    }

    /** The phone says so in its own language, whatever the TV's words, and without the signal of a failure. */
    @Test fun aPlayCancelledOnTheTvIsNoFailure() {
        bedroom.thinks = true
        val phone = Phone()
        phone.controller.connect(bedroom.target)
        phone.eventually("it connects") { phone.controller.state.value.playbackState != null }
        val heard = CopyOnWriteArrayList<SiloCastLaunchFeedback>()
        val listening = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) {
            phone.controller.launchFeedback.collect(heard::add)
        }
        phone.plays("next")
        phone.eventually("the TV is asked") { bedroom.offers.size == 1 }
        bedroom.takesBack(bedroom.offers.last().requestId)
        phone.eventually("the viewer hears why") { phone.controller.state.value.let { it.launch == null && it.error == cancelledOnTv } }
        bedroom.thinks = false

        bedroom.failsWith = "No room."
        phone.plays("next")
        phone.eventually("that one is a failure") { SiloCastLaunchFeedback.Failed in heard }
        listening.cancel()
        assertEquals(SiloCastText.Verbatim("No room."), phone.controller.state.value.error)
        assertEquals(1, heard.count { it == SiloCastLaunchFeedback.Failed })
    }

    /** It was on its way when the viewer pressed Back, and the TV turns it down after it took the offer back. */
    @Test fun theAnswerToALaunchThatWasCancelledSaysNothingNew() {
        office.signedIn = true
        val phone = Phone().onAChannel()
        phone.sends("ch-5")
        phone.eventually("the TV is asked") { office.channels.size == 1 }
        office.takesBack(office.offers.last().requestId)
        office.refuses("handoff_required")
        phone.eventually("the viewer hears why") { phone.controller.state.value.let { it.launch == null && it.error != null } }
        Thread.sleep(300)
        assertEquals(cancelledOnTv, phone.controller.state.value.error)

        phone.sends("ch-6")
        phone.eventually("the TV is asked again") { office.channels.size == 2 }
        office.refuses("handoff_required")
        phone.eventually("that one has an answer of its own") { phone.controller.state.value.error == SiloCastText.Verbatim("No.") }
    }

    @Test fun aPlayAlsoEndsWhenTheViewersOtherChoiceCannotBeReached() {
        bedroom.thinks = true
        val phone = Phone().follows(office, bedroom)
        phone.plays("next")
        phone.eventually("the TV is asked") { bedroom.offers.size == 1 }
        phone.controller.connect(office.target.copy(serverId = "elsewhere"))
        phone.eventually("the viewer hears why") { phone.controller.state.value.error != null }
        bedroom.thinks = false
        phone.eventually("nothing is starting") { phone.controller.state.value.launch == null }
        assertTrue(phone.approved.isEmpty())
    }

    @Test fun pickingATvForAFilmCountsToo() {
        val phone = Phone()
        phone.controller.launchOnTarget(bedroom.target, SiloCastPlay.Title(SiloCastLaunchRequest("server", film("next"))))
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        assertEquals(listOf("bedroom"), phone.approved)
    }

    @Test fun aTvThatWasPickedBeforeIsOnlyFollowedWhenTheRemoteComesBack() {
        val phone = Phone().follows(office, bedroom)
        phone.follow(from = bedroom, to = office)
        phone.plays("next")
        phone.wasRefusedBy(office)
    }

    @Test fun aPickedTvStaysPickedAfterTheConnectionDropped() {
        val phone = Phone()
        phone.controller.connect(bedroom.target)
        phone.eventually("it connects") { phone.controller.state.value.playbackState != null }
        bedroom.drop()
        phone.eventually("it connects again") { bedroom.hellos == 2 && phone.controller.state.value.isConnected }
        phone.plays("next")
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        assertEquals(listOf("bedroom"), phone.approved)
    }

    @Test fun aRefusedResumeLeavesNothingBehind() {
        store.save(SiloCastPersistedTarget("bedroom", "Bedroom", "server"))
        bedroom.refuses = true
        val phone = Phone()
        phone.controller.onAppForeground()
        phone.eventually("the TV turns it away") { bedroom.turnedAway > 0 }
        bedroom.refuses = false
        phone.follows(office, bedroom)
        phone.plays("next")
        phone.wasRefusedBy(bedroom)
    }

    @Test fun norDoesAResumeThatTheViewerLeft() {
        store.save(SiloCastPersistedTarget("bedroom", "Bedroom", "server"))
        val phone = Phone().resumes(bedroom)
        phone.follows(office, bedroom)
        phone.plays("next")
        phone.wasRefusedBy(bedroom)
    }

    @Test fun aPickedTvThatWasResumedCanBeSignedInLater() {
        store.save(SiloCastPersistedTarget("bedroom", "Bedroom", "server"))
        bedroom.signedIn = true
        val phone = Phone().resumes(bedroom)
        phone.plays("next")
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        assertTrue(phone.approved.isEmpty())
        bedroom.signedIn = false
        bedroom.takesTokens = false
        phone.eventually("the remote shows it") { phone.controller.state.value.launch == null }
        phone.plays("another")
        phone.eventually("that one starts too") { bedroom.launches == listOf("next", "another") }
        assertEquals(listOf("bedroom"), phone.approved)
    }

    @Test fun aPickRightAfterDisconnectingDialsAnew() {
        val phone = Phone()
        phone.controller.connect(bedroom.target)
        repeat(20) { round ->
            phone.eventually("it connects") { phone.controller.state.value.isConnected && phone.isAt(bedroom) }
            phone.controller.disconnect()
            phone.controller.connect(bedroom.target)
            phone.eventually("round $round dials") { bedroom.dialled == round + 2 }
        }
    }

    @Test fun aPickOfTheTvThatWasJustResumedKeepsTheConnection() {
        store.save(SiloCastPersistedTarget("bedroom", "Bedroom", "server"))
        val phone = Phone().resumes(bedroom)
        phone.controller.connect(bedroom.target)
        phone.controller.launchOnTarget(bedroom.target, SiloCastPlay.Title(SiloCastLaunchRequest("server", film("next"))))
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        assertEquals(listOf("bedroom"), phone.approved)
        assertEquals(1, bedroom.hellos)
    }

    @Test fun somethingElseUnderTheNameAndIdOfAPickedTvIsNotThatTv() {
        val phone = Phone()
        phone.controller.launchOnTarget(office.target, SiloCastPlay.Title(SiloCastLaunchRequest("server", film("first"))))
        phone.eventually("the picked TV gets its sign-in") { phone.controller.state.value.playbackState?.sessionId == "before-first" }
        bedroom.film = "first"
        phone.follow(from = office, to = bedroom, session = "before-first")
        phone.approved.clear()
        phone.looked.clear()
        val other = Tv("office", "Office", session = "before")
        other.film = "first"
        phone.finds(other)
        phone.follow(from = bedroom, to = other)
        phone.plays("next")
        phone.wasRefusedBy(other)
    }

    @Test fun aReconnectGoesToTheTvItLost() {
        val phone = Phone()
        phone.controller.connect(office.target)
        phone.eventually("it connects") { phone.controller.state.value.playbackState != null }
        val other = Tv("office", "Office", session = "before")
        phone.finds(other)
        office.drop()
        phone.eventually("it connects again") { office.hellos == 2 || other.hellos > 0 }
        assertEquals(0, other.hellos)
    }

    /** An Apple TV takes another port when it starts to play. The network says so before the phone loses it, or after. */
    @Test fun aReconnectFindsTheTvAtItsNewPort() {
        val phone = Phone()
        phone.controller.connect(office.target)
        phone.eventually("it connects") { phone.controller.state.value.playbackState != null }
        val moved = Tv("office", "Office", session = "before")
        phone.finds(moved)
        office.close()
        phone.eventually("it connects at the new port") { phone.isAt(moved) && moved.hellos == 1 }

        val again = Tv("office", "Office", session = "before")
        moved.close()
        phone.eventually("it is lost") { phone.controller.state.value.isReconnecting }
        phone.finds(again)
        phone.eventually("it connects at the next one") { phone.isAt(again) && again.hellos == 1 }

        val elsewhere = Tv("office", "Office", session = "before", server = "another")
        phone.finds(elsewhere)
        again.close()
        phone.eventually("it gives up") { phone.controller.state.value.let { !it.isReconnecting && it.error != null } }
        assertEquals(0, elsewhere.dialled, "a TV of another server is not the one it lost")
    }

    @Test fun aTvRememberedByAnEarlierVersionCountsAsPicked() {
        context.getSharedPreferences("silocast", Context.MODE_PRIVATE).edit()
            .putString("last_target", """{"deviceId":"bedroom","name":"Bedroom","serverId":"server"}""").commit()
        val phone = Phone()
        phone.controller.onAppForeground()
        phone.eventually("it finds the TV again") { phone.controller.state.value.destination?.deviceId == "bedroom" }
        phone.plays("next")
        phone.eventually("the film starts") { bedroom.launches == listOf("next") }
        assertEquals(listOf("bedroom"), phone.approved)
    }

    private val key = ByteArray(16) { it.toByte() }

    /** The phone scanned this Roku's code at [tv]'s address. */
    private fun paired(tv: Tv) = SiloCastRememberedRoku.from(tv.target, key)

    /** It says it is the paired Roku, and that it needs no key. */
    private fun Phone.neverTalksOpenlyTo(tv: Tv) {
        eventually("the phone comes") { tv.heard.isNotEmpty() }
        assertNotNull(SiloCastSealed.readHello(tv.heard.first()), "it asks for the key first, not ${tv.heard.first()}")
        assertEquals(1, tv.heard.size)
        assertFalse(isAt(tv))
        assertTrue(tv.offers.isEmpty() && approved.isEmpty() && looked.isEmpty())
    }

    @Test fun aPairedRokuIsNotResumedWithoutItsKey() {
        val other = Tv("roku", "Den", session = "after", transport = SiloCastTransport.Plain)
        store.save(SiloCastPersistedTarget("roku", "Den", "server", isRoku = true))
        val phone = Phone(paired(other))
        phone.finds(other)
        phone.controller.onAppForeground()
        phone.neverTalksOpenlyTo(other)
        assertFalse(phone.controller.launchOnConnectedTarget(film("next")), "a Play is for this phone")
    }

    @Test fun aTvUnderTheIdOfTheRokuIsNotResumed() {
        val other = Tv("roku", "Den", session = "after")
        store.save(SiloCastPersistedTarget("roku", "Den", "server", isRoku = true))
        val phone = Phone(paired(other))
        phone.finds(other)
        phone.controller.onAppForeground()
        Thread.sleep(500)
        assertEquals(0, other.dialled)
    }

    @Test fun norDoesTheRemoteFollowToOneWithoutItsKey() {
        val other = Tv("roku", "Den", session = "after", transport = SiloCastTransport.Plain)
        val phone = Phone(paired(other))
        phone.finds(other)
        phone.controller.connect(office.target)
        phone.eventually("it connects") { phone.controller.state.value.playbackState != null }
        phone.controller.follow(
            RemoteMove("before", RemoteDevice("roku", "Den", "roku", "after", "film", "1", groupId = null, leader = true)),
        )
        phone.neverTalksOpenlyTo(other)
        assertTrue(phone.isAt(office))
    }

    @Test fun aPairedRokuIsResumedAndSignedInAsBefore() {
        val roku = Tv("roku", "Den", session = "after", transport = SiloCastTransport.Sealed, key = key)
        store.save(SiloCastPersistedTarget("roku", "Den", "server", isRoku = true))
        val phone = Phone(paired(roku))
        phone.finds(roku)
        phone.resumes(roku)
        phone.plays("next")
        phone.eventually("the film starts") { roku.launches == listOf("next") }
        assertEquals(listOf("roku"), phone.approved)
    }

    @Test fun aWaitingPlayIsNotTakenAlongForAnotherProfile() {
        bedroom.thinks = true
        val phone = Phone().follows(office, bedroom)
        phone.plays("next")
        phone.eventually("the TV is asked") { bedroom.offers.size == 1 }
        bedroom.reports = false
        bedroom.busy = true
        phone.controller.connect(bedroom.target)
        phone.eventually("the phone dials") { bedroom.dialled == 3 }
        phone.scope = phone.scope.copy(profileId = "p2", identityGeneration = 1)
        bedroom.busy = false
        val text = SiloCastText.Res(CommonR.string.cast_remote_error_serverChanged)
        phone.eventually("the Play ends") { phone.controller.state.value.let { it.isConnected && it.launch == null && it.error == text } }
        bedroom.thinks = false
        Thread.sleep(300)
        assertEquals(1, bedroom.offers.size)
        assertTrue(bedroom.launches.isEmpty() && phone.approved.isEmpty())
    }

    @Test fun aWaitingPlayReplacesNothingAtAnotherAddress() {
        bedroom.thinks = true
        val phone = Phone().follows(office, bedroom)
        phone.plays("next")
        phone.eventually("the TV is asked") { bedroom.offers.size == 1 }
        val real = Tv("bedroom", "Bedroom", session = "after")
        real.signedIn = true
        phone.finds(real)
        phone.controller.connect(real.target)
        val text = SiloCastText.Res(CommonR.string.cast_remote_error_didNotStart)
        phone.eventually("the viewer hears of it") { phone.isAt(real) && phone.controller.state.value.let { it.playbackState != null && it.error == text } }
        phone.keepsTheErrorOf(real, text)
        assertTrue(real.offers.isEmpty() && real.launches.isEmpty())
    }

    @Test fun aRefusedPlaysErrorStaysWhileTheTvReports() {
        val phone = Phone()
        phone.controller.connect(bedroom.target)
        phone.eventually("the TV says what it plays") { phone.controller.state.value.playbackState != null }
        bedroom.failsWith = "Remote playback handoff failed."
        phone.plays("next")
        phone.keepsTheErrorOf(bedroom, SiloCastText.Verbatim("Remote playback handoff failed."))

        phone.plays("next")
        phone.eventually("it is turned down again") { bedroom.offers.size == 2 && phone.controller.state.value.error != null }
        bedroom.failsWith = null
        phone.plays("next")
        assertNull(phone.controller.state.value.error, "another Play takes the error away at once")
        phone.eventually("the film starts") { phone.controller.state.value.playbackState?.contentId == "next" }
        assertNull(phone.controller.state.value.error)
    }

    @Test fun soDoesTheErrorOfAPlayThatFailedOnTheTv() {
        bedroom.signedIn = true
        val phone = Phone()
        phone.controller.connect(bedroom.target)
        phone.eventually("the TV says what it plays") { phone.controller.state.value.playbackState != null }
        bedroom.reports = false
        phone.plays("next")
        phone.eventually("the TV gets the film") { bedroom.launches == listOf("next") }
        bedroom.complains("This title can't be played.")
        phone.keepsTheErrorOf(bedroom, SiloCastText.Verbatim("This title can't be played."))
    }

    @Test fun anErrorThatStaysGoesByItselfWhenTheTvFallsSilent() {
        bedroom.failsWith = "Remote playback handoff failed."
        val phone = Phone(dispatcher = StandardTestDispatcher(clock))
        // The phone's time stands still meanwhile.
        fun soon(what: String, condition: () -> Boolean) = phone.eventually(what) {
            clock.runCurrent()
            condition()
        }
        phone.controller.connect(bedroom.target)
        soon("the TV says what it plays") { phone.controller.state.value.playbackState != null }
        phone.plays("next")
        soon("the viewer hears why") { phone.controller.state.value.error != null }
        // A Roku and an Apple TV say once that their title ended, and no more after that.
        bedroom.film = "ended"
        bedroom.reportAgain()
        soon("the phone hears of it") { phone.controller.state.value.playbackState?.contentId == "ended" }
        assertNotNull(phone.controller.state.value.error, "it stays for now")
        pass(6.0)
        assertNull(phone.controller.state.value.error)
    }

    @Test fun anErrorThatStaysGoesWithTheConnection() {
        bedroom.failsWith = "Remote playback handoff failed."
        val phone = Phone()
        fun failsAPlay() {
            phone.controller.connect(bedroom.target)
            phone.eventually("the TV says what it plays") { phone.controller.state.value.playbackState != null }
            phone.plays("next")
            phone.eventually("the viewer hears why") { phone.controller.state.value.error != null }
        }
        failsAPlay()
        phone.controller.disconnect()
        assertNull(phone.controller.state.value.error, "the viewer disconnects")
        phone.eventually("the TV hears of it") { bedroom.goodbyes == 1 }

        failsAPlay()
        bedroom.disconnects()
        phone.eventually("the TV disconnects") { phone.controller.state.value.connectedTarget == null }
        phone.eventually("the error goes too") { phone.controller.state.value.error == null }
    }

    @Test fun aQueuedPlayDoesNotLeadBackFromTheTvPickedAfterIt() {
        val phone = Phone()
        phone.identityWaits = true
        phone.controller.launchOnTarget(bedroom.target, SiloCastPlay.Title(SiloCastLaunchRequest("server", film("next"))))
        phone.controller.connect(office.target)
        phone.eventually("the Remote is there") { phone.isAt(office) }
        phone.identityWaits = false
        Thread.sleep(300)
        assertTrue(phone.isAt(office))
        assertEquals(0, bedroom.dialled)
        assertNull(phone.controller.state.value.launch)
    }

    @Test fun aTvOfAnotherServerHearsNothingFromAFollow() {
        val other = Tv("den", "Den", session = "after", server = "elsewhere")
        val phone = Phone()
        phone.finds(other)
        phone.controller.connect(office.target)
        phone.eventually("it connects") { phone.controller.state.value.playbackState != null }
        phone.controller.follow(
            RemoteMove("before", RemoteDevice("x", "Den", "android_tv", "after", "film", "1", groupId = null, leader = true)),
        )
        Thread.sleep(500)
        assertEquals(0, other.dialled)
        assertTrue(phone.isAt(office))
    }

    @Test fun theRemoteOffersEachActionItKnowsOnce() {
        fun action(id: String, name: String) = SiloCastContextAction(id, name)
        bedroom.actions = listOf(action("1", "skip_intro"), action("2", "dance"), action("1", "play_next"), action("3", "play_next")) +
            (0 until 1_000).map { action("many-$it", if (it % 2 == 0) "skip_intro" else "sing-$it") } + action("4", "keep_watching")
        val phone = Phone()
        phone.controller.connect(bedroom.target)
        phone.eventually("it connects") { phone.controller.state.value.playbackState != null }
        assertEquals(listOf("1", "3", "4"), phone.controller.state.value.playbackState?.contextActions?.map { it.id })
    }

    private val clock = TestCoroutineScheduler()

    /** Time goes by for a phone on [clock]. The TVs answer in real time, which is much faster. */
    private fun pass(seconds: Double) = repeat((seconds * 10).toInt()) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        clock.advanceTimeBy(100)
        clock.runCurrent()
        Thread.sleep(5)
    }

    @Test fun aTvThatHangsUpAfterEachHelloIsDialledAFewTimesOnly() {
        for (manners in Manners.entries - Manners.Good) {
            val tv = Tv("den", "Den", session = "after")
            tv.manners = manners
            val phone = Phone(dispatcher = StandardTestDispatcher(clock))
            phone.controller.connect(tv.target)
            pass(3.0)
            assertTrue(tv.dialled <= 3, "$manners: ${tv.dialled} times in three seconds")
            pass(27.0)
            assertEquals(6, tv.dialled, "$manners")
            assertFalse(phone.controller.state.value.isConnected)
            assertEquals(SiloCastText.Res(CommonR.string.cast_remote_error_lostTv), phone.controller.state.value.error)
            phone.controller.close()
        }
    }

    @Test fun aNetworkThatIsBackAfterTwelveSecondsBringsTheRemoteBack() {
        val phone = Phone(dispatcher = StandardTestDispatcher(clock))
        phone.controller.connect(bedroom.target)
        pass(10.0)
        bedroom.refuses = true
        bedroom.drop()
        pass(12.0)
        assertEquals(5, bedroom.turnedAway)
        assertTrue(phone.controller.state.value.isReconnecting)
        bedroom.refuses = false
        pass(3.0)
        assertTrue(phone.controller.state.value.isConnected)

        pass(10.0)
        bedroom.refuses = true
        bedroom.drop()
        pass(30.0)
        assertEquals(5 + 6, bedroom.turnedAway, "gone for good, it gives up")
        assertEquals(SiloCastText.Res(CommonR.string.cast_remote_error_lostTv), phone.controller.state.value.error)
    }

    @Test fun aConnectionThatHeldComesBackAtOnce() {
        val phone = Phone(dispatcher = StandardTestDispatcher(clock))
        fun secondsUntil(what: String, condition: () -> Boolean): Double {
            var passed = 0
            while (!condition()) {
                assertTrue(passed++ < 100, "$what: ${phone.controller.state.value}")
                pass(0.1)
            }
            return passed / 10.0
        }
        fun connected(times: Int) = bedroom.hellos == times && phone.controller.state.value.let { it.isConnected && it.playbackState != null }
        phone.controller.connect(bedroom.target)
        secondsUntil("it connects") { connected(1) }
        pass(10.0)
        bedroom.drop()
        assertTrue(secondsUntil("it dials") { bedroom.dialled == 2 } < 1.0, "it held")
        secondsUntil("it connects again") { connected(2) }
        bedroom.drop()
        assertTrue(secondsUntil("it dials once more") { bedroom.dialled == 3 } >= 1.0, "that one did not hold")
        secondsUntil("it connects a third time") { connected(3) }
        pass(10.0)
        bedroom.drop()
        assertTrue(secondsUntil("it dials") { bedroom.dialled == 4 } < 1.0, "now it held again")
    }

    @Test fun anOlderTvsErrorNeverShowsTheServersAddress() {
        val phone = Phone()
        phone.controller.connect(bedroom.target)
        phone.eventually("it connects") { phone.controller.state.value.isConnected }
        fun shownFor(message: String): SiloCastText? {
            bedroom.failsWith = message
            phone.plays("next")
            phone.eventually("the launch ends") { phone.controller.state.value.let { it.launch == null && it.error != null } }
            return phone.controller.state.value.error
        }
        assertEquals(SiloCastText.Res(CommonR.string.catalog_error_network), shownFor("Failed to connect to /10.0.2.2:18642"))
        assertEquals(SiloCastText.Res(CommonR.string.catalog_error_network), shownFor("This TV can't reach fixture.example."))
        assertEquals(SiloCastText.Verbatim("This TV can't reach Home."), shownFor("This TV can't reach Home."))
    }

    private val cancelledOnTv = SiloCastText.Res(CommonR.string.cast_remote_error_cancelledOnTv)

    private fun film(id: String) = SiloCastPlaybackRequest(contentId = id, startFromBeginning = true)

    private inner class Phone(paired: SiloCastRememberedRoku? = null, dispatcher: CoroutineDispatcher = Dispatchers.IO) {
        val approved = CopyOnWriteArrayList<String>()
        /** Codes this phone asked its server about, for whatever reason. */
        val looked = CopyOnWriteArrayList<String>()
        val browser = SiloCastNsdBrowser(context).apply { setDebugTargets(listOf(office.target, bedroom.target)) }
        private val client = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        @Volatile var scope = AuthScopeSnapshot("server", "p1", "https://fixture.example", null)
        /** It takes a while to find out who is using the phone. */
        @Volatile var identityWaits = false
        val controller = SiloCastController(
            browser = browser,
            serverRegistry = registry(ServerEntry(id = "server", url = "https://fixture.example", fetchedName = "Home")),
            tokenManager = object : TokenManager by TokenManagerImpl() {
                override suspend fun snapshotCurrentScope() = scope.also { while (identityWaits) delay(10) }
                override suspend fun getProfileId() = scope.profileId
            },
            deviceLoginApi = object : DeviceLoginApi by DefaultDeviceLoginApi(client, ApiV2Gate.Unrestricted) {
                override suspend fun lookupDeviceLoginForScope(scope: AuthScopeSnapshot, code: String): ApiResult<DeviceLoginLookupResponse> {
                    looked += code
                    return ApiResult.Success(
                        DeviceLoginLookupResponse("pending", code, "match", clientPurpose = "remote_playback", temporary = true),
                    )
                }
                override suspend fun approveRemotePlaybackForScope(scope: AuthScopeSnapshot, code: String): ApiResult<DeviceLoginDecisionResponse> {
                    val tv = tvs.first { it.code == code }
                    approved += tv.id
                    tv.approved = true
                    return ApiResult.Success(DeviceLoginDecisionResponse("approved"))
                }
                override suspend fun denyDeviceLoginForScope(scope: AuthScopeSnapshot, code: String): ApiResult<DeviceLoginDecisionResponse> {
                    looked += code
                    return ApiResult.Success(DeviceLoginDecisionResponse("denied"))
                }
            },
            catalogRepository = CatalogRepository(CatalogApi(client)),
            lastTargetStore = store,
            deviceNameProvider = { "Phone" },
            deviceIdProvider = { "phone" },
            profileNameProvider = { "Anna" },
            rokuStore = object : SiloCastRokuStore {
                override fun all() = listOfNotNull(paired)
                override fun remember(roku: SiloCastRememberedRoku) = Unit
                override fun forget(deviceId: String) = Unit
            },
            dispatcher = dispatcher,
        ).also { phones += this }

        /** The viewer picked [from]. Its film goes to [to], and the Remote goes with it. */
        fun follows(from: Tv, to: Tv) = apply {
            controller.connect(from.target)
            eventually("the picked TV says what it plays") { controller.state.value.playbackState?.sessionId == from.session }
            follow(from, to)
        }

        /** On [office], with a channel on. */
        fun onAChannel() = apply {
            controller.connect(office.target)
            // The film it reports by itself comes first, or it would take the channel's place.
            eventually("it is connected") { controller.state.value.let { it.playsChannels == true && it.playbackState?.sessionId == office.session } }
            office.shows("ch-1", request = null)
            eventually("a channel is on") { controller.state.value.channelId == "ch-1" }
        }

        fun sends(channel: String) = checkNotNull(controller.launchChannelOnConnectedTarget(TvChannel(channel, "Channel")))

        fun endOf(play: SiloCastPlay.Channel): SiloCastChannelOutcome = runBlocking { withTimeout(15_000) { play.outcome.await() } }

        fun isAt(tv: Tv) = controller.state.value.connectedTarget.let { it?.deviceId == tv.id && it.port == tv.target.port }

        /** The app opens, and goes back to the saved TV by itself. */
        fun resumes(at: Tv) = apply {
            controller.onAppForeground()
            eventually("it finds the TV again") { controller.state.value.destination != null && isAt(at) }
        }

        /** The network shows [tv] now instead of the one with the same ID. */
        fun finds(tv: Tv) {
            browser.setDebugTargets(browser.targets.value.filterNot { it.deviceId == tv.id } + tv.target)
            eventually("the network shows it") { controller.state.value.targets.any { it.deviceId == tv.id && it.port == tv.target.port } }
        }

        fun follow(from: Tv, to: Tv, session: String = from.session) {
            controller.follow(
                RemoteMove(session, RemoteDevice(to.id, to.name, "android_tv", to.session, "film", "1", groupId = null, leader = true)),
            )
            eventually("the Remote follows") {
                isAt(to) && controller.state.value.let { it.playbackState?.sessionId == to.session && it.launch == null }
            }
        }

        /** Play on the phone, and yes to replacing what is on. */
        fun plays(id: String) {
            assertTrue(controller.launchOnConnectedTarget(film(id)))
            if (controller.state.value.pendingReplace != null) controller.confirmReplace()
        }

        fun wasRefusedBy(tv: Tv) {
            eventually("the launch ends") { controller.state.value.let { it.launch == null && it.error != null } }
            assertEquals(SiloCastText.Res(CommonR.string.cast_remote_error_codeUnverified), controller.state.value.error)
            assertNull(controller.state.value.destination, "the viewer is asked to choose a TV")
            eventually("the TV hears of it") { tv.cancelled && tv.goodbyes > 0 }
            assertNull(store.load(), "nothing goes back there by itself")
            assertTrue(approved.isEmpty(), "$approved")
            assertTrue(looked.isEmpty(), "nothing it says goes to the server")
            assertTrue(tv.offers.all { it.resumeToken == null })
            assertTrue(tv.launches.isEmpty())
        }

        /** It outlasts the reports of [tv], then goes with one. */
        fun keepsTheErrorOf(tv: Tv, error: SiloCastText) {
            eventually("the viewer hears why") { controller.state.value.let { it.launch == null && it.error == error } }
            repeat(3) { tv.reportAgain(); Thread.sleep(100) }
            assertEquals(error, controller.state.value.error, "it stays while the TV reports")
            ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
            tv.reportAgain()
            eventually("it goes") { controller.state.value.error == null }
        }

        fun eventually(what: String, condition: () -> Boolean) {
            val until = System.nanoTime() + 15_000_000_000
            while (!condition()) {
                assertTrue(System.nanoTime() < until, "$what: ${controller.state.value}")
                Thread.sleep(10)
            }
        }
    }

    /** How a TV behaves after the first hello. */
    private enum class Manners { Good, HangsUp, UnknownVersion, BrokenFrame }

    /** A TV, or a Roku with [transport]. A sealed one lets in only who knows [key]. */
    private inner class Tv(
        val id: String, val name: String, val session: String,
        private val transport: SiloCastTransport = SiloCastTransport.TlsPsk, private val key: ByteArray? = null,
        server: String = "server",
    ) {
        /** It has its own sign-in for the profile, so it needs none from the phone. */
        @Volatile var signedIn = false
        @Volatile var film = "film"
        @Volatile var actions: List<SiloCastContextAction>? = null
        /** It closes every connection at once. */
        @Volatile var refuses = false
        @Volatile var turnedAway = 0
        @Volatile var dialled = 0
        @Volatile var takesTokens = true
        /** It takes connections only once this is over. */
        @Volatile var busy = false
        @Volatile var manners = Manners.Good
        private val lines = CopyOnWriteArrayList<Frames>()
        /** It says what it plays. */
        @Volatile var reports = true
        /** It answers an offer only once this is over. */
        @Volatile var thinks = false
        @Volatile var beforeReady: (() -> Unit)? = null
        /** It takes every offer back as soon as it said that it is ready. */
        @Volatile var regrets = false
        /** It turns every offer down with this text. */
        @Volatile var failsWith: String? = null
        @Volatile var approved = false
        @Volatile var cancelled = false
        val offers = CopyOnWriteArrayList<SiloCastHandoffOffer>()
        val launches = CopyOnWriteArrayList<String>()
        val channels = CopyOnWriteArrayList<SiloCastChannelLaunchRequest>()
        val controls = CopyOnWriteArrayList<SiloCastControlCommand>()
        @Volatile var hellos = 0
        @Volatile var goodbyes = 0
        private val json = Json { encodeDefaults = false; ignoreUnknownKeys = true }
        private val listener = ServerSocket(0)
        private val open = CopyOnWriteArrayList<AutoCloseable>()
        /** The first thing each phone said. */
        val heard = CopyOnWriteArrayList<String>()
        val code = "$id-${listener.localPort}"
        val target = SiloCastTarget(id, name, "127.0.0.1", listener.localPort, 2, serverId = server, isPlaying = true,
            transport = transport, keyId = key?.let(SiloCastSealed::keyId))

        init {
            tvs += this
            thread(isDaemon = true) {
                while (!listener.isClosed) {
                    val socket = runCatching { listener.accept() }.getOrNull() ?: break
                    dialled++
                    if (refuses) {
                        socket.close()
                        turnedAway++
                        continue
                    }
                    thread(isDaemon = true) {
                        while (busy) Thread.sleep(10)
                        runCatching {
                            if (transport == SiloCastTransport.TlsPsk) {
                                val session = SiloCastTls.accept(socket)
                                open += AutoCloseable { session.close() }
                                serve(Frames(session.input, session.output))
                            } else {
                                open += socket
                                val frames = Frames(socket.getInputStream(), socket.getOutputStream())
                                serve(if (key == null) frames else sealed(frames, key) ?: return@runCatching)
                            }
                        }
                    }
                }
            }
        }

        private open inner class Frames(private val input: InputStream, private val output: OutputStream) {
            private val buffer = SiloCastFrameBuffer()
            private val waiting = ArrayDeque<ByteArray>()
            private val chunk = ByteArray(8_192)
            private var isFirst = true

            open fun read(): ByteArray? {
                while (waiting.isEmpty()) {
                    val read = input.read(chunk)
                    if (read < 0) return null
                    waiting += buffer.append(chunk.copyOf(read))
                }
                return waiting.removeFirst().also { if (isFirst) heard += it.decodeToString() }.also { isFirst = false }
            }

            fun writeNonsense() = synchronized(output) {
                output.write(ByteArray(8) { -1 })
                output.flush()
            }

            open fun write(frame: ByteArray) = synchronized(output) {
                output.write(SiloCastFrame.encode(frame))
                output.flush()
            }
        }

        private fun sealed(frames: Frames, key: ByteArray): Frames? {
            val phone = SiloCastSealed.readHello(frames.read()?.decodeToString() ?: return null) ?: return null
            val nonce = SiloCastSealed.newNonce()
            frames.write(SiloCastSealed.helloText(SiloCastSealed.keyId(key), nonce).encodeToByteArray())
            val keys = SiloCastSealed.sessionKeys(key, phone.nonce, nonce)
            return object : Frames(InputStream.nullInputStream(), OutputStream.nullOutputStream()) {
                private var received = 0L
                private var sent = 0L
                override fun read() = frames.read()?.let { SiloCastSealed.open(keys, SiloCastSealed.FROM_PHONE, received++, it) }
                override fun write(frame: ByteArray) = synchronized(this) {
                    frames.write(SiloCastSealed.seal(keys, SiloCastSealed.FROM_TV, sent++, frame))
                }
            }
        }

        private fun serve(frames: Frames) {
            fun say(message: SiloCastMessage) = frames.write(json.encodeToString(SiloCastMessage.serializer(), message).encodeToByteArray())
            fun ready(requestId: String) = say(
                SiloCastMessage.HandoffReady(SiloCastHandoffReady(requestId, "server", "p1", "2030-01-01T00:00:00Z", signedIn, "token-$id")),
            )
            val versions = if (manners == Manners.UnknownVersion) listOf(99) else listOf(2)
            // First: a phone that heard the hello may be told something at once.
            if (manners != Manners.HangsUp) lines += frames
            say(SiloCastMessage.Hello(SiloCastHello(SiloCastPeerRole.Tv, name, id, "server", "Home", versions, features = SiloCastFeature.receiverFeatures)))
            if (manners == Manners.BrokenFrame) frames.writeNonsense()
            if (manners == Manners.HangsUp) return drop()
            while (true) {
                val frame = frames.read() ?: return
                when (val message = SiloCastMessage.decodeOrNull(json, frame.decodeToString())) {
                    is SiloCastMessage.Hello -> { hellos++; if (reports) say(SiloCastMessage.State(playing(film, session))) }
                    is SiloCastMessage.Ping -> say(SiloCastMessage.Pong())
                    is SiloCastMessage.HandoffOffer -> {
                        val offer = message.handoffOffer
                        cancelled = false
                        offers += offer
                        val failure = failsWith
                        if (failure != null) say(SiloCastMessage.HandoffCancel(SiloCastHandoffCancel(offer.requestId, SiloCastHandoffCancelReason.HandoffFailed, failure)))
                        else if (signedIn || takesTokens && offer.resumeToken == "token-$id") {
                            beforeReady?.invoke()
                            ready(offer.requestId)
                            if (regrets) say(SiloCastMessage.HandoffCancel(SiloCastHandoffCancel(offer.requestId, SiloCastHandoffCancelReason.ControllerCancelled, "Gone.")))
                        } else {
                            thread(isDaemon = true) {
                                while (thinks) Thread.sleep(10)
                                runCatching {
                                    say(SiloCastMessage.HandoffChallenge(SiloCastHandoffChallenge(offer.requestId, code, "match", "2030-01-01T00:00:00Z")))
                                }
                                repeat(300) { if (!approved && !cancelled) Thread.sleep(10) }
                                if (approved) runCatching { ready(offer.requestId) }
                            }
                        }
                    }
                    is SiloCastMessage.HandoffCancel -> { goodbyes = 0; cancelled = true }
                    is SiloCastMessage.Close -> goodbyes++
                    is SiloCastMessage.Launch -> {
                        val film = message.launch.playback.contentId
                        launches += film
                        if (reports) say(SiloCastMessage.State(playing(film, "$session-$film")))
                    }
                    is SiloCastMessage.LaunchChannel -> channels += message.launchChannel
                    is SiloCastMessage.Control -> controls += message.control
                    else -> Unit
                }
            }
        }

        private fun playing(film: String, session: String) = SiloCastPlaybackState(
            contentId = film, sessionId = session, title = film, isPlaying = true, isLoading = false, isBuffering = false,
            currentTime = 10.0, duration = 100.0, audioTracks = emptyList(), subtitleTracks = emptyList(), qualityOptions = emptyList(),
            activeQualityId = "auto", isQualitySwitching = false, playbackSpeed = 1.0, videoGravity = "fit", hdrEnabled = false,
            supportsVideoGravity = false, supportsHDRToggle = false, volume = 1.0, isMuted = false, hasNextEpisode = false,
            contextActions = actions,
        )

        fun reportAgain() = say(SiloCastMessage.State(playing(film, session)))

        fun shows(
            channel: String, request: String?, isLoading: Boolean = false, keeps: ClosedFloatingPointRange<Double>? = null,
            error: String? = null,
        ) = say(
            SiloCastMessage.State(
                playing("", "viewing-$channel").copy(
                    contentId = null, isLoading = isLoading, error = error,
                    channel = SiloCastChannelState(channel, "live", canPause = true, keeps?.start, keeps?.endInclusive, request),
                ),
            ),
        )

        fun refuses(code: String) = say(SiloCastMessage.Error(SiloCastError(code, "No.")))

        fun takesBack(offer: String) =
            say(SiloCastMessage.HandoffCancel(SiloCastHandoffCancel(offer, SiloCastHandoffCancelReason.ControllerCancelled, "Gone.")))

        fun complains(text: String) = say(SiloCastMessage.Error(SiloCastError("launch_failed", text)))

        fun disconnects() = say(SiloCastMessage.Close.withReason(SiloCastCloseReason.TvDisconnected))

        private fun say(message: SiloCastMessage) =
            lines.last().write(json.encodeToString(SiloCastMessage.serializer(), message).encodeToByteArray())

        /** The network drops every connection without a goodbye. */
        fun drop() = open.toList().forEach { open -= it; it.close() }

        fun close() {
            runCatching { listener.close() }
            drop()
        }
    }

    private inline fun <reified T> unreachable(): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java),
    ) { _, method, _ -> if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else error(method.name) } as T

    private fun registry(entry: ServerEntry): ServerRegistry = Proxy.newProxyInstance(
        ServerRegistry::class.java.classLoader, arrayOf(ServerRegistry::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getActiveEntry" -> MutableStateFlow(entry)
            "getActiveServerId" -> MutableStateFlow(entry.id)
            "getEntries" -> MutableStateFlow(listOf(entry))
            "getActiveAccount" -> MutableStateFlow(null)
            else -> error(method.name)
        }
    } as ServerRegistry
}
