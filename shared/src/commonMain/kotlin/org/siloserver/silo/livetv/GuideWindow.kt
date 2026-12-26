package org.siloserver.silo.livetv

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvGuideCell
import org.siloserver.silo.model.livetv.TvGuidePage
import org.siloserver.silo.model.livetv.TvGuideQuery
import org.siloserver.silo.model.livetv.TvProgramSummary
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.isTvNotFound
import org.siloserver.silo.util.formatEpochMillisRfc3339
import org.siloserver.silo.util.parseRfc3339ToEpochMillis

/** The longest window one guide request may span. */
const val GUIDE_WINDOW_MS = 6 * 60 * 60 * 1000L

/** The grid starts on a half hour, so its ruler reads :00 and :30. */
const val GUIDE_STEP_MS = 30 * 60 * 1000L

/** How far Earlier and Later move the guide. */
const val GUIDE_SHIFT_MS = 3 * 60 * 60 * 1000L

/** The server keeps each channel's timeline from 48 hours back to 14 days ahead. */
const val GUIDE_PAST_LIMIT_MS = 48 * 60 * 60 * 1000L
const val GUIDE_FUTURE_LIMIT_MS = 14 * 24 * 60 * 60 * 1000L

// A row cut short is continued by itself, one request per cut. This bounds a
// channel so dense that even its own row keeps passing the response limits.
private const val MAX_ROW_PASSES = 40

/** A guide cell with its instants parsed once. */
data class GuideCell(
    /** The same for the same program or run however the hours read cut it. */
    val key: String,
    val startMs: Long,
    val endMs: Long,
    val cell: TvGuideCell,
    /** What the catalog shows of its program, when asked for. */
    val summary: TvProgramSummary? = null,
) {
    /** The listed program; null for time with nothing scheduled, no listing or a run of short programs. */
    val program get() = cell.program?.takeIf { cell.status == TvGuideCell.STATUS_PROGRAM && it.hasListing }

    /** No guide listing covers this time. The channel may well be showing something. */
    val noListing: Boolean
        get() = cell.status == TvGuideCell.STATUS_PROGRAM && cell.program?.hasListing == false

    /** How many short programs the server sent as this one entry; 0 for any other cell. */
    val shortPrograms: Int get() = cell.block?.programCount?.takeIf { cell.status == TvGuideCell.STATUS_BLOCK } ?: 0
}

/** A channel's cells, which tile the time from [startMs] to [endMs]. Time outside that has not been read. */
data class GuideRow(
    override val channel: TvChannel,
    val cells: List<GuideCell>,
    val startMs: Long = cells.firstOrNull()?.startMs ?: 0L,
    val endMs: Long = cells.lastOrNull()?.endMs ?: 0L,
    /** The server kept cutting the row short: its end was never read and is drawn as unavailable. */
    val incomplete: Boolean = false,
    override val readStamp: Long = 0L,
) : ListedChannel<GuideRow> {
    override fun withChannel(channel: TvChannel) = if (channel === this.channel) this else copy(channel = channel)
}

/** A page of a list with what the server said beside its rows. */
data class ListAnswer<T>(
    val page: ListPage<T>,
    val lineupRevision: String,
    /** Server time minus this device's clock when the answer arrived. */
    val clockOffsetMs: Long,
    /** The profile zone's offsets over the time the page names. */
    val utcOffsets: TvUtcOffsets,
)

data class GuideRequest(
    val startMs: Long,
    val endMs: Long,
    val filter: ListFilter = ListFilter(),
    /** One channel's row only, also for a channel the profile unlisted. */
    val channelId: String? = null,
    /** Read each program's catalog summary too (artwork, overview); pages are larger for it. */
    val includeSummary: Boolean = false,
    val backdropWidth: Int? = null,
)

/** The half hour that holds [nowMs], less one step so the now-line never sits on the edge. */
fun guideWindowStart(nowMs: Long): Long = nowMs.floorDiv(GUIDE_STEP_MS) * GUIDE_STEP_MS - GUIDE_STEP_MS

/** Keeps a window start inside what the server holds. */
fun clampGuideStart(startMs: Long, nowMs: Long): Long {
    val earliest = guideNowViewStart(nowMs - GUIDE_PAST_LIMIT_MS)
    val latest = guideWindowStart(nowMs + GUIDE_FUTURE_LIMIT_MS - GUIDE_WINDOW_MS)
    return startMs.coerceIn(earliest, latest)
}

