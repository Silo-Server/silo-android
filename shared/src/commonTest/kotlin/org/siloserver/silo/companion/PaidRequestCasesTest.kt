package org.siloserver.silo.companion

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.companion.CompanionTarget
import org.siloserver.silo.model.companion.DialogueLine
import org.siloserver.silo.model.companion.DialogueLines
import org.siloserver.silo.model.companion.EarlierEpisodes
import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.RecapTranslation
import org.siloserver.silo.model.companion.RecappedEpisode
import org.siloserver.silo.model.companion.WatchCompanionRead
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.CompanionAnswer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The sequences in which an app could spend the server owner's money, or keep
 * text it may not show, without the viewer choosing it. The numbers are those
 * of the list the Silo clients share.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PaidRequestCasesTest {
    private val api = FakeCompanionApi()
    private val target = CatchMeUpTarget("ep1-4", fileId = 9, isMovie = false)
    private val lost = CompanionAnswer<Nothing>(ApiResult.NetworkError(IllegalStateException("lost")))

    private fun TestScope.repository() = WatchCompanionRepository(api, { "en" }, { testScheduler.currentTime })
    private fun TestScope.page() = CatchMeUpController(repository(), backgroundScope)

    private var reportDelayMs = 0L

    private val player = object : CompanionPlayer {
        override var positionSeconds = 766.0
        override var isPaused = true
        override val subtitleLanguage = "en"
        override suspend fun attemptId(sessionId: String) = "attempt"
        override suspend fun reportProgress(sessionId: String, positionSeconds: Double): Boolean {
            delay(reportDelayMs)
            return true
        }
    }

    private fun TestScope.reader() = PlayerCompanionController(repository(), player, backgroundScope).also {
        it.onPlayback(CompanionPlayback("ep1-4", 9, "s1", isEpisode = true, isPart = false, hasTextSubtitles = true))
        runCurrent()
    }

    private fun resumed(
        soFar: RecapSection?,
        previously: RecapSection = NONE,
        lastSeason: RecapSection = NONE,
        at: Double = 766.0,
        file: String = "9",
    ) = read(previously, lastSeason, soFar, CompanionTarget("ep1-4", file, at))

    private fun untranslated(seconds: Int = 750) =
        upTo(seconds, "Bis $seconds.").copy(translation = RecapTranslation("not_started", "en"))

    /** Answers [answers] in turn, then the last one again and again. */
    private fun answer(vararg answers: CompanionAnswer<WatchCompanionRead>) {
        var next = 0
        api.onRead = { answers[minOf(next++, answers.lastIndex)] }
    }

    private val asked: List<String> get() = api.asked.map { it.second.kind }

    private fun episodes(vararg states: String) = EarlierEpisodes(
        states.mapIndexed { i, state ->
            RecappedEpisode(episode(i + 1), listOf(RecapBullet("Event.")), translation = RecapTranslation(state, "en"))
        },
    )

    @Test
    fun case1_whatOnlyALaterReadBringsUpIsNotAskedFor() = runTest {
        for (later in listOf(MISSING, untranslated())) {
            answer(ok(resumed(null, previously = WRITING)), ok(resumed(later, previously = WRITING)))
            val page = page()
            page.open(target)
            advanceTimeBy(30_000)
            assertTrue(asked.isEmpty())
            page.close()
        }
        // But the translation of a recap the viewer waits for comes with it.
        answer(ok(resumed(WRITING)), ok(resumed(untranslated())))
        page().open(target)
        advanceTimeBy(3_100)
        assertEquals(listOf("so_far"), asked)
    }

    @Test
    fun case2_aFailedRefusedOrLostRecapWaitsForTheViewer() = runTest {
        val reads = mapOf(
            "failed" to listOf(RecapSection("failed"), MISSING),
            "refused" to listOf(MISSING, MISSING),
            "another client's writer" to listOf(WRITING, MISSING),
        )
        for ((how, sections) in reads) {
            for (then in listOf(MISSING, untranslated())) {
                api.asked.clear()
                api.onAsk = { refused(500) }
                // Previously keeps the page reading.
                answer(*(sections + then).map { ok(resumed(it, previously = WRITING)) }.toTypedArray())
                val page = page()
                page.open(target)
                advanceTimeBy(30_000)
                page.setBackground(true)
                page.setBackground(false)
                advanceTimeBy(30_000)
                val first = if (how == "refused") 1 else 0
                assertEquals(first, asked.size, how)
                page.retry(RecapKind.Previously, RecapKind.SoFar)
                advanceTimeBy(1_000)
                assertEquals(first + 1, asked.size, "$how, then Try again")
                page.close()
            }
        }
    }

    @Test
    fun case2_aRefusedTranslationWaitsForTheViewer() = runTest {
        api.onAsk = { refused(503) }
        answer(ok(resumed(untranslated())))
        val page = page()
        page.open(target)
        advanceTimeBy(30_000)
        page.setBackground(true)
        page.setBackground(false)
        advanceTimeBy(30_000)
        assertEquals(1, asked.size)
    }

    @Test
    fun case2_theReaderAsksOnceTooAcrossTheBackground() = runTest {
        api.onRead = { ok(read(soFar = MISSING)) }
        for (refusal in listOf(true, false)) {
            api.asked.clear()
            api.onAsk = { if (refusal) refused(500) else ok(WRITING) }
            val reader = reader()
            reader.open()
            advanceTimeBy(30_000)
            reader.setBackground(true)
            reader.setBackground(false)
            advanceTimeBy(30_000)
            assertEquals(1, asked.size)
            assertTrue(reader.state.value.soFar.canRetry)
            reader.retry(RecapKind.SoFar)
            runCurrent()
            assertEquals(2, asked.size)
            reader.close()
        }
    }

    @Test
    fun case3_afterAFailureOpeningLastSeasonAsksForLastSeasonAlone() = runTest {
        for (reading in listOf(true, false)) {
            api.asked.clear()
            api.onAsk = { if (it.kind == "so_far") lost else ok(WRITING) }
            api.onRead = { if (reading) lost else ok(resumed(MISSING, lastSeason = MISSING)) }
            val page = page()
            page.open(target)
            advanceTimeBy(30_000)
            api.asked.clear()
            api.onRead = { ok(resumed(MISSING, lastSeason = MISSING)) }
            page.setLastSeasonOpen(true)
            advanceTimeBy(2_000)
            assertEquals(listOf("last_season"), asked)
            page.close()
        }
    }

    @Test
    fun case4_whatOnlyTheOriginalsReadTurnsUpIsNotAskedFor() = runTest {
        val shown = upTo(750, "Bis 750.").copy(translation = RecapTranslation("ready", "en"))
        var moved = false
        api.onRead = {
            if (it.original) moved = true
            ok(if (moved) resumed(MISSING, at = 1_000.0) else resumed(shown))
        }
        val page = page()
        page.open(target)
        runCurrent()
        page.showOriginal(true)
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
        assertTrue(page.state.value.soFar.canRetry)
    }

    @Test
    fun case5_aPointOrFileThatChangesAndComesBackIsNotAskedFor() = runTest {
        val first = ok(resumed(WRITING, previously = WRITING))
        val back = ok(resumed(untranslated(), previously = WRITING))
        val away = listOf(
            resumed(null, previously = WRITING, at = 0.0),
            resumed(WRITING, previously = WRITING, at = 300.0),
            resumed(WRITING, previously = WRITING, file = "8"),
        )
        for (other in away) {
            answer(first, ok(other), back)
            val page = page()
            page.open(target)
            advanceTimeBy(30_000)
            assertTrue(asked.isEmpty())
            page.close()
        }
    }

    @Test
    fun case6_anEpisodeOpenedWhileAnothersReadWasOutIsAskedForAlone() = runTest {
        answer(ok(resumed(null, previously = ready("One.", "Two."))))
        api.onEarlier = { delay(500); ok(episodes("not_started", "not_started")) }
        val page = page()
        page.open(target)
        advanceTimeBy(1_000)
        page.openEpisode("ep1-1")
        runCurrent()
        page.openEpisode("ep1-2")
        advanceTimeBy(1_000)
        assertEquals(listOf("ep1-2"), api.asked.map { it.second.episodeId })
        page.closeEpisode()
        page.setBackground(true)
        page.setBackground(false)
        advanceTimeBy(5_000)
        assertEquals(1, asked.size)
    }

    @Test
    fun case6_anEpisodesLostWriterWaitsUntilItIsOpenedAgain() = runTest {
        answer(ok(resumed(null, previously = ready("One."))))
        var state = "preparing"
        api.onEarlier = { ok(episodes(state)) }
        val page = page()
        page.open(target)
        runCurrent()
        page.openEpisode("ep1-1")
        runCurrent()
        state = "not_started"
        advanceTimeBy(10_000)
        page.setBackground(true)
        page.setBackground(false)
        advanceTimeBy(10_000)
        assertTrue(asked.isEmpty())
        page.openEpisode("ep1-1")
        runCurrent()
        assertEquals(1, asked.size)
    }

    @Test
    fun case7_aRecapThatWasStoredAMomentAgoIsNotAskedFor() = runTest {
        val stored = upTo(750, "Bis 750.").copy(translation = RecapTranslation("ready", "en"))
        var gone = false
        api.onRead = { ok(resumed(if (gone) MISSING else stored, previously = if (gone) MISSING else ready("One."))) }
        val page = page()
        page.open(target)
        runCurrent()
        gone = true
        page.showOriginal(true)
        page.setBackground(true)
        page.setBackground(false)
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case8_tryAgainAsksOnANewReadOnly() = runTest {
        var stored = false
        api.onRead = {
            val section = if (stored) upTo(750, "Now.") else MISSING
            delay(1_000)
            ok(resumed(section, previously = RecapSection("failed")))
        }
        val page = page()
        page.open(target)
        advanceTimeBy(500)
        stored = true
        page.retry(RecapKind.Previously, RecapKind.SoFar)
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
        assertEquals("Now.", page.state.value.soFar.bullets.single().text)
    }

    @Test
    fun case9_withoutTheVersionPlayStartsNothingIsAskedFor() = runTest {
        api.onRead = { ok(resumed(MISSING)) }
        var version: Int? = null
        val page = page()
        page.open(target.copy(fileId = null)) { version }
        advanceTimeBy(1_000)
        version = 9
        page.setBackground(true)
        page.setBackground(false)
        advanceTimeBy(1_000)
        page.open(target.copy(fileId = null, isMovie = true))
        advanceTimeBy(1_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case10_aMoveBackAsksOnlyForWhatNoReadHadAnswered() = runTest {
        for (wasRead in listOf(true, false)) {
            api.asked.clear()
            player.positionSeconds = 766.0
            api.onRead = {
                if (it.at != null && !wasRead) delay(1_000)
                ok(read(soFar = it.at?.let { at -> if (at > 700) upTo(750, "Later.") else MISSING }))
            }
            val reader = reader()
            reader.open()
            runCurrent()
            player.positionSeconds = 400.0
            reader.onPosition(400.0)
            advanceTimeBy(5_000)
            assertEquals(if (wasRead) emptyList() else listOf("so_far"), asked)
            assertTrue(reader.state.value.soFar.bullets.isEmpty())
            reader.close()
        }
    }

    @Test
    fun case11_nothingIsAskedForOnceTheSurfaceIsClosed() = runTest {
        api.onRead = { delay(1_000); ok(resumed(MISSING, previously = MISSING)) }
        val page = page()
        page.open(target)
        advanceTimeBy(500)
        page.close()
        val reader = reader()
        advanceTimeBy(1_500)
        reader.open()
        advanceTimeBy(500)
        reader.close()
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case11_anotherProfileInheritsNeitherPermissionNorText() = runTest {
        api.onRead = { ok(resumed(upTo(750, "Now."), previously = WRITING)) }
        val page = page()
        page.open(target)
        runCurrent()
        assertEquals(1, page.state.value.soFar.bullets.size)
        page.setBackground(true)
        api.profile = "another"
        api.onRead = { ok(resumed(MISSING, previously = MISSING)) }
        page.setBackground(false)
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
        assertTrue(page.state.value.soFar.bullets.isEmpty())
    }

    @Test
    fun case12_justSaidAndALibraryThatIsOffAskForNothing() = runTest {
        api.onRead = { ok(read(soFar = MISSING, previously = MISSING)) }
        api.onLines = { ok(DialogueLines("ready")) }
        val reader = reader()
        reader.open(766.0, wasPaused = false)
        reader.retry(RecapKind.SoFar)
        advanceTimeBy(30_000)
        assertEquals(CompanionSection.JustSaid, reader.state.value.section)
        api.onRead = { ok(resumed(null, previously = OFF, lastSeason = OFF)) }
        page().open(target)
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case13_aReadForThePageTakesTextFromPastTheResumePointToo() = runTest {
        api.onRead = { ok(resumed(upTo(750, "Later."))) }
        val page = page()
        page.open(target)
        runCurrent()
        assertEquals("Later.", page.state.value.soFar.bullets.single().text)
        api.onRead = { ok(resumed(MISSING, at = 300.0)) }
        page.preview(target)
        advanceTimeBy(1_000)
        assertTrue(page.state.value.soFar.bullets.isEmpty())
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case14_textOfAnotherVersionGoes() = runTest {
        api.onRead = { ok(resumed(upTo(750, "Theatrical."), previously = ready("One."), lastSeason = ready("Then."))) }
        api.onEarlier = { ok(episodes("ready")) }
        val page = page()
        page.open(target)
        runCurrent()
        assertEquals(1, page.state.value.stops.size)
        api.onRead = { ok(resumed(WRITING, previously = WRITING, lastSeason = ready("Then."), file = "8")) }
        page.setLastSeasonOpen(true)
        advanceTimeBy(1_000)
        assertTrue(page.state.value.soFar.bullets.isEmpty())
        assertTrue(page.state.value.stops.isEmpty())
    }

    @Test
    fun case15_theOriginalGoesWithItsPoint() = runTest {
        var at = 766.0
        api.onRead = {
            val point = at.toInt() / 30 * 30
            ok(resumed(if (it.original) upTo(point, "To $point.") else upTo(point, "Bis $point.").copy(translation = RecapTranslation("ready", "en")), at = at))
        }
        val page = page()
        page.open(target)
        runCurrent()
        page.showOriginal(true)
        runCurrent()
        assertEquals("To 750.", page.state.value.soFar.bullets.single().text)
        at = 300.0
        page.setBackground(true)
        page.setBackground(false)
        runCurrent()
        assertEquals("To 300.", page.state.value.soFar.bullets.single().text)
    }

    @Test
    fun case16_aMovieHasNoEpisodesToTripOver() = runTest {
        api.onRead = { ok(resumed(if (it.original) upTo(750, "Later.") else untranslated())) }
        val page = page()
        page.open(target.copy(isMovie = true))
        runCurrent()
        page.showOriginal(true)
        page.openEpisode("none")
        page.setLastSeasonOpen(true)
        advanceTimeBy(5_000)
        page.retry(RecapKind.Previously, RecapKind.SoFar)
        advanceTimeBy(5_000)
        assertTrue(page.state.value.stops.isEmpty())
        assertEquals(1, page.state.value.soFar.bullets.size)
    }

    @Test
    fun case17_lastSeasonOpenedWhileAnotherReadFailsIsStillAskedFor() = runTest {
        var down = false
        api.onRead = { if (down) lost else ok(resumed(WRITING, lastSeason = MISSING)) }
        val page = page()
        page.open(target)
        runCurrent()
        down = true
        advanceTimeBy(3_500)
        page.setLastSeasonOpen(true)
        advanceTimeBy(3_000)
        down = false
        advanceTimeBy(5_000)
        assertEquals(listOf("last_season"), asked)
    }

    @Test
    fun case17_theBackgroundDoesNotLoseARequestThatWasNotSentYet() = runTest {
        api.onRead = { delay(1_000); ok(resumed(MISSING)) }
        val page = page()
        page.open(target)
        advanceTimeBy(500)
        page.setBackground(true)
        page.setBackground(false)
        advanceTimeBy(1_500)
        assertEquals(listOf("so_far"), asked)
        assertFalse(page.state.value.soFar.canRetry)
        assertNull(page.state.value.translation)
    }

    @Test
    fun case1_theFirstReadDecidesForEveryRecapEvenIfTheFirstRequestIsCutShort() = runTest {
        var gone = false
        api.onRead = { ok(resumed(MISSING, previously = if (gone) MISSING else ready("One."))) }
        api.onAsk = { delay(5_000); ok(WRITING) }
        val page = page()
        page.open(target)
        runCurrent()
        page.setBackground(true)
        gone = true
        page.setBackground(false)
        advanceTimeBy(30_000)
        assertEquals(listOf("so_far"), asked)
    }

    @Test
    fun case2_aRequestAnsweredWithAFailureEndsItsPermission() = runTest {
        var written = false
        api.onRead = { ok(resumed(if (written) untranslated() else MISSING, previously = WRITING)) }
        api.onAsk = { ok(RecapSection("failed", retryAfterSeconds = 60)) }
        val page = page()
        page.open(target)
        runCurrent()
        assertEquals(RecapStatus.Failed, page.state.value.soFar.status)
        advanceTimeBy(30_000)
        assertFalse(page.state.value.soFar.canRetry)
        written = true
        advanceTimeBy(30_000)
        assertEquals(1, asked.size)
        assertEquals("Bis 750.", page.state.value.soFar.bullets.single().text)
    }

    @Test
    fun case5_theReaderAsksForThePointItReadAndNoOther() = runTest {
        player.positionSeconds = 779.0
        api.onRead = {
            if (it.at != null) player.positionSeconds = 781.0
            ok(read(soFar = it.at?.let { MISSING }))
        }
        val reader = reader()
        reader.open()
        runCurrent()
        assertEquals(779.0, api.asked.single().second.atSeconds)
        // Picture in Picture for a while: the recap that was chosen is still the one that is waited for.
        reader.setBackground(true)
        player.positionSeconds = 900.0
        reader.onPosition(900.0)
        api.onRead = { ok(read(soFar = it.at?.let { at -> untranslated(at.toInt() / 30 * 30) })) }
        reader.setBackground(false)
        advanceTimeBy(1_000)
        assertEquals(779.0, api.reads.last().at)
        assertTrue(api.asked.all { it.second.atSeconds == 779.0 })
    }

    @Test
    fun case11_aProfileSwitchWhileTheVersionIsLookedForEndsThePanel() = runTest {
        api.onRead = { ok(resumed(MISSING)) }
        val page = page()
        page.open(target.copy(fileId = null)) { delay(2_000); 9 }
        advanceTimeBy(500)
        page.setBackground(true)
        api.profile = "another"
        page.setBackground(false)
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case12_aLibraryThatIsOffEndsEveryRequest() = runTest {
        api.onRead = { ok(resumed(MISSING, previously = MISSING)) }
        api.onAsk = { refused(409) }
        val page = page()
        page.open(target)
        advanceTimeBy(30_000)
        assertEquals(listOf("so_far"), asked)
        assertEquals(RecapStatus.Off, page.state.value.previously.status)
    }

    @Test
    fun case13_aPreviewThatNamedNoVersionCountsForTheVersionItWasAbout() = runTest {
        api.onRead = { ok(resumed(upTo(750, "Later."))) }
        val page = page()
        page.open(target)
        runCurrent()
        api.onRead = { ok(resumed(MISSING, at = 300.0)) }
        page.preview(target.copy(fileId = null))
        advanceTimeBy(1_000)
        assertTrue(page.state.value.soFar.bullets.isEmpty())
    }

    @Test
    fun case13_aMoveBackByHalfASecondBeforeThePointCounts() = runTest {
        player.positionSeconds = 750.0
        api.onRead = { ok(read(soFar = it.at?.let { at -> upTo(at.toInt() / 30 * 30, "To $at.") })) }
        val reader = reader()
        reader.open()
        runCurrent()
        assertEquals(750, reader.state.value.soFar.upToSeconds)
        player.positionSeconds = 749.5
        reader.onPosition(749.5)
        assertTrue(reader.state.value.soFar.bullets.isEmpty())
        advanceTimeBy(1_100)
        assertEquals(720, reader.state.value.soFar.upToSeconds)
    }

    @Test
    fun case17_theBackgroundDuringTheProgressReportLosesNothing() = runTest {
        api.onRead = { ok(read(soFar = it.at?.let { MISSING })) }
        reportDelayMs = 1_000
        val reader = reader()
        reader.open()
        advanceTimeBy(500)
        reader.setBackground(true)
        reader.setBackground(false)
        advanceTimeBy(2_000)
        assertEquals(listOf("so_far"), asked)
    }

    @Test
    fun case17_anEpisodeWhoseEventsFailedToLoadIsReadOnceItIsOpened() = runTest {
        answer(ok(resumed(null, previously = ready("One."))))
        api.onEarlier = { lost }
        val page = page()
        page.open(target)
        advanceTimeBy(1_000)
        api.onEarlier = { ok(episodes("not_started")) }
        page.openEpisode("ep1-1")
        advanceTimeBy(1_000)
        assertEquals("Event.", page.state.value.stops.single().sentences.single().text)
        assertEquals(listOf("ep1-1"), api.asked.map { it.second.episodeId })
    }

    @Test
    fun case17_aFailedRecapWhosePointMovesOffersTryAgain() = runTest {
        var at = 766.0
        api.onRead = {
            val section = if (at > 700) upTo(600, "Old.", state = "failed") else MISSING
            ok(resumed(section, previously = WRITING, at = at))
        }
        val page = page()
        page.open(target)
        runCurrent()
        assertEquals(RecapStatus.Failed, page.state.value.soFar.status)
        at = 300.0
        advanceTimeBy(5_000)
        assertEquals(RecapStatus.Failed, page.state.value.soFar.status)
        assertTrue(page.state.value.soFar.canRetry)
        assertTrue(page.state.value.soFar.bullets.isEmpty() && asked.isEmpty())
    }

    @Test
    fun case1_soFarOpenedTooEarlyIsNotAskedForLater() = runTest {
        player.positionSeconds = 100.0
        api.onRead = { ok(read(soFar = it.at?.let { MISSING })) }
        val reader = reader()
        reader.open(100.0, wasPaused = true)
        reader.select(CompanionSection.SoFar)
        assertTrue(reader.state.value.soFarTooEarly)
        reader.setBackground(true)
        player.positionSeconds = 180.0
        reader.setBackground(false)
        advanceTimeBy(5_000)
        assertTrue(asked.isEmpty())
        assertTrue(reader.state.value.soFar.canRetry)
    }

    @Test
    fun case2_theFirstReadAfterOpeningAnEpisodeDecides() = runTest {
        answer(ok(resumed(null, previously = ready("One."))))
        api.onEarlier = { refused(400) }
        val page = page()
        page.open(target)
        runCurrent()
        var state = "preparing"
        api.onEarlier = { ok(episodes(state)).also { state = "not_started" } }
        page.openEpisode("ep1-1")
        advanceTimeBy(10_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case5_aRecapIsNotAskedForFarFromItsPoint() = runTest {
        api.onRead = { ok(read(soFar = it.at?.let { WRITING })) }
        val reader = reader()
        reader.open()
        runCurrent()
        reader.setBackground(true)
        player.positionSeconds = 900.0
        api.onRead = { ok(read(soFar = it.at?.let { untranslated() })) }
        reader.setBackground(false)
        advanceTimeBy(5_000)
        assertTrue(asked.isEmpty())
        assertEquals("Bis 750.", reader.state.value.soFar.bullets.single().text)
    }

    @Test
    fun case12_aTranslationRefusedBecauseTheLibraryIsOffTakesTheTextToo() = runTest {
        val translated = ready("One.").copy(translation = RecapTranslation("not_started", "en"))
        var off = false
        api.onRead = { ok(if (off) read(previously = OFF, lastSeason = OFF) else resumed(null, previously = translated)) }
        api.onAsk = { off = true; CompanionAnswer(ApiResult.Error(409, "capability_disabled", "")) }
        val page = page()
        page.open(target)
        advanceTimeBy(5_000)
        assertEquals(1, asked.size)
        assertTrue(page.state.value.stops.isEmpty())
        assertFalse(page.state.value.offered)

        off = false
        val reader = reader()
        reader.open(10.0, wasPaused = false)
        advanceTimeBy(5_000)
        assertEquals(2, asked.size)
        assertFalse(reader.state.value.open)
        assertEquals(CompanionOffer.JustSaid, reader.state.value.offer)
    }

    @Test
    fun case13_anAnswerOlderThanThePagesReadDoesNotShow() = runTest {
        var at = 766.0
        api.onRead = {
            val point = at.toInt() / 30 * 30
            val answer = ok(resumed(upTo(point, "To $point."), at = at))
            if (at > 700) delay(5_000)
            answer
        }
        val page = page()
        page.open(target)
        runCurrent()
        at = 300.0
        page.preview(target)
        advanceTimeBy(10_000)
        assertEquals("To 300.", page.state.value.soFar.bullets.single().text)
    }

    @Test
    fun case15_anOriginalFollowsAPointThatMovesOn() = runTest {
        var at = 766.0
        api.onRead = {
            val point = at.toInt() / 30 * 30
            ok(resumed(if (it.original) upTo(point, "To $point.") else upTo(point, "Bis $point.").copy(translation = RecapTranslation("ready", "en")), at = at))
        }
        val page = page()
        page.open(target)
        runCurrent()
        page.showOriginal(true)
        runCurrent()
        at = 905.0
        page.preview(target)
        advanceTimeBy(1_000)
        assertEquals("To 900.", page.state.value.soFar.bullets.single().text)
    }

    @Test
    fun case17_anEpisodeOpenedWhileItsEventsFailToLoadIsStillTranslated() = runTest {
        answer(ok(resumed(null, previously = ready("One."))))
        var down = true
        api.onEarlier = { delay(500); if (down) lost else ok(episodes("not_started")) }
        val page = page()
        page.open(target)
        advanceTimeBy(100)
        page.openEpisode("ep1-1")
        advanceTimeBy(500)
        down = false
        advanceTimeBy(5_000)
        assertEquals(listOf("ep1-1"), api.asked.map { it.second.episodeId })
    }

    @Test
    fun case17_justSaidIsReadAgainAfterASmallMoveBack() = runTest {
        player.positionSeconds = 100.0
        api.onLines = { at -> delay(500); ok(DialogueLines("ready", listOf(DialogueLine("At $at.", at - 2, at - 0.2)))) }
        val reader = reader()
        reader.open(100.0, wasPaused = false)
        reader.select(CompanionSection.JustSaid)
        advanceTimeBy(100)
        player.positionSeconds = 99.5
        reader.onPosition(99.5)
        advanceTimeBy(5_000)
        assertEquals("At 99.5.", reader.state.value.justSaid.lines.single().text)
    }

    @Test
    fun case2_lastSeasonsLostWriterIsNotReplacedWhileSoFarIsWritten() = runTest {
        var lastSeason = WRITING
        api.onRead = { ok(resumed(WRITING, lastSeason = lastSeason)) }
        val page = page()
        page.open(target)
        runCurrent()
        page.setLastSeasonOpen(true)
        advanceTimeBy(3_100)
        lastSeason = MISSING
        advanceTimeBy(60_000)
        assertTrue(asked.isEmpty())
        assertTrue(page.state.value.lastSeason.canRetry)
    }

    @Test
    fun case3_anEpisodeWhoseEventsCouldNotBeReadIsNotAskedForLater() = runTest {
        api.onRead = { ok(resumed(WRITING, previously = ready("One."))) }
        var tries = 0
        api.onEarlier = { if (++tries <= 3) lost else ok(episodes("not_started")) }
        val page = page()
        page.open(target)
        runCurrent()
        page.openEpisode("ep1-1")
        advanceTimeBy(60_000)
        assertTrue(tries > 3)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case12_aServerWithoutAWriterKeepsWhatIsStored() = runTest {
        val translated = ready("One.").copy(translation = RecapTranslation("not_started", "en"))
        api.onRead = { ok(resumed(MISSING, previously = translated)) }
        api.onAsk = { CompanionAnswer(ApiResult.Error(409, "capability_not_configured", "")) }
        val page = page()
        page.open(target)
        advanceTimeBy(30_000)
        assertEquals(1, asked.size)
        assertEquals(1, page.state.value.stops.size)
        assertEquals(RecapStatus.Off, page.state.value.soFar.status)
    }

    @Test
    fun case15_showOriginalKeepsWhenItIsWhatLearnsOfAMoveBack() = runTest {
        var at = 766.0
        api.onRead = {
            val point = at.toInt() / 30 * 30
            ok(resumed(if (it.original) upTo(point, "To $point.") else upTo(point, "Bis $point.").copy(translation = RecapTranslation("ready", "en")), at = at))
        }
        val page = page()
        page.open(target)
        runCurrent()
        at = 300.0
        page.showOriginal(true)
        advanceTimeBy(1_000)
        assertEquals("To 300.", page.state.value.soFar.bullets.single().text)
    }

    @Test
    fun case15_theReadersOriginalDoesNotHoldBackANewerRecap() = runTest {
        api.onRead = {
            val point = (it.at ?: 0.0).toInt() / 30 * 30
            if (point > 800) delay(2_000)
            val soFar = if (it.original) upTo(point, "To $point.") else upTo(point, "Bis $point.").copy(translation = RecapTranslation("ready", "en"))
            ok(read(soFar = soFar.takeIf { point > 0 }))
        }
        val reader = reader()
        reader.open()
        runCurrent()
        player.positionSeconds = 905.0
        reader.onPosition(905.0)
        reader.select(CompanionSection.SoFar)
        reader.showOriginal(true)
        advanceTimeBy(1_000)
        assertEquals("To 750.", reader.state.value.soFar.bullets.single().text)
        advanceTimeBy(5_000)
        assertEquals("Bis 900.", reader.state.value.soFar.bullets.single().text)
        reader.showOriginal(true)
        advanceTimeBy(5_000)
        assertEquals("To 900.", reader.state.value.soFar.bullets.single().text)
    }

    @Test
    fun case3_tryAgainIsForTheRecapItStandsUnder() = runTest {
        api.onRead = { lost }
        val page = page()
        page.open(target)
        page.setLastSeasonOpen(true)
        advanceTimeBy(30_000)
        api.onRead = { ok(resumed(MISSING, previously = MISSING, lastSeason = MISSING)) }
        page.retry(RecapKind.LastSeason)
        advanceTimeBy(2_000)
        assertEquals(listOf("last_season"), asked)

        api.asked.clear()
        api.onRead = { ok(read(previously = MISSING, lastSeason = MISSING)) }
        api.onAsk = { refused(500) }
        val reader = reader()
        reader.open(10.0, wasPaused = false)
        runCurrent()
        reader.setLastSeasonOpen(true)
        runCurrent()
        assertEquals(listOf("previously", "last_season"), asked)
        reader.retry(RecapKind.Previously)
        runCurrent()
        assertEquals(listOf("previously", "last_season", "previously"), asked)
    }

    @Test
    fun case11_lostAccessThatOnlyThePagesReadLearnsOfTakesTheText() = runTest {
        api.onRead = { ok(resumed(upTo(750, "Now."))) }
        val page = page()
        page.open(target)
        runCurrent()
        api.onRead = { refused(404) }
        page.preview(target)
        advanceTimeBy(1_000)
        assertTrue(page.state.value.soFar.bullets.isEmpty())
    }

    @Test
    fun case12_theReaderKeepsWhatIsStoredWithoutAWriter() = runTest {
        api.onRead = { ok(read(previously = ready("One.").copy(translation = RecapTranslation("not_started", "en")))) }
        api.onAsk = { CompanionAnswer(ApiResult.Error(409, "capability_not_configured", "")) }
        val reader = reader()
        reader.open(10.0, wasPaused = false)
        advanceTimeBy(5_000)
        assertEquals(1, asked.size)
        assertEquals("One.", reader.state.value.previously.bullets.single().text)
    }

    @Test
    fun case17_expandingLastSeasonDoesNotStopPreviously() = runTest {
        api.onRead = { if (it.openLastSeason || it.at != null) Unit else delay(1_000); ok(read(previously = NONE, lastSeason = ready("Then."))) }
        val reader = reader()
        advanceTimeBy(1_100)
        reader.open(10.0, wasPaused = false)
        reader.select(CompanionSection.Previously)
        advanceTimeBy(100)
        reader.setLastSeasonOpen(true)
        advanceTimeBy(5_000)
        assertEquals(RecapStatus.Empty, reader.state.value.previously.status)
        assertEquals("Then.", reader.state.value.lastSeason.bullets.single().text)
    }

    @Test
    fun case17_aClosedLastSeasonIsNotLeftPreparingWithoutAWriter() = runTest {
        api.onRead = { if (it.openLastSeason) delay(60_000); ok(resumed(MISSING, lastSeason = ready("Then.").copy(bullets = emptyList()))) }
        api.onAsk = { delay(1_000); CompanionAnswer(ApiResult.Error(409, "capability_not_configured", "")) }
        val page = page()
        page.open(target)
        runCurrent()
        page.setLastSeasonOpen(true)
        advanceTimeBy(5_000)
        assertEquals(RecapStatus.Off, page.state.value.lastSeason.status)
    }

    @Test
    fun case12_olderTextStaysWithoutAWriterButPromisesNothing() = runTest {
        api.onRead = { ok(resumed(upTo(600, "Old.", state = "not_started"))) }
        api.onAsk = { CompanionAnswer(ApiResult.Error(409, "capability_not_configured", "")) }
        val page = page()
        page.open(target)
        advanceTimeBy(5_000)
        assertEquals("Old.", page.state.value.soFar.bullets.single().text)
        assertEquals(RecapStatus.Failed, page.state.value.soFar.status)
        assertFalse(page.state.value.soFar.canRetry)
    }

    @Test
    fun case14_theEpisodesAndTheOriginalGoWithTheirRecap() = runTest {
        val translated = ready("Eins.").copy(translation = RecapTranslation("ready", "en"))
        var gone = false
        api.onEarlier = { ok(episodes("ready")) }
        api.onRead = { ok(resumed(null, previously = if (gone) NONE else if (it.original) ready("One.") else translated)) }
        val page = page()
        val reader = reader()
        page.open(target)
        reader.open(10.0, wasPaused = false)
        runCurrent()
        page.showOriginal(true)
        reader.showOriginal(true)
        runCurrent()
        assertEquals(1, page.state.value.stops.size)
        assertEquals("One.", reader.state.value.previously.bullets.single().text)
        gone = true
        for (background in listOf(true, false)) { page.setBackground(background); reader.setBackground(background) }
        advanceTimeBy(1_000)
        assertTrue(page.state.value.stops.isEmpty())
        assertTrue(reader.state.value.previously.bullets.isEmpty())
    }

    @Test
    fun case14_showOriginalBringsNoEpisodesWithoutTheirRecap() = runTest {
        api.onEarlier = { ok(episodes("ready")) }
        api.onRead = {
            val soFar = if (it.original) upTo(750, "Later.") else upTo(750, "Später.").copy(translation = RecapTranslation("ready", "en"))
            ok(resumed(soFar, previously = RecapSection("failed")))
        }
        val page = page()
        page.open(target)
        runCurrent()
        page.showOriginal(true)
        advanceTimeBy(1_000)
        assertEquals("Later.", page.state.value.soFar.bullets.single().text)
        assertTrue(page.state.value.stops.isEmpty())
    }

    private fun missing(language: String) = MISSING.copy(language = language)
    private fun writing(language: String) = WRITING.copy(language = language)

    /** What the server said of a recap in turn, and how many requests one opening may send for it. */
    private val languageTurns = listOf(
        "asked for, then another language" to (listOf(missing("en"), writing("en"), missing("es"), writing("es")) to 2),
        "another client was writing it" to (listOf(writing("en"), missing("es"), writing("es")) to 1),
        "each language once" to (listOf(missing("en"), missing("es"), missing("fr"), missing("es"), missing("en")) to 3),
        "back to a language that was used" to (listOf(missing("en"), missing("es"), missing("en")) to 2),
        "its writer is gone" to (listOf(missing("en"), writing("en"), missing("en")) to 1),
        "gone, and only then another language" to (listOf(missing("en"), missing("en"), missing("es"), writing("es")) to 2),
        "failed, then another language" to (listOf(RecapSection("failed", language = "en"), missing("es"), writing("es")) to 1),
        "a server that names no language" to (listOf(missing("en"), MISSING, missing("en")) to 1),
        "nothing left to read" to (listOf(writing("en"), RecapSection("empty", reason = "no_subtitles", language = "en")) to 0),
        "stored after all, then gone" to (listOf(missing("en"), upTo(750, "Now."), missing("es")) to 1),
    )

    @Test
    fun case18_aRecapThatTurnsToAnotherLanguageIsAskedForOnceInEach() = runTest {
        for ((what, turn) in languageTurns) {
            val (sections, requests) = turn
            api.asked.clear()
            // Previously keeps the page reading, whatever becomes of So far.
            answer(*sections.map { ok(resumed(it, previously = WRITING)) }.toTypedArray())
            val page = page()
            page.open(target)
            advanceTimeBy(60_000)
            assertEquals(requests, asked.size, what)
            page.setBackground(true)
            page.setBackground(false)
            advanceTimeBy(30_000)
            assertEquals(requests, asked.size, "$what, then the background")
            page.close()
        }
    }

    @Test
    fun case18_aRefusalUsesUpItsOwnLanguageOnly() = runTest {
        for (refusal in listOf(429, 503, 422)) {
            api.asked.clear()
            answer(
                *listOf(missing("en"), missing("en"), missing("es"), writing("es"), untranslated().copy(language = "es"))
                    .map { ok(resumed(it, previously = WRITING)) }.toTypedArray(),
            )
            api.onAsk = { if (asked.size == 1) refused(refusal) else ok(writing("es")) }
            val page = page()
            page.open(target)
            advanceTimeBy(3_100)
            assertEquals(RecapStatus.Failed, page.state.value.soFar.status)
            advanceTimeBy(3_000)
            assertEquals(2, asked.size)
            assertEquals(RecapStatus.Preparing, page.state.value.soFar.status)
            assertFalse(page.state.value.soFar.canRetry)
            // The recap in the new language brings its translation, as the first would have.
            advanceTimeBy(30_000)
            assertEquals(3, asked.size)
            page.close()
        }
    }

    @Test
    fun case18_theLanguageARequestWasAnsweredInCountsAsUsed() = runTest {
        answer(*listOf(missing("en"), missing("es")).map { ok(resumed(it, previously = WRITING)) }.toTypedArray())
        api.onAsk = { ok(writing("es")) }
        page().open(target)
        advanceTimeBy(30_000)
        assertEquals(1, asked.size)
    }

    @Test
    fun case18_aLanguageThatChangesForWhatNobodyChoseAsksForNothing() = runTest {
        // Last season stays closed, and So far turns up only later.
        answer(
            ok(resumed(null, previously = writing("en"), lastSeason = missing("en"))),
            ok(resumed(missing("en"), previously = writing("en"), lastSeason = missing("es"))),
            ok(resumed(missing("es"), previously = writing("en"), lastSeason = missing("fr"))),
        )
        val page = page()
        page.open(target)
        advanceTimeBy(30_000)
        page.close()
        // Nor does it once the recap is for another point.
        answer(ok(resumed(writing("en"), previously = WRITING)), ok(resumed(missing("es"), previously = WRITING, at = 300.0)))
        page.open(target)
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case18_theReaderAsksInTheNewLanguageForWhereTheFilmIsNow() = runTest {
        for (now in listOf(770.0, 900.0)) {
            api.asked.clear()
            player.positionSeconds = 766.0
            var language = "en"
            api.onRead = {
                val isAsked = asked.size == if (language == "en") 1 else 2
                ok(read(soFar = it.at?.let { if (isAsked) writing(language) else missing(language) }))
            }
            val reader = reader()
            reader.open()
            // The server reads the pictures, and gives up on them.
            advanceTimeBy(130_000)
            player.positionSeconds = now
            reader.onPosition(now)
            language = "es"
            advanceTimeBy(30_000)
            // The server takes a point only from close to where playback is.
            assertEquals(listOf(766.0, if (now > 800) now else 766.0), api.asked.map { it.second.atSeconds })
            assertEquals(RecapStatus.Preparing, reader.state.value.soFar.status)
            reader.close()
        }
    }

    @Test
    fun case18_aRewindEndsTheActionForEveryLanguage() = runTest {
        api.onRead = { ok(read(soFar = it.at?.let { writing("en") })) }
        val reader = reader()
        reader.open()
        runCurrent()
        player.positionSeconds = 400.0
        reader.onPosition(400.0)
        api.onRead = { ok(read(soFar = it.at?.let { missing("es") })) }
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
        assertTrue(reader.state.value.soFar.canRetry)
    }

    @Test
    fun case18_theReaderCoversPreviouslyAndLastSeasonToo() = runTest {
        var language = "en"
        api.onRead = { ok(read(previously = missing(language), lastSeason = missing(language))) }
        api.onAsk = { language = "es"; ok(writing("en")) }
        val reader = reader()
        reader.open(10.0, wasPaused = false)
        advanceTimeBy(10_000)
        assertEquals(listOf("previously", "previously"), asked)
        assertTrue(api.asked.all { it.second.atSeconds == null })
        api.asked.clear()
        language = "en"
        reader.setLastSeasonOpen(true)
        advanceTimeBy(10_000)
        assertEquals(listOf("last_season", "last_season"), asked)
    }

    @Test
    fun case18_theReaderReadsWhereTheFilmIsNowBeforeItAsks() = runTest {
        var language = "en"
        api.onRead = {
            ok(read(soFar = it.at?.let { at -> if (at > 800) upTo(900, "Now.") else if (asked.isEmpty()) missing(language) else if (language == "es") missing("es") else writing("en") }))
        }
        val reader = reader()
        reader.open()
        advanceTimeBy(10_000)
        player.positionSeconds = 905.0
        reader.onPosition(905.0)
        language = "es"
        advanceTimeBy(10_000)
        assertEquals(1, asked.size)
        assertEquals("Now.", reader.state.value.soFar.bullets.single().text)
    }

    @Test
    fun case18_aRequestCutShortDoesNotGoOutInAUsedLanguage() = runTest {
        var language = "en"
        api.onRead = { ok(read(soFar = it.at?.let { missing(language) })) }
        api.onAsk = { language = "es"; ok(writing("en")) }
        val reader = reader()
        reader.open()
        runCurrent()
        reportDelayMs = 1_000
        advanceTimeBy(3_500)
        reader.setBackground(true)
        language = "en"
        reader.setBackground(false)
        advanceTimeBy(30_000)
        assertEquals(1, asked.size)
    }

    @Test
    fun case18_anotherReadThatSaysOffEndsTheAction() = runTest {
        val shown = upTo(750, "Bis 750.").copy(translation = RecapTranslation("ready", "en"))
        var wentOff = false
        api.onRead = {
            if (it.original) wentOff = true
            ok(
                when {
                    it.original -> resumed(null, previously = OFF, lastSeason = OFF)
                    wentOff -> resumed(shown, previously = missing("es"))
                    else -> resumed(shown, previously = writing("en"))
                },
            )
        }
        val page = page()
        page.open(target)
        runCurrent()
        page.showOriginal(true)
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case18_theServersWaitHoldsTheNewLanguageBackWithoutUsingItUp() = runTest {
        val asks = mutableListOf<Long>()
        answer(*listOf(missing("en"), missing("en"), missing("es")).map { ok(resumed(it, previously = WRITING)) }.toTypedArray())
        api.onAsk = {
            asks += testScheduler.currentTime
            if (asks.size == 1) refused(503, retryAfter = 30) else ok(writing("es"))
        }
        page().open(target)
        advanceTimeBy(29_000)
        assertEquals(1, asks.size)
        advanceTimeBy(30_000)
        assertEquals(2, asks.size)
        assertTrue(asks.last() >= 30_000)
    }

    @Test
    fun case18_aNewLanguageSomebodyElseHasWrittenIsWaitedForAndTranslated() = runTest {
        answer(
            *listOf(missing("en"), writing("es"), untranslated().copy(language = "es"))
                .map { ok(resumed(it, previously = WRITING)) }.toTypedArray(),
        )
        api.onAsk = { if (asked.size == 1) refused(500) else ok(untranslated().copy(translation = RecapTranslation("preparing", "en"))) }
        val page = page()
        page.open(target)
        advanceTimeBy(3_100)
        assertEquals(RecapStatus.Preparing, page.state.value.soFar.status)
        assertFalse(page.state.value.soFar.canRetry)
        advanceTimeBy(3_000)
        assertEquals(2, asked.size)
    }

    @Test
    fun case18_aSecondFailureHasItsOwnWait() = runTest {
        fun failed(language: String, wait: Int) = RecapSection("failed", language = language, retryAfterSeconds = wait)
        answer(
            *listOf(failed("en", 5), missing("es"), failed("es", 900)).map { ok(resumed(it, previously = WRITING)) }.toTypedArray(),
        )
        val page = page()
        page.open(target)
        advanceTimeBy(100_000)
        assertEquals(RecapStatus.Failed, page.state.value.soFar.status)
        assertFalse(page.state.value.soFar.canRetry)
        advanceTimeBy(900_000)
        assertTrue(page.state.value.soFar.canRetry)
    }

    @Test
    fun case18_aPageReadThatSaysOffBeforeThePanelsFirstEndsTheActionToo() = runTest {
        api.onRead = {
            when (api.reads.size) {
                1 -> { delay(1_000); ok(resumed(null, previously = OFF, lastSeason = OFF)) }
                2 -> { delay(5_000); ok(resumed(missing("en"))) }
                else -> ok(resumed(missing("en")))
            }
        }
        val page = page()
        page.preview(target)
        advanceTimeBy(500)
        page.open(target)
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case18_anotherReadThatFindsNothingToWriteOrTheRecapStoredEndsTheAction() = runTest {
        val shown = ready("Eins.").copy(translation = RecapTranslation("ready", "en"))
        for (found in listOf(RecapSection("empty", reason = "no_subtitles", language = "en"), upTo(750, "Now."))) {
            var looked = false
            api.onRead = {
                if (it.original) looked = true
                ok(resumed(if (it.original) found else if (looked) missing("es") else writing("en"), previously = shown))
            }
            val page = page()
            page.open(target)
            runCurrent()
            page.showOriginal(true)
            advanceTimeBy(30_000)
            assertTrue(asked.isEmpty())
            page.close()
        }
    }

    @Test
    fun case18_theServersWaitHoldsTheNewTranslationBackToo() = runTest {
        answer(
            *listOf(missing("en"), writing("es"), untranslated().copy(language = "es"))
                .map { ok(resumed(it, previously = WRITING)) }.toTypedArray(),
        )
        api.onAsk = { if (asked.size == 1) refused(503, retryAfter = 30) else ok(untranslated().copy(translation = RecapTranslation("preparing", "en"))) }
        val page = page()
        page.open(target)
        advanceTimeBy(20_000)
        assertEquals(1, asked.size)
        assertEquals(RecapTranslationView.Translating, page.state.value.translation)
        advanceTimeBy(15_000)
        assertEquals(2, asked.size)
    }

    @Test
    fun case18_aFailureThatFollowsAnotherLanguagesFailureHasItsOwnWait() = runTest {
        fun failed(language: String, wait: Int) = RecapSection("failed", language = language, retryAfterSeconds = wait)
        answer(*listOf(failed("en", 5), failed("es", 900)).map { ok(resumed(it, previously = WRITING)) }.toTypedArray())
        val page = page()
        page.open(target)
        advanceTimeBy(100_000)
        assertEquals(RecapStatus.Failed, page.state.value.soFar.status)
        assertFalse(page.state.value.soFar.canRetry)
        advanceTimeBy(900_000)
        assertTrue(page.state.value.soFar.canRetry)
    }

    @Test
    fun case18_offForAPanelThatStillLooksForItsVersionEndsTheAction() = runTest {
        api.onRead = { ok(if (api.reads.size == 1) resumed(null, previously = OFF, lastSeason = OFF) else resumed(missing("en"))) }
        val page = page()
        page.preview(target.copy(fileId = null))
        page.open(target.copy(fileId = null)) { delay(2_000); 9 }
        advanceTimeBy(30_000)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun case18_theOriginalOfAnOlderPointTakesNothingFromTheNewOne() = runTest {
        var language = "en"
        api.onRead = {
            val at = it.at ?: 0.0
            if (at > 800 && !it.original) delay(2_000)
            ok(read(soFar = when {
                at > 800 -> missing(language)
                it.original -> upTo(750, "Now.")
                else -> upTo(750, "Jetzt.").copy(translation = RecapTranslation("ready", "en"))
            }.takeIf { _ -> at > 0 }))
        }
        val reader = reader()
        reader.open()
        runCurrent()
        player.positionSeconds = 905.0
        reader.onPosition(905.0)
        reader.select(CompanionSection.SoFar)
        reader.showOriginal(true)
        advanceTimeBy(2_500)
        assertEquals(1, asked.size)
        reader.showOriginal(false)
        reader.showOriginal(true)
        runCurrent()
        language = "es"
        advanceTimeBy(10_000)
        assertEquals(2, asked.size)
    }

    @Test
    fun case18_aLateAnswerThatItIsWrittenDoesNotLoseTheTranslation() = runTest {
        val shown = ready("Eins.").copy(translation = RecapTranslation("ready", "en"))
        var polls = 0
        api.onRead = {
            if (it.original) {
                ok(resumed(upTo(750, "Ahora.").copy(language = "es"), previously = shown))
            } else {
                val poll = ++polls
                if (poll == 2) delay(1_000)
                ok(resumed(if (poll <= 2) writing("es") else untranslated().copy(language = "es"), previously = shown))
            }
        }
        val page = page()
        page.open(target)
        advanceTimeBy(3_100)
        page.showOriginal(true)
        advanceTimeBy(30_000)
        assertEquals(listOf("so_far"), asked)
    }

    @Test
    fun case1_aStoredRecapThatAServerUpdateMakesStaleWaitsForTheViewer() = runTest {
        api.onRead = { ok(resumed(previously = ready("Old."), soFar = NONE)) }
        val page = page()
        page.open(target)
        val reader = reader()
        reader.open(60.0, false)
        runCurrent()
        assertEquals("Old.", page.state.value.stops.single().summary)
        assertEquals("Old.", reader.state.value.previously.bullets.single().text)
        api.onRead = { ok(resumed(previously = MISSING, soFar = NONE)) }
        listOf(page::setBackground, reader::setBackground).forEach { it(true); it(false) }
        advanceTimeBy(60_000)
        assertTrue(api.asked.isEmpty())
        assertTrue(page.state.value.previously.canRetry && reader.state.value.previously.canRetry)

        page.retry(RecapKind.Previously)
        advanceTimeBy(1_000)
        reader.close()
        reader.open(60.0, false)
        advanceTimeBy(1_000)
        assertEquals(listOf("previously", "previously"), api.asked.map { it.second.kind })
    }

    @Test
    fun case5_aFirstAnswerThatComesLateIsAskedForWhereTheFilmIsNow() = runTest {
        api.onRead = { query ->
            // The film plays on for 40 s while the first read is out.
            if (query.at == 766.0) player.positionSeconds = 806.0
            ok(read(soFar = query.at?.let { MISSING }))
        }
        val reader = reader()
        reader.open()
        advanceTimeBy(1_000)
        assertEquals(listOf(766.0, 806.0), api.reads.mapNotNull { it.at }.take(2))
        assertEquals(806.0, api.asked.single().second.atSeconds)
    }

    @Test
    fun case12_aTranslationNobodyCanWriteIsNotOnItsWay() = runTest {
        api.onRead = { ok(resumed(soFar = untranslated())) }
        api.onAsk = { refused(409) }
        val page = page()
        page.open(target)
        val reader = reader()
        reader.open()
        advanceTimeBy(1_000)
        for (view in listOf(page.state.value.soFar, reader.state.value.soFar)) {
            assertEquals("Bis 750.", view.bullets.single().text)
            assertEquals(RecapTranslationView.Failed, view.translation)
        }
    }
}
