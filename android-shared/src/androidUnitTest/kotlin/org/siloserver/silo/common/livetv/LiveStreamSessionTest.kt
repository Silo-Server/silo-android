package org.siloserver.silo.common.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.player.MediaCodecCapabilitiesProbe
import org.siloserver.silo.common.player.MediaCodecCapabilitiesProbe.takesLiveHevc
import org.siloserver.silo.model.playback.HdrCapabilities
import org.siloserver.silo.model.playback.VideoDecodeCapability
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.TvHevc
import org.siloserver.silo.network.apiv2.TvStreamAnswer
import org.siloserver.silo.network.apiv2.TvStreamApi
import org.siloserver.silo.network.apiv2.TvStreamSession
import org.siloserver.silo.network.apiv2.TvStreamStalls

@OptIn(ExperimentalCoroutinesApi::class)
class LiveStreamSessionTest {
    /** A server with one session per start, and a network that can be cut. */
    private class Server(private val scope: TestScope) : TvStreamApi {
        class Start(
            val channel: String, val attempt: String, val replacing: String?, val atMs: Long, val hevc: TvHevc?, val wanted: () -> Boolean,
        )

        val beats = mutableListOf<String>()
        val reports = mutableMapOf<String, TvStreamStalls?>()
        val pauses = mutableListOf<Boolean>()

        val starts = mutableListOf<Start>()
        val stopped = mutableListOf<String>()
        val sessions = mutableMapOf<String, TvStreamSession>()
        var online = true
        var keepsSeconds = 300
        var onStart: suspend (Start) -> TvStreamAnswer = { ready(it) }

        fun ready(start: Start, state: String = "ready"): TvStreamAnswer {
            val session = TvStreamSession("s${starts.indexOf(start) + 1}", start.channel, state, 15, timeshiftSeconds = keepsSeconds)
            sessions[session.id] = session
            return TvStreamAnswer.Session(session)
        }

        fun end(id: String, reason: String) {
            sessions[id] = TvStreamSession(id, sessions.getValue(id).channelId, "ended", 15, endReason = reason)
        }

        override fun playlist(session: TvStreamSession) = session.id

        var takesHevc = true
        override suspend fun takesHevc() = takesHevc

        override suspend fun start(
            channel: String, player: String, attempt: String, replacing: String?, hevc: TvHevc?, wanted: () -> Boolean,
        ): TvStreamAnswer {
            if (!online) return TvStreamAnswer.NoAnswer
            val start = Start(channel, attempt, replacing, scope.currentTime, hevc, wanted).also { starts += it }
            return onStart(start)
        }

        override suspend fun read(id: String, waitSeconds: Int) = when {
            !online -> TvStreamAnswer.NoAnswer
            else -> sessions[id]?.let { TvStreamAnswer.Session(it) } ?: TvStreamAnswer.Refused(404, "not_found")
        }

        override suspend fun heartbeat(id: String, paused: Boolean, stalls: TvStreamStalls?): TvStreamAnswer {
            beats += id
            reports[id] = stalls
            pauses += paused
            val answer = read(id)
            val over = (answer as? TvStreamAnswer.Session)?.session?.state == "ended"
            return if (over) TvStreamAnswer.Refused(410, "tv_session_ended") else answer
        }

        override suspend fun stop(id: String): ApiResult<Unit> {
            stopped += id
            return ApiResult.Success(Unit)
        }
    }

    private class Rig(private val test: TestScope, limits: suspend () -> TvHevc? = { null }) {
        val server = Server(test)
        val loads = mutableListOf<String>()
        private val picture = object : LivePicture {
            override fun load(url: String, closeToLive: Boolean) {
                loads += url
            }

            override fun halt() = Unit
        }
        val movedToLive = mutableListOf<MovedToLive>()
        val session = LiveStreamSession(
            test.backgroundScope, test.backgroundScope, { connection, id -> connection.stop(id) }, picture,
            { test.currentTime }, onState = {},
            limits = limits,
            onMovedToLive = { movedToLive += it },
        )

        /** The viewer's screen says whether another channel was playing. */
        fun watch(channel: String, canGoBack: Boolean = false) {
            session.watch(channel, canGoBack) { server }
            test.runCurrent()
        }

        fun play(channel: String) {
            watch(channel)
            session.pictureStarted()
        }

        fun refusal() = assertIs<LiveSessionState.Stopped>(session.state)
    }