private fun TvGuideCell.parsed(summaries: Map<String, TvProgramSummary>, windowStartMs: Long): GuideCell? {
    val startMs = parseRfc3339ToEpochMillis(startAt) ?: return null
    val endMs = parseRfc3339ToEpochMillis(endAt) ?: return null
    if (endMs <= startMs) return null
    val key = when {
        status == TvGuideCell.STATUS_PROGRAM && program != null -> "program:${program.id}"
        status == TvGuideCell.STATUS_BLOCK && block != null -> "block:${block.startAt}"
        // Empty time has no id. The end that the hours read did not cut names it.
        startMs > windowStartMs -> "from:$startMs"
        else -> "to:$endMs"
    }
    return GuideCell(key, startMs, endMs, this, program?.mediaItemId?.let(summaries::get))
}

/**
 * Joins a cell from a later read onto a row that was cut short. It extends
 * the row's last cell when both are the same program (or both unavailable
 * time), the usual case of one program cut in two; otherwise it starts where
 * the row ends, so the row has neither an overlap nor a hole.
 */
private fun MutableList<GuideCell>.append(next: GuideCell) {
    val last = lastOrNull()
    when {
        last == null || next.startMs >= last.endMs && next.key != last.key -> add(next)
        next.endMs <= last.endMs -> Unit
        next.key == last.key || next.cell.status == TvGuideCell.STATUS_UNAVAILABLE && last.cell.status == next.cell.status ->
            set(lastIndex, last.copy(endMs = next.endMs, cell = last.cell.copy(endAt = next.cell.endAt)))
        else -> add(next.copy(startMs = last.endMs, cell = next.cell.copy(startAt = formatEpochMillisRfc3339(last.endMs))))
    }
}

/**
 * Reads the rows [ask] names over the request's hours. When a dense channel
 * makes the server cut the page short in time, each row it left unfinished is
 * continued by itself, so one such channel does not cost a page of others.
 */
suspend fun loadGuideRows(
    request: GuideRequest,
    ask: ListAsk,
    now: () -> Long,
    readStamp: Long = 0L,
    readPage: suspend (TvGuideQuery) -> ApiResult<TvGuidePage>,
): ApiResult<ListAnswer<GuideRow>> {
    val answer = readPage(
        TvGuideQuery(
            startMs = request.startMs,
            endMs = request.endMs,
            limit = ask.limit,
            offset = ask.offset,
            around = ask.around,
            collectionId = request.filter.collectionId,
            favoritesOnly = request.filter.favoritesOnly,
            channelId = request.channelId,
            search = request.filter.search,
            group = request.filter.group,
            includeSummary = request.includeSummary,
            backdropWidth = request.backdropWidth,
        ),
    )
    val page = when (answer) {
        is ApiResult.Success -> answer.data
        is ApiResult.Error -> return answer
        is ApiResult.NetworkError -> return answer
    }
    val clockOffsetMs = parseRfc3339ToEpochMillis(page.serverTime)?.let { it - now() } ?: 0L
    var offsets = TvUtcOffsets.of(page.utcOffsets)
    val rows = page.items.map { item ->
        val cells = ArrayList<GuideCell>(item.cells.size)
        item.cells.forEach { cell -> cell.parsed(page.summaries, request.startMs)?.let { cells.append(it) } }
        var passes = 0
        // The page says how far it reaches; a row's own cells can end sooner only when some could not be read.
        var coveredMs = parseRfc3339ToEpochMillis(page.end) ?: request.endMs
        while (coveredMs < request.endMs && passes < MAX_ROW_PASSES) {
            passes += 1
            currentCoroutineContext().ensureActive()
            val rest = readPage(
                TvGuideQuery(
                    startMs = coveredMs,
                    endMs = request.endMs,
                    limit = 1,
                    channelId = item.channel.id,
                    includeSummary = request.includeSummary,
                    backdropWidth = request.backdropWidth,
                ),
            )
            // The channel left the lineup under the read: its row stays as far as it was read.
            if (rest.isTvNotFound()) break
            val more = when (rest) {
                is ApiResult.Success -> rest.data
                is ApiResult.Error -> return rest
                is ApiResult.NetworkError -> return rest
            }
            offsets = offsets.plus(TvUtcOffsets.of(more.utcOffsets))
            more.items.filter { it.channel.id == item.channel.id }.forEach { row ->
                row.cells.forEach { cell -> cell.parsed(more.summaries, coveredMs)?.let { cells.append(it) } }
            }
            // No progress: the server gave nothing past what the row has.
            val reachedMs = parseRfc3339ToEpochMillis(more.end) ?: request.endMs
            if (reachedMs <= coveredMs) break
            coveredMs = reachedMs
        }
        // What was not read is shown as unavailable time, so every row tiles
        // its hours, and the row says so: the guide does not pass it off as the schedule.
        val incomplete = coveredMs < request.endMs
        if (incomplete) {
            cells += GuideCell(
                key = "from:$coveredMs",
                startMs = coveredMs,
                endMs = request.endMs,
                cell = TvGuideCell(
                    startAt = formatEpochMillisRfc3339(coveredMs),
                    endAt = formatEpochMillisRfc3339(request.endMs),
                    status = TvGuideCell.STATUS_UNAVAILABLE,
                ),
            )
        }
        GuideRow(item.channel, cells, request.startMs, request.endMs, incomplete, readStamp)
    }
    val offset = page.position?.offset ?: ask.offset
    return ApiResult.Success(
        ListAnswer(
            page = ListPage(
                offset = offset,
                total = page.position?.total ?: (offset + rows.size),
                items = rows,
                // Rows of other hours do not stand beside these.
                revision = listRevision(page.lineupRevision, page.searchRevision) + "|" + request.startMs,
                partial = page.searchPartial,
            ),
            lineupRevision = page.lineupRevision,
            clockOffsetMs = clockOffsetMs,
            utcOffsets = offsets,
        ),
    )
}

