package org.siloserver.silo.android.ui.screens.libraries

import org.siloserver.silo.model.section.LibraryCollection
import org.siloserver.silo.model.section.LibraryCollectionsResponse

/** One group on a library's Collections page. [name] is empty for collections in no group, which get no heading. */
data class LibraryCollectionSection(
    val name: String,
    val collections: List<LibraryCollection>,
)

/**
 * The groups in the server's order, with the ungrouped collections in their
 * own place among them. A server without groups gives one unnamed section.
 */
internal fun LibraryCollectionsResponse.toSections(): List<LibraryCollectionSection> {
    val ungrouped = ungrouped
    val sections = if (groups.isEmpty() && ungrouped == null) {
        listOf(LibraryCollectionSection("", collections))
    } else {
        val slots = groups.map { it.sortOrder to LibraryCollectionSection(it.name, it.collections) } +
            listOfNotNull(ungrouped?.let { it.sortOrder to LibraryCollectionSection("", it.collections) })
        slots.sortedBy { (order, _) -> order }.map { (_, section) -> section }
    }
    return sections.filter { it.collections.isNotEmpty() }
}
