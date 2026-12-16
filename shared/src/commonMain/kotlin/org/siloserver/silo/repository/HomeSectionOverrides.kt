package org.siloserver.silo.repository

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
