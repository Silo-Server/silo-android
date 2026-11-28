package org.siloserver.silo.model.catalog

import org.siloserver.silo.common.i18n.SharedPlural
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText

/**
 * A season list row whose one video plays several consecutive episodes
 * (a file named S12E15-E16). The server lists it once, as its first episode,
 * and names the later ones in [EpisodeListItem.spannedEpisodes]. Matches the
 * web app's episodeRange.ts.
 */
object EpisodeRange {
    /** One episode of a multi-episode video, the row's own first. */
    data class Part(
        val contentId: String,
        val episodeNumber: Int,
        val title: String?,
        val overview: String?,
    )

    /** The last episode number [row] plays (S01E02-E03 gives 3), or null for a single episode. */
    fun end(row: EpisodeListItem): Int? = row.episodeNumberEnd?.takeIf { it > row.episodeNumber }

    /** Whether [row]'s video plays more than one episode. */
    fun isMultiEpisode(row: EpisodeListItem): Boolean = end(row) != null

    /** How many episodes [row] plays: 1 for a single episode. */
    fun count(row: EpisodeListItem): Int = 1 + row.spannedEpisodes.size

    /** [count] for a multi-episode row, the "2 episodes" tag it shows; null for a single episode. */
    fun countOrNull(row: EpisodeListItem): Int? = count(row).takeIf { isMultiEpisode(row) }

    /** Every episode [row]'s video plays, in order, starting with the row itself. */
    fun parts(row: EpisodeListItem): List<Part> =
        listOf(Part(row.contentId, row.episodeNumber, row.title, row.overview)) +
            row.spannedEpisodes.map { Part(it.contentId, it.episodeNumber, it.title, it.overview) }

    /** The row in [rows] whose video also plays [contentId], when that episode is folded into another. */
    fun anchorOf(rows: List<EpisodeListItem>, contentId: String?): EpisodeListItem? =
        contentId?.let { id -> rows.firstOrNull { row -> row.spannedEpisodes.any { it.contentId == id } } }

    /**
     * The row [contentId] shows: its own row in [rows], or when it is folded
     * into another row's video, its [foldedRow]. Null when [rows] has neither.
     */
    fun rowFor(rows: List<EpisodeListItem>, contentId: String?): EpisodeListItem? =
        rows.firstOrNull { it.contentId == contentId } ?: foldedRow(rows, contentId)

    /**
     * The episode [contentId] folded into a row of [rows], as a single-episode
     * row of its own: its number, title and description, with its video's
     * still, runtime and watch state. It has no air date: the anchor's is the
     * first episode's. Null unless it is folded into one.
     */
    fun foldedRow(rows: List<EpisodeListItem>, contentId: String?): EpisodeListItem? =
        anchorOf(rows, contentId)?.let { foldedRow(it, contentId) }

    /** [foldedRow] for an [anchor] already found with [anchorOf]; null unless [contentId] is one of its later episodes. */
    fun foldedRow(anchor: EpisodeListItem, contentId: String?): EpisodeListItem? {
        val part = anchor.spannedEpisodes.firstOrNull { it.contentId == contentId } ?: return null
        return anchor.copy(
            contentId = part.contentId,
            episodeNumber = part.episodeNumber,
            title = part.title,
            overview = part.overview,
            airDate = null,
            episodeNumberEnd = null,
            spannedEpisodes = emptyList(),
            pendingTranslationLanguage = null,
            machineTranslatedFields = emptyList(),
        )
    }

    // A trailing part number: "Name (2)", "Name, Part 2", "Name: Part 2",
    // "Name - Part 2". Metadata providers title the halves of a two-parter this way.
    private val PartSuffix = Regex("""^(.*?)(?:\s*\(\d+\)|[\s,:–-]+Part\s+\d+)\s*$""", RegexOption.IGNORE_CASE)

    /**
     * The title a multi-episode row shows. Parts named "Name (1)", "Name (2)"
     * (or "Name, Part 1") show their shared name once; numbered parts with
     * other names drop their numbers and are joined with " / ", as are parts
     * without numbers (kept as given). Untitled parts are left out.
     */
    fun combinedTitle(row: EpisodeListItem): String {
        val titles = (listOf(row.title) + row.spannedEpisodes.map { it.title })
            .map { it?.trim().orEmpty() }
            .filter { it.isNotEmpty() }
        if (titles.size <= 1) return titles.firstOrNull().orEmpty()
        val bases = titles.map { PartSuffix.find(it)?.groupValues?.get(1)?.trim().orEmpty() }
        if (bases.any { it.isEmpty() }) return titles.joinToString(" / ")
        return if (bases.all { it == bases.first() }) bases.first() else bases.joinToString(" / ")
    }

