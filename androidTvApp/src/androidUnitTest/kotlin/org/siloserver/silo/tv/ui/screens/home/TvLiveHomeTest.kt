package org.siloserver.silo.tv.ui.screens.home

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.siloserver.silo.livetv.LiveTvHomeRow
import org.siloserver.silo.livetv.OnNow
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvHomeRow
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.offersExploreAll
import org.siloserver.silo.tv.ui.components.TvMarqueeContent
import org.siloserver.silo.tv.ui.components.TvHeroFactToken
import org.siloserver.silo.tv.ui.components.TvRowStyle
import org.siloserver.silo.tv.ui.components.focusedSectionIndex
import org.siloserver.silo.tv.ui.components.liveExplorePreview
import org.siloserver.silo.tv.ui.components.tvCardReturnTarget
import org.siloserver.silo.tv.ui.focus.TvExploreAllItemId
import org.siloserver.silo.tv.ui.focus.TvReturnResolution
import org.siloserver.silo.tv.ui.focus.resolveTvReturnTarget
import org.siloserver.silo.tv.ui.focus.toTvReturnSections
import org.siloserver.silo.tv.ui.shell.TvLiveNavigation

class TvLiveHomeTest {
    private val catalog = listOf(
        ResolvedSection("movies", "recent", "Movies"),
        ResolvedSection("series", "recent", "Series"),
    )

    private fun row(id: String, title: String = "", entries: List<OnNowEntry> = listOf(
        OnNowEntry(TvChannel("harbor", "Harbor", number = "1"), null, null),
        OnNowEntry(TvChannel("lantern", "Lantern", number = "1"), null, null),
    )) = LiveTvHomeRow(
        TvHomeRow(id, "favorites", itemLimit = 4, available = true, hidden = false, title = title),
        OnNow(entries, "test", 0),
    )

    @Test
    fun keepsServerPlacementAndStationIdentityWhenDisplayNumbersRepeat() {
        val sections = catalog.withLiveRows(
            mapOf(null to listOf(row("top")), "movies" to listOf(row("favorites", "My stations"))),
            "On Now", "Off air",
        )
        assertEquals(listOf("On Now", "Movies", "My stations", "Series"), sections.map { it.title })
        val top = sections.first()
        assertTrue(top.offersExploreAll)
        assertEquals(2, top.items.distinctBy { it.contentId }.size)
        assertTrue(top.items.all { it.contentId.startsWith(LIVE_HOME_PREFIX) && it.title.endsWith("Off air") })
        assertEquals(TvRowStyle.Backdrop, top.tvHomeRowStyle())
        val previews = top.items.map { TvMarqueeContent.from(it, top.title, top.id) }
        assertEquals(listOf("Off air", "Off air"), previews.map { it.title })
        assertEquals(listOf("1 Harbor", "1 Lantern"), previews.map { (it.metaParts.first() as TvHeroFactToken.TextToken).value })
    }

    @Test
    fun lateOnNowInsertionKeepsTheFocusedRowDistinctFromItsNewNeighbor() {
        val updated = catalog.withLiveRows(mapOf(null to listOf(row("top"))), "On Now", "Off air")
        val previous = catalog.focusedSectionIndex("movies", 0)
        assertEquals(0, previous)
        val moved = updated.focusedSectionIndex("movies", previous)
        assertEquals(1, moved)
        assertEquals(0, updated.focusedSectionIndex(updated.first().id, moved))
        assertEquals(0, catalog.focusedSectionIndex(updated.first().id, 0))
        assertEquals(-1, emptyList<ResolvedSection>().focusedSectionIndex("movies", 0))
    }

    @Test
    fun returningBeforeHomeRefreshRestoresTheExactStationOrExploreAllInItsOwnRow() {
        val navigation = TvLiveNavigation()
        val rows = listOf(row("top"), row("favorites"))
        val favorites = rows.last()
        val station = favorites.onNow.items.last()
        val before = catalog.withLiveRows(mapOf(null to rows), "On Now", "Off air")
        val launchRow = before[1]
        for (request in listOf(
            TvLiveNavigation.HomeRequest(favorites.row, watchId = station.channel.id),
            TvLiveNavigation.HomeRequest(favorites.row, details = station),
            TvLiveNavigation.HomeRequest(favorites.row),
        )) {
            val explore = request.watchId == null && request.details == null
            val target = launchRow.tvCardReturnTarget(1, if (explore) null else launchRow.items[1].contentId)
            navigation.openFromHome(request, rows, generation = 4)
            navigation.homeRequest = null // The guide consumed the request.
            val returned = catalog.withLiveRows(mapOf(null to navigation.takeHomeRows(4)), "On Now", "Off air")
            val expectedId = if (explore) TvExploreAllItemId else "live-tv:lantern"
            assertEquals(
                TvReturnResolution.Exact(1, if (explore) 2 else 1, "live-tv:favorites", expectedId),
                resolveTvReturnTarget(target, returned.toTvReturnSections { it.offersExploreAll }),
            )
            assertTrue(navigation.takeHomeRows(4).isEmpty())
        }
        navigation.openFromHome(TvLiveNavigation.HomeRequest(favorites.row), rows, generation = 4)
        assertTrue(navigation.takeHomeRows(5).isEmpty())
    }

    @Test
    fun exploreAllKeepsTheSameStationsCurrentProgramAfterAReorder() {
        val before = catalog.withLiveRows(mapOf(null to listOf(row("favorites"), row("top"))), "On Now", "Off air")
        val source = before.first()
        val id = TvMarqueeContent.from(source.items.last(), source.title, source.id).id
        val changed = source.items.last().copy(title = "Evening update")
        val reordered = source.copy(items = listOf(changed, source.items.first()))
        assertEquals(changed, reordered.liveExplorePreview(id))
        assertEquals(null, before[1].liveExplorePreview(id)) // Same station in another row.
        assertEquals(null, source.copy(items = source.items.take(1)).liveExplorePreview(id))
    }

    @Test
    fun absentOrEmptyLineupsDoNotLeaveFocusableRows() {
        assertEquals(catalog, catalog.withLiveRows(emptyMap(), "On Now", "Off air"))
        val empty = row("empty", entries = emptyList())
        assertEquals(catalog, catalog.withLiveRows(mapOf(null to listOf(empty)), "On Now", "Off air"))
    }
}
