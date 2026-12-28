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
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.RecapTranslation
import org.siloserver.silo.model.companion.RecappedEpisode
import org.siloserver.silo.model.companion.WatchCompanionCapability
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
        page.retry(RecapKind.Previously, RecapKind.SoFar)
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
        advanceTimeBy(5_000)
        page.close()
        page.open(target)
        advanceTimeBy(1_000)
        assertEquals(1, asks.size)
        assertFalse(page.state.value.soFar.canRetry)
        advanceTimeBy(15_000)
        assertTrue(page.state.value.soFar.canRetry)
        page.retry(RecapKind.Previously, RecapKind.SoFar)
        runCurrent()
        assertEquals(2, asks.size)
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
        page.retry(RecapKind.Previously, RecapKind.SoFar)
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
    fun aPointReachedOnAnotherDeviceWaitsForTryAgainWhicheverReadLearnsOfIt() = runTest {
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
            advanceTimeBy(1_000)
            assertTrue(api.asked.isEmpty())
            assertTrue(page.state.value.hasSoFar && page.state.value.soFar.canRetry)
            page.retry(RecapKind.Previously, RecapKind.SoFar)
            runCurrent()
            assertEquals(listOf("so_far"), api.asked.map { it.second.kind })
            page.close()
        }
    }

    @Test
    fun aPointFoundByShowOriginalIsNotLeftWaitingWhenThatReadIsCutShort() = runTest {
        val translated = ready("Eins.").copy(translation = RecapTranslation("ready", "en"))
        api.onRead = { ok(read(previously = translated, target = playing.copy(resumeSeconds = 0.0))) }
        val page = controller()
        page.open(target)
        runCurrent()
        api.onRead = { ok(read(previously = translated, soFar = MISSING, target = playing)) }
        api.onEarlier = { delay(1_000); ok(EarlierEpisodes()) }
        page.showOriginal(true)
        runCurrent()
        page.showOriginal(true)
        advanceTimeBy(5_000)
        assertTrue(page.state.value.soFar.canRetry)
        assertTrue(api.asked.isEmpty())
    }

    @Test
    fun aRecapThatComesAfterShowOriginalShowsAsWrittenToo() = runTest {
        val previously = ready("Eins.").copy(translation = RecapTranslation("ready", "en"))
        val soFar = upTo(750, "Später.").copy(translation = RecapTranslation("ready", "en"))
        var written = false
        api.onRead = {
            ok(
                read(
                    previously = if (it.original) ready("One.") else previously,
                    soFar = if (!written) WRITING else if (it.original) upTo(750, "Later.") else soFar,
                    target = playing,
                ),
            )
        }
        val page = controller()
        page.open(target)
        runCurrent()
        page.showOriginal(true)
        runCurrent()
        written = true
        advanceTimeBy(10_000)
        assertEquals("One.", page.state.value.previously.bullets.single().text)
        assertEquals("Later.", page.state.value.soFar.bullets.single().text)
        assertEquals(2, api.reads.count { it.original })
        page.showOriginal(false)
        runCurrent()
        assertEquals("Später.", page.state.value.soFar.bullets.single().text)
    }

    @Test
    fun aRecapThatComesWhileTheOriginalIsReadShowsAsWrittenToo() = runTest {
        val translation = RecapTranslation("ready", "en")
        var written = false
        api.onRead = {
            ok(
                read(
                    previously = if (!written) WRITING else if (it.original) ready("One.") else ready("Eins.").copy(translation = translation),
                    soFar = if (it.original) upTo(750, "Later.") else upTo(750, "Später.").copy(translation = translation),
                    target = playing,
                ),
            )
        }
        api.onEarlier = { delay(20_000); ok(EarlierEpisodes()) }
        val page = controller()
        page.open(target)
        runCurrent()
        page.showOriginal(true)
        runCurrent()
        written = true
        advanceTimeBy(60_000)
        assertEquals("One.", page.state.value.previously.bullets.single().text)
        assertEquals("Later.", page.state.value.soFar.bullets.single().text)
        assertEquals(2, api.reads.count { it.original })
    }

    @Test
    fun aLastSeasonClosedDuringShowOriginalOpensAgainAsWritten() = runTest {
        val translation = RecapTranslation("ready", "en")
        api.onRead = {
            val text = if (it.original) ready("Then.") else ready("Damals.").copy(translation = translation)
            ok(
                read(
                    previously = NONE,
                    lastSeason = if (it.openLastSeason) text else text.copy(bullets = emptyList()),
                    soFar = if (it.original) upTo(750, "Later.") else upTo(750, "Später.").copy(translation = translation),
                    target = playing,
                ),
            )
        }
        val page = controller()
        page.open(target)
        runCurrent()
        page.setLastSeasonOpen(true)
        runCurrent()
        assertEquals("Damals.", page.state.value.lastSeason.bullets.single().text)
        page.setLastSeasonOpen(false)
        page.showOriginal(true)
        runCurrent()
        assertEquals("Later.", page.state.value.soFar.bullets.single().text)
        page.setLastSeasonOpen(true)
        runCurrent()
        assertEquals("Then.", page.state.value.lastSeason.bullets.single().text)
        assertEquals(2, api.reads.count { it.original })
    }

    @Test
    fun waitingTextFromPastTheResumePointNeverShows() = runTest {
        var soFar = upTo(600, "Early.", state = "preparing")
        var resume = 766.0
        api.onRead = { ok(read(previously = NONE, lastSeason = ready("Then."), soFar = soFar, target = playing.copy(resumeSeconds = resume))) }
        val page = controller()
        page.open(target)
        runCurrent()
        page.setSoFarBusy(true)
        soFar = upTo(750, "Later.")
        advanceTimeBy(5_000)
        assertEquals("Early.", page.state.value.soFar.bullets.single().text)
        resume = 660.0
        soFar = upTo(600, "Early.")
        page.setLastSeasonOpen(true)
        runCurrent()
        page.setSoFarBusy(false)
        advanceTimeBy(5_000)
        assertEquals("Early.", page.state.value.soFar.bullets.single().text)
    }

    @Test
    fun anOriginalForAnotherPointWaitsForItsRecap() = runTest {
        val translation = RecapTranslation("ready", "en")
        var point = 600
        var resume = 630.0
        api.onRead = {
            val soFar = if (it.original) upTo(point, "To $point.") else upTo(point, "Bis $point.").copy(translation = translation)
            ok(read(previously = NONE, lastSeason = ready("Then."), soFar = soFar, target = playing.copy(resumeSeconds = resume)))
        }
        val page = controller()
        page.open(target)
        runCurrent()
        point = 750
        resume = 766.0
        page.showOriginal(true)
        runCurrent()
        assertEquals("To 750.", page.state.value.soFar.bullets.single().text)
        assertEquals(750, page.state.value.soFar.upToSeconds)
        point = 660
        resume = 670.0
        page.setLastSeasonOpen(true)
        runCurrent()
        assertFalse(page.state.value.soFar.bullets.any { "750" in it.text })
    }

    @Test
    fun playbackElsewhereDoesNotBuyARecapForEveryPoint() = runTest {
        var resume = 600.0
        api.onRead = {
            resume += 30
            ok(read(previously = NONE, soFar = MISSING, target = playing.copy(resumeSeconds = resume)))
        }
        val page = controller()
        page.open(target)
        advanceTimeBy(300_000)
        assertEquals(1, api.asked.size)
        assertEquals(RecapStatus.Failed, page.state.value.soFar.status)
        assertTrue(page.state.value.soFar.canRetry)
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

    @Test
    fun aFileWithoutSubtitlesHasNoSoFar() = runTest {
        val none = RecapSection("empty", reason = "no_subtitles")
        api.onRead = { ok(read(previously = NONE, soFar = none, target = playing)) }
        val movie = target.copy(isMovie = true)
        val page = controller()
        page.preview(movie)
        advanceTimeBy(1_000)
        assertFalse(page.state.value.offers(movie))
        // It can lose them after the page read them.
        api.onRead = { ok(read(previously = NONE, soFar = MISSING, target = playing)) }
        page.setBackground(true)
        page.setBackground(false)
        advanceTimeBy(1_000)
        assertTrue(page.state.value.offers(movie))
        api.onRead = { ok(read(previously = NONE, soFar = none, target = playing)) }
        page.open(movie)
        advanceTimeBy(30_000)
        assertFalse(page.state.value.hasSoFar)
        assertFalse(page.state.value.offers(movie))
        assertEquals("no_subtitles", page.state.value.soFar.emptyReason)
        assertTrue(api.asked.isEmpty())
    }

    @Test
    fun aServerThatIsBackLetsThePageOfferItsRecap() = runTest {
        val movie = target.copy(isMovie = true)
        api.onRead = { refused(503) }
        val page = controller()
        page.preview(movie)
        advanceTimeBy(30_000)
        assertFalse(page.state.value.offers(movie))
        api.onRead = { ok(read(soFar = MISSING, target = playing)) }
        advanceTimeBy(35_000)
        assertTrue(page.state.value.offers(movie))
        assertTrue(api.asked.isEmpty())
    }

    @Test
    fun eachPartOfTheRecapSaysHowItsTranslationStands() = runTest {
        fun RecapSection.translated(state: String) = copy(translation = RecapTranslation(state, "en"))
        api.onRead = {
            ok(read(previously = ready("Eins.").translated("preparing"), soFar = upTo(750, "Now.").translated("ready"), target = playing))
        }
        val page = controller()
        page.open(target)
        runCurrent()
        assertTrue(page.state.value.translation is RecapTranslationView.Translated)
        assertEquals(RecapTranslationView.Translating, page.state.value.otherTranslation)
    }

    @Test
    fun aPageReadOlderThanThePanelsDoesNotBringTheMenuBack() = runTest {
        val movie = target.copy(isMovie = true)
        api.onRead = { ok(read(previously = NONE, soFar = MISSING, target = playing)) }
        val page = controller()
        page.preview(movie)
        advanceTimeBy(1_000)
        page.setBackground(true)
        val before = api.reads.size
        api.onRead = {
            if (api.reads.size == before + 1) {
                delay(5_000)
                ok(read(previously = NONE, soFar = MISSING, target = playing))
            } else {
                ok(read(previously = NONE, soFar = RecapSection("empty", reason = "no_subtitles"), target = playing))
            }
        }
        page.setBackground(false)
        advanceTimeBy(500)
        page.open(movie)
        advanceTimeBy(1_000)
        page.close()
        advanceTimeBy(10_000)
        assertFalse(page.state.value.offers(movie))
    }

    @Test
    fun lastSeasonsTranslationNobodyReadsForAnyMoreSaysSoToo() = runTest {
        var down = false
        api.onRead = {
            if (down) refused(503) else ok(read(previously = NONE, lastSeason = ready("Damals.").copy(translation = RecapTranslation("preparing", "en")), target = playing))
        }
        val page = controller()
        page.open(target)
        runCurrent()
        page.setLastSeasonOpen(true)
        runCurrent()
        down = true
        advanceTimeBy(30_000)
        assertEquals(RecapTranslationView.Failed, page.state.value.lastSeason.translation)
        assertEquals(RecapStatus.Ready, page.state.value.lastSeason.status)
    }

    @Test
    fun aTranslationNobodyReadsForAnyMoreDoesNotSayItIsOnItsWay() = runTest {
        var down = false
        api.onRead = {
            if (down) refused(503) else ok(read(previously = NONE, soFar = upTo(750, "Jetzt.").copy(translation = RecapTranslation("preparing", "en")), target = playing))
        }
        val page = controller()
        page.open(target)
        runCurrent()
        assertEquals(RecapTranslationView.Translating, page.state.value.translation)
        down = true
        advanceTimeBy(30_000)
        assertEquals(RecapTranslationView.Failed, page.state.value.translation)
        assertEquals("Jetzt.", page.state.value.soFar.bullets.single().text)
    }

    @Test
    fun turningItOffEndsWhateverThePanelWaitsFor() = runTest {
        val untranslated = ready("One.").copy(translation = RecapTranslation("ready", "de"))
        val events = EarlierEpisodes(listOf(RecappedEpisode(episode(1), listOf(RecapBullet("Event.")), translation = RecapTranslation("preparing", "de"))))
        val learns = mapOf<String, () -> Unit>(
            "a read" to { api.onRead = { turnedOff() } },
            "a request" to { api.onRead = { ok(read(previously = MISSING, target = playing)) }; api.onAsk = { turnedOff() } },
            "the episodes" to { api.onEarlier = { turnedOff() } },
            "the original" to { api.onRead = { if (it.original) turnedOff() else ok(read(previously = untranslated, target = playing)) } },
        )
        for ((name, turnOff) in learns) {
            api.onRead = { ok(read(previously = if (name == "a read") WRITING else untranslated, target = playing)) }
            api.onEarlier = { ok(events) }
            val page = controller()
            page.preview(target)
            advanceTimeBy(1_000)
            page.open(target)
            runCurrent()
            turnOff()
            when (name) {
                "a request" -> page.open(target)
                "the episodes" -> page.openEpisode("ep1-1")
                "the original" -> page.showOriginal(true)
            }
            advanceTimeBy(4_000)
            assertEquals(RecapStatus.Off, page.state.value.previously.status, name)
            assertTrue(page.state.value.stops.isEmpty(), name)
            assertFalse(page.state.value.offers(target), name)
            api.log.clear()
            advanceTimeBy(600_000)
            assertTrue(api.log.isEmpty(), "$name goes on with ${api.log}")
        }
    }

    @Test
    fun aPageReadFromBeforeTheSwitchBringsNothingBack() = runTest {
        for (late in listOf(ok(read(target = playing)), refused(503))) {
            var reads = 0
            api.onRead = { if (reads++ == 0) { delay(5_000); late } else turnedOff() }
            val page = controller()
            page.preview(target)
            advanceTimeBy(1_000)
            page.open(target)
            advanceTimeBy(60_000)
            assertFalse(page.state.value.offers(target))
            assertEquals(RecapStatus.Off, page.state.value.previously.status)
            assertEquals(2, reads)
        }
    }

    @Test
    fun aPageFindsTheSwitchAsItStandsWhenItOpens() = runTest {
        val repository = WatchCompanionRepository(api, { "en" }, { testScheduler.currentTime })
        fun opened() = CatchMeUpController(repository, backgroundScope).also {
            it.preview(target)
            advanceTimeBy(1_000)
        }.state.value
        val on = api.capability
        api.capability = ApiResult.Success(WatchCompanionCapability("disabled"))
        assertFalse(opened().offered)
        api.capability = on
        api.onRead = { ok(read(target = playing)) }
        assertTrue(opened().offers(target))
        api.capability = ApiResult.Success(WatchCompanionCapability("disabled"))
        api.onRead = { turnedOff() }
        assertFalse(opened().offered)
    }

    @Test
    fun aRecapWhoseTitleIsRemovedIsNotWaitedFor() = runTest {
        api.onRead = { ok(read(previously = WRITING, soFar = WRITING, target = playing)) }
        val page = controller()
        page.open(target)
        advanceTimeBy(10_000)
        assertEquals(RecapStatus.Preparing, page.state.value.previously.status)
        api.onRead = { refused(404) }
        advanceTimeBy(4_000)
        assertEquals(RecapStatus.Failed, page.state.value.previously.status)
        assertFalse(page.state.value.previously.canRetry)
        api.log.clear()
        advanceTimeBy(600_000)
        assertTrue(api.log.isEmpty())
    }
}
