package org.siloserver.silo.model.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText

class EpisodeRangeTest {
    private fun row(title: String?, vararg parts: Pair<String?, String?>, overview: String? = null) =
        EpisodeListItem(
            contentId = "e1",
            seasonNumber = 1,
            episodeNumber = 1,
            title = title,
            overview = overview,
            episodeNumberEnd = if (parts.isEmpty()) null else 1 + parts.size,
            spannedEpisodes = parts.mapIndexed { index, (partTitle, partOverview) ->
                SpannedEpisode("e${index + 2}", index + 2, partTitle, partOverview)
            },
        )

    @Test fun tabsShowOnlyWhenTheEpisodesDescriptionsDiffer() {
        assertTrue(EpisodeRange.partsDiffer(row("A", "B" to "Second", overview = "First")))
        assertFalse(EpisodeRange.partsDiffer(row("A", "B" to " Same ", overview = "Same")))
        assertFalse(EpisodeRange.partsDiffer(row("A", "B" to null, overview = "")))
        assertFalse(EpisodeRange.partsDiffer(row("A", overview = "Only")))
    }

    @Test fun aFoldedEpisodeIsFoundInItsAnchorsRowAndShownAsASingleEpisode() {
        val anchor = row("Of Course He's Dead (1)", "Of Course He's Dead (2)" to "Same").copy(
            contentId = "e15", episodeNumber = 15, episodeNumberEnd = 16, runtime = 25, airDate = "2026-01-05",
            spannedEpisodes = listOf(SpannedEpisode("e16", 16, "Of Course He's Dead (2)", "Same")),
        )
        val rows = listOf(EpisodeListItem("e14", 1, 14), anchor)
        assertEquals(anchor, EpisodeRange.anchorOf(rows, "e16"))
        val folded = EpisodeRange.foldedRow(rows, "e16")!!
        assertEquals("e16", folded.contentId)
        assertEquals(16, folded.episodeNumber)
        assertEquals("Of Course He's Dead (2)", folded.title)
        assertEquals(25, folded.runtime)
        assertNull(folded.airDate, "the anchor's air date is its first episode's")
        assertFalse(EpisodeRange.isMultiEpisode(folded))
        assertEquals(null, EpisodeRange.foldedRow(rows, "e14"))
    }

    @Test fun aRowFoundByIdIsItsOwnOrTheFoldedEpisodesView() {
        val anchor = row("A", "B" to null)
        val rows = listOf(anchor)
        assertEquals(anchor, EpisodeRange.rowFor(rows, "e1"))
        assertEquals("e2", EpisodeRange.rowFor(rows, "e2")?.contentId)
        assertNull(EpisodeRange.rowFor(rows, "e9"))
        assertNull(EpisodeRange.rowFor(rows, null))
    }

    @Test fun onlyAMultiEpisodeRowCountsItsEpisodes() {
        assertEquals(2, EpisodeRange.countOrNull(row("A", "B" to null)))
        assertNull(EpisodeRange.countOrNull(row("A")))
    }

    @Test fun episodeTabsShowEachEpisodesDescriptionAndKeepTheSelectionInRange() {
        val twoPart = row("A", "B" to "Second", overview = "First")
        val first = EpisodeRange.partTabs(twoPart, hidesOverview = false, selectedIndex = 0)!!
        assertEquals(listOf(1, 2), first.parts.map { it.episodeNumber })
        // The first tab keeps the row's description as the page loaded it.
        assertEquals("Loaded", first.overview("Loaded"))
        val second = EpisodeRange.partTabs(twoPart, hidesOverview = false, selectedIndex = 1)!!
        assertEquals("Second", second.overview("Loaded"))
        // A selection left over from a longer row falls back to the first tab.
        assertEquals(0, EpisodeRange.partTabs(twoPart, hidesOverview = false, selectedIndex = 5)!!.selectedIndex)
        assertNull(EpisodeRange.partTabs(twoPart, hidesOverview = true, selectedIndex = 0))
        assertNull(EpisodeRange.partTabs(row("A", "B" to "Same", overview = "Same"), hidesOverview = false, selectedIndex = 0))
        assertNull(EpisodeRange.partTabs(row("A", overview = "Only"), hidesOverview = false, selectedIndex = 0))
        assertNull(EpisodeRange.partTabs(null, hidesOverview = false, selectedIndex = 0))
    }