    /**
     * Whether [row]'s episodes have different descriptions, so its page offers
     * a tab per episode. When they share one, or none has one, the page shows
     * the first episode's description alone.
     */
    fun partsDiffer(row: EpisodeListItem): Boolean {
        val first = row.overview?.trim().orEmpty()
        return row.spannedEpisodes.any { it.overview?.trim().orEmpty() != first }
    }

    /**
     * The episode tabs [row]'s page offers, with [selectedIndex] kept to one
     * of them: one per episode when [row] plays several whose descriptions
     * differ ([partsDiffer]). Null otherwise, and while spoiler protection
     * [hidesOverview], since the tabs only swap descriptions.
     */
    fun partTabs(row: EpisodeListItem?, hidesOverview: Boolean, selectedIndex: Int): PartTabs? {
        if (row == null || hidesOverview || !isMultiEpisode(row) || !partsDiffer(row)) return null
        val parts = parts(row)
        return PartTabs(parts, selectedIndex.takeIf { it in parts.indices } ?: 0)
    }

    /** A multi-episode page's episode tabs; see [partTabs]. */
    data class PartTabs(val parts: List<Part>, val selectedIndex: Int) {
        val selected: Part get() = parts[selectedIndex]

        /**
         * The description shown under the tabs: [rowOverview] (the row's own,
         * however it was loaded) on the first tab, a later episode's own past it.
         */
        fun overview(rowOverview: String?): String? =
            if (selectedIndex > 0) selected.overview?.takeIf { it.isNotBlank() } else rowOverview
    }

    /** "Season 1, Episodes 4 to 5", how a screen reader says a range code. */
    fun spoken(seasonNumber: Int, startEpisode: Int, endEpisode: Int): UiText =
        UiText.Key(
            SharedString.EpisodeRangeSpoken,
            listOf(UiText.Number(seasonNumber), UiText.Number(startEpisode), UiText.Number(endEpisode)),
        )

    /** [spoken] for [row], or null for a single episode. */
    fun spoken(row: EpisodeListItem): UiText? = end(row)?.let { spoken(row.seasonNumber, row.episodeNumber, it) }

    /** "2 episodes", the tag on a multi-episode row. */
    fun countText(count: Int): UiText = UiText.Plural(SharedPlural.EpisodeRangeCount, count)

    /** "E5", an episode tab. */
    fun partCode(episodeNumber: Int): UiText =
        UiText.Key(SharedString.EpisodePartCode, listOf(UiText.Raw(episodeNumber.toString())))

    /** "Episode 5, World War Three", how a screen reader says an episode tab. */
    fun partSpoken(part: Part): UiText =
        UiText.Key(SharedString.EpisodePartSpoken, listOf(UiText.Number(part.episodeNumber), isolated(part.title?.trim().orEmpty())))

    /**
     * "Part of S12·E15–E16 · Of Course He's Dead", the link on a folded
     * episode's page; [spoken] words the code for a screen reader.
     */
    fun partOf(anchor: EpisodeListItem, spoken: Boolean = false): UiText {
        val end = end(anchor) ?: anchor.episodeNumber
        val code = if (spoken) {
            spoken(anchor.seasonNumber, anchor.episodeNumber, end)
        } else {
            EpisodeLabel.code(anchor.seasonNumber, anchor.episodeNumber, EpisodeCodeStyle.Dotted, end)
        }
        return UiText.Key(SharedString.EpisodePartOf, listOf(code, isolated(combinedTitle(anchor))))
    }

    /**
     * [title] in Unicode isolates (FSI…PDI) where it is joined to a code, so
     * a right-to-left title cannot reorder the code and separator beside it
     * in any interface, while the sentence keeps its own direction. A title
     * shown alone stays as it is.
     */
    private fun isolated(title: String): String = if (title.isEmpty()) title else "\u2068$title\u2069"
}
