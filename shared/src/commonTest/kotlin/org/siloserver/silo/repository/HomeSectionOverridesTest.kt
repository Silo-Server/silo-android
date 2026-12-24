package org.siloserver.silo.repository

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.SectionOverride
import kotlin.test.Test
import kotlin.test.assertEquals

class HomeSectionOverridesTest {
    private val config = JsonObject(mapOf("genre" to JsonPrimitive("drama")))
    private val renamed = SectionOverride(
        id = "ov-recent", sectionId = "recent", position = 0, hidden = false,
        title = "New this week", featured = true, itemLimit = 12, config = config,
    )
    private val custom = SectionOverride(
        id = "ov-custom", position = 1, isUserAdded = true,
        userSectionType = "hidden_gems", userTitle = "Gems", userConfig = JsonObject(emptyMap()),
    )
    private val removed = SectionOverride(id = "ov-gone", sectionId = "gone", position = 4, removed = true)

    private fun row(id: String, hidden: Boolean = false, isCustom: Boolean = false) =
        ProfileSectionSetting(id = id, title = id, hidden = hidden, isCustom = isCustom)

    @Test
    fun reorderKeepsRenamesAddedAndRemovedRowsAndWritesEveryPosition() {
        val ids = ArrayDeque(listOf("new-1"))
        val built = buildHomeSectionOverrides(
            rows = listOf(row("continue", hidden = true), row("ov-custom", isCustom = true), row("recent")),
            saved = listOf(renamed, custom, removed),
            targetIds = setOf("continue", "ov-custom", "recent"), reorder = true,
            newId = { ids.removeFirst() },
        )

        assertEquals(
            listOf(
                removed,
                SectionOverride(id = "new-1", sectionId = "continue", position = 0, hidden = true),
                custom.copy(position = 1, hidden = false),
                renamed.copy(position = 2, hidden = false),
            ),
            built,
        )
    }

    // Until the profile orders its Home itself, rows keep following the
    // admin's order, so a visibility change must not pin any position.
    @Test
    fun hidingARowOnAFreshProfileWritesNoPositionsAndOnlyThatRow() {
        val built = buildHomeSectionOverrides(
            rows = listOf(row("recent"), row("continue", hidden = true), row("trending")),
            saved = emptyList(),
            targetIds = setOf("continue"), reorder = false,
            newId = { "new" },
        )

        assertEquals(listOf(SectionOverride(id = "new", sectionId = "continue", hidden = true)), built)
    }

    @Test
    fun unpinningACollectionLeavesEveryOtherSavedRowAlone() {
        val pinned = JsonObject(mapOf("library_collection_id" to JsonPrimitive("c1")))
        // The server shows the personal collection of a row that names both kinds, so this isn't c1's row.
        val personal = JsonObject(pinned + ("user_collection_id" to JsonPrimitive("u1")))
        fun collectionRow(id: String, config: JsonObject, isCustom: Boolean) =
            row(id, isCustom = isCustom).copy(sectionType = "collection", config = config)
        fun added(id: String, config: JsonObject) =
            SectionOverride(id = id, isUserAdded = true, userSectionType = "collection", userConfig = config)

        assertEquals(
            CollectionPinChange(
                listOf(renamed, custom, added("ov-personal", personal), SectionOverride(id = "new", sectionId = "films", hidden = true)),
                listOf("ov-pin", "films"),
            ),
            collectionPinChange(
                PinnableCollection("c1", isUserCollection = false), "Films", pinned = false,
                rows = listOf(
                    row("recent"), row("ov-custom", isCustom = true),
                    collectionRow("ov-personal", personal, isCustom = true), collectionRow("ov-pin", pinned, isCustom = true),
                    collectionRow("films", pinned, isCustom = false),
                ),
                saved = listOf(renamed, custom, added("ov-personal", personal), added("ov-pin", pinned)),
                newId = { "new" }, scopedReplace = false,
            ),
        )
    }
}
