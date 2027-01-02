package org.siloserver.silo.repository

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.section.RecipeDefinition
import org.siloserver.silo.model.section.RowCollection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.getOrNull

/** What Add Row found, and why a part of it is missing. */
data class RowSource<T>(val items: List<T> = emptyList(), val error: UiText? = null, val isLoading: Boolean = true)

/** What a profile can add to a page: recipes, its own collections and the server's. */
class RowSources(
    private val layouts: ProfileHomeLayoutRepository,
    private val personal: CollectionRepository,
    private val sections: SectionRepository,
) {
    /** Next Up is a Home setting, collections have their own pickers, and the server refuses admin-only recipes. */
    suspend fun recipes(): RowSource<RecipeDefinition> {
        val result = layouts.recipes()
        return RowSource(
            items = result.getOrNull().orEmpty()
                .filter { !it.adminOnly && it.type !in NOT_OFFERED && it.presets.isNotEmpty() }
                .distinctBy { it.type },
            error = if (result is ApiResult.Success) null else result.errorText(SharedString.HomeEditorLoadFailed),
            isLoading = false,
        )
    }

    /** The profile's collections, then those in [libraries] by name. A part that fails leaves the rest usable. */
    suspend fun collections(libraries: List<UserLibrary>): RowSource<RowCollection> = coroutineScope {
        val own = async { personal.listCollections() }
        val shared = libraries.map { library -> async { library to sections.getLibraryCollections(library.id) } }
        val mine = own.await()
        val theirs = shared.awaitAll()
        val ownRows = mine.getOrNull()?.collections.orEmpty().map {
            RowCollection(it.id, true, it.name, null, it.itemCount, it.posterUrl, it.posterThumbhash)
        }
        val serverRows = theirs.flatMap { (library, result) ->
            result.getOrNull().orEmpty().map {
                RowCollection(it.id, it.kind == "user_collections", it.name, library.name, it.itemCount, it.posterUrl, it.posterThumbhash)
            }
        }.sortedBy { it.title.lowercase() }
        val failed = (listOf(mine) + theirs.map { it.second }).firstOrNull { it !is ApiResult.Success }
        RowSource(
            // A household collection shared into a library is the profile's own too when it made it.
            items = (ownRows + serverRows).distinctBy { it.reference },
            error = failed?.errorText(SharedString.CollectionsLoadFailed),
            isLoading = false,
        )
    }

    private companion object {
        val NOT_OFFERED = setOf(
            "admin_curated_list", "collection", "collection_posters", "custom_filter", "genre", "award_winners", "next_up",
        )
    }
}
