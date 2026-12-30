package org.siloserver.silo.companion

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.companion.DialogueLine
import org.siloserver.silo.model.companion.DialogueLines
import org.siloserver.silo.model.companion.EarlierEpisodes
import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.RecapTranslation
import org.siloserver.silo.model.companion.RecappedEpisode
import org.siloserver.silo.model.companion.WatchCompanionCapability
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerCompanionControllerTest {
    private val api = FakeCompanionApi()
    private val player = object : CompanionPlayer {
        override var positionSeconds = 766.0
        override var isPaused = true
        override val subtitleLanguage = "en"
        var accepts = true
        override suspend fun attemptId(sessionId: String) = "attempt-$sessionId"
        override suspend fun reportProgress(sessionId: String, positionSeconds: Double): Boolean {
            api.log += "progress:$positionSeconds"
            return accepts
        }
    }
    private val playback = CompanionPlayback("ep1-4", 7, "s1", isEpisode = true, isPart = false, hasTextSubtitles = true)

    private fun TestScope.controller() =
        PlayerCompanionController(WatchCompanionRepository(api, { "en" }, { testScheduler.currentTime }), player, backgroundScope)

    private fun TestScope.started(): PlayerCompanionController = controller().also {
        it.onPlayback(playback)
        runCurrent()
    }

    @Test
    fun nothingIsAskedForUntilASectionIsOpen() = runTest {
        api.onRead = { ok(read(previously = MISSING, lastSeason = MISSING, soFar = MISSING)) }
        val companion = started()
        listOf(800.0, 100.0, 900.0).forEach(companion::onPosition)
        companion.setBackground(true)
        companion.setBackground(false)
        advanceTimeBy(600_000)
        assertEquals(listOf("capability", "read"), api.log)

        companion.open(positionSeconds = 60.0, wasPaused = false)
        runCurrent()
        assertEquals(listOf("previously"), api.asked.map { it.second.kind })
        assertEquals("attempt-s1", api.asked.single().second.playbackAttemptId)
    }

    @Test
    fun aHiddenPlayerReadsItsOfferOnceItIsBack() = runTest {
        api.onRead = { refused(503, retryAfter = 5) }
        val companion = started()
        companion.setBackground(true)
        api.log.clear()
        advanceTimeBy(60_000)
        companion.onPlayback(playback.copy(contentId = "ep1-5", sessionId = "s2"))
        advanceTimeBy(60_000)
        assertTrue(api.log.isEmpty())
        api.onRead = { ok(read()) }
        companion.setBackground(false)
        runCurrent()
        assertEquals(CompanionOffer.CatchUp, companion.state.value.offer)
        assertEquals("ep1-5", api.reads.last().contentId)
    }

    @Test
    fun aPageOfEarlierEpisodesIsReadAgainAfterTheBackground() = runTest {
        api.onRead = { ok(read()) }
        api.onEarlier = { ok(EarlierEpisodes(listOf(RecappedEpisode(episode(1), listOf(RecapBullet("Event.")))))) }
        val companion = started()
        companion.open(60.0, false)
        companion.showEarlier()
        runCurrent()
        assertEquals(1, companion.state.value.earlier?.items?.size)
        companion.setBackground(true)
        api.onEarlier = { refused(404) }
        companion.setBackground(false)
        runCurrent()
        assertNull(companion.state.value.earlier)
        assertFalse(companion.state.value.open)
    }

    @Test
    fun aLibraryTurnedOffWhileItPlaysLeavesOnlyJustSaid() = runTest {
        api.onRead = { ok(read(previously = ready("Eins.").copy(translation = RecapTranslation("ready", "en")))) }
        val companion = started()
        companion.open(60.0, false)
        runCurrent()
        api.onRead = { ok(read(previously = OFF, lastSeason = OFF)) }
        companion.showOriginal(true)
        runCurrent()
        assertTrue(companion.state.value.previously.bullets.isEmpty())
        assertFalse(companion.state.value.open)
        assertEquals(CompanionOffer.JustSaid, companion.state.value.offer)
    }

    @Test
    fun lostAccessWhileReadingTheOriginalTakesTheTranslationAway() = runTest {
        api.onRead = { ok(read(previously = ready("Eins.").copy(translation = RecapTranslation("ready", "en")))) }
        val companion = started()
        companion.open(60.0, false)
        runCurrent()
        assertEquals(1, companion.state.value.previously.bullets.size)
        api.onRead = { refused(404) }
        companion.showOriginal(true)
        runCurrent()
        assertTrue(companion.state.value.previously.bullets.isEmpty())
        assertFalse(companion.state.value.open)
    }

    @Test
    fun soFarReadsThenReportsThenAsksForTheReportedPosition() = runTest {
        var stored = false
        api.onRead = { ok(read(soFar = if (it.at == null) null else if (stored) upTo(750, "Now.") else MISSING)) }
        api.onAsk = { stored = true; ok(WRITING) }
        val companion = started()
        api.log.clear()
        companion.open()
        runCurrent()
        assertEquals(CompanionSection.SoFar, companion.state.value.section)
        assertEquals(listOf("read", "progress:766.0", "ask:so_far"), api.log)
        assertEquals(766.0, api.asked.single().second.atSeconds)

        player.positionSeconds = 830.0
        advanceTimeBy(3_100)
        assertEquals("Now.", companion.state.value.soFar.bullets.single().text)
        assertEquals(766.0, api.reads.last().at, "the reads follow the point that was asked for")
    }

    @Test
    fun aReportTheServerRefusesAsksForNothing() = runTest {
        player.accepts = false
        api.onRead = { ok(read(soFar = MISSING)) }
        val companion = started()
        companion.open()
        advanceTimeBy(60_000)
        assertTrue(api.asked.isEmpty())
        assertEquals(RecapStatus.Failed, companion.state.value.soFar.status)
    }

    @Test
    fun aBusyServerIsAskedAgainOnlyByTheViewerAfterItsOwnWait() = runTest {
        api.onRead = { ok(read(previously = MISSING)) }
        api.onAsk = { refused(503, retryAfter = 20) }
        val companion = started()
        companion.open(60.0, false)
        runCurrent()
        api.log.clear()
        advanceTimeBy(19_000)
        assertFalse(companion.state.value.previously.canRetry)
        advanceTimeBy(60_000)
        assertTrue(api.log.isEmpty())
        assertTrue(companion.state.value.previously.canRetry)
        companion.retry(RecapKind.Previously)
        runCurrent()
        assertEquals(listOf("read", "progress:766.0", "ask:previously"), api.log)
    }

    @Test
    fun aLostWriterIsNotAskedForAgainUntilTheViewerDoes() = runTest {
        api.onRead = { ok(read(previously = MISSING)) }
        val companion = started()
        companion.open(60.0, false)
        advanceTimeBy(120_000)
        assertEquals(1, api.asked.size)
        assertEquals(RecapStatus.Failed, companion.state.value.previously.status)
        assertTrue(companion.state.value.previously.canRetry)
        companion.retry(RecapKind.Previously)
        runCurrent()
        assertEquals(2, api.asked.size)
    }

    @Test
    fun tryAgainWaitsForTheServersCooldown() = runTest {
        api.onRead = { ok(read(previously = RecapSection(state = "failed", retryAfterSeconds = 90))) }
        val companion = started()
        companion.open(60.0, false)
        advanceTimeBy(89_000)
        assertFalse(companion.state.value.previously.canRetry)
        advanceTimeBy(2_000)
        assertTrue(companion.state.value.previously.canRetry)
        assertTrue(api.asked.isEmpty())
    }

    @Test
    fun closingEndsThePolls() = runTest {
        api.onRead = { ok(read(previously = WRITING)) }
        val companion = started()
        companion.open(60.0, false)
        advanceTimeBy(10_000)
        companion.close()
        api.log.clear()
        advanceTimeBy(60_000)
        assertTrue(api.log.isEmpty())
    }

    @Test
    fun textFromPastThePlayheadGoesWhenPlaybackMovesBack() = runTest {
        api.onRead = { ok(read(soFar = it.at?.let { upTo(750, "Later.") })) }
        api.onLines = { ok(DialogueLines("ready", listOf(DialogueLine("Said.", 760.0)))) }
        val companion = started()
        companion.open()
        runCurrent()
        companion.select(CompanionSection.JustSaid)
        runCurrent()
        assertEquals(1, companion.state.value.justSaid.lines.size)
        companion.close()

        player.positionSeconds = 400.0
        companion.onPosition(400.0)
        assertTrue(companion.state.value.soFar.bullets.isEmpty())
        assertTrue(companion.state.value.justSaid.lines.isEmpty())

        player.positionSeconds = 60.0
        companion.open(60.0, true)
        companion.select(CompanionSection.SoFar)
        assertTrue(companion.state.value.soFarTooEarly)
    }

    @Test
    fun anAnswerThatArrivesAfterAMoveBackNeverShows() = runTest {
        api.onRead = { ok(read(soFar = it.at?.let { upTo(750, "Later.") })) }
        val companion = started()
        companion.open()
        player.positionSeconds = 200.0
        runCurrent()
        assertTrue(companion.state.value.soFar.bullets.isEmpty())
    }

    @Test
    fun anotherPlaybackStartsClean() = runTest {
        val companion = started()
        companion.open(60.0, false)
        runCurrent()
        assertTrue(companion.state.value.previously.bullets.isNotEmpty())
        companion.onPlayback(playback.copy(contentId = "ep1-5", sessionId = "s2"))
        assertEquals(PlayerCompanionState(), companion.state.value)
    }

    @Test
    fun newerTextWaitsWhileTheViewerIsOnTheOlder() = runTest {
        var stored = false
        api.onRead = { ok(read(soFar = it.at?.let { if (stored) upTo(750, "New.") else upTo(600, "Old.", state = "preparing") })) }
        val companion = started()
        companion.open()
        runCurrent()
        assertEquals("Old.", companion.state.value.soFar.bullets.single().text)
        assertEquals(750, companion.state.value.soFarWritingUpTo)
        companion.setReaderBusy(true)
        stored = true
        advanceTimeBy(3_100)
        assertEquals("Old.", companion.state.value.soFar.bullets.single().text)
        companion.setReaderBusy(false)
        assertEquals("New.", companion.state.value.soFar.bullets.single().text)
        assertNull(companion.state.value.soFarWritingUpTo)
    }

    @Test
    fun theOriginalStaysUntilItsTranslationIsReady() = runTest {
        var state = "not_started"
        api.onRead = {
            val text = if (state == "ready" && !it.original) "Eins." else "One."
            ok(read(previously = ready(text).copy(translation = RecapTranslation(state, "de").takeUnless { _ -> it.original })))
        }
        api.onAsk = { state = "preparing"; ok(ready("One.").copy(translation = RecapTranslation("preparing", "de"))) }
        val companion = started()
        companion.open(60.0, false)
        runCurrent()
        assertEquals("One.", companion.state.value.previously.bullets.single().text)
        assertEquals(RecapTranslationView.Translating, companion.state.value.previously.translation)
        state = "ready"
        advanceTimeBy(3_100)
        assertEquals("Eins.", companion.state.value.previously.bullets.single().text)
        assertIs<RecapTranslationView.Translated>(companion.state.value.previously.translation)
        companion.showOriginal(true)
        runCurrent()
        assertEquals("One.", companion.state.value.previously.bullets.single().text)
        companion.showOriginal(false)
        assertEquals("Eins.", companion.state.value.previously.bullets.single().text)
        assertEquals(1, api.asked.size)
    }

    @Test
    fun lastSeasonIsAskedForOnlyOnceItsRowIsOpened() = runTest {
        api.onRead = { ok(read(previously = NONE, lastSeason = MISSING)) }
        val companion = started()
        companion.open(10.0, false)
        advanceTimeBy(30_000)
        assertEquals(CompanionSection.Previously, companion.state.value.section)
        assertTrue(companion.state.value.hasLastSeason)
        assertTrue(api.asked.isEmpty())
        companion.setLastSeasonOpen(true)
        runCurrent()
        assertEquals(listOf("last_season"), api.asked.map { it.second.kind })
    }

    @Test
    fun theButtonFollowsWhatTheServerAndLibraryOffer() = runTest {
        api.onRead = { ok(read(previously = OFF, lastSeason = OFF)) }
        assertEquals(CompanionOffer.JustSaid, started().state.value.offer)
        val untitled = controller()
        untitled.onPlayback(playback.copy(hasTextSubtitles = false))
        runCurrent()
        assertEquals(CompanionOffer.None, untitled.state.value.offer)
        // A server without the endpoints.
        api.capability = ApiResult.Error(404, "not_found", "")
        advanceTimeBy(61_000)
        val old = started()
        assertEquals(PlayerCompanionState(), old.state.value)
        old.open()
        assertFalse(old.state.value.open)
    }

    @Test
    fun aMoveBackBeforeTheFirstAnswerAsksForTheNewPlace() = runTest {
        api.onLines = { at ->
            delay(2_000)
            ok(DialogueLines("ready", listOf(DialogueLine("At $at.", at - 5))))
        }
        player.isPaused = false
        val companion = started()
        companion.open()
        runCurrent()
        player.positionSeconds = 300.0
        companion.onPosition(300.0)
        repeat(4) { advanceTimeBy(500); companion.onPosition(300.0) }
        advanceTimeBy(3_000)
        assertEquals("At 300.0.", companion.state.value.justSaid.lines.single().text)
    }

    @Test
    fun lostAccessTakesTheTextAndTheButtonAway() = runTest {
        val companion = started()
        companion.open(60.0, false)
        runCurrent()
        assertTrue(companion.state.value.previously.bullets.isNotEmpty())
        api.onRead = { refused(404) }
        companion.retry(RecapKind.Previously)
        runCurrent()
        assertEquals(PlayerCompanionState(), companion.state.value)
    }

    @Test
    fun aPageOfEarlierEpisodesLoadsAgainAfterTheBackground() = runTest {
        api.onEarlier = { delay(1_000); ok(EarlierEpisodes()) }
        val companion = started()
        companion.open(60.0, false)
        companion.showEarlier()
        runCurrent()
        companion.setBackground(true)
        companion.setBackground(false)
        advanceTimeBy(1_100)
        assertEquals(false, companion.state.value.earlier?.loading)
    }

    @Test
    fun theFirstSectionFollowsHowTheFilmStood() {
        assertEquals(CompanionSection.Previously, initialCompanionSection(119.0, wasPaused = true, hasEarlierRecap = true))
        assertEquals(CompanionSection.JustSaid, initialCompanionSection(119.0, wasPaused = true, hasEarlierRecap = false))
        assertEquals(CompanionSection.SoFar, initialCompanionSection(120.0, wasPaused = true, hasEarlierRecap = true))
        assertEquals(CompanionSection.JustSaid, initialCompanionSection(120.0, wasPaused = false, hasEarlierRecap = true))
    }

    @Test
    fun readingPicturesForMinutesIsNoFailure() = runTest {
        var tries = 0
        // A try in every few is lost on the way, never three in a row.
        api.onLines = {
            when {
                testScheduler.currentTime > 300_000 -> ok(DialogueLines("ready", listOf(DialogueLine("Said.", 760.0))))
                ++tries % 3 == 0 -> refused(503)
                else -> ok(DialogueLines("preparing"))
            }
        }
        api.onRead = { ok(read(soFar = it.at?.let { if (testScheduler.currentTime > 600_000) upTo(750, "Now.") else WRITING })) }
        val companion = started()
        companion.open()
        companion.select(CompanionSection.JustSaid)
        advanceTimeBy(290_000)
        assertEquals(JustSaidStatus.Preparing, companion.state.value.justSaid.status)
        advanceTimeBy(20_000)
        assertEquals("Said.", companion.state.value.justSaid.lines.single().text)
        companion.select(CompanionSection.SoFar)
        advanceTimeBy(280_000)
        assertEquals(RecapStatus.Preparing, companion.state.value.soFar.status)
        advanceTimeBy(20_000)
        assertEquals("Now.", companion.state.value.soFar.bullets.single().text)
    }

    @Test
    fun aServerThatIsBackShowsTheRecapsWithoutAnotherStart() = runTest {
        val down = listOf<() -> Unit>(
            { api.capability = ApiResult.NetworkError(IllegalStateException("lost")) },
            { api.onRead = { refused(503) } },
        )
        for (fail in down) {
            fail()
            val companion = controller()
            companion.onPlayback(playback)
            advanceTimeBy(60_000)
            assertFalse(companion.state.value.offer == CompanionOffer.CatchUp)
            api.capability = ApiResult.Success(WatchCompanionCapability("available", justSaid = true, recaps = true))
            api.onRead = { ok(read()) }
            advanceTimeBy(35_000)
            assertEquals(CompanionOffer.CatchUp, companion.state.value.offer)
            assertTrue(api.asked.isEmpty())
            companion.onPlayback(null)
            advanceTimeBy(61_000)
        }
    }

    @Test
    fun lostAccessThatOnlyALateOfferReadLearnsOfTakesTheLines() = runTest {
        api.onRead = { refused(503) }
        api.onLines = { ok(DialogueLines("ready", listOf(DialogueLine("Said.", 760.0)))) }
        val companion = started()
        advanceTimeBy(10_000)
        assertEquals(CompanionOffer.JustSaid, companion.state.value.offer)
        companion.open()
        runCurrent()
        assertEquals(1, companion.state.value.justSaid.lines.size)
        api.onRead = { refused(404) }
        advanceTimeBy(35_000)
        assertEquals(PlayerCompanionState(), companion.state.value)
    }

    @Test
    fun recapsTurnedOnMeanwhileAreFoundOnceTheServerIsBack() = runTest {
        val on = ApiResult.Success(WatchCompanionCapability("available", justSaid = true, recaps = true))
        api.capability = ApiResult.Success(WatchCompanionCapability("available", justSaid = true))
        val companion = started()
        advanceTimeBy(61_000)
        api.capability = ApiResult.NetworkError(IllegalStateException("lost"))
        companion.onPlayback(playback.copy(contentId = "ep1-5", sessionId = "s2"))
        advanceTimeBy(10_000)
        api.capability = on
        advanceTimeBy(35_000)
        assertEquals(CompanionOffer.CatchUp, companion.state.value.offer)
    }

    @Test
    fun turningItOffEndsWhateverTheViewerHasOpen() = runTest {
        val translated = ready("Eins.").copy(translation = RecapTranslation("ready", "en"))
        val surfaces = mapOf<String, (PlayerCompanionController) -> Unit>(
            "a recap being written" to { it.open(60.0, false) },
            "a request" to { it.open(60.0, false) },
            "the original" to { it.open(60.0, false); runCurrent(); it.showOriginal(true) },
            "earlier episodes" to { it.open(60.0, false); runCurrent(); it.showEarlier() },
            "Just said" to { it.open(766.0, false) },
        )
        for ((name, open) in surfaces) {
            api.capability = ApiResult.Success(WatchCompanionCapability("available", justSaid = true, recaps = true))
            api.onRead = { ok(read(previously = if (name == "a recap being written") WRITING else if (name == "a request") MISSING else translated)) }
            api.onLines = { ok(DialogueLines("preparing")) }
            val companion = started()
            assertEquals(CompanionOffer.CatchUp, companion.state.value.offer, name)
            api.onAsk = { turnedOff() }
            api.onEarlier = { turnedOff() }
            api.onLines = { turnedOff() }
            if (name == "a recap being written") companion.open(60.0, false).also { runCurrent() }
            if (name != "a request") api.onRead = { if (it.original || name != "the original") turnedOff() else ok(read(previously = translated)) }
            if (name == "earlier episodes") api.onRead = { ok(read(previously = translated)) }
            api.capability = ApiResult.Success(WatchCompanionCapability("disabled"))
            open(companion)
            advanceTimeBy(10_000)
            assertEquals(PlayerCompanionState(), companion.state.value, name)
            api.log.clear()
            advanceTimeBy(600_000)
            assertTrue(api.log.isEmpty(), "$name goes on with ${api.log}")
        }
    }

    @Test
    fun thePlayerFindsTheSwitchAsItStandsWhenItStarts() = runTest {
        val on = ApiResult.Success(WatchCompanionCapability("available", justSaid = true, recaps = true))
        val off = ApiResult.Success(WatchCompanionCapability("disabled"))
        val companion = started()
        assertEquals(CompanionOffer.CatchUp, companion.state.value.offer)
        // The answer that it was on is not a minute old.
        api.capability = off
        api.onRead = { turnedOff() }
        companion.onPlayback(playback.copy(sessionId = "s2"))
        runCurrent()
        assertEquals(CompanionOffer.None, companion.state.value.offer)
        api.capability = on
        api.onRead = { ok(read()) }
        companion.onPlayback(playback.copy(sessionId = "s3"))
        runCurrent()
        assertEquals(CompanionOffer.CatchUp, companion.state.value.offer)
    }
}
