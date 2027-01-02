package org.siloserver.silo.common.livetv

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.livetv.GuideBlock
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.livetv.TvUtcOffsets
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvProgramKind
import org.siloserver.silo.model.livetv.TvProgramSummary
import org.siloserver.silo.model.livetv.TvSearchMatch
import org.siloserver.silo.util.parseRfc3339ToEpochMillis
import org.siloserver.silo.viewmodel.GuideSelection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

/**
 * How the Live TV screens of the phone and TV apps write times, channel names
 * and what a screen reader says for a guide cell. Every instant from the
 * server is UTC, and it is shown where the profile's zone puts it.
 *
 * The server says what that zone's offset is over the time it answered for
 * ([offsets]), and that is what a time is written with: the device may not
 * know the zone at all, or know it by rules that have changed since. The
 * device's own zone database ([zone]) decides only an instant the server did
 * not describe.
 *
 * [chosenZoneId] is the zone the profile picked as the server names it, null
 * when it follows the device.
 */
class LiveTvFormat(
    private val resources: Resources,
    val zone: ZoneId,
    private val locale: java.util.Locale,
    private val chosenZoneId: String? = null,
    private val offsets: TvUtcOffsets = TvUtcOffsets.None,
) {
    private val time = LocaleFormat.dateFormatter("jmm", "h:mm a", locale)
    private val day = LocaleFormat.dateFormatter("EEEMMMd", "EEE, MMM d", locale)
    private val calendarDay = LocaleFormat.dateFormatter("yMMMd", "MMM d, yyyy", locale)

    /** Where [ms] is shown: at the server's offset for it, else by the device's rules for the zone. */
    fun zoneAt(ms: Long): ZoneId = chosenZoneId?.let { offsets.offsetSecondsAt(ms) }
        ?.let { seconds -> runCatching { ZoneOffset.ofTotalSeconds(seconds) }.getOrNull() }
        ?: zone

    fun time(ms: Long): String = time.withZone(zoneAt(ms)).format(Instant.ofEpochMilli(ms))

    /** The day [ms] falls on, to read: "Thu, Dec 3". */
    fun day(ms: Long): String = day.withZone(zoneAt(ms)).format(Instant.ofEpochMilli(ms))

    /** Whether two instants fall on the same calendar day in the guide's zone. */
    fun sameDay(a: Long, b: Long): Boolean =
        Instant.ofEpochMilli(a).atZone(zoneAt(a)).toLocalDate() == Instant.ofEpochMilli(b).atZone(zoneAt(b)).toLocalDate()

    /** The zone the profile picked, when this device's zone database has it. */
    private val knownChosenZone: ZoneId? = chosenZoneId?.let { runCatching { ZoneId.of(it) }.getOrNull() }

    /**
     * Whether to say which zone the times are in: the profile picked one, and
     * it is not simply the device's. A picked zone the device does not know
     * is always named; its times come from the server's offsets.
     */
    val showsZoneLine: Boolean
        get() = chosenZoneId != null && (knownChosenZone == null || knownChosenZone != ZoneId.systemDefault())

    /**
     * The zone the player's clock should use at [ms], as an id the platform
     * reads: the server's offset when it gave one, else the picked zone.
     */
    fun playerZoneId(ms: Long): String? =
        chosenZoneId?.let { zoneAt(ms).id }

    fun timeRange(startMs: Long, endMs: Long): String =
        resources.getString(R.string.tv_time_range, time(startMs), time(endMs))

    /**
     * [timeRange] where nothing else says which zone the times are in. It is named after the end when it isn't
     * the device's, and after both times when the clocks change between them: the end can then read as the earlier one.
     */
    fun zonedTimeRange(startMs: Long, endMs: Long): String {
        val start = zoneAt(startMs).rules.getOffset(Instant.ofEpochMilli(startMs))
        val end = zoneAt(endMs).rules.getOffset(Instant.ofEpochMilli(endMs))
        val changes = start != end
        return resources.getString(
            R.string.tv_time_range,
            if (changes) time(startMs) + " " + zoneCode(startMs, start) else time(startMs),
            if (changes || showsZoneLine) time(endMs) + " " + zoneCode(endMs, end) else time(endMs),
        )
    }

    /** "CET", or "GMT+2" where the device doesn't know the zone or has other rules for it than the server. */
    private fun zoneCode(ms: Long, offset: ZoneOffset): String {
        if (offset == ZoneOffset.UTC) return "UTC"
        val at = Instant.ofEpochMilli(ms)
        val named = (knownChosenZone ?: zone).takeIf { it.rules.getOffset(at) == offset }
        return DateTimeFormatter.ofPattern(if (named == null) "O" else "zzz", locale).format(at.atZone(named ?: offset))
    }

    /**
     * A guide cell's times as its program has them. A cell is cut to the
     * window it was read for; the program began when it began.
     */
    fun programRange(cell: GuideCell): String = programBounds(cell).let { (start, end) -> timeRange(start, end) }

    /** When a cell's program really starts and ends; the cell's own times without a program. */
    fun programBounds(cell: GuideCell): Pair<Long, Long> {
        val start = cell.program?.startAt?.let(::parseRfc3339ToEpochMillis) ?: cell.startMs
        val end = cell.program?.endAt?.let(::parseRfc3339ToEpochMillis) ?: cell.endMs
        return minOf(start, cell.startMs) to maxOf(end, cell.endMs)
    }

    /** How far through its program a cell is at [nowMs], from 0 to 1. */
    fun programProgress(cell: GuideCell, nowMs: Long): Float = programBounds(cell).let { (start, end) ->
        ((nowMs - start).toFloat() / (end - start).coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    /**
     * The zone as people call it ("Central European Time"), for "Times are in
     * …". A zone this device does not know goes by the name the server has.
     */
    fun zoneName(): String = when {
        chosenZoneId == null -> zone.getDisplayName(TextStyle.FULL, locale)
        knownChosenZone != null -> knownChosenZone.getDisplayName(TextStyle.FULL, locale)
        else -> chosenZoneId.replace('_', ' ')
    }

    /** "S2 · E5" for an episode; null for a movie. */
    fun episodeLabel(program: TvProgram): String? {
        val season = program.seasonNumber ?: return null
        val episode = program.episodeNumber ?: return null
        return resources.getString(R.string.catalog_episodeCaption, LocaleFormat.integer(season), LocaleFormat.integer(episode))
    }

    /** The line under a program's title: the episode label and the episode's own title. */
    fun episodeLine(program: TvProgram): String? =
        listOfNotNull(episodeLabel(program), program.subtitle?.takeIf { it.isNotBlank() })
            .joinToString(" · ").takeIf { it.isNotEmpty() }

    /** A length in minutes, to read: "1h 36m", "40 min". Null for none. */
    fun runtime(minutes: Int?): String? {
        if (minutes == null || minutes <= 0) return null
        return if (minutes >= 60 && minutes % 60 == 0) {
            resources.getString(R.string.catalog_runtimeHours, LocaleFormat.integer(minutes / 60))
        } else if (minutes >= 60) {
            resources.getString(R.string.catalog_runtimeHoursMinutes, LocaleFormat.integer(minutes / 60), LocaleFormat.integer(minutes % 60))
        } else {
            resources.getString(R.string.catalog_runtimeMinutes, LocaleFormat.integer(minutes))
        }
    }

    /** "1h 29m left" for a program that ends at [endMs]; null once it is over. */
    fun timeLeft(endMs: Long, nowMs: Long): String? {
        val minutes = ((endMs - nowMs + 59_999) / 60_000).toInt()
        val remaining = if (minutes in 1..59) {
            resources.getString(R.string.catalog_runtimeMinutesShort, LocaleFormat.integer(minutes))
        } else runtime(minutes) ?: return null
        return resources.getString(R.string.tv_progress_timeLeft, remaining)
    }

    /** Use the episode label and episode title when a card describes a series. */
    fun secondLine(program: OnNowProgram): String? {
        val season = program.seasonNumber
        val episode = program.episodeNumber
        if (season != null && episode != null) {
            val label = resources.getString(R.string.catalog_episodeCaption, LocaleFormat.integer(season), LocaleFormat.integer(episode))
            return listOfNotNull(label, program.episodeTitle).joinToString(" · ")
        }
        program.episodeTitle?.let { return it }
        return programFacts(program).takeIf { it.isNotEmpty() }
    }

    /** Guide data supplies the same facts for live sources without a catalog item. */
    fun programFacts(program: OnNowProgram): String =
        summaryFacts(program.summary, program.program).joinToString(" · ")

    fun summaryFacts(summary: TvProgramSummary?, program: TvProgram): List<String> = listOfNotNull(
        summary?.genres?.firstOrNull { it.isNotBlank() } ?: program.categories.firstOrNull { it.isNotBlank() },
        // Only a program read by itself has a date. In a list this is its year.
        programDate(summary, program, live = summary == null),
        summary?.contentRating?.takeIf { it.isNotBlank() } ?: program.rating?.takeIf { it.isNotBlank() },
    )

    /** Everything the details say of the program in short: all its genres, its date, rating and length. */
    fun detailFacts(selection: GuideSelection): List<String> {
        val program = selection.cell.program ?: return emptyList()
        val item = selection.item
        val summary = selection.cell.summary
        val genres = listOf(item?.genres, summary?.genres, program.categories).firstNotNullOfOrNull { names ->
            names?.filter { it.isNotBlank() }?.distinctBy { it.lowercase() }?.takeIf { it.isNotEmpty() }
        }
        return genres.orEmpty() + listOfNotNull(
            programDate(summary, program, live = selection.channel.mode == TvCapabilities.MODE_LIVE)
                ?: item?.year?.takeIf { it > 0 }?.toString(),
            listOf(item?.contentRating, summary?.contentRating, program.rating).firstOrNull { !it.isNullOrBlank() },
            runtime(item?.runtime?.takeIf { it > 0 } ?: summary?.runtime),
        )
    }

    /**
     * "Aired Jan 20, 2008" for an episode with its full date, a movie's release date, else the year. What a
     * guide dates on anything else [live] can be when it was made, so only the year of that is shown.
     */
    private fun programDate(summary: TvProgramSummary?, program: TvProgram, live: Boolean): String? {
        program.airDate?.let(::calendarDate)?.let { return resources.getString(R.string.detail_missing_aired, it) }
        if (!live || program.programKind == TvProgramKind.Movie) program.releaseDate?.let(::calendarDate)?.let { return it }
        return (summary?.year?.takeIf { it > 0 } ?: program.year)?.takeIf { it > 0 }?.toString()
    }

    private fun calendarDate(date: String): String? = runCatching { LocalDate.parse(date).format(calendarDay) }.getOrNull()

    /** "2:18 AM  Beyond Tomorrow": when the next program starts and what it is; says so when nothing follows. */
    fun upNext(next: OnNowProgram?): String =
        next?.let { time(it.startMs) + "  " + it.heading } ?: resources.getString(R.string.tv_onNow_nothingNext)

    /**
     * "Final, 8:00 PM" for a channel a search found by a program that starts
     * later, with its day when that is not today; null for any other channel.
     */
    fun upcomingMatch(channel: TvChannel, nowMs: Long): String? {
        val match = channel.matched?.takeIf { it.by == TvSearchMatch.BY_UPCOMING } ?: return null
        val title = match.programTitle?.takeIf { it.isNotBlank() } ?: return null
        val startMs = match.programStartAt?.let(::parseRfc3339ToEpochMillis) ?: return title
        val at = if (sameDay(startMs, nowMs)) time(startMs) else day(startMs) + " " + time(startMs)
        return resources.getString(R.string.tv_search_upcoming, title, at)
    }

    /** What an On Now entry without a program says: no listings, or nothing on. */
    fun nothingOn(entry: OnNowEntry): String =
        resources.getString(if (entry.noListing) R.string.tv_guide_noListings else R.string.tv_onNow_reason_noProgram)

    /** What TalkBack says for an On Now card: the channel, then what it shows and until when. */
    fun cardDescription(entry: OnNowEntry): String {
        if (entry.channel.cannotPlay) return channelSpoken(entry.channel) + ". " + resources.getString(R.string.tv_live_unplayable)
        val now = entry.now ?: return channelSpoken(entry.channel) + ". " + nothingOn(entry)
        val mark = now.program.mark(onAir = true)?.let { resources.getString(it.text) }
        val title = listOfNotNull(now.heading, mark, secondLine(now)).joinToString(", ")
        return channelSpoken(entry.channel) + ". " +
            resources.getString(R.string.tv_guide_spoken_onNow, title, time(now.startMs), time(now.endMs))
    }

    /** What a guide block shows as its title. */
    fun blockTitle(block: GuideBlock): String = block.single?.let(::cellTitle) ?: shortPrograms(block.shortPrograms)

    fun cellTitle(cell: GuideCell): String = when {
        cell.shortPrograms > 0 -> shortPrograms(cell.shortPrograms)
        cell.noListing -> resources.getString(R.string.tv_guide_noListings)
        else -> cell.program?.title?.takeIf { it.isNotBlank() } ?: resources.getString(R.string.tv_guide_nothingScheduled)
    }

    private fun shortPrograms(count: Int): String = resources.getQuantityString(R.plurals.tv_guide_shortPrograms, count, count)

    /**
     * What TalkBack says for a guide cell: the channel, then the title and
     * its times, with "on now" for what the channel shows at [nowMs].
     */
    fun cellDescription(channel: TvChannel, block: GuideBlock, nowMs: Long): String {
        val single = block.single
        // A single program can extend beyond either edge of the visible grid.
        val (startMs, endMs) = single?.let(::programBounds) ?: (block.startMs to block.endMs)
        val start = time(startMs)
        val end = time(endMs)
        val onNow = block.startMs <= nowMs && nowMs < block.endMs
        val what = when {
            single != null && single.program == null && !single.noListing ->
                resources.getString(R.string.tv_guide_spoken_nothingScheduled, start, end)
            else -> {
                val mark = single?.program?.mark(onNow)?.let { resources.getString(it.text) }
                val title = listOfNotNull(blockTitle(block), mark, single?.program?.let(::episodeLine)).joinToString(", ")
                resources.getString(
                    if (onNow && single?.noListing != true) R.string.tv_guide_spoken_onNow else R.string.tv_guide_spoken_program,
                    title, start, end,
                )
            }
        }
        return channelSpoken(channel) + ". " + what
    }

    /** What TalkBack says for a channel: "Channel 8 Series Marathon", and "Favorite" when it is one. */
    fun channelSpoken(channel: TvChannel): String = listOfNotNull(
        resources.getString(R.string.tv_guide_spoken_channel, channelName(channel)),
        resources.getString(R.string.tv_guide_spoken_favorite).takeIf { channel.favorite },
    ).joinToString(", ")

    companion object {
        /** A channel's number and name; the number is a display string and can be absent. */
        fun channelName(channel: TvChannel): String =
            listOfNotNull(channel.number?.takeIf { it.isNotBlank() }, channel.name).joinToString(" ")

        /**
         * The zone Live TV shows times in: the one the profile picked, when
         * this device knows it, else the device's own.
         */
        fun zoneFor(chosen: String?): ZoneId =
            chosen?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
    }
}

@Composable
fun rememberLiveTvFormat(chosenTimeZone: String?, offsets: TvUtcOffsets = TvUtcOffsets.None): LiveTvFormat {
    val resources = LocalContext.current.resources
    val locale = currentFormatLocale()
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    return remember(chosenTimeZone, offsets, locale, resources, configuration) {
        LiveTvFormat(resources, LiveTvFormat.zoneFor(chosenTimeZone), locale, chosenTimeZone, offsets)
    }
}

/** The cell of [block] details open for: the program on at [nowMs] when the block holds it, else its first. */
fun GuideBlock.detailCell(nowMs: Long): GuideCell = cellAt(nowMs)
