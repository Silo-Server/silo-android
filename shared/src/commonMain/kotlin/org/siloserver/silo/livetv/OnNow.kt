package org.siloserver.silo.livetv

import org.siloserver.silo.model.livetv.ProgramMark
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvHomeRow
import org.siloserver.silo.model.livetv.TvOnNowItem
import org.siloserver.silo.model.livetv.TvOnNowPage
import org.siloserver.silo.model.livetv.TvOnNowSlot
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvProgramSummary
import org.siloserver.silo.util.parseRfc3339ToEpochMillis

/** A program on air or next, with its instants parsed once. */
data class OnNowProgram(
    val program: TvProgram,
    val summary: TvProgramSummary?,
    val startMs: Long,
    val endMs: Long,
) {
    /** The series for an episode, else the item's title; the schedule's own title without a summary. */
    val heading: String get() = summary?.heading?.takeIf { it.isNotBlank() } ?: program.title

    val seasonNumber: Int? get() = summary?.seasonNumber ?: program.seasonNumber
    val episodeNumber: Int? get() = summary?.episodeNumber ?: program.episodeNumber

    /** An episode's own title. */
    val episodeTitle: String?
        get() = (if (summary?.seriesTitle.isNullOrBlank()) program.subtitle else summary?.title)?.takeIf { it.isNotBlank() }

    val rating: String? get() = (summary?.contentRating ?: program.rating)?.takeIf { it.isNotBlank() }

    fun mark(nowMs: Long): ProgramMark? = program.mark(onAir = nowMs in startMs until endMs)

    /** How far through the program [nowMs] is, from 0 to 1. */
    fun progress(nowMs: Long): Float =
        if (endMs <= startMs) 0f else ((nowMs - startMs).toFloat() / (endMs - startMs)).coerceIn(0f, 1f)
}

/** One channel of the On Now view. A channel with nothing to play keeps its place. */
data class OnNowEntry(
    override val channel: TvChannel,
    val now: OnNowProgram?,
    val next: OnNowProgram?,
    /** The channel can be watched, but no guide listing says what it shows. */
    val noListing: Boolean = false,
    /** When what the entry says stops being true: its program ends, or the next one starts. */
    val changesAtMs: Long? = now?.endMs ?: next?.startMs,
    override val readStamp: Long = 0L,
    /** The programs after the one on, where they were asked for. */
    val upcoming: List<OnNowProgram>? = null,
) : ListedChannel<OnNowEntry> {
    /** What comes after the program on, as far as it is known. */
    val following: List<OnNowProgram> get() = upcoming ?: listOfNotNull(next)

    /**
     * This channel at [nowMs], from what was read before. The server can leave a gap
     * between two programs, so none starts early or outlasts its end.
     */
    fun at(nowMs: Long): OnNowEntry {
        val onAir = (listOfNotNull(now) + following).firstOrNull { nowMs in it.startMs until it.endMs }
        val later = following.firstOrNull { it.startMs > nowMs }
        val unlisted = noListing && onAir == null && nowMs < (changesAtMs ?: Long.MAX_VALUE)
        if (onAir == now && later == next && unlisted == noListing) return this
        return copy(
            now = onAir, next = later, noListing = unlisted,
            changesAtMs = if (unlisted) changesAtMs else onAir?.endMs ?: later?.startMs,
        )
    }

    override fun withChannel(channel: TvChannel) = if (channel === this.channel) this else copy(channel = channel)
}

/** What some channels show, as of one instant on the server. */
data class OnNow(
    val items: List<OnNowEntry>,
    val lineupRevision: String,
    /** Server time minus this device's clock when the answer arrived. */
    val clockOffsetMs: Long,
    /** The profile zone's offsets over the programs named, as the server gave them. */
    val utcOffsets: TvUtcOffsets = TvUtcOffsets.None,
)

/** When the first of these entries stops being true. */
fun List<OnNowEntry>.earliestChangeMs(): Long? = mapNotNull { it.changesAtMs }.minOrNull()

private fun TvOnNowSlot.parsed(): OnNowProgram? {
    val startMs = parseRfc3339ToEpochMillis(program.startAt) ?: return null
    // Without an end it is only ever shown by its start.
    val endMs = parseRfc3339ToEpochMillis(program.endAt) ?: startMs
    return OnNowProgram(program, summary, startMs, endMs)
}

data class LiveTvHomeRow(val row: TvHomeRow, val onNow: OnNow)

/** The On Now rows of Home. [failed]: something could not be read just now, and [rows] keeps what was held of it. */
data class LiveTvHomeAnswer(val rows: List<LiveTvHomeRow>, val failed: Boolean = false)

private fun TvOnNowItem.entry(stamp: Long): OnNowEntry {
    val onAir = now?.parsed()
    val following = next?.parsed()
    val listed = onAir?.program?.hasListing != false
    return OnNowEntry(
        channel = channel,
        now = onAir.takeIf { listed },
        next = following,
        noListing = !listed,
        changesAtMs = onAir?.endMs ?: following?.startMs,
        readStamp = stamp,
        upcoming = upcoming?.mapNotNull { it.parsed() },
    )
}

internal fun TvOnNowPage.homePreview(limit: Int, nowMs: Long) = onNow(nowMs).let { it.copy(items = it.items.take(limit)) }

internal fun TvOnNowPage.onNow(nowMs: Long, stamp: Long = 0L) = OnNow(
    items = items.distinctBy { it.channel.id }.map { it.entry(stamp) },
    lineupRevision = lineupRevision,
    clockOffsetMs = parseRfc3339ToEpochMillis(serverTime)?.let { it - nowMs } ?: 0L,
    utcOffsets = TvUtcOffsets.of(utcOffsets),
)

internal fun TvOnNowPage.listAnswer(ask: ListAsk, nowMs: Long, stamp: Long, byKind: Boolean = false): ListAnswer<OnNowEntry> {
    val offset = position?.offset ?: ask.offset
    return ListAnswer(
        page = ListPage(
            offset = offset,
            total = position?.total ?: (offset + items.size),
            items = items.map { it.entry(stamp) },
            revision = listRevision(lineupRevision, searchRevision),
            partial = searchPartial,
            byKind = byKind,
        ),
        lineupRevision = lineupRevision,
        clockOffsetMs = parseRfc3339ToEpochMillis(serverTime)?.let { it - nowMs } ?: 0L,
        utcOffsets = TvUtcOffsets.of(utcOffsets),
    )
}
