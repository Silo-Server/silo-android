package org.siloserver.silo.repository

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.SectionOverride
import org.siloserver.silo.model.shuffle.ShuffleScopeKind

/** Recomputing display metadata does not change a profile's row choices. */
internal fun List<ProfileSectionSetting>.sameHomeLayout(other: List<ProfileSectionSetting>): Boolean =
    map { it.rowKey() to it.hidden } == other.map { it.rowKey() to it.hidden }

/** Only the choices made in this editor since its last confirmed save. */
internal data class HomeSectionEdit(
    val order: List<String>? = null,
    val hidden: Map<String, Boolean> = emptyMap(),
    /** Rows the profile built here, new to the page. */
    val added: List<ProfileSectionSetting> = emptyList(),
    /** Rows the profile built, now or earlier, and deleted, as the viewer saw them. */
    val removed: List<ProfileSectionSetting> = emptyList(),
) {
    private val removedIds = removed.ids()
    val targetIds = order.orEmpty().toSet() + hidden.keys + added.ids() + removedIds

    /** The new row that takes the page's one hero banner. */
    val hero: String? = added.lastOrNull { it.featured }?.id

    fun followedBy(next: HomeSectionEdit) = HomeSectionEdit(
        order = next.order ?: order?.let { ids -> ids.filterNot { it in next.removedIds } + next.added.map { it.id } },
        hidden = (hidden + next.hidden) - next.removedIds,
        added = added.filterNot { it.id in next.removedIds } + next.added,
        removed = removed + next.removed,
    )

    /** This edit without what it does to the rows in [ids]. */
    fun without(ids: Set<String>) = HomeSectionEdit(
        order = order?.filterNot { it in ids },
        hidden = hidden - ids,
        added = added.filterNot { it.id in ids },
        removed = removed.filterNot { it.id in ids },
    )

    /**
     * The rows a save on [current] writes. A deleted row that is already gone
     * is not one: its id could name an override the page no longer shows.
     */
    fun targetsOn(current: List<ProfileSectionSetting>): Set<String> = targetIds - (removedIds - current.ids())

    fun matches(rows: List<ProfileSectionSetting>): Boolean {
        val byId = rows.associateBy { it.id }
        return hidden.all { (id, value) -> byId[id]?.hidden == value } &&
            (order == null || rows.map { it.id }.filter { it in order } == order) &&
            added.all { it.id in byId } && removedIds.none { it in byId }
    }

    /**
     * [rows] with this edit's rows added at the end and deleted. Positions can
     * be sparse, so a new row goes one past the highest. A row the server
     * already stored, although its reply was lost, is not added again.
     */
    private fun withMembership(rows: List<ProfileSectionSetting>): List<ProfileSectionSetting> {
        val kept = rows.filterNot { it.id in removedIds }
        val ids = kept.ids()
        var position = kept.maxOfOrNull { it.position } ?: -1
        return kept + added.filterNot { it.id in ids }.map { it.copy(position = ++position) }
    }

    /**
     * A move assigns absolute positions. A changed list needs a fresh user
     * choice, and so does deleting a row that another device has since made
     * into a different one under the same id.
     */
    fun applyTo(
        current: List<ProfileSectionSetting>,
        edited: List<ProfileSectionSetting>,
    ): List<ProfileSectionSetting>? {
        val currentById = current.associateBy { it.id }
        if (removed.any { seen -> currentById[seen.id]?.isSameRowAs(seen) == false }) return null
        val page = withMembership(current)
        val editedPage = withMembership(edited)
        val byId = page.associateBy { it.id }
        val original = editedPage.associateBy { it.id }
        if ((targetIds - removedIds).any { byId[it] == null || byId[it]?.isCustom != original[it]?.isCustom }) return null
        if (order != null) {
            val ids = page.map { it.id }
            if (ids.size != order.size || (ids != order && ids != editedPage.map { it.id })) return null
        }
        val rows = order?.mapIndexed { index, id -> byId.getValue(id).copy(position = index) } ?: page
        return rows.map { row ->
            row.copy(hidden = hidden[row.id] ?: row.hidden, featured = if (hero == null) row.featured else row.id == hero)
        }
    }
}

/**
 * A visibility change keeps the exact saved position, even when positions
 * are sparse. Only a deliberate reorder writes new positions. Scoped saves
 * name just the affected rows. Older servers need all other overrides back
 * unchanged, including those the editor could not see. A target that is no
 * longer among [rows] was deleted, so its override is left out. With a
 * [newHero] the other targets give up the banner.
 */
fun buildHomeSectionOverrides(
    rows: List<ProfileSectionSetting>,
    saved: List<SectionOverride>,
    targetIds: Set<String>,
    reorder: Boolean,
    newId: () -> String,
    scopedReplace: Boolean = false,
    newHero: Boolean = false,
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
                    featured = if (newHero && existing.featured == true) row.featured else existing.featured,
                )
            }
            // A profile-built row only exists as its override, so this one is new.
            row.isCustom -> SectionOverride(
                id = row.id,
                position = if (reorder) index else row.position,
                hidden = row.hidden,
                featured = true.takeIf { row.featured },
                itemLimit = row.itemLimit,
                isUserAdded = true,
                userSectionType = row.sectionType,
                userTitle = row.title,
                userConfig = row.config,
            )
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
    val deleted = targetIds - rows.ids()
    val unlisted = saved.filter { it !in matched && !(it.sectionId.isBlank() && it.id in deleted) }
    return unlisted + rowOverrides
}

internal fun List<ProfileSectionSetting>.ids(): Set<String> = mapTo(mutableSetOf()) { it.id }

/** Whether [other] is this row still showing the same thing, wherever it stands. */
private fun ProfileSectionSetting.isSameRowAs(other: ProfileSectionSetting) = isCustom == other.isCustom &&
    sectionType == other.sectionType && title == other.title && config.orEmpty() == other.config.orEmpty()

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

    val shuffleKind: ShuffleScopeKind
        get() = if (isUserCollection) ShuffleScopeKind.USER_COLLECTION else ShuffleScopeKind.LIBRARY_COLLECTION
}

private val CollectionRowTypes = setOf("collection", "user_collection", "library_collection")

/** The collection whose titles this row shows, or null for any other row. */
internal fun ProfileSectionSetting.rowCollection(): PinnableCollection? {
    if (sectionType.lowercase() !in CollectionRowTypes) return null
    fun id(key: String) = (config?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    // A row that names both shows the personal one, as the server decides it.
    return id(USER_COLLECTION_KEY)?.let { PinnableCollection(it, isUserCollection = true) }
        ?: id(LIBRARY_COLLECTION_KEY)?.let { PinnableCollection(it, isUserCollection = false) }
}

/** This row shows the titles of [collection], whether or not the row is hidden. */
internal fun ProfileSectionSetting.isRowOf(collection: PinnableCollection): Boolean = rowCollection() == collection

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