    @Test
    fun oneHardwareDecoderMustTakeBothProfilesAndOnlyTheCurrentOutputGetsHdr() {
        val decoder = VideoDecodeCapability("hevc", profiles = listOf("main", "main 10"), hardware = true)
        assertTrue(decoder.takesLiveHevc())
        assertFalse(decoder.copy(hardware = false).takesLiveHevc())
        for (profile in decoder.profiles) assertFalse(decoder.copy(profiles = listOf(profile)).takesLiveHevc())
        val hdr = HdrCapabilities(hdr10 = true, hlg = true, dolbyVisionProfiles = listOf(5))
        val codec = MediaCodecCapabilitiesProbe.ProbeResult(
            setOf("hevc"), listOf(decoder), hdr, "2160p", false, hevcHdr10Decoder = true, liveHevcSize = 1920 to 1080,
        )
        assertNull(liveLimits(codec.copy(liveHevcSize = null), hdr, null))
        assertEquals(hevc, liveLimits(codec, hdr.copy(hdr10 = false), 2_000))
        assertEquals(listOf("hdr10", "hlg"), liveLimits(codec, hdr, null)?.ranges)
        assertEquals(emptyList(), liveLimits(codec.copy(hevcHdr10Decoder = false), hdr, null)?.ranges)
        assertNull(liveLimits(codec, hdr, 0)?.bitrate)
    }

    private val hevc = TvHevc(1920, 1080, listOf("hlg"), 2_000_000)
    @Test
    fun oldServerOrSlowProbeStartsWithoutHevc() = runTest {
        val old = Rig(this) { hevc }
        old.server.takesHevc = false
        old.watch("news")
        assertNull(old.server.starts.single().hevc)
        val slow = Rig(this) { awaitCancellation() }
        slow.watch("news")
        advanceTimeBy(501)
        assertNull(slow.server.starts.single().hevc)
    }

    @Test
    fun lostAnswerRepeatsTheSameLimitsAndRefusalUsesTheNormalRetry() = runTest {
        var limits = hevc
        val rig = Rig(this) { limits }
        rig.server.onStart = {
            when (rig.server.starts.size) {
                1 -> TvStreamAnswer.NoAnswer
                2 -> TvStreamAnswer.Refused(503, "dependency_unavailable", retryAfterSeconds = 20)
                else -> rig.server.ready(it)
            }
        }
        rig.watch("news")
        limits = hevc.copy(bitrate = null)
        advanceTimeBy(20_999)
        assertEquals(2, rig.server.starts.size)
        val (first, repeated) = rig.server.starts
        assertEquals(first.attempt, repeated.attempt)
        assertEquals(hevc, repeated.hevc)
        advanceTimeBy(2)
        val fresh = rig.server.starts.last()
        assertTrue(fresh.attempt != first.attempt)
        assertEquals(limits, fresh.hevc)
    }

    @Test
    fun playerFailureReplacesOnlyAnUnseenSessionAndOmitsHevcUntilTheNextPick() = runTest {
        val rig = Rig(this) { hevc }
        rig.play("news")
        rig.session.frameShown()
        assertFalse(rig.session.failedBeforeFrame())
        rig.server.end("s1", "expired")
        rig.session.pictureBroke()
        advanceTimeBy(1_001)
        assertTrue(rig.session.failedBeforeFrame())
        runCurrent()
        assertEquals(listOf(hevc, hevc, null), rig.server.starts.map { it.hevc })
        assertEquals("s2", rig.server.starts.last().replacing)
        assertFalse(rig.session.failedBeforeFrame())
        rig.server.end("s3", "expired")
        rig.session.pictureBroke()
        advanceTimeBy(2_001)
        assertEquals("s4", rig.loads.last())
        assertNull(rig.server.starts.last().hevc)
        rig.watch("sport")
        rig.watch("news")
        assertEquals(hevc, rig.server.starts.last().hevc)
    }

    @Test
    fun aRefusedReplacementStopsWithTheOriginalConversionReason() = runTest {
        val rig = Rig(this) { hevc }
        rig.watch("news")
        rig.server.onStart = { TvStreamAnswer.Refused(409, "tv_stream_limit_reached", "conversion_off") }
        assertTrue(rig.session.failedBeforeFrame())
        runCurrent()
        assertEquals(LiveStop.ConversionOff, rig.refusal().why)
        assertEquals(listOf(hevc, null), rig.server.starts.map { it.hevc })
    }

    @Test
    fun anOutageIsTriedAgainFurtherApartAndJoinsTheSameSession() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.online = false
        rig.session.pictureBroke()
        runCurrent()
        assertEquals(LiveSessionState.Recovering("news", notAnswering = false), rig.session.state)

        advanceTimeBy(1_000 + 2_000 + 4_000 + 1)
        rig.server.online = true
        // The fourth try comes eight seconds after the third, not sooner.
        advanceTimeBy(7_900)
        assertEquals(1, rig.loads.size)
        advanceTimeBy(200)

