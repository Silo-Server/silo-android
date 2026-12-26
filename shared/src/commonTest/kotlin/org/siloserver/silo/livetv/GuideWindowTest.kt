package org.siloserver.silo.livetv

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.livetv.TvGuideBlock
import org.siloserver.silo.model.livetv.TvGuideCell
import org.siloserver.silo.model.livetv.TvGuidePage
import org.siloserver.silo.model.livetv.TvGuideQuery
import org.siloserver.silo.model.livetv.TvGuideRow
import org.siloserver.silo.model.livetv.TvProgramSummary
import org.siloserver.silo.model.livetv.TvUtcOffset
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class GuideWindowTest {
    private val start = T0
    private val end = T0 + 6 * 60 * MINUTE

    private suspend fun load(
        startMs: Long = start,
        readPage: suspend (TvGuideQuery) -> ApiResult<TvGuidePage>,
    ) = loadGuideRows(GuideRequest(startMs, startMs + (end - start)), ListAsk(80, 40), { T0 }, 0L, readPage)

    private fun rows(answer: ApiResult<ListAnswer<GuideRow>>) = assertIs<ApiResult.Success<ListAnswer<GuideRow>>>(answer).data.page.items

    private fun row(id: String, vararg cells: TvGuideCell) = TvGuideRow(tvChannel(id), cells.toList())
    private fun spans(row: GuideRow) = row.cells.map { Triple((it.startMs - start) / MINUTE, (it.endMs - start) / MINUTE, it.program?.id) }

    /** A server that cuts a page an hour in, and one channel's row after each further two hours. */
    private inner class CuttingServer(val losesChannels: Boolean = false) {
        val asked = mutableListOf<String?>()

        fun answer(query: TvGuideQuery): ApiResult<TvGuidePage> {
            asked += query.channelId
            val id = query.channelId
            if (id != null && losesChannels) return notFound()
            val to = minOf(end, query.startMs + (if (id == null) 60 else 120) * MINUTE)
            // One film runs the whole time; the other channel changes with every read.
            val film = org.siloserver.silo.livetv.program("film", start, end, mediaItemId = "m-film")
            val rows = (id?.let(::listOf) ?: listOf("long", "short")).map {
                if (it == "long") row(it, TvGuideCell(iso(query.startMs), iso(to), TvGuideCell.STATUS_PROGRAM, film))
                else row(it, programCell("s${(query.startMs - start) / MINUTE}", query.startMs, to))
            }
            val summaries = mapOf("m-film" to TvProgramSummary(mediaItemId = "m-film", title = "Film"))
            return ApiResult.Success(
                guidePage(rows, query.startMs, to).copy(
                    summaries = summaries,
                    utcOffsets = if (id == null) emptyList() else listOf(TvUtcOffset(iso(query.startMs), query.startMs.toInt())),
                ),
            )
        }
    }

    @Test
    fun rowsCutShortAreFinishedOneChannelAtATimeWithoutAHoleOrASecondCopyOfAProgram() = runTest {
        val server = CuttingServer()
        val answer = load { server.answer(it) }
        val (long, short) = rows(answer)

        // The page is read once; each row is then continued by itself.
        assertEquals(listOf(null, "long", "long", "long", "short", "short", "short"), server.asked)
        assertEquals(listOf(Triple(0L, 360L, "film")), spans(long))
        assertEquals("Film", long.cells.single().summary?.title)
        assertEquals(listOf(0L to 60L, 60L to 180L, 180L to 300L, 300L to 360L), spans(short).map { it.first to it.second })
        assertEquals(false, short.incomplete)
        // What a continued row said about the zone is kept too.
        assertEquals((start + 60 * MINUTE).toInt(), (answer as ApiResult.Success).data.utcOffsets.offsetSecondsAt(start + 70 * MINUTE))
    }

    @Test
    fun timeThatCouldNotBeReadIsEmptyAndSaidToBeIncomplete() = runTest {
        // Both channels leave the lineup while their rows are read.
        val server = CuttingServer(losesChannels = true)
        val (long, short) = rows(load { server.answer(it) })

        assertEquals(listOf(Triple(0L, 60L, "film"), Triple(60L, 360L, null)), spans(long))
        assertEquals(true, short.incomplete)
    }

    @Test
    fun aCellKeepsItsNameWhateverHoursItIsReadWith() = runTest {
        val film = org.siloserver.silo.livetv.program("film", start - 60 * MINUTE, start + 90 * MINUTE)
        val clips = TvGuideBlock(iso(start + 90 * MINUTE), iso(start + 122 * MINUTE), 12)
        suspend fun at(startMs: Long) = rows(
            load(startMs) { query ->
                val cells = arrayOf(
                    TvGuideCell(iso(maxOf(query.startMs, start - 60 * MINUTE)), film.endAt, TvGuideCell.STATUS_PROGRAM, film),
                    TvGuideCell(clips.startAt, clips.endAt, TvGuideCell.STATUS_BLOCK, block = clips),
                    gapCell(start + 122 * MINUTE, query.endMs),
                )
                ApiResult.Success(guidePage(listOf(row("1", *cells)), query.startMs, query.endMs))
            },
        ).single()

        val before = at(start)
        val after = at(start + 30 * MINUTE)
        assertEquals(before.cells.map { it.key }, after.cells.map { it.key })
        // Rows of other hours never stand in one list with these.
        assertEquals(12, guideBlocks(before.cells, 5 * MINUTE)[1].shortPrograms)
        assertNull(guideBlocks(before.cells, 5 * MINUTE)[1].single)
    }

    @Test
    fun timeWithoutAListingIsOneEmptyCellAndNothingFollowsIt() = runTest {
        val hole = org.siloserver.silo.livetv.program("hole", start, start + 240 * MINUTE).copy(title = "Channel 1", listing = "none")
        val row = rows(
            load { query ->
                val cells = arrayOf(
                    TvGuideCell(hole.startAt, hole.endAt, TvGuideCell.STATUS_PROGRAM, hole),
                    programCell("film", start + 240 * MINUTE, query.endMs),
                )
                ApiResult.Success(guidePage(listOf(row("1", *cells)), query.startMs, query.endMs))
            },
        ).single()

        assertEquals(listOf(true, false), row.cells.map { it.noListing })
        assertNull(row.cells[0].program)
        assertNull(guideHero(row, start)?.next)
        assertEquals("film", guideHero(row, start + 250 * MINUTE)?.cell?.program?.id)
    }

    @Test
    fun namesWhatAChannelShowsAtAnInstantAndTheProgramAfterIt() {
        val row = GuideRow(
            tvChannel("1"),
            listOf(
                GuideCell("a", start, start + 30 * MINUTE, programCell("a", start, start + 30 * MINUTE)),
                GuideCell("gap", start + 30 * MINUTE, start + 45 * MINUTE, gapCell(start + 30 * MINUTE, start + 45 * MINUTE)),
                GuideCell("b", start + 45 * MINUTE, end, programCell("b", start + 45 * MINUTE, end)),
            ),
        )

        val during = nowAndNext(row, start + 10 * MINUTE)
        assertEquals("a", during.now?.program?.id)
        // Unavailable time is skipped: "next" is the next thing with a title.
        assertEquals("b", during.next?.program?.id)
        assertNull(nowAndNext(row, start + 40 * MINUTE).now?.program)
        assertNull(nowAndNext(row, end + MINUTE).now)
        assertNull(nowAndNext(null, start).now)
    }

    @Test
    fun aRunOfShortProgramsIsOneBlockAndALoneShortProgramStaysItsOwn() {
        fun cell(id: String, fromMin: Long, toMin: Long, program: Boolean = true) = GuideCell(
            id, start + fromMin * MINUTE, start + toMin * MINUTE,
            if (program) programCell(id, start + fromMin * MINUTE, start + toMin * MINUTE) else gapCell(start + fromMin * MINUTE, start + toMin * MINUTE),
        )
        val blocks = guideBlocks(
            listOf(
                cell("long", 0, 30), cell("s1", 30, 31), cell("s2", 31, 33), cell("s3", 33, 34),
                cell("gap", 34, 36, program = false), cell("alone", 36, 38), cell("long2", 38, 90),
            ),
            minMs = 5 * MINUTE,
        )

        assertEquals(listOf(1, 3, 1, 1, 1), blocks.map { it.cells.size })
        val run = blocks[1]
        assertEquals(start + 30 * MINUTE to start + 34 * MINUTE, run.startMs to run.endMs)
        // The block opens the program on at that time.
        assertEquals("s2", run.cellAt(start + 32 * MINUTE).program?.id)
        assertEquals("s1", run.cellAt(start).program?.id)
        // Unavailable time is never folded into a run of programs.
        assertNull(blocks[2].single?.program)
    }

    @Test
    fun theWindowStartsOnAHalfHourAndStaysInsideWhatTheServerKeeps() {
        val half = 30 * MINUTE
        val now = (T0 / half) * half + 7 * MINUTE
        assertEquals((T0 / half) * half - half, guideWindowStart(now))
        // 48 hours back and 14 days ahead, less the window itself.
        assertEquals(guideWindowStart(now - GUIDE_PAST_LIMIT_MS) + half, clampGuideStart(now - 30L * 24 * 60 * MINUTE, now))
        assertEquals(guideWindowStart(now + GUIDE_FUTURE_LIMIT_MS - GUIDE_WINDOW_MS), clampGuideStart(now + 30L * 24 * 60 * MINUTE, now))
        assertEquals(guideWindowStart(now), clampGuideStart(guideWindowStart(now), now))
    }
}
