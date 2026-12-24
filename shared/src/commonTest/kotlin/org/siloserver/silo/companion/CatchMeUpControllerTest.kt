package org.siloserver.silo.companion

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.companion.CompanionTarget
import org.siloserver.silo.model.companion.EarlierEpisodes
import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapTranslation
import org.siloserver.silo.model.companion.RecappedEpisode
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.CompanionAnswer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CatchMeUpControllerTest {
    private val api = FakeCompanionApi()
    private val target = CatchMeUpTarget("ep1-4", fileId = 9, isMovie = false)
    private val playing = CompanionTarget("ep1-4", "9", 766.0)

    private fun TestScope.controller() =
        CatchMeUpController(WatchCompanionRepository(api, { "en" }, { testScheduler.currentTime }), backgroundScope)

    @Test
    fun thePageReadsAndOnlyOpeningAsks() = runTest {
        api.onRead = { ok(read(previously = MISSING, soFar = MISSING, target = playing)) }
        val page = controller()
        page.preview(target)
        advanceTimeBy(600_000)
        assertTrue(page.state.value.offers(target))
        assertTrue(api.asked.isEmpty())
        assertTrue(api.reads.all { it.titlePage && it.contentId == "ep1-4" && it.at == null })

        page.open(target)
        runCurrent()
        assertEquals(listOf("so_far", "previously"), api.asked.map { it.second.kind })
        assertTrue(api.asked.all { (id, request) ->
            id == "ep1-4" && request.playbackAttemptId == null && request.atSeconds == null && request.fileId == "9"
        })
    }

    @Test
    fun aPageThatReturnsWithoutItsVersionForAMomentStillOffers() = runTest {
        api.onRead = { ok(read(soFar = MISSING, target = playing)) }
        val movie = target.copy(isMovie = true)
        val page = controller()
        page.preview(movie)
        advanceTimeBy(1_000)
        page.setBackground(true)
        page.setBackground(false)
        page.preview(movie.copy(fileId = null))
        page.preview(movie)
        advanceTimeBy(1_000)
        assertTrue(page.state.value.offers(movie))
    }

    @Test
    fun lastSeasonIsAskedForOnlyWhenOpened() = runTest {
        api.onRead = { ok(read(previously = NONE, lastSeason = MISSING, target = playing)) }
        val page = controller()
        page.open(target)
        advanceTimeBy(10_000)
        assertTrue(page.state.value.opensSeason)
        assertTrue(api.asked.isEmpty())
        page.setLastSeasonOpen(true)
        runCurrent()
        assertEquals(listOf("last_season"), api.asked.map { it.second.kind })
    }

    @Test
    fun anotherEpisodesRecapNeverShows() = runTest {
        api.onRead = { ok(read(target = CompanionTarget("ep1-9", "12", 0.0))) }
        val page = controller()
        page.open(target)
        advanceTimeBy(5_000)
        assertTrue(page.state.value.stops.isEmpty())
        assertNull(page.state.value.resumeSeconds)
    }

    @Test
    fun openingAnEpisodeTranslatesItOnce() = runTest {
        var translation = "not_started"
        api.onRead = { ok(read(previously = ready("One."), target = playing)) }
        api.onEarlier = {
            ok(EarlierEpisodes(listOf(RecappedEpisode(episode(1), listOf(RecapBullet("Event.")), translation = RecapTranslation(translation, "de")))))
        }
        api.onAsk = { translation = "preparing"; CompanionAnswer(ApiResult.Success(ready("Event.")), 3) }
        val page = controller()
        page.open(target)
        advanceTimeBy(1_000)
        assertTrue(api.asked.isEmpty(), "a stored recap asks for nothing")
        page.openEpisode("ep1-1")
        runCurrent()
        assertEquals("ep1-1", api.asked.single().second.episodeId)
        assertEquals(RecapTranslationView.Translating, page.state.value.stops.single().translation)
        translation = "ready"
        advanceTimeBy(10_000)
        assertNull(page.state.value.stops.single().translation)
        assertEquals(1, api.asked.size)
    }

    @Test
    fun anEpisodeClosedBeforeItsReadAnswersIsNotTranslated() = runTest {
        api.onRead = { ok(read(previously = ready("One.", "Two."), target = playing)) }
        val items = listOf(
            RecappedEpisode(episode(1), listOf(RecapBullet("Event.")), translation = RecapTranslation("not_started", "de")),
            RecappedEpisode(episode(2), listOf(RecapBullet("Event."))),
        )
        api.onEarlier = { delay(500); ok(EarlierEpisodes(items)) }
        val page = controller()
        page.open(target)
        advanceTimeBy(1_000)
        page.openEpisode("ep1-1")
        runCurrent()
        page.openEpisode("ep1-2")
        advanceTimeBy(60_000)
        assertTrue(api.asked.isEmpty())
    }

    @Test
    fun episodeDetailsBelongToTheRecapOnScreen() = runTest {
        var recap = ready("One.")
        api.onRead = { ok(read(previously = recap, soFar = WRITING, target = playing)) }
        api.onEarlier = { ok(EarlierEpisodes(listOf(RecappedEpisode(recap.bullets.first().episode!!, listOf(RecapBullet("Event.")))))) }
        val page = controller()
        page.open(target)
        advanceTimeBy(1_000)
        assertEquals("Event.", page.state.value.stops.single().sentences.single().text, "without waiting for So far")
        recap = recap.copy(bullets = recap.bullets.map { it.copy(episode = episode(3)) })
        page.setBackground(true)
        page.setBackground(false)
        advanceTimeBy(1_000)
        assertEquals(listOf(3), page.state.value.stops.map { it.episode.number })
    }

    @Test
    fun aNewerSoFarWaitsWhileTheViewerReadsTheOlder() = runTest {
        var soFar = upTo(600, "Old.", state = "preparing")
        api.onRead = { ok(read(soFar = soFar, target = playing)) }
        val page = controller()
        page.open(target)
        runCurrent()
        assertEquals(750, page.state.value.soFarWritingUpTo)
        page.setSoFarBusy(true)
        soFar = upTo(750, "New.")
        advanceTimeBy(3_100)
        assertEquals("Old.", page.state.value.soFar.bullets.single().text)
        page.setSoFarBusy(false)
        assertEquals("New.", page.state.value.soFar.bullets.single().text)
        assertEquals(null, page.state.value.soFarWritingUpTo)
    }

    @Test
    fun aBusyServerIsNotAskedForTheNextRecapEither() = runTest {
        api.onRead = { ok(read(previously = MISSING, soFar = MISSING, target = playing)) }
        api.onAsk = { refused(429, retryAfter = 20) }
        val page = controller()
        page.open(target)
        advanceTimeBy(19_000)
        assertEquals(listOf("so_far"), api.asked.map { it.second.kind })
    }

    @Test
    fun lostAccessTakesTheTextAway() = runTest {
        api.onRead = { ok(read(target = playing)) }
        val page = controller()
        page.open(target)
        runCurrent()
        assertEquals(1, page.state.value.stops.size)
        api.onRead = { refused(404) }
        page.retry()
        runCurrent()
        assertTrue(page.state.value.stops.isEmpty())
        assertFalse(page.state.value.offers(target))
        assertTrue(page.state.value.open)
    }

    @Test
    fun lostAccessTakesTheTextAwayWhicheverCallLearnsOfIt() = runTest {
        val untranslated = ready("One.").copy(translation = RecapTranslation("not_started", "de"))
        api.onRead = { ok(read(previously = untranslated, target = playing)) }
        api.onAsk = { refused(404) }
        val page = controller()
        page.open(target)
        runCurrent()
        assertTrue(page.state.value.stops.isEmpty(), "the translation")
        page.close()

        api.onRead = { ok(read(target = playing)) }
        api.onEarlier = { refused(404) }
        page.open(target)
        runCurrent()
        assertTrue(page.state.value.stops.isEmpty(), "the episodes")
        assertFalse(page.state.value.offers(target))
    }

    @Test
    fun aLibraryTurnedOffMeanwhileLeavesNoText() = runTest {
        api.onRead = { ok(read(soFar = upTo(750, "Now."), target = playing)) }
        api.onEarlier = { ok(EarlierEpisodes(listOf(RecappedEpisode(episode(1), listOf(RecapBullet("Event.")))))) }
        val page = controller()
        page.open(target)
        page.setSoFarBusy(true)
        runCurrent()
        assertEquals(1, page.state.value.stops.size)
        page.setBackground(true)
        api.onRead = { ok(read(previously = OFF, lastSeason = OFF, target = playing)) }
        page.setBackground(false)
        runCurrent()
        assertTrue(page.state.value.stops.isEmpty())
        assertTrue(page.state.value.soFar.bullets.isEmpty())
        assertFalse(page.state.value.offered)
    }

    @Test
    fun textFromPastTheResumePointGoesEvenWhileTheViewerIsOnIt() = runTest {
        api.onRead = { ok(read(soFar = upTo(750, "Later."), target = playing)) }
        val page = controller()
        page.open(target)
        page.setSoFarBusy(true)
        runCurrent()
        assertEquals("Later.", page.state.value.soFar.bullets.single().text)
        page.setBackground(true)
        api.onRead = { ok(read(soFar = WRITING, target = playing.copy(resumeSeconds = 300.0))) }
        page.setBackground(false)
        runCurrent()
        assertTrue(page.state.value.soFar.bullets.isEmpty())
    }

    @Test
    fun theServersWaitOutlivesTheLastTryAndThePanel() = runTest {
        api.onRead = { ok(read(previously = MISSING, soFar = MISSING, target = playing)) }
        val asks = mutableListOf<Long>()
        api.onAsk = { asks += testScheduler.currentTime; refused(429, retryAfter = 20) }
        val page = controller()
        page.open(target)
        advanceTimeBy(70_000)
        page.close()
        page.open(target)
        advanceTimeBy(70_000)
        assertTrue(asks.size > 4)
        assertTrue(asks.zipWithNext().all { (a, b) -> b - a >= 20_000 }, "$asks")
    }

    @Test
    fun anEpisodeTranslationCutShortByTheBackgroundGoesOn() = runTest {
        var translation = "not_started"
        api.onRead = { ok(read(previously = ready("One."), target = playing)) }
        api.onEarlier = {
            ok(EarlierEpisodes(listOf(RecappedEpisode(episode(1), listOf(RecapBullet("Event.")), translation = RecapTranslation(translation, "de")))))
        }
        api.onAsk = { translation = "preparing"; CompanionAnswer(ApiResult.Success(ready("Event.")), 3) }
        val page = controller()
        page.open(target)
        advanceTimeBy(1_000)
        page.openEpisode("ep1-1")
        runCurrent()
        page.setBackground(true)
        translation = "ready"
        page.setBackground(false)
        advanceTimeBy(10_000)
        assertNull(page.state.value.stops.single().translation)
        assertEquals(1, api.asked.size)
    }

    @Test
    fun nothingIsReadBeforeTheVersionPlayStartsIsKnown() = runTest {
        api.onRead = { ok(read(soFar = MISSING, target = playing)) }
        val page = controller()
        page.open(target.copy(fileId = null)) { delay(2_000); 9 }
        advanceTimeBy(1_000)
        assertTrue(page.state.value.open)
        assertTrue(api.reads.isEmpty())
        page.setBackground(true)
        page.setBackground(false)
        advanceTimeBy(2_100)
        assertTrue(api.reads.all { it.fileId == 9 })
        assertEquals("9", api.asked.single().second.fileId)
    }

    @Test
    fun aVersionThatIsNotFoundAsksForNothingUntilTheViewerTriesAgain() = runTest {
        api.onRead = { ok(read(soFar = MISSING, target = playing)) }
        var version: Int? = null
        val page = controller()
        page.open(target.copy(fileId = null)) { version }
        advanceTimeBy(60_000)
        assertTrue(api.log.isEmpty())
        assertEquals(RecapStatus.Failed, page.state.value.previously.status)
        assertTrue(page.state.value.previously.canRetry)
        version = 9
        page.retry()
        runCurrent()
        assertEquals("9", api.asked.single().second.fileId)
    }

    @Test
    fun aLateEpisodesAnswerBringsNothingBack() = runTest {
        var off = false
        api.onRead = { ok(if (off) read(previously = OFF, lastSeason = OFF, target = playing) else read(soFar = WRITING, target = playing)) }
        api.onEarlier = { delay(5_000); ok(EarlierEpisodes(listOf(RecappedEpisode(episode(1), listOf(RecapBullet("Event.")))))) }
        val page = controller()
        page.open(target)
        runCurrent()
        off = true
        advanceTimeBy(10_000)
        assertTrue(page.state.value.stops.isEmpty())
    }

    @Test
    fun theOriginalReadTooDropsTextFromPastTheResumePoint() = runTest {
        api.onRead = { ok(read(soFar = upTo(750, "Later.").copy(translation = RecapTranslation("ready", "en")), target = playing)) }
        val page = controller()
        page.open(target)
        runCurrent()
        api.onRead = { ok(read(target = playing.copy(resumeSeconds = 60.0))) }
        page.showOriginal(true)
        runCurrent()
        assertTrue(page.state.value.soFar.bullets.isEmpty())
        assertFalse(page.state.value.hasSoFar)
    }

    @Test
    fun theOriginalNeedsNoTranslationOfAnEpisode() = runTest {
        api.onRead = { ok(read(previously = ready("One.").copy(translation = RecapTranslation("ready", "en")), target = playing)) }
        api.onEarlier = {
            ok(EarlierEpisodes(listOf(RecappedEpisode(episode(1), listOf(RecapBullet("Event.")), translation = RecapTranslation("not_started", "de")))))
        }
        val page = controller()
        page.open(target)
        runCurrent()
        page.showOriginal(true)
        runCurrent()
        page.openEpisode("ep1-1")
        advanceTimeBy(10_000)
        assertTrue(api.asked.isEmpty())
        page.showOriginal(false)
        runCurrent()
        assertEquals("ep1-1", api.asked.single().second.episodeId)
    }

    @Test
    fun aLastSeasonReadTooDropsTextFromPastTheResumePoint() = runTest {
        api.onRead = { ok(read(previously = NONE, lastSeason = ready("Then."), soFar = upTo(750, "Later."), target = playing)) }
        val page = controller()
        page.open(target)
        runCurrent()
        assertEquals("Later.", page.state.value.soFar.bullets.single().text)
        api.onRead = { ok(read(previously = NONE, lastSeason = ready("Then."), target = playing.copy(resumeSeconds = 60.0))) }
        page.setLastSeasonOpen(true)
        runCurrent()
        assertTrue(page.state.value.soFar.bullets.isEmpty())
        assertEquals("Then.", page.state.value.lastSeason.bullets.single().text)
    }

    @Test
    fun theOriginalIsReadEachTimeAndOpeningAnEpisodeDoesNotStopIt() = runTest {
        val translated = ready("Eins.").copy(translation = RecapTranslation("ready", "en"))
        api.onRead = { if (it.original) { delay(1_000); ok(read(previously = ready("One."), target = playing)) } else ok(read(previously = translated, target = playing)) }
        val page = controller()
        page.open(target)
        runCurrent()
        repeat(2) {
            page.showOriginal(true)
            runCurrent()
            assertEquals("Eins.", page.state.value.previously.bullets.single().text)
            page.openEpisode("ep1-1")
            advanceTimeBy(1_100)
            assertEquals("One.", page.state.value.previously.bullets.single().text)
            page.showOriginal(false)
        }
        assertEquals(2, api.reads.count { it.original })
    }

    @Test
    fun theOriginalOfAMovieComesBackAfterTheBackground() = runTest {
        val translated = upTo(750, "Später.").copy(translation = RecapTranslation("ready", "en"))
        api.onRead = {
            if (it.original) delay(1_000)
            ok(read(previously = NONE, soFar = if (it.original) upTo(750, "Later.") else translated, target = playing))
        }
        val page = controller()
        page.open(target.copy(isMovie = true))
        runCurrent()
        page.showOriginal(true)
        advanceTimeBy(1_100)
        assertEquals("Later.", page.state.value.soFar.bullets.single().text)
        page.setBackground(true)
        page.setBackground(false)
        // The usual read answers first.
        advanceTimeBy(1_100)
        assertEquals("Later.", page.state.value.soFar.bullets.single().text)
        assertEquals(RecapTranslationView.Original, page.state.value.translation)
    }

    @Test
    fun aPointReachedOnAnotherDeviceIsRecappedWhicheverReadLearnsOfIt() = runTest {
        val translated = ready("Eins.").copy(translation = RecapTranslation("ready", "en"))
        val asks = listOf<(CatchMeUpController) -> Unit>({ it.setLastSeasonOpen(true) }, { it.showOriginal(true) })
        for (look in asks) {
            api.asked.clear()
            api.onRead = { ok(read(previously = translated, lastSeason = ready("Then."), target = playing.copy(resumeSeconds = 0.0))) }
            val page = controller()
            page.open(target)
            runCurrent()
            assertTrue(api.asked.isEmpty())
            api.onRead = { ok(read(previously = translated, lastSeason = ready("Then."), soFar = MISSING, target = playing)) }
            look(page)
            runCurrent()
            assertEquals(listOf("so_far"), api.asked.map { it.second.kind })
            page.close()
        }
    }

    @Test
    fun aHiddenPageReadsNothing() = runTest {
        api.onRead = { ok(read(target = playing)) }
        val page = controller()
        page.preview(target)
        page.setBackground(true)
        advanceTimeBy(10_000)
        assertTrue(api.log.isEmpty())
        page.setBackground(false)
        advanceTimeBy(1_000)
        assertTrue(page.state.value.offers(target))
    }

    @Test
    fun nothingIsOfferedWithoutRecaps() = runTest {
        api.onRead = { ok(read(previously = OFF, lastSeason = OFF)) }
        val page = controller()
        assertFalse(page.state.value.offers(target))
        page.preview(target)
        advanceTimeBy(1_000)
        assertFalse(page.state.value.offered)
        assertFalse(page.state.value.offers(target))
    }

    @Test
    fun theTimelineJoinsWhatIsCitedAndWhatWasLeftOut() {
        val bullets = listOf(
            RecapBullet("B.", episode(2)), RecapBullet("C.", episode(2)), RecapBullet("A.", episode(1)),
        )
        val stops = recapTimeline(bullets, listOf(RecappedEpisode(episode(3), synopsis = "Quiet."), RecappedEpisode(episode(2), listOf(RecapBullet("Event.")))))
        assertEquals(listOf(1, 2, 3), stops.map { it.episode.number })
        assertEquals(listOf("A.", "B. C.", ""), stops.map { it.summary })
        assertEquals(listOf("A.", "Event.", "Quiet."), stops.map { it.sentences.first().text })
    }
}
