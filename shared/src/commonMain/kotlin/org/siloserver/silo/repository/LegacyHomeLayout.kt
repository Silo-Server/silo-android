package org.siloserver.silo.repository

import kotlinx.serialization.Serializable
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.network.AuthScopeSnapshot

/** Read only the active profile's pre-sync choices. Retire them once the server has a layout. */
interface LegacyHomeLayoutStore {
    suspend fun read(owner: AuthScopeSnapshot): LegacyHomeLayout?
    suspend fun retire(owner: AuthScopeSnapshot)
}

@Serializable
data class LegacyHomeLayout(
    val orderedSectionIds: List<String> = emptyList(),
    val hiddenSectionIds: Set<String> = emptySet(),
) {
    /** Preserve the previous Home while offline or waiting for the very first import. */
    internal fun arrange(sections: List<ResolvedSection>): List<ResolvedSection> {
        val rank = orderedSectionIds.withIndex().associate { it.value to it.index }
        return sections.filterNot { it.id in hiddenSectionIds }.sortedBy { rank[it.id] ?: Int.MAX_VALUE }
    }

    internal fun edit(rows: List<ProfileSectionSetting>): HomeSectionEdit {
        // Keep new and unavailable rows in their server slots. Synthetic rows
        // such as separate Next Up have no setting and cannot be overridden.
        val ids = rows.map { it.id }
        val known = ids.toSet()
        val order = orderedSectionIds.distinct().filter { it in known }
        val ranked = order.toSet()
        val replacement = order.iterator()
        val merged = ids.map { if (it in ranked) replacement.next() else it }
        return HomeSectionEdit(
            order = merged.takeUnless { it == ids },
            hidden = hiddenSectionIds.intersect(known).associateWith { true },
        )
    }
}
