package org.siloserver.silo.repository

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.SectionOverride

/** Recomputing display metadata does not change a profile's row choices. */
internal fun List<ProfileSectionSetting>.sameHomeLayout(other: List<ProfileSectionSetting>): Boolean =
    map { it.rowKey() to it.hidden } == other.map { it.rowKey() to it.hidden }

/** Only the choices made in this editor since its last confirmed save. */
internal data class HomeSectionEdit(
    val order: List<String>? = null,
    val hidden: Map<String, Boolean> = emptyMap(),
) {
    val targetIds = order.orEmpty().toSet() + hidden.keys

    fun followedBy(next: HomeSectionEdit) = HomeSectionEdit(next.order ?: order, hidden + next.hidden)

    fun matches(rows: List<ProfileSectionSetting>): Boolean {
        val byId = rows.associateBy { it.id }
        return hidden.all { (id, value) -> byId[id]?.hidden == value } &&
            (order == null || rows.map { it.id }.filter { it in order } == order)
    }

    /** A move assigns absolute positions. A changed list needs a fresh user choice. */
    fun applyTo(
        current: List<ProfileSectionSetting>,
        edited: List<ProfileSectionSetting>,
    ): List<ProfileSectionSetting>? {
        val byId = current.associateBy { it.id }
        val original = edited.associateBy { it.id }
        if (targetIds.any { byId[it] == null || byId[it]?.isCustom != original[it]?.isCustom }) return null
        if (order != null) {
            val ids = current.map { it.id }
            if (ids.size != order.size || (ids != order && ids != edited.map { it.id })) return null
        }
        val rows = order?.mapIndexed { index, id -> byId.getValue(id).copy(position = index) } ?: current
        return rows.map { row -> hidden[row.id]?.let { row.copy(hidden = it) } ?: row }
    }
}

/**
 * A visibility change keeps the exact saved position, even when positions
 * are sparse. Only a deliberate reorder writes new positions. Scoped saves
 * name just the affected rows. Older servers need all other overrides back
 * unchanged, including those the editor could not see.
 */
fun buildHomeSectionOverrides(
    rows: List<ProfileSectionSetting>,
    saved: List<SectionOverride>,
    targetIds: Set<String>,
    reorder: Boolean,
    newId: () -> String,
    scopedReplace: Boolean = false,
): List<SectionOverride> {
    // The server resolves the last saved override for a section, so that is
    // the one a row keeps.
    val savedByRow = LinkedHashMap<String, SectionOverride>()
    for (override in saved) {
        val key = override.rowKey() ?: continue
        savedByRow[key] = override
    }
    val matched = mutableSetOf<SectionOverride>()
    val rowOverrides = rows.mapIndexedNotNull { index, row ->
        if (row.id !in targetIds) return@mapIndexedNotNull null
        val existing = savedByRow[row.rowKey()]
        when {
            existing != null -> {
                matched += existing
                existing.copy(
                    id = existing.id.ifBlank { newId() },
                    position = if (reorder) index else existing.position,
                    hidden = row.hidden,
                )
            }
            // A profile-built row only exists as its saved override; without
            // it there is no recipe to write back.
            row.isCustom -> null
            reorder -> SectionOverride(id = newId(), sectionId = row.id, position = index, hidden = row.hidden)
            row.hidden -> SectionOverride(id = newId(), sectionId = row.id, hidden = true)
            // An untouched visible admin row needs no override.
            else -> null
        }
    }
    // Naming an unlisted override would replace it even in a scoped save.
    // Leave those rows to the server so concurrent changes survive.
    if (scopedReplace) return rowOverrides

    // Unlisted overrides go first: should one duplicate a listed row's
    // section, the listed row's override is still the last and wins.
    val unlisted = saved.filter { it !in matched }
    return unlisted + rowOverrides
}

/** Admin rows are matched by section id, profile-built rows by override id. */
internal fun ProfileSectionSetting.rowKey(): String = if (isCustom) "custom:$id" else "admin:$id"

internal fun SectionOverride.rowKey(): String? = when {
    sectionId.isNotBlank() -> "admin:$sectionId"
    id.isNotBlank() -> "custom:$id"
    else -> null
}