/** What pages must share to stand in one list: the lineup, and for a search the programs it matched. */
internal fun listRevision(lineup: String, search: String?): String = "$lineup|${search.orEmpty()}"

/** The cell of a row that holds [ms], or the nearest one when [ms] is outside the row; -1 for no cells. */
fun cellIndexAt(cells: List<GuideCell>, ms: Long): Int {
    if (cells.isEmpty()) return -1
    var low = 0
    var high = cells.size - 1
    while (low < high) {
        val mid = (low + high) ushr 1
        if (cells[mid].endMs <= ms) low = mid + 1 else high = mid
    }
    return low
}

data class NowAndNext(val now: GuideCell?, val next: GuideCell?)

/** What a channel shows at [ms] and the program that follows it, from a loaded row. */
fun nowAndNext(row: GuideRow?, ms: Long): NowAndNext {
    val cells = row?.cells ?: return NowAndNext(null, null)
    val index = cellIndexAt(cells, ms)
    val current = cells.getOrNull(index)
    if (current == null || current.startMs > ms || current.endMs <= ms) return NowAndNext(null, null)
    val next = cells.drop(index + 1).firstOrNull { it.program != null }
    return NowAndNext(current, next)
}

/**
 * What a guide row draws: one program or stretch of unavailable time, or a
 * run of programs each too short to draw and to step through one by one.
 */
data class GuideBlock(
    val key: String,
    val startMs: Long,
    val endMs: Long,
    /** One cell, or two and more short programs shown as one block. */
    val cells: List<GuideCell>,
) {
    /** How many short programs the block stands for; 0 when it is one program or empty time. */
    val shortPrograms: Int = if (cells.size > 1) cells.size else cells.sumOf { it.shortPrograms }

    val single: GuideCell? get() = cells.singleOrNull()?.takeIf { shortPrograms == 0 }

    /** Empty time: nothing scheduled, or no listing. */
    val empty: Boolean get() = single?.let { it.program == null } == true

    /** The cell of the block that holds [ms], else its first. */
    fun cellAt(ms: Long): GuideCell = cells.firstOrNull { it.startMs <= ms && ms < it.endMs } ?: cells.first()
}

/**
 * Groups a row's cells for drawing. Consecutive programs shorter than
 * [minMs] become one block, so a channel of clips a few seconds long (several
 * hundred cells in six hours) stays a handful of blocks a remote can cross.
 * A short program between two long ones stays its own block.
 */
fun guideBlocks(cells: List<GuideCell>, minMs: Long): List<GuideBlock> {
    val blocks = ArrayList<GuideBlock>(cells.size)
    var run = ArrayList<GuideCell>()
    fun flush() {
        if (run.isEmpty()) return
        blocks += GuideBlock(run.first().key, run.first().startMs, run.last().endMs, run)
        run = ArrayList()
    }
    for (cell in cells) {
        val short = cell.program != null && cell.endMs - cell.startMs < minMs
        if (short) {
            run += cell
        } else {
            flush()
            blocks += GuideBlock(cell.key, cell.startMs, cell.endMs, listOf(cell))
        }
    }
    flush()
    return blocks
}

/** What the Full Guide's hero shows: one program and what follows it on its channel. */
data class GuideHero(
    val channel: TvChannel,
    val cell: GuideCell,
    val next: GuideCell?,
)

/** The hero for [row] at [atMs]: the cell there, or the nearest one the row has. */
fun guideHero(row: GuideRow?, atMs: Long): GuideHero? {
    val index = cellIndexAt(row?.cells ?: return null, atMs)
    val cell = row.cells.getOrNull(index) ?: return null
    // Past time with no listing, the guide does not know what follows.
    val next = if (cell.noListing) null else row.cells.drop(index + 1).firstOrNull { it.program != null }
    return GuideHero(row.channel, cell, next)
}