    @Test fun eachTabAndFoldedRowUsesItsOwnMachineTranslationProvenance() {
        val anchor = EpisodeListItem(
            contentId = "e1",
            seasonNumber = 1,
            episodeNumber = 1,
            title = "One",
            overview = "Provider first",
            episodeNumberEnd = 3,
            spannedEpisodes = listOf(
                SpannedEpisode("e2", 2, "Two", "AI second", listOf("overview")),
                SpannedEpisode("e3", 3, "Three", "", listOf("overview")),
            ),
        )
        val firstTab = EpisodeRange.partTabs(anchor, hidesOverview = false, selectedIndex = 0)!!
        assertFalse(firstTab.isMachineTranslated(rowMachineTranslated = false))
        assertTrue(firstTab.isMachineTranslated(rowMachineTranslated = true))

        val secondTab = EpisodeRange.partTabs(anchor, hidesOverview = false, selectedIndex = 1)!!
        assertTrue(secondTab.isMachineTranslated(rowMachineTranslated = false))

        // Blank overview shows no AI label even when flagged.
        val thirdTab = EpisodeRange.partTabs(anchor, hidesOverview = false, selectedIndex = 2)!!
        assertFalse(thirdTab.isMachineTranslated(rowMachineTranslated = true))

        val folded = EpisodeRange.foldedRow(anchor, "e2")!!
        assertEquals(listOf("overview"), folded.machineTranslatedFields)
    }

    @Test fun aMultiEpisodeRowsCodeNamesItsRangeInEachSpelling() {
        val twoPart = row("A", "B" to null).copy(episodeNumber = 4, episodeNumberEnd = 5)
        assertEquals(
            UiText.Key(SharedString.EpisodeRangeTag, listOf(UiText.Raw("01"), UiText.Raw("04"), UiText.Raw("05"))),
            EpisodeLabel.code(twoPart),
        )
        assertEquals(
            UiText.Key(SharedString.EpisodeRangeCode, listOf(UiText.Raw("1"), UiText.Raw("4"), UiText.Raw("5"))),
            EpisodeLabel.code(twoPart, EpisodeCodeStyle.Dotted),
        )
        assertEquals(
            UiText.Key(SharedString.EpisodeTag, listOf(UiText.Raw("01"), UiText.Raw("04"))),
            EpisodeLabel.code(twoPart.copy(episodeNumberEnd = null, spannedEpisodes = emptyList())),
        )
    }

    @Test fun aTitleJoinedToARangeCodeOrSpokenLabelIsIsolated() {
        val twoPart = row(" שלום (1) ", "שלום (2)" to null).copy(seasonNumber = 12, episodeNumber = 15, episodeNumberEnd = 16)
        // The link names the video by its first episode's own title.
        assertEquals(
            UiText.Key(
                SharedString.EpisodePartOf,
                listOf(EpisodeLabel.code(12, 15, EpisodeCodeStyle.Dotted, 16), "\u2068שלום (1)\u2069"),
            ),
            EpisodeRange.partOf(twoPart),
        )
        assertEquals(
            UiText.Key(SharedString.EpisodePartSpoken, listOf(UiText.Number(5), "\u2068World War Three\u2069")),
            EpisodeRange.partSpoken(EpisodeRange.Part("e5", 5, " World War Three ", null)),
        )
        assertEquals(
            UiText.Key(SharedString.EpisodePartSpoken, listOf(UiText.Number(5), "")),
            EpisodeRange.partSpoken(EpisodeRange.Part("e5", 5, null, null)),
        )
    }
}