        assertEquals(listOf("s1", "s1"), rig.loads)
        assertEquals(1, rig.server.starts.size)
        rig.session.pictureStarted()
        assertEquals(LiveSessionState.Playing("news"), rig.session.state)
    }

    @Test
    fun theNetworkReturningEndsTheWaitAndAGoneSessionIsStartedAnew() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.online = false
        rig.session.pictureBroke()
        advanceTimeBy(90_000)
        rig.server.end("s1", "expired")
        rig.server.online = true
        val at = currentTime

        rig.session.networkReturned()
        runCurrent()

        assertEquals(listOf("s1", "s2"), rig.loads)
        assertEquals(at, rig.server.starts.last().atMs)
    }

    @Test
    fun aStallThatEndsByItselfKeepsTheStreamAndOneThatDoesNotIsReloaded() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.session.pictureStalled()
        assertIs<LiveSessionState.Recovering>(rig.session.state)
        rig.session.pictureStarted()
        advanceTimeBy(60_000)
        assertEquals(LiveSessionState.Playing("news"), rig.session.state)
        assertEquals(1, rig.loads.size)

        rig.session.pictureStalled()
        rig.session.pictureBroke()
        advanceTimeBy(1_001)
        assertEquals(2, rig.loads.size)
    }

    @Test
    fun eachBeatTellsHowOftenAndHowLongTheSessionStalled() = runTest {
        val rig = Rig(this)
        fun stall(ms: Long, end: () -> Unit = rig.session::pictureStarted) {
            rig.session.stallBegan()
            advanceTimeBy(ms)
            end()
        }
        rig.play("news")
        advanceTimeBy(1_000)
        stall(249)
        // Too short to report, so the next one is the first.
        assertNull(rig.session.lastStallAt)
        val first = currentTime
        rig.session.stallBegan()
        advanceTimeBy(5_000)
        assertNull(rig.session.lastStallAt)
        rig.session.pictureStarted()
        assertEquals(first, rig.session.lastStallAt)
        stall(249)
        assertEquals(first, rig.session.lastStallAt)
        // What the viewer does ends a stall: from there on the wait is theirs.
        stall(1_000) { rig.session.stallEnded() }
        advanceTimeBy(500)
        stall(2_000) { rig.session.setPaused(true) }
        rig.session.setPaused(false)
        rig.session.pictureStarted()
        advanceTimeBy(15_000)
        assertEquals(TvStreamStalls(3, 8_000), rig.server.reports["s1"])
        assertFalse(rig.server.pauses.any { it })
        advanceTimeBy(15_000)
        assertEquals(TvStreamStalls(3, 8_000), rig.server.reports["s1"])

        // One that ends the session has been told by then, and is nothing to the next session.
        rig.session.stallBegan()
        advanceTimeBy(15_000)
        assertEquals(4, rig.server.reports["s1"]?.count)
        rig.server.end("s1", "upstream_lost")
        advanceTimeBy(17_000)
        assertEquals("s2", rig.loads.last())
        assertNull(rig.session.lastStallAt)
        rig.session.pictureStarted()
        advanceTimeBy(15_001)
        assertEquals(TvStreamStalls(0, 0), rig.server.reports["s2"])
    }

    @Test
    fun aStartMayTakeAsLongAsTheExtraBufferNeeds() = runTest {
        val rig = Rig(this)
        rig.server.onStart = { rig.server.ready(it, "starting") }
        rig.watch("news")
        advanceTimeBy(49_500)
        rig.server.sessions["s1"] = TvStreamSession("s1", "news", "ready", 15)
        advanceTimeBy(1_000)
        assertEquals(listOf("s1"), rig.loads)
        assertEquals(1, rig.server.starts.size)
    }

    @Test
    fun itStopsAfterTenMinutesAndTheViewersTryStartsOver() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.online = false
        rig.session.pictureBroke()
        advanceTimeBy(9 * 60_000)
        assertIs<LiveSessionState.Recovering>(rig.session.state)
        advanceTimeBy(61_000)
        assertEquals(LiveStop.ServerUnreachable, rig.refusal().why)

        rig.server.online = true
        rig.session.networkReturned()
        runCurrent()
        assertEquals(LiveStop.ServerUnreachable, rig.refusal().why)
        rig.session.retry()
        runCurrent()
        assertEquals(2, rig.loads.size)
    }

    @Test
    fun anEndSomebodyChoseIsNotStartedAgain() = runTest {
        val expected = mapOf(
            "stopped_by_admin" to LiveStop.StoppedByAdmin,
            "replaced" to LiveStop.Replaced,
            "access_changed" to LiveStop.AccessChanged,
            "signed_out" to LiveStop.SignedOut,
            "profile_changed" to LiveStop.SignedOut,
            "repeating_clip" to LiveStop.RepeatingClip,
            "unsupported_source" to LiveStop.Unsupported,
            "outranked" to LiveStop.Stopped,
            "something_new" to LiveStop.Stopped,
        )
        for ((reason, why) in expected) {
            val rig = Rig(this)
            rig.play("news")
            // Longer than a start sent before this one could still take to arrive.
            advanceTimeBy(16_000)
            rig.server.end("s1", reason)
            advanceTimeBy(120_000)
            assertEquals(why, rig.refusal().why, reason)
            assertEquals(1, rig.server.starts.size, reason)
        }
        for (reason in listOf("ingest_ended", "upstream_lost", "server_stopping", "expired", "source_changed")) {
            val rig = Rig(this)
            rig.play("news")
            rig.server.end("s1", reason)
            advanceTimeBy(16_001)
            assertEquals(listOf("s1", "s2"), rig.loads, reason)
        }
    }

    @Test
    fun anEndTheServerAnnouncesIsActedOnAtOnce() = runTest {
        val rig = Rig(this)
        rig.play("news")
        advanceTimeBy(2_000)
        // Another device's session.
        rig.session.sessionEnded("s9")
        runCurrent()
        assertTrue(rig.server.beats.isEmpty())

        rig.server.end("s1", "stopped_by_admin")
        rig.session.sessionEnded("s1")
        runCurrent()
        assertEquals(LiveStop.StoppedByAdmin, rig.refusal().why)
    }

    @Test
    fun eachLimitKeepsItsOwnReason() = runTest {
        val expected = mapOf(
            "source" to LiveStop.NoStreamSource,
            "server" to LiveStop.NoStreamServer,
            "account" to LiveStop.NoStreamAccount,
            "conversion_off" to LiveStop.ConversionOff,
            "conversion_limit" to LiveStop.ConversionLimit,
            "a_later_one" to LiveStop.NoStream,
        )
        for ((reason, why) in expected) {
            val rig = Rig(this)
            rig.server.onStart = { TvStreamAnswer.Refused(409, "tv_stream_limit_reached", reason) }
            rig.watch("news")
            assertEquals(why, rig.refusal().why)
            assertFalse(rig.refusal().started)
        }
    }

    @Test
    fun aChannelThatDoesNotAnswerIsTriedAgainNoSoonerThanItsSourceAsked() = runTest {
        val rig = Rig(this)
        rig.server.onStart = { TvStreamAnswer.Refused(503, "dependency_unavailable", retryAfterSeconds = 20) }
        rig.watch("news")
        assertEquals(LiveSessionState.Recovering("news", notAnswering = true), rig.session.state)
        advanceTimeBy(19_900)
        assertEquals(1, rig.server.starts.size)
        rig.server.onStart = { rig.server.ready(it) }
        advanceTimeBy(200)
        assertEquals(1, rig.loads.size)
        assertEquals(2, rig.server.starts.map { it.attempt }.distinct().size)
    }

    @Test
    fun aStartingChannelIsPolledUntilItIsReady() = runTest {
        val rig = Rig(this)
        rig.server.onStart = { rig.server.ready(it, "starting") }
        rig.watch("news")
        advanceTimeBy(5_000)
        assertTrue(rig.loads.isEmpty())
        assertEquals(LiveSessionState.Tuning("news"), rig.session.state)
        rig.server.sessions["s1"] = TvStreamSession("s1", "news", "ready", 15)
        advanceTimeBy(1_001)
        assertEquals(listOf("s1"), rig.loads)

        rig.server.onStart = { rig.server.ready(it, "starting") }
        rig.watch("weather")
        rig.server.end("s2", "unsupported_source")
        advanceTimeBy(1_001)
        assertEquals(LiveStop.Unsupported, rig.refusal().why)
    }

    @Test
    fun aStartRefusedAfterItsAnswerGoesBackToTheSessionThatWasKeptAlive() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = { rig.server.ready(it, "starting") }
        rig.watch("weather", canGoBack = true)
        rig.server.beats.clear()
        advanceTimeBy(29_500)
        // Longer than a session lives without a word from its player.
        assertEquals(1, rig.server.beats.count { it == "s1" })
        rig.server.sessions["s2"] = TvStreamSession(
            "s2", "weather", "ended", 15, endReason = "ingest_ended",
            refusal = TvStreamSession.Refusal("tv_stream_limit_reached", "conversion_off"),
        )
        advanceTimeBy(1_001)
        assertEquals(LiveStop.ConversionOff, rig.refusal().why)

        rig.watch("news")
        assertEquals(listOf("s1", "s1"), rig.loads)
        assertEquals(2, rig.server.starts.size)
        assertTrue(rig.server.stopped.isEmpty())
    }

    @Test
    fun aDeadChannelIsLeftAtOnceWhenAnotherOneWasPlaying() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = { TvStreamAnswer.Refused(503, "dependency_unavailable", retryAfterSeconds = 20) }
        rig.watch("dead", canGoBack = true)
        assertEquals(LiveStop.SourceDown, rig.refusal().why)
        assertEquals(2, rig.server.starts.size)
    }

    @Test
    fun aPickDuringAStartReplacesTheChannelThatWasPlaying() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = { rig.server.ready(it, if (it.channel == "slow") "starting" else "ready") }
        rig.watch("slow", canGoBack = true)
        rig.watch("weather", canGoBack = true)
        assertEquals(listOf(null, "s1", "s1"), rig.server.starts.map { it.replacing })
        assertEquals(listOf("s1", "s3"), rig.loads)
        // Nobody waits for the one in between.
        assertEquals(listOf("s2"), rig.server.stopped)
    }

    @Test
    fun aNewPickDoesNotWaitForTheOldOneAndItsLateSessionIsStopped() = runTest {
        val rig = Rig(this)
        val slow = CompletableDeferred<Unit>()
        rig.server.onStart = { start ->
            if (start.channel == "dead") slow.await()
            rig.server.ready(start)
        }
        rig.watch("dead")
        rig.watch("news")
        assertEquals(listOf("s2"), rig.loads)
        slow.complete(Unit)
        runCurrent()
        assertEquals(listOf("s1"), rig.server.stopped)
        rig.session.pictureStarted()
        assertEquals(LiveSessionState.Playing("news"), rig.session.state)

        rig.session.leave()
        runCurrent()
        assertEquals(listOf("s1", "s2"), rig.server.stopped)
    }

    /** Another channel is looked up for a phone, which can take a while. */
    @Test
    fun aHeldChangeStopsWhatOpensAndKeepsWhatPlayedBefore() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = { rig.server.ready(it, if (it.channel == "slow") "starting" else "ready") }
        rig.watch("slow", canGoBack = true)
        rig.session.hold()
        runCurrent()
        assertEquals(listOf("s2"), rig.server.stopped)
        rig.server.beats.clear()
        advanceTimeBy(60_000)
        assertEquals(setOf("s1"), rig.server.beats.toSet())
        assertEquals(listOf("s1"), rig.loads)

        rig.watch("weather", canGoBack = true)
        assertEquals("s1", rig.server.starts.last().replacing)
        // Ready, so it has taken the place of the first. Held, it only hands that on.
        rig.session.hold()
        rig.watch("news")
        assertEquals("s3", rig.server.starts.last().replacing)
        assertEquals(listOf("s2"), rig.server.stopped)
    }

    @Test
    fun goingBackDuringAStartStopsThatStart() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = { rig.server.ready(it, "starting") }
        rig.watch("slow", canGoBack = true)
        rig.watch("news")
        // Left alone it would hold a stream, and end this channel once it is ready.
        assertEquals(listOf("s2"), rig.server.stopped)
        assertEquals(listOf("s1", "s1"), rig.loads)
        assertEquals(2, rig.server.starts.size)
    }

    @Test
    fun leavingDuringAStartStopsWhatItMade() = runTest {
        val rig = Rig(this)
        val slow = CompletableDeferred<Unit>()
        rig.server.onStart = { start -> slow.await(); rig.server.ready(start) }
        rig.watch("news")
        rig.session.leave()
        slow.complete(Unit)
        runCurrent()
        assertEquals(listOf("s1"), rig.server.stopped)
        assertEquals(LiveSessionState.Idle, rig.session.state)
        assertTrue(rig.loads.isEmpty())
    }

    @Test
    fun aRefusedChangeLeavesTheChannelBeforeReadyToComeBackTo() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = { TvStreamAnswer.Refused(409, "tv_stream_limit_reached", "source") }
        rig.watch("weather", canGoBack = true)
        assertEquals("s1", rig.server.starts.last().replacing)
        assertFalse(rig.refusal().started)

        rig.watch("news")
        assertEquals(listOf("s1", "s1"), rig.loads)
        assertTrue(rig.server.stopped.isEmpty())
        assertEquals(2, rig.server.starts.size)
    }

    @Test
    fun aChannelGivenUpForARefusedChangeIsStartedAgain() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = {
            rig.server.end("s1", "replaced")
            TvStreamAnswer.Refused(422, "tv_unsupported_source")
        }
        rig.watch("weather", canGoBack = true)
        assertEquals(LiveStop.Unsupported, rig.refusal().why)
        rig.server.onStart = { rig.server.ready(it) }
        rig.watch("news")
        assertEquals(listOf("s1", "s3"), rig.loads)
    }

    /** Quick starts can arrive the wrong way round. The server then ends the one the viewer wants. */
    @Test
    fun aStartOvertakenByEarlierOnesIsMadeAgainThreeTimes() = runTest {
        for (state in listOf("starting", "ready")) {
            val rig = Rig(this)
            rig.play("news")
            // Every start of the new channel is ended at once by one that arrives after it.
            rig.server.onStart = { start -> rig.server.ready(start, state).also { rig.server.end("s${rig.server.starts.size}", "replaced") } }
            rig.watch("weather", canGoBack = true)
            repeat(40) {
                advanceTimeBy(500)
                rig.session.pictureBroke()
            }
            assertEquals(LiveStop.Replaced, rig.refusal().why, state)
            assertEquals(4, rig.server.starts.count { it.channel == "weather" }, state)

            // Try again is no pick of a channel.
            rig.session.retry()
            repeat(5) {
                advanceTimeBy(500)
                rig.session.pictureBroke()
            }
            assertEquals(LiveStop.Replaced, rig.refusal().why, state)
            assertEquals(5, rig.server.starts.count { it.channel == "weather" }, state)
        }
    }

    @Test
    fun theEndOfAnOvertakenSessionCanBeHeardLate() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.watch("weather", canGoBack = true)
        advanceTimeBy(500)
        rig.server.end("s2", "replaced")
        // Heard with the next heartbeat.
        advanceTimeBy(17_000)
        assertEquals(listOf("s1", "s2", "s3"), rig.loads)
        // By now no earlier start can be on its way.
        rig.server.end("s3", "replaced")
        advanceTimeBy(20_000)
        assertEquals(LiveStop.Replaced, rig.refusal().why)
        assertEquals(3, rig.server.starts.size)
    }

    @Test
    fun aStartIsWantedForAsLongAsTheViewerStaysOnItsChannel() = runTest {
        val rig = Rig(this)
        rig.server.onStart = { awaitCancellation() }
        rig.watch("news")
        rig.session.networkReturned()
        runCurrent()
        val (first, repeated) = rig.server.starts
        assertTrue(first.wanted() && repeated.wanted())
        rig.watch("weather")
        assertFalse(first.wanted() || repeated.wanted())
        assertTrue(rig.server.starts.last().wanted())
        rig.session.leave()
        assertFalse(rig.server.starts.last().wanted())
    }

    @Test
    fun aGivenUpStartThatStillLandsDoesNotEndTheChannelGoneBackTo() = runTest {
        val rig = Rig(this)
        rig.play("news")
        val slow = CompletableDeferred<Unit>()
        rig.server.onStart = { start -> slow.await(); rig.server.ready(start) }
        rig.watch("weather", canGoBack = true)
        rig.watch("news")
        rig.session.pictureStarted()
        advanceTimeBy(20_000)

        // It took over from the session it named, as it was asked to.
        slow.complete(Unit)
        rig.server.end("s1", "replaced")
        runCurrent()
        assertEquals(listOf("s2"), rig.server.stopped)
        rig.server.onStart = { rig.server.ready(it, "starting") }
        advanceTimeBy(12_000)
        assertEquals(listOf("news", "weather", "news"), rig.server.starts.map { it.channel })

        // The old session's end is no news to the one that is starting.
        rig.server.beats.clear()
        advanceTimeBy(30_000)
        assertIs<LiveSessionState.Recovering>(rig.session.state)
        assertEquals(setOf("s3"), rig.server.beats.toSet())
        rig.server.sessions["s3"] = TvStreamSession("s3", "news", "ready", 15)
        advanceTimeBy(1_001)
        assertEquals("s3", rig.loads.last())
    }

    @Test
    fun aChannelGoneBackToLongAgoCanBeTakenByAnotherPlayer() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = { TvStreamAnswer.Refused(409, "tv_stream_limit_reached", "source") }
        rig.watch("weather", canGoBack = true)
        rig.watch("news")
        rig.session.pictureStarted()
        advanceTimeBy(60_000)

        rig.server.end("s1", "replaced")
        advanceTimeBy(16_000)
        assertEquals(LiveStop.Replaced, rig.refusal().why)
        assertEquals(listOf("news", "weather"), rig.server.starts.map { it.channel })
    }

    @Test
    fun aRefusalAfterAnUnfinishedStartStopsThatStartAndGoesBack() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = {
            if (it.channel == "slow") rig.server.ready(it, "starting") else TvStreamAnswer.Refused(409, "tv_stream_limit_reached", "source")
        }
        rig.watch("slow", canGoBack = true)
        rig.watch("weather", canGoBack = true)
        assertEquals(LiveStop.NoStreamSource, rig.refusal().why)
        // The one that was playing is named, not the unfinished one.
        assertEquals(listOf(null, "s1", "s1"), rig.server.starts.map { it.replacing })
        assertEquals(listOf("s2"), rig.server.stopped)
        rig.watch("news")
        assertEquals(listOf("s1", "s1"), rig.loads)
    }

    @Test
    fun aChangeBeforeTheFirstPictureStillHandsOverTheSession() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.onStart = { TvStreamAnswer.Refused(409, "tv_stream_limit_reached", "source") }
        // Two refusals in a row, the second before the picture is back.
        for (dead in listOf("weather", "sport")) {
            rig.watch(dead, canGoBack = true)
            assertEquals("s1", rig.server.starts.last().replacing)
            assertEquals(LiveStop.NoStreamSource, rig.refusal().why)
            rig.watch("news")
        }
        assertEquals(listOf("s1", "s1", "s1"), rig.loads)
        assertTrue(rig.server.stopped.isEmpty())

        // Ready, but never seen: the next start names it as well.
        rig.server.onStart = { rig.server.ready(it) }
        rig.watch("films", canGoBack = true)
        rig.watch("music", canGoBack = true)
        assertEquals(listOf("s1", "s4"), rig.server.starts.takeLast(2).map { it.replacing })
    }

    @Test
    fun aRefusalWithNothingToGoBackToKeepsNoStream() = runTest {
        val rig = Rig(this)
        rig.watch("news")
        rig.server.onStart = { TvStreamAnswer.Refused(409, "tv_stream_limit_reached", "source") }
        // No picture yet, so there is no channel to return to.
        rig.watch("weather")
        assertEquals("s1", rig.server.starts.last().replacing)
        runCurrent()
        assertEquals(listOf("s1"), rig.server.stopped)
    }

    @Test
    fun theNetworkReturningRepeatsAStartInsteadOfMakingASecondOne() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.end("s1", "expired")
        val slow = CompletableDeferred<Unit>()
        rig.server.onStart = { start -> slow.await(); rig.server.ready(start) }
        rig.session.pictureBroke()
        advanceTimeBy(1_001)
        rig.session.networkReturned()
        runCurrent()
        assertEquals(1, rig.server.starts.drop(1).also { assertEquals(2, it.size) }.map { it.attempt }.distinct().size)
        slow.complete(Unit)
        runCurrent()
        // Both answers are about the same session.
        assertTrue(rig.server.stopped.isEmpty())
        assertEquals(2, rig.loads.size)
    }

    @Test
    fun aStartFromBeforeTheNetworkReturnedIsStoppedWhenTheViewerMovesOn() = runTest {
        for (next in listOf("weather", null)) {
            val rig = Rig(this)
            val first = CompletableDeferred<Unit>()
            rig.server.onStart = { start ->
                when (rig.server.starts.size) {
                    1 -> { first.await(); rig.server.ready(start) }
                    // Given up before it was sent.
                    2 -> { while (start.wanted()) delay(10); TvStreamAnswer.NoAnswer }
                    else -> rig.server.ready(start)
                }
            }
            rig.watch("news")
            rig.session.networkReturned()
            runCurrent()
            assertEquals(2, rig.server.starts.size)
            if (next == null) rig.session.leave() else rig.watch(next)
            advanceTimeBy(100)
            // The first one lands only now, and nobody is waiting for its stream.
            first.complete(Unit)
            advanceTimeBy(100)
            assertEquals(listOf("s1"), rig.server.stopped, "$next")
            if (next != null) assertEquals(listOf("s3"), rig.loads)
        }
    }

    @Test
    fun aLostAnswerIsAskedForAgainWithTheSameAttempt() = runTest {
        val rig = Rig(this)
        rig.server.onStart = { start ->
            if (rig.server.starts.size == 1) TvStreamAnswer.NoAnswer else rig.server.ready(start)
        }
        rig.watch("news")
        advanceTimeBy(1_001)
        assertEquals(1, rig.loads.size)
        assertEquals(1, rig.server.starts.map { it.attempt }.distinct().size)
    }

    @Test
    fun aStreamThatRanOutWhilePausedStartsWhenTheViewerResumes() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.session.setPaused(true)
        rig.server.end("s1", "expired")
        advanceTimeBy(20 * 60_000)
        assertEquals(1, rig.server.starts.size)
        assertEquals(LiveSessionState.Playing("news"), rig.session.state)
        rig.session.setPaused(false)
        runCurrent()
        assertEquals(listOf("s1", "s2"), rig.loads)
        assertTrue(rig.movedToLive.isEmpty())
        rig.session.pictureStarted()
        assertEquals(listOf(MovedToLive.PausedTooLong), rig.movedToLive)
        // Only a pause explains the jump: a later drop doesn't say it again.
        rig.session.pictureBroke()
        advanceTimeBy(1_001)
        rig.session.pictureStarted()
        assertEquals(1, rig.movedToLive.size)
    }

    @Test
    fun playSaysWhyItGoesOnAtLiveAndNothingWhenItGoesOnWhereItWasPaused() = runTest {
        class Case(val pausedMs: Long, val end: String?, val notice: MovedToLive?, val keepsSeconds: Int = 300)
        val cases = listOf(
            Case(400_000, "expired", MovedToLive.PausedTooLong),
            // The stream was gone long before, but by now its place would be too.
            Case(400_000, "upstream_lost", MovedToLive.PausedTooLong),
            Case(60_000, "upstream_lost", MovedToLive.Restarted),
            // Play comes before the heartbeat that would have told of the end.
            Case(5_000, "server_stopping", MovedToLive.Restarted),
            Case(60_000, null, null),
            // Nothing is kept, so the pause cannot have been longer than that.
            Case(60_000, "upstream_lost", MovedToLive.Restarted, keepsSeconds = 0),
        )
        for (case in cases) {
            val name = "${case.pausedMs} ${case.end} ${case.keepsSeconds}"
            val rig = Rig(this)
            rig.server.keepsSeconds = case.keepsSeconds
            rig.play("news")
            rig.session.setPaused(true)
            case.end?.let { rig.server.end("s1", it) }
            advanceTimeBy(case.pausedMs)
            rig.session.setPaused(false)
            // Also without the player having run into the end by itself.
            advanceTimeBy(1_500)
            assertEquals(if (case.end == null) 1 else 2, rig.loads.size, name)
            rig.session.pictureStarted()
            assertEquals(listOfNotNull(case.notice), rig.movedToLive, name)
        }
    }

    @Test
    fun aStreamThatOutlivedADropDuringThePauseIsNotCalledRestarted() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.server.online = false
        rig.session.pictureBroke()
        rig.session.setPaused(true)
        advanceTimeBy(20_000)
        rig.server.online = true
        rig.session.setPaused(false)
        advanceTimeBy(1_500)
        rig.session.pictureStarted()
        assertEquals(setOf("s1"), rig.loads.toSet())
        assertTrue(rig.movedToLive.isEmpty())
    }

    @Test
    fun aDropLongAfterAPauseSaysNothingAboutThePause() = runTest {
        val rig = Rig(this)
        rig.play("news")
        rig.session.setPaused(true)
        advanceTimeBy(20_000)
        rig.session.setPaused(false)
        advanceTimeBy(60_000)
        rig.server.end("s1", "upstream_lost")
        rig.session.pictureBroke()
        advanceTimeBy(1_001)
        rig.session.pictureStarted()
        assertEquals(listOf("s1", "s2"), rig.loads)
        assertTrue(rig.movedToLive.isEmpty())
    }

    /** The same outage outlasts the session both times. Only who was watching when it began differs. */
    @Test
    fun aDropIsRecoveredForSomeoneWatchingAndNotForAChannelPausedBefore() = runTest {
        for (pausedBefore in listOf(false, true)) {
            val rig = Rig(this)
            rig.play("news")
            rig.session.setPaused(pausedBefore)
            rig.server.online = false
            // A paused picture has nothing to miss, so its player reports no trouble.
            if (!pausedBefore) rig.session.pictureBroke()
            advanceTimeBy(9 * 60_000)
            rig.server.end("s1", "expired")
            rig.server.online = true
            advanceTimeBy(20_000)
            assertEquals(if (pausedBefore) 1 else 2, rig.server.starts.size)
        }
    }

    @Test
    fun aPhoneThatComesBackPausedTakesNoStreamUntilPlay() = runTest {
        val rig = Rig(this)
        rig.session.watch("news", canGoBack = false, startPaused = true) { rig.server }
        advanceTimeBy(60 * 60_000)
        rig.session.networkReturned()
        runCurrent()
        assertTrue(rig.server.starts.isEmpty())
        assertEquals(LiveSessionState.Playing("news"), rig.session.state)
        rig.session.setPaused(false)
        runCurrent()
        assertEquals(1, rig.loads.size)
    }

    @Test
    fun comingBackToAPausedChannelSaysWhyPlayGoesToLive() = runTest {
        // Leaving the app ends the stream, however short the trip.
        for ((away, notice) in mapOf(60_000L to MovedToLive.Restarted, 301_000L to MovedToLive.PausedTooLong)) {
            val rig = Rig(this)
            rig.play("news")
            rig.session.setPaused(true)
            // The app goes to the background and comes back.
            rig.session.leave()
            rig.session.watch("news", canGoBack = false, startPaused = true) { rig.server }
            advanceTimeBy(away)
            rig.session.setPaused(false)
            runCurrent()
            rig.session.pictureStarted()
            assertEquals(listOf(notice), rig.movedToLive)
        }
    }

    @Test
    fun aPauseDuringRecoveryEndsTheRetriesAndOneDuringTheFirstTuneDoesNot() = runTest {
        val rig = Rig(this)
        rig.server.onStart = { rig.server.ready(it, "starting") }
        rig.watch("news")
        rig.session.setPaused(true)
        rig.server.sessions["s1"] = TvStreamSession("s1", "news", "ready", 15)
        advanceTimeBy(1_001)
        assertEquals(1, rig.loads.size)
        rig.session.setPaused(false)
        rig.session.pictureStarted()

        rig.server.online = false
        rig.session.pictureBroke()
        advanceTimeBy(20_000)
        rig.session.setPaused(true)
        advanceTimeBy(20_000)
        rig.server.end("s1", "expired")
        rig.server.online = true
        rig.session.networkReturned()
        advanceTimeBy(30 * 60_000)
        assertEquals(1, rig.server.starts.size)
        rig.server.onStart = { rig.server.ready(it) }
        rig.session.setPaused(false)
        runCurrent()
        assertEquals(2, rig.server.starts.size)
    }

    @Test
    fun aServerThatNeverAnswersDoesNotHoldTheRetry() = runTest {
        val rig = Rig(this)
        rig.play("news")
        val hung = object : TvStreamApi by rig.server {
            override suspend fun read(id: String, waitSeconds: Int): TvStreamAnswer = awaitCancellation()
        }
        rig.session.leave()
        rig.session.watch("news", false) { hung }
        runCurrent()
        rig.session.pictureStarted()
        rig.session.pictureBroke()
        advanceTimeBy(12_000)
        rig.server.online = true
        rig.session.networkReturned()
        runCurrent()
        assertIs<LiveSessionState.Recovering>(rig.session.state)
        advanceTimeBy(10 * 60_000)
        assertEquals(LiveStop.ServerUnreachable, rig.refusal().why)
    }
}