private const val USER_COLLECTION_KEY = "user_collection_id"
private const val LIBRARY_COLLECTION_KEY = "library_collection_id"

/** A collection that Home or a library page can show as a row of its titles. */
data class PinnableCollection(val id: String, val isUserCollection: Boolean) {
    internal val configKey = if (isUserCollection) USER_COLLECTION_KEY else LIBRARY_COLLECTION_KEY
}

private val CollectionRowTypes = setOf("collection", "user_collection", "library_collection")

/** This row shows the titles of [collection], whether or not the row is hidden. */
internal fun ProfileSectionSetting.isRowOf(collection: PinnableCollection): Boolean {
    if (sectionType.lowercase() !in CollectionRowTypes) return false
    fun id(key: String) = (config?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    // A row that names both shows the personal one, as the server decides it.
    val userId = id(USER_COLLECTION_KEY)
    return if (collection.isUserCollection) userId == collection.id
    else userId == null && id(LIBRARY_COLLECTION_KEY) == collection.id
}

internal fun List<ProfileSectionSetting>.show(collection: PinnableCollection): Boolean =
    any { !it.hidden && it.isRowOf(collection) }

/** The overrides a page needs, and the rows they decide ([listedIds]) for a scoped save. */
internal data class CollectionPinChange(val overrides: List<SectionOverride>, val listedIds: List<String>)

/**
 * What to save so a page does, or does not, show a row of [collection]. Null
 * when it is already so. A row the profile hid comes back where it was;
 * otherwise a new one goes to the bottom of the page. Taking it away removes a
 * row the profile added and hides one the administrator added.
 */
internal fun collectionPinChange(
    collection: PinnableCollection,
    title: String,
    pinned: Boolean,
    rows: List<ProfileSectionSetting>,
    saved: List<SectionOverride>,
    newId: () -> String,
    scopedReplace: Boolean,
): CollectionPinChange? {
    if (rows.show(collection) == pinned) return null
    val matching = rows.filter { it.isRowOf(collection) }
    if (pinned) {
        val hidden = matching.firstOrNull()
        if (hidden != null) {
            val shown = rows.map { if (it.id == hidden.id) it.copy(hidden = false) else it }
            return CollectionPinChange(
                buildHomeSectionOverrides(shown, saved, setOf(hidden.id), reorder = false, newId, scopedReplace),
                listOf(hidden.id),
            )
        }
        val added = SectionOverride(
            id = newId(),
            // Positions can be sparse, so the row count could land above other rows.
            position = (rows.maxOfOrNull { it.position } ?: -1) + 1,
            itemLimit = COLLECTION_ROW_TITLES,
            isUserAdded = true,
            userSectionType = "collection",
            userTitle = title.takeCodePoints(ROW_TITLE_LIMIT),
            userConfig = JsonObject(mapOf(collection.configKey to JsonPrimitive(collection.id))),
        )
        return CollectionPinChange(if (scopedReplace) listOf(added) else saved + added, listOf(added.id))
    }
    val (added, byAdmin) = matching.filterNot { it.hidden }.partition { it.isCustom }
    val addedIds = added.mapTo(mutableSetOf()) { it.id }
    val adminIds = byAdmin.mapTo(mutableSetOf()) { it.id }
    val kept = rows.filterNot { it.isCustom && it.id in addedIds }
        .map { if (!it.isCustom && it.id in adminIds) it.copy(hidden = true) else it }
    return CollectionPinChange(
        buildHomeSectionOverrides(
            kept, saved.filterNot { it.sectionId.isBlank() && it.id in addedIds }, adminIds, reorder = false, newId, scopedReplace,
        ),
        (addedIds + adminIds).toList(),
    )
}

private const val COLLECTION_ROW_TITLES = 20

/** The server refuses a longer row title, though a collection's name can be any length. */
private const val ROW_TITLE_LIMIT = 200

private fun String.takeCodePoints(count: Int): String {
    var end = 0
    repeat(count) {
        if (end >= length) return this
        end += if (this[end].isHighSurrogate() && getOrNull(end + 1)?.isLowSurrogate() == true) 2 else 1
    }
    return take(end)
}
