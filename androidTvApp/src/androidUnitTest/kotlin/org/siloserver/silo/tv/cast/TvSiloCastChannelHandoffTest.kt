package org.siloserver.silo.tv.cast

import android.app.Application
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.media3.datasource.DefaultHttpDataSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLog
import org.siloserver.silo.cast.SiloCastChannelLaunchRequest
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.cast.SiloCastFeature
import org.siloserver.silo.cast.SiloCastHandoffCancel
import org.siloserver.silo.cast.SiloCastHandoffOffer
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastMessage
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.common.livetv.BindLiveViewer
import org.siloserver.silo.common.livetv.LiveStreamPlayer
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.ScheduledChannelWaiting
import org.siloserver.silo.common.livetv.StreamStatus
import org.siloserver.silo.livetv.ChannelPhase
import org.siloserver.silo.livetv.LiveTvSettings
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.LiveTvApi
import org.siloserver.silo.network.apiv2.LiveTvV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.tv.ui.screens.livetv.BindChannelRemote
import org.siloserver.silo.tv.ui.screens.livetv.TvChannelPicture
import org.siloserver.silo.tv.ui.screens.livetv.TvChannelRemote
import org.siloserver.silo.tv.ui.screens.livetv.rememberPicksUnderOwnLogin
import org.siloserver.silo.util.formatEpochMillisRfc3339
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

