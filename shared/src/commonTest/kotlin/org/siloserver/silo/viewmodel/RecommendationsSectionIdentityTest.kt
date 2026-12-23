package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.recommendation.DiscoverRow
import org.siloserver.silo.model.section.SectionItem
import kotlin.test.Test
import kotlin.test.assertEquals

class RecommendationsSectionIdentityTest {
    /**
     * `discoverRowSectionKey` returns an empty kind for row types it does not
     * recognise, and both identity fields are `omitempty`, so unrecognised rows
     * — and every row from a server predating `section_kind` — fall back to
     * type+label. Section IDs key a LazyColumn, where a duplicate is a crash,
     * so collisions must resolve rather than propagate.
     */
    @Test
    fun collidingSectionIdentitiesStayUniqueForLazyListKeys() {
        val keyless = { contentId: String ->
            DiscoverRow(
                type = "server_row_this_client_does_not_know",
                label = "Handpicked",
                items = listOf(SectionItem(contentId = contentId, type = "movie", title = contentId)),
            )
        }

        val ids = listOf(keyless("movie-a"), keyless("movie-b"), keyless("movie-c"))
            .toResolvedSections()
            .map { it.id }

        assertEquals(3, ids.size)
        assertEquals(ids.size, ids.toSet().size, "section ids must be unique: $ids")
    }

    /**
     * The regression that motivated the singleton allowlist. Identifying a row
     * by a bare kind is only sound for kinds that appear at most once. A
     * repeatable kind arriving without a key must NOT collapse onto one id,
     * because [toResolvedSections] resolves duplicate ids by dropping rows —
     * the second section would disappear from the feed entirely.
     */
    @Test
    fun repeatableKindsWithoutKeysDoNotCollapseIntoOneSection() {
        val sections = listOf(
            row("cluster", "Because you enjoy Drama", "cluster", null, "movie-a"),
            row("cluster", "Because you enjoy Comedy", "cluster", null, "movie-b"),
        ).toResolvedSections()

        assertEquals(2, sections.size, "keyless repeatable rows must both survive")
        val ids = sections.map { it.id }
        assertEquals(ids.size, ids.toSet().size, "section ids must be unique: $ids")
    }

    private fun row(
        type: String,
        label: String,
        sectionKind: String,
        sectionKey: String? = null,
        contentId: String,
    ) = DiscoverRow(
        type = type,
        label = label,
        sectionKind = sectionKind,
        sectionKey = sectionKey,
        items = listOf(
            SectionItem(
                contentId = contentId,
                type = "movie",
                title = contentId,
            ),
        ),
    )
}
