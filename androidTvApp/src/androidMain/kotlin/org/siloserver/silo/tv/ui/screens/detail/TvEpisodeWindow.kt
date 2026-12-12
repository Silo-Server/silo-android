package org.siloserver.silo.tv.ui.screens.detail

import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.sortedForDisplay

/** A bounded cache; missing seasons never silently join two nonadjacent episode runs. */
internal class TvEpisodeWindow {
    private val pages = mutableMapOf<Int, List<EpisodeListItem>>()

    fun get(season: Int): List<EpisodeListItem>? = pages[season]

    fun put(season: Int, episodes: List<EpisodeListItem>) {
        pages[season] = episodes.sortedBy { it.episodeNumber }
    }

    /** Rewrites cached pages in place: one season, or every season when [season] is null. */
    fun mapEpisodes(season: Int?, transform: (EpisodeListItem) -> EpisodeListItem) {
        pages.replaceAll { number, episodes ->
            if (season == null || number == season) episodes.map(transform) else episodes
        }
    }

    fun orderedSeasons(seasons: List<Season>): List<Int> =
        seasons.sortedForDisplay().map { it.seasonNumber }.distinct()

    fun retainNear(seasons: List<Season>, selected: Int) {
        val order = orderedSeasons(seasons)
        val index = order.indexOf(selected)
        if (index < 0) return
        val keep = pages.keys.filter { pages[it].orEmpty().isNotEmpty() }
            .sortedBy { kotlin.math.abs(order.indexOf(it) - index) }.take(5).toSet()
        pages.keys.removeAll { pages[it].orEmpty().isNotEmpty() && it !in keep }
    }

    fun snapshot(seasons: List<Season>, selected: Int): EpisodeWindowSnapshot {
        val order = orderedSeasons(seasons)
        val index = order.indexOf(selected)
        if (index < 0 || selected !in pages) return EpisodeWindowSnapshot()
        var first = index
        var last = index
        while (first > 0 && order[first - 1] in pages) first--
        while (last < order.lastIndex && order[last + 1] in pages) last++
        return EpisodeWindowSnapshot(
            episodes = order.subList(first, last + 1).flatMap { pages.getValue(it) }
                .distinctBy { it.contentId },
            previousSeason = order.getOrNull(first - 1),
            nextSeason = order.getOrNull(last + 1),
        )
    }
}

internal data class EpisodeWindowSnapshot(
    val episodes: List<EpisodeListItem> = emptyList(),
    val previousSeason: Int? = null,
    val nextSeason: Int? = null,
)

data class TvEpisodeCarouselJump(
    val contentId: String,
    val revision: Int,
    val requestFocus: Boolean = false,
    /** Set when crossing a season edge: +1 forward, -1 backward, 0 otherwise. */
    val direction: Int = 0,
)

/**
 * The jump the rail last landed. Focusing its landing clears the published
 * jump, yet a season's gap cards can arrive after its episodes: the rail
 * keeps a season-edge jump that landed on an episode while the viewer stays
 * there, so a leading (or trailing) gap that shows up later still gets the
 * landing. Once the viewer has been on the landing and moved off it, the
 * jump is spent, even if they come back.
 */
internal class TvEpisodeJumpLanding {
    private var jump: TvEpisodeCarouselJump? = null
    private var key: String? = null
    /** Focus reached the landing; until then a re-landing still takes it. */
    private var reached = false
    /** The viewer reached the landing and then moved off it. */
    private var left = false

    /**
     * A rail card gained focus. Called from each focus change rather than
     * after a composition, so a move away and back between frames still
     * counts as leaving.
     */
    fun focused(cardKey: String) {
        val landing = key ?: return
        if (cardKey == landing) reached = true else if (reached) left = true
    }

    /**
     * The jump to land: [published], else the last edge jump while the viewer
     * is still on the episode it landed on.
     */
    fun active(published: TvEpisodeCarouselJump?, rememberedKey: String?): TvEpisodeCarouselJump? =
        published ?: jump?.takeIf { it.direction != 0 && keepsLanding(it, rememberedKey) }

    /**
     * Lands [jump] on [targetKey]. Null when there is nothing to do: it
     * already landed there, or it is spent. Otherwise whether to take focus:
     * a re-landing takes it only while the rail still holds it on the
     * landing (or focus is still on its way there), so a viewer who went up
     * to the hero is never pulled back.
     */
    fun land(jump: TvEpisodeCarouselJump, targetKey: String, rememberedKey: String?, focusedKey: String?): Boolean? {
        val relanding = jump == this.jump
        if (relanding && (targetKey == key || !keepsLanding(jump, rememberedKey))) return null
        val holdsFocus = !relanding || !reached || focusedKey == key
        this.jump = jump
        key = targetKey
        reached = focusedKey == targetKey
        left = false
        return jump.requestFocus && holdsFocus
    }

    /**
     * Only a landing on the jump's own episode moves for late gaps; a landing
     * already on a gap, stack or fold card stays put, even when unfolding a
     * stack changes which card is the season's edge. A re-landing on a late
     * gap stays active until focus reaches it, so the rail doesn't cancel its
     * focus request on the next frame.
     */
    private fun keepsLanding(jump: TvEpisodeCarouselJump, rememberedKey: String?): Boolean =
        !left && rememberedKey == key && (key == jump.contentId || !reached)
}