/**
 * A phone and a TV's Live TV screen over the real connection: the receiver, the viewer and the remote are the app's
 * own. Only the picture is a state here, and each test decides when a channel is found, shows it and has stopped.
 * The phone is on another profile, so it needs a handoff.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land-television")
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
class TvSiloCastChannelHandoffTest {
    private val timeline = CopyOnWriteArrayList<String>()

    /** Channels whose lookup waits. */
    private val lookups = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val asked = CopyOnWriteArrayList<String>()
    private val liveStopped = AtomicReference(CompletableDeferred(Unit))
    private val tv = ReceiverOverTheWire(
        awaitPlaybackTeardown = { note("answered") },
        awaitLiveTeardown = { liveStopped.get().await() },
        beforeLookup = { id ->
            asked += id
            lookups[id]?.await()
        },
    )
    private val knowsChannels = listOf(SiloCastFeature.ReplaceConfirmation, SiloCastFeature.LiveTv)
    private lateinit var screen: Screen
    private val frames = BroadcastFrameClock()

    /** Time passes and the screen is drawn while a test waits for the phone. */
    private val clock = thread(start = false, isDaemon = true) {
        while (!Thread.interrupted()) {
            SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + 10)
            onMain {
                Snapshot.sendApplyNotifications()
                frames.sendFrame(System.nanoTime())
            }
            try { Thread.sleep(5) } catch (_: InterruptedException) { return@thread }
        }
    }

    /** With the login in use at that moment. */
    private fun note(what: String) {
        timeline += "$what ${if (runBlocking { tv.tokens.hasTemporaryScope() }) "phone" else "tv"}"
    }

    @BeforeTest fun start() {
        for (id in listOf("ch-5", "ch-6", "ch-7")) tv.channels[id] = channel(id)
        tv.receiver.start()
        screen = onMain { Screen() }
        clock.start()
    }

    @AfterTest fun stop() {
        clock.interrupt()
        clock.join()
        onMain { screen.close() }
        tv.close()
    }

    private fun channel(id: String) = TvChannel(id, "News $id", mode = "scheduled")

    private fun <T> onMain(block: () -> T): T = runBlocking { withContext(Dispatchers.Main) { block() } }

    private fun eventually(what: String, met: () -> Boolean) {
        val until = System.nanoTime() + 15_000_000_000
        while (System.nanoTime() < until) {
            if (onMain(met)) return
            Thread.sleep(10)
        }
        fail("Never: $what. The viewer is on ${onMain { screen.viewer.channel?.id }}")
    }

    /** As the Live TV screen sets them up. Its guide, controls and the player of a program are left out. */
    private inner class Screen : Closeable {
        private val client = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        private val live = LiveTvV2Api(client, TokenManagerImpl(), ApiV2Gate.Unrestricted)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val now = System.currentTimeMillis()

        /** The launches of films that reached navigation. */
        val titles = CopyOnWriteArrayList<String>()

        /** Every tune of a channel. */
        val tuned = CopyOnWriteArrayList<String>()
        private val server = object : LiveTvApi by live {
            override suspend fun capabilities() = ApiResult.Success(TvCapabilities("available", true))
            override suspend fun tune(channelId: String): ApiResult<TvTune> {
                tuned += channelId
                return ApiResult.Success(
                    TvTune(
                        TvTune.STATUS_ON_AIR, serverTime = formatEpochMillisRfc3339(now), lineupRevision = "r", fileId = "7", mediaItemId = "film",
                        startPositionSeconds = 0.0, slotEndAt = formatEpochMillisRfc3339(now + 3_600_000), program = TvProgram("p", title = "Film"),
                    ),
                )
            }
        }
        private val settings = object : LiveTvSettings {
            override suspend fun effective(keys: List<String>) = ApiResult.Success(emptyMap<String, EffectiveSettingValue>())
            override suspend fun writeLastChannel(channelId: String) = ApiResult.Success(Unit)
        }
        private val store = LiveTvStore(server, settings, scope, System::currentTimeMillis, { emptyFlow() })
        private val guide = LiveTvGuideViewModel(store, CatalogRepository(CatalogApi(client)))
        private val scheduled = LiveTvChannelViewModel(store)
        private val stream = LiveStreamPlayer(DefaultHttpDataSource.Factory())
        val viewer = LiveViewer()
        val remote = TvChannelRemote(
            viewer, stream, scheduled, TvChannelPicture(), tv.receiver, leave = { viewer.leave(guide) }, startAgain = {},
        )
        private lateinit var picks: (() -> Unit) -> Unit
        private var launch by mutableStateOf<TvSiloCastReceiver.Launch?>(null)
        private var isOpen by mutableStateOf(true)
        private val app: ActivityController<ComponentActivity> = Robolectric.buildActivity(ComponentActivity::class.java).setup()

        init {
            val activity = app.get()
            val recomposer = Recomposer(Dispatchers.Main + frames)
            scope.launch(Dispatchers.Main + frames) { recomposer.runRecomposeAndApplyChanges() }
            activity.setContentView(
                ComposeView(activity).apply {
                    setParentCompositionContext(recomposer)
                    setContent {
                        if (!isOpen) return@setContent
                        // Navigation does this.
                        LaunchedEffect(Unit) {
                            tv.receiver.launchRequests.collect {
                                if (!tv.receiver.confirmLaunch(it.id)) return@collect
                                if (it.target is TvSiloCastReceiver.Launch.Target.Title) titles += it.id else launch = it
                            }
                        }
                        BindChannelRemote(remote, viewer, guide, tv.receiver, launch, { launch = null }, { it() }) {
                            viewer.stopSessions(stream, scheduled)
                        }
                        picks = rememberPicksUnderOwnLogin(viewer, tv.receiver) { it() }
                        BindLiveViewer(viewer, stream, live, store, scheduled, activity, onLeft = {}, tv.receiver::awaitStopped)
                        val state by scheduled.state.collectAsState()
                        if (viewer.channel != null && !hasPlayer(state.play != null, state.phase, state.channelId)) {
                            ScheduledChannelWaiting(viewer, scheduled) {}
                        }
                    }
                },
            )
        }

        private fun hasPlayer(plays: Boolean, phase: ChannelPhase, id: String?) =
            plays && phase == ChannelPhase.Playing && id == viewer.channel?.id

        /** The viewer picks [id] on the TV. */
        fun pick(id: String) = viewer.watch(channel(id), guide.state.value, picks)

        fun opens(id: String) = scheduled.state.value.let { viewer.channel?.id == id && hasPlayer(it.play != null, it.phase, it.channelId) }

        /** The viewer goes to another page. */
        fun leave() { isOpen = false }

        fun isLeft() = viewer.onPicked == null

        fun isStopped() = scheduled.state.value.channelId == null

        fun showPicture() {
            viewer.scheduledStatus = StreamStatus(loading = false)
        }

        override fun close() {
            app.pause().stop().destroy()
            scope.cancel()
            client.close()
        }
    }

    private fun showPicture(id: String) {
        eventually("$id opens") { screen.opens(id) }
        onMain { screen.showPicture() }
        eventually("$id is on") { !screen.viewer.isOpening }
    }

    private fun watchOnTheTv(id: String) {
        onMain { screen.pick(id) }
        showPicture(id)
    }

    private inner class Film(launchId: String? = null) : TvSiloCastPlayer {
        private val registration = tv.receiver.registerPlayer(this, launchId)
        val handled = mutableListOf<String>()
        var left = 0

        override fun leaveLaunch() {
            left++
            registration.close()
        }

        override fun handle(command: SiloCastControlCommand): Boolean {
            handled += command.name
            if (command.name == SiloCastControlCommand.Stop) {
                note("film stopped")
                registration.close()
            }
            return true
        }

        override fun state() = filmState()
    }

    private fun filmState() = SiloCastPlaybackState(
        contentId = "movie-1", sessionId = "session", title = "Film", isPlaying = true, isLoading = false, isBuffering = false,
        currentTime = 0.0, duration = 0.0, audioTracks = emptyList(), subtitleTracks = emptyList(), qualityOptions = emptyList(),
        activeQualityId = "auto", isQualitySwitching = false, playbackSpeed = 1.0, videoGravity = "fit", hdrEnabled = false,
        supportsVideoGravity = false, supportsHDRToggle = false, volume = 1.0, isMuted = false, hasNextEpisode = false,
    )

    private fun ReceiverOverTheWire.Phone.handOff() {
        offer()
        await<SiloCastMessage.HandoffReady>()
    }

    private fun ReceiverOverTheWire.Phone.asksFor(channel: String, request: String) =
        say(SiloCastMessage.LaunchChannel(SiloCastChannelLaunchRequest(ReceiverOverTheWire.SERVER_ID, channel, request)))

    private fun ReceiverOverTheWire.Phone.opens(channel: String, request: String) {
        handOff()
        asksFor(channel, request)
        showPicture(channel)
        awaitState { it.channel?.requestId == request && it.isPlaying }
    }

    private fun ReceiverOverTheWire.Phone.awaitState(wanted: (SiloCastPlaybackState) -> Boolean): SiloCastPlaybackState {
        while (true) await<SiloCastMessage.State>().state.takeIf(wanted)?.let { return it }
    }

    private fun ReceiverOverTheWire.Phone.control(command: SiloCastControlCommand, session: String?) =
        say(SiloCastMessage.Control(command.copy(sessionId = session)))

    private fun ReceiverOverTheWire.Phone.cancelled(): SiloCastHandoffCancel = await<SiloCastMessage.HandoffCancel>().handoffCancel

    private fun ReceiverOverTheWire.Phone.errorCode(): String = await<SiloCastMessage.Error>().error.code

    private fun viewing() = onMain { screen.viewer.viewing?.id }

    private fun onScreen() = onMain { screen.viewer.channel?.id }

    /** [id] is being looked up, for as long as the returned one is not complete. */
    private fun ReceiverOverTheWire.Phone.waitsFor(id: String, request: String): CompletableDeferred<Unit> {
        val found = CompletableDeferred<Unit>()
        lookups[id] = found
        handOff()
        asksFor(id, request)
        eventually("$id is looked up") { id in asked }
        return found
    }

    @Test fun aChannelIsReplacedOnlyWithConsentAndStopsUnderTheLoginThatOpenedIt() {
        watchOnTheTv("ch-5")
        tv.Phone(features = knowsChannels).use { phone ->
            phone.offer()
            val question = phone.cancelled()
            assertEquals("replace_confirmation_required", question.reason)
            assertEquals("ch-5", question.nowPlaying?.contentId)
            assertEquals("ch-5", onScreen())

            timeline.clear()
            phone.offer { it.copy(replaceConfirmed = true, replacingContentId = "ch-5") }
            phone.await<SiloCastMessage.HandoffReady>()
            assertNull(onScreen())
            assertEquals(listOf("answered tv"), timeline)
            assertTrue(runBlocking { tv.tokens.hasTemporaryScope() })
        }
    }

    @Test fun aPhoneFollowsItsChannelFromTheRequestToThePicture() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.handOff()
            phone.asksFor("ch-5", "first")
            assertTrue(phone.awaitState { it.channel?.requestId == "first" }.isLoading)
            showPicture("ch-5")
            val first = phone.awaitState { it.channel?.requestId == "first" && it.isPlaying }
            assertEquals(false, first.isLoading)

            // Channel up: the login is the phone's already, and the screen stays as it is.
            phone.handOff()
            phone.asksFor("ch-6", "second")
            val second = phone.awaitState { it.channel?.requestId == "second" }
            assertEquals("ch-6" to true, second.channel?.id to second.isLoading)

            // A command for the channel before comes too late, and one the new channel can't do yet is refused.
            phone.control(SiloCastControlCommand.stop(), first.sessionId)
            assertEquals("command_failed", phone.errorCode())
            phone.control(SiloCastControlCommand.goLive(), second.sessionId)
            assertEquals("command_failed", phone.errorCode())
            assertEquals("ch-6", onScreen())

            phone.control(SiloCastControlCommand.stop(), second.sessionId)
            assertEquals("controller_cancelled", phone.cancelled().reason)
            eventually("the channel closes") { screen.viewer.channel == null }
        }
    }

    @Test fun aChannelNobodyCanPlayBringsBackTheOneThatHadAPicture() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.opens("ch-5", "first")
            val before = viewing()
            phone.handOff()
            phone.asksFor("ch-6", "second")
            eventually("ch-6 opens") { screen.opens("ch-6") }

            val found = phone.waitsFor("hidden", "third")
            // The phone follows the third, so the second must not be seen or heard any more.
            eventually("ch-6 stops") { screen.isStopped() }
            onMain { screen.showPicture() }
            found.complete(Unit)
            assertEquals("channel_unavailable", phone.errorCode())
            eventually("ch-5 is back") { screen.viewer.channel?.id == "ch-5" }
            assertEquals(before, viewing())
        }
    }

    @Test fun stopEndsAChannelThatIsStillLookedUp() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.opens("ch-5", "first")
            val playing = viewing()
            val found = phone.waitsFor("ch-6", "second")
            phone.control(SiloCastControlCommand.stop(), playing)
            assertEquals("controller_cancelled", phone.cancelled().reason)
            eventually("ch-5 closes") { screen.viewer.channel == null }
            found.complete(Unit)

            // With nothing on, too.
            lookups.clear()
            asked.clear()
            val again = phone.waitsFor("ch-6", "third")
            phone.control(SiloCastControlCommand.stop(), session = null)
            assertEquals("controller_cancelled", phone.cancelled().reason)
            again.complete(Unit)

            phone.opens("ch-7", "fourth")
            assertFalse("ch-6" in screen.tuned)
        }
    }

    @Test fun aChoiceOnTheTvWinsOverAChannelThatIsStillLookedUp() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.opens("ch-5", "first")
            val found = phone.waitsFor("ch-6", "second")
            watchOnTheTv("ch-7")
            assertEquals("controller_cancelled", phone.cancelled().reason)
            found.complete(Unit)
            phone.awaitState { it.channel?.id == "ch-7" && it.isPlaying }
            assertFalse("ch-6" in screen.tuned)
        }
    }

    @Test fun aLookupEndsWithTheLoginItWasMadeUnder() {
        tv.Phone(features = knowsChannels).use { phone ->
            val found = phone.waitsFor("ch-5", "first")
            runBlocking { tv.identity.changing(IdentityTransitionKind.PROFILE_SWITCH) { } }
            assertEquals("handoff_required", phone.errorCode())
            found.complete(Unit)
            phone.opens("ch-7", "second")
            assertFalse("ch-5" in screen.tuned)
        }
    }

    @Test fun whileAChannelOpensOnlyItsOwnPhoneChangesIt() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.handOff()
            phone.asksFor("ch-5", "first")
            phone.awaitState { it.channel?.requestId == "first" }

            tv.Phone(features = knowsChannels, deviceId = "other").use { other ->
                other.offer()
                assertEquals("launch_pending", other.cancelled().reason)
            }
            phone.handOff()
            val film = SiloCastLaunchRequest(ReceiverOverTheWire.SERVER_ID, SiloCastPlaybackRequest("movie-1", startFromBeginning = true))
            phone.say(SiloCastMessage.Launch(film))
            assertEquals("launch_pending", phone.errorCode())
            phone.opens("ch-6", "second")
        }
    }

    private fun backDuringALaunch() = assertTrue(onMain { tv.receiver.backFromLaunch() })

    @Test fun backEndsAChannelThatIsOpeningAndKeepsThePhone() {
        tv.Phone(features = knowsChannels).use { phone ->
            val found = phone.waitsFor("ch-5", "first")
            assertNotNull(tv.receiver.standbyState.value?.preparing)
            backDuringALaunch()
            assertEquals("controller_cancelled", phone.cancelled().reason)
            found.complete(Unit)
            lookups.clear()
            phone.handOff()
            phone.asksFor("ch-5", "second")
            eventually("ch-5 opens") { screen.opens("ch-5") }
            backDuringALaunch()
            assertEquals("controller_cancelled", phone.cancelled().reason)
            eventually("the TV waits for the phone") { screen.viewer.channel == null && tv.receiver.standbyState.value?.let { it.preparing == null } == true }
            assertFalse(tv.receiver.backFromLaunch(), "Back disconnects again")

            // With a channel on, that one goes on.
            phone.opens("ch-6", "third")
            phone.waitsFor("ch-7", "fourth")
            backDuringALaunch()
            assertEquals("controller_cancelled", phone.cancelled().reason)
            assertEquals("ch-6", onScreen())
            lookups.clear()
            phone.handOff()
            phone.asksFor("ch-7", "fifth")
            eventually("ch-7 opens") { screen.opens("ch-7") }
            backDuringALaunch()
            assertEquals("controller_cancelled", phone.cancelled().reason)
            eventually("ch-6 is back") { screen.opens("ch-6") }
            assertFalse(tv.receiver.backFromLaunch())
        }
    }

    @Test fun backDuringTheHandoffKeepsThePhoneAndTheLaunchAfterItOpensNothing() {
        val film = SiloCastLaunchRequest(ReceiverOverTheWire.SERVER_ID, SiloCastPlaybackRequest("movie-1", startFromBeginning = true))
        fun back(phone: ReceiverOverTheWire.Phone) {
            assertNotNull(tv.receiver.standbyState.value?.preparing)
            assertTrue(tv.receiver.backFromLaunch())
            assertEquals("controller_cancelled", phone.cancelled().reason)
            assertFalse(tv.receiver.backFromLaunch(), "Back disconnects again")
        }
        tv.Phone(features = knowsChannels).use { phone ->
            tv.api.pollStatus = "pending"
            phone.offer()
            phone.await<SiloCastMessage.HandoffChallenge>()
            back(phone)
            tv.api.pollStatus = "approved"

            // It may have been ready, and the launch on its way.
            phone.handOff()
            assertTrue(tv.receiver.isLent.value)
            back(phone)
            phone.asksFor("ch-5", "first")
            // Which one depends on how far the login has gone back.
            phone.errorCode()
            eventually("the login is gone") { !tv.receiver.isLent.value }

            phone.handOff()
            back(phone)
            phone.say(SiloCastMessage.Launch(film))
            phone.errorCode()
            eventually("the login is gone again") { !tv.receiver.isLent.value }
            assertTrue(asked.isEmpty())
            assertNull(onScreen())

            // A film on its way to its player is held back as well, and makes room for the next.
            phone.handOff()
            phone.say(SiloCastMessage.Launch(film))
            Thread.sleep(200)
            back(phone)
            phone.opens("ch-5", "second")
        }
    }

    /** In the player. The next one is for the player itself. */
    private fun backInThePlayer(phone: ReceiverOverTheWire.Phone, request: String = "request") {
        assertTrue(onMain { tv.receiver.backFromLaunch() })
        assertEquals("controller_cancelled" to request, phone.cancelled().let { it.reason to it.requestId })
        assertFalse(onMain { tv.receiver.backFromLaunch() }, "the next one is for the player")
    }

    @Test fun backDuringAHandoffLeavesTheChannelThatIsOn() {
        val consent = { offer: SiloCastHandoffOffer -> offer.copy(replaceConfirmed = true, replacingContentId = "ch-5") }
        watchOnTheTv("ch-5")
        val own = viewing()
        tv.Phone(features = knowsChannels).use { phone ->
            tv.api.pollStatus = "pending"
            phone.offer(consent)
            phone.await<SiloCastMessage.HandoffChallenge>()
            backInThePlayer(phone)
            tv.api.pollStatus = "approved"
            assertEquals("ch-5" to own, onScreen() to viewing())

            // The phone's own channel is on. The TV is ready at once for the next one.
            phone.offer(consent)
            phone.await<SiloCastMessage.HandoffReady>()
            phone.opens("ch-6", "first")
            val first = viewing()
            phone.handOff()
            backInThePlayer(phone)
            phone.asksFor("ch-7", "late")
            assertEquals("handoff_required", phone.errorCode())
            assertEquals("ch-6" to first, onScreen() to viewing())
            assertFalse("ch-7" in asked)
            phone.opens("ch-7", "second")
        }
    }

    @Test fun backDuringAHandoffLeavesTheFilmThatIsOn() {
        val film = onMain { Film() }
        tv.Phone(features = knowsChannels).use { phone ->
            tv.api.pollStatus = "pending"
            phone.offer { it.copy(replaceConfirmed = true, replacingContentId = "movie-1") }
            phone.await<SiloCastMessage.HandoffChallenge>()
            backInThePlayer(phone)
            assertEquals(emptyList(), film.handled)
        }
    }

    /** The film stops for the phone's channel, which takes a moment. Nothing opens after Back, and Back was still the launch's. */
    @Test fun backWhileTheFilmClosesForAChannelEndsTheChannel() {
        onMain { Film() }
        val stopped = CompletableDeferred<Unit>()
        liveStopped.set(stopped)
        tv.Phone(features = knowsChannels).use { phone ->
            assertFalse(tv.receiver.isStarting.value)
            phone.offer { it.copy(profileId = "profile-1", replaceConfirmed = true, replacingContentId = "movie-1") }
            eventually("the film makes way") { "film stopped tv" in timeline }
            assertTrue(tv.receiver.isStarting.value)
            stopped.complete(Unit)
            phone.await<SiloCastMessage.HandoffReady>()
            assertTrue(tv.receiver.isStarting.value, "the launch comes next")
            backInThePlayer(phone)
            eventually("that is over") { !tv.receiver.isStarting.value }
            phone.asksFor("ch-5", "late")
            phone.errorCode()
            assertNull(onScreen())

            phone.opens("ch-6", "second")
            assertFalse(tv.receiver.isStarting.value, "its player is there")
        }
    }

    /** The film of a phone is its launch until the first picture, and the player's from then on. */
    @Test fun backClosesAPhonesFilmUntilItsFirstPicture() {
        val film = SiloCastLaunchRequest(ReceiverOverTheWire.SERVER_ID, SiloCastPlaybackRequest("movie-1", startFromBeginning = true))
        tv.Phone(features = knowsChannels).use { phone ->
            fun opens(): Film {
                val before = screen.titles.size
                phone.handOff()
                phone.say(SiloCastMessage.Launch(film))
                eventually("the film opens") { screen.titles.size > before }
                return onMain { Film(screen.titles.last()) }
            }
            val first = opens()
            assertTrue(tv.receiver.isStarting.value)
            backInThePlayer(phone)
            assertEquals(1 to emptyList<String>(), first.left to first.handled)
            eventually("the TV waits for the phone") { tv.receiver.standbyState.value?.let { it.preparing == null } == true }

            val second = opens()
            // It holds nobody off while it loads, as before.
            phone.handOff()
            backInThePlayer(phone)
            assertEquals(1, second.left)

            val third = opens()
            onMain { tv.receiver.launchShown(screen.titles.last()) }
            assertFalse(tv.receiver.isStarting.value)
            assertFalse(onMain { tv.receiver.backFromLaunch() })
            assertEquals(0, third.left)
        }
    }

    /** Back is for the viewer's own film from the beginning. */
    @Test fun aFilmOfTheTvIsNotAPhonesToClose() {
        val own = onMain { Film() }
        assertFalse(tv.receiver.isStarting.value)
        assertFalse(onMain { tv.receiver.backFromLaunch() })
        assertEquals(0, own.left)
    }

    /** Channel up twice: the phone follows the newer request, also while the TV still opens the first. */
    @Test fun backEndsAChannelAndTheOfferOfTheNextOne() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.waitsFor("ch-5", "first")
            phone.offer { it.copy(requestId = "newer") }
            phone.await<SiloCastMessage.HandoffReady>()
            backDuringALaunch()
            assertEquals(setOf("request", "newer"), setOf(phone.cancelled().requestId, phone.cancelled().requestId))
            assertFalse(tv.receiver.backFromLaunch(), "Back disconnects again")
        }
    }

    @Test fun aChannelOpensOnWithoutItsPhoneWhichMayReturnAndChangeIt() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.handOff()
            phone.asksFor("ch-5", "first")
            eventually("ch-5 opens") { screen.opens("ch-5") }
        }
        tv.Phone(features = knowsChannels, deviceId = "other").use { other ->
            other.offer()
            assertEquals("launch_pending", other.cancelled().reason)
        }
        assertEquals("ch-5", onScreen())
        tv.Phone(features = knowsChannels).use { it.opens("ch-6", "second") }
        assertFalse(onMain { screen.viewer.isLaunching })
    }

    @Test fun theLoginOfAPhoneThatLeftGoesWithTheChannelThatDoesNotCome() {
        // On Live TV the guide asks for it.
        onMain { screen.leave() }
        eventually("another page is on") { screen.isLeft() }
        val found = tv.Phone(features = knowsChannels).use { it.waitsFor("ch-5", "first") }
        Thread.sleep(200)
        assertTrue(tv.receiver.isLent.value, "The channel is on its way under it")
        tv.channels -= "ch-5"
        found.complete(Unit)
        eventually("the login is gone") { !tv.receiver.isLent.value }
        assertNull(onScreen())
    }

    /** [end] leaves the guide next, with the phone's login still there. Nothing picked from it may play under that. */
    private fun theGuideWaitsForTheLogin(end: () -> Unit) {
        val answered = CompletableDeferred<Unit>()
        liveStopped.set(answered)
        end()
        eventually("the guide is next") { screen.viewer.channel == null && tv.receiver.standbyState.value == null }
        onMain { screen.pick("ch-7") }
        Thread.sleep(200)
        assertNull(onScreen(), "Picked under the phone's login")
        assertTrue(tv.receiver.isLent.value, "The server has yet to answer the stop")

        answered.complete(Unit)
        eventually("the login is gone") { !tv.receiver.isLent.value }
        assertFalse(runBlocking { tv.tokens.hasTemporaryScope() })
        watchOnTheTv("ch-7")
        onMain { screen.viewer.close() }
    }

    /** Back on the TV. */
    private fun back() = onMain {
        tv.receiver.returnControlToTv()
        screen.viewer.close()
    }

    @Test fun afterAPhonesChannelTheGuideWaitsForItsLoginToGo() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.opens("ch-5", "first")
            theGuideWaitsForTheLogin(::back)
        }
    }

    @Test fun soItDoesAfterAPhonesLaunchThatCameToNothing() {
        // Back sends each of them away for a while.
        tv.Phone(features = knowsChannels, deviceId = "one").use { phone ->
            phone.handOff()
            phone.asksFor("hidden", "first")
            assertEquals("channel_unavailable", phone.errorCode())
            theGuideWaitsForTheLogin(::back)
        }
        tv.Phone(features = knowsChannels, deviceId = "two").use { phone ->
            phone.waitsFor("ch-5", "first")
            phone.control(SiloCastControlCommand.stop(), session = null)
            assertEquals("controller_cancelled", phone.cancelled().reason)
            theGuideWaitsForTheLogin { phone.close() }
        }
        tv.Phone(features = knowsChannels, deviceId = "three").use { phone ->
            lookups.clear()
            phone.handOff()
            phone.asksFor("ch-6", "first")
            eventually("ch-6 opens") { screen.opens("ch-6") }
            theGuideWaitsForTheLogin(::back)
        }
    }

    @Test fun aChannelAskedForAgainWaitsForItsPictureToReturn() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.opens("ch-5", "first")
            onMain { screen.viewer.scheduledStatus = StreamStatus(loading = true) }
            for (request in listOf("second", "third")) {
                phone.handOff()
                phone.asksFor("ch-5", request)
                assertTrue(phone.awaitState { it.channel?.requestId == request }.isLoading)
            }
            onMain { screen.showPicture() }
            phone.awaitState { it.channel?.requestId == "third" && it.isPlaying && !it.isLoading }
        }
    }

    @Test fun aReceiverThatStartsAnewDoesNotWaitForALaunchFromBefore() {
        tv.Phone(features = knowsChannels).use { phone ->
            phone.opens("ch-5", "first")
            phone.handOff()
            phone.asksFor("ch-6", "second")
            eventually("ch-6 opens") { screen.opens("ch-6") }
            phone.waitsFor("ch-7", "third")
            onMain { tv.receiver.stop() }
            eventually("ch-5 is back") { screen.opens("ch-5") }
        }
        onMain {
            screen.viewer.close()
            ShadowLog.clear()
            tv.receiver.start()
        }
        lookups.clear()
        tv.Phone(features = knowsChannels).use { it.opens("ch-7", "fourth") }
    }

    @Test fun aFilmStopsOnlyForAChannelThatCanBePlayedAndBeforeThatStarts() {
        tv.channels["odd"] = TvChannel("odd", "Odd", mode = "live", unplayable = TvChannel.UNPLAYABLE_UNSUPPORTED)
        tv.Phone(features = knowsChannels).use { phone ->
            phone.handOff()
            timeline.clear()
            Film()
            for (id in listOf("odd", "hidden")) {
                phone.handOff()
                phone.asksFor(id, "request")
                assertEquals("channel_unavailable", phone.errorCode())
            }
            assertEquals(emptyList<String>(), timeline)

            phone.handOff()
            phone.asksFor("ch-5", "request")
            eventually("ch-5 opens") { screen.opens("ch-5") }
            assertEquals(listOf("film stopped phone", "answered phone"), timeline)
        }
    }

    @Test fun aPhoneThatDoesNotKnowChannelsSeesTheFilmOrAnIdleTv() {
        val film = object : TvSiloCastPlayer {
            val handled = CopyOnWriteArrayList<String>()
            override fun handle(command: SiloCastControlCommand) = handled.add(command.name)
            override fun state() = filmState()
        }
        watchOnTheTv("ch-5")
        tv.Phone(features = listOf(SiloCastFeature.ReplaceConfirmation)).use { phone ->
            onMain { screen.remote.program = film }
            phone.offer()
            assertEquals("movie-1", phone.cancelled().nowPlaying?.contentId)
            onMain { screen.remote.program = null }
            phone.offer()
            assertEquals("News ch-5" to null, phone.cancelled().nowPlaying?.let { it.title to it.subtitle })
            phone.offer { it.copy(replaceConfirmed = true, replacingContentId = "ch-5") }
            phone.await<SiloCastMessage.HandoffReady>()

            // Another phone on this login opened it.
            tv.Phone(features = knowsChannels, deviceId = "other").use { it.opens("ch-5", "request") }
            onMain { screen.remote.program = film }
            val shown = phone.awaitState { it.contentId == "movie-1" }
            assertNull(shown.channel)
            assertEquals("session", shown.sessionId)
            phone.control(SiloCastControlCommand.pause(), "session")
            eventually("the film is paused") { film.handled.isNotEmpty() }

            // Between two programs.
            onMain { screen.remote.program = null }
            val idle = phone.awaitState { it.contentId == null }
            assertEquals("Ready", idle.title)
            assertNull(idle.channel)
            phone.control(SiloCastControlCommand.pause(), null)
            assertEquals("player_not_ready", phone.errorCode())
        }
    }
}
