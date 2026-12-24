package org.siloserver.silo.tv.search

import android.app.SearchManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.BaseColumns
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.Koin
import org.koin.core.context.GlobalContext
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.common.settings.EpisodeSpoilerStore
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.settings.EpisodeSpoilerPrefs
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.tv.data.preferences.TvLibraryScopeStore
import org.siloserver.silo.tv.ui.util.visibleOnTv

/**
 * Titles for Android TV's own search, which asks only apps that have a
 * provider. The manifest lets in nobody but a holder of GLOBAL_SEARCH, the
 * system's search app: the answer is one profile's library.
 *
 * It answers with nothing whenever the launcher's Watch Next row would be empty
 * too: signed out, no profile chosen, Profile Selection hiding the last viewer,
 * or a phone's cast identity in place of this TV's own profile.
 */
class TvSearchSuggestionsProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = MatrixCursor(COLUMNS)
        val term = selectionArgs?.firstOrNull()?.trim().orEmpty()
        // The system creates providers before Application.onCreate, so Koin
        // may not have started when a query arrives.
        val koin = GlobalContext.getOrNull()
        if (term.isEmpty() || koin == null) return cursor
        // Called on a binder thread; the search app waits for this answer.
        val titles = runBlocking { koin.search(term) }
        // Until the profile's choice is known, an unwatched episode's still stays hidden.
        val spoilerPrefs = koin.get<EpisodeSpoilerStore>().state.value.gapPrefs
        titles.forEachIndexed { index, item -> cursor.addRow(item.toRow(index, spoilerPrefs)) }
        return cursor
    }

    private suspend fun Koin.search(term: String): List<BrowseItem> {
        val tokens = get<TokenManager>()
        suspend fun viewer() = tokens.snapshotCurrentScope()?.takeIf {
            !it.profileId.isNullOrBlank() && !tokens.hasTemporaryScope() &&
                get<ProfileLaunchPreferences>().allowsWatchNext()
        }?.let { Triple(it.serverId, it.profileId, it.identityGeneration) }
        val asked = viewer() ?: return emptyList()
        val showAudiobooks = get<TvLibraryScopeStore>().getShowAudiobooksTab()
        val titles = mutableListOf<BrowseItem>()
        var continuation: CatalogContinuationV2? = null
        // Books and hidden audiobooks can fill whole pages, so read on, as
        // Silo's own Search does. Out of time, offer what was found so far.
        withTimeoutOrNull(QUERY_TIMEOUT_MS) {
            do {
                val page = get<CatalogRepository>()
                    .browse(source = "query", query = term, continuation = continuation, limit = PAGE_SIZE)
                if (page !is ApiResult.Success) break
                titles += page.data.items.visibleOnTv().filter { showAudiobooks || !isAudiobookItemType(it.type) }
                continuation = page.data.continuation
            } while (titles.size < MAX_RESULTS && page.data.hasMore && continuation != null)
        }
        // Whoever asked must still be the one watching when the answer lands.
        return if (viewer() == asked) titles.take(MAX_RESULTS) else emptyList()
    }

    private fun BrowseItem.toRow(index: Int, spoilerPrefs: EpisodeSpoilerPrefs): Array<Any?> = arrayOf(
        index,
        title,
        if (EpisodeSpoilers.hidesBrowseArtwork(this, spoilerPrefs)) seriesPosterUrl else posterUrl,
        year.takeIf { it > 0 },
        runtime?.let { it * 60_000L },
        "silo://item/${Uri.encode(contentId)}",
        // Never offered again from the search app's own history: the next
        // person here may not be allowed to see it.
        SearchManager.SUGGEST_NEVER_MAKE_SHORTCUT,
    )

    override fun getType(uri: Uri): String = SearchManager.SUGGEST_MIME_TYPE

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val MAX_RESULTS = 10
        const val PAGE_SIZE = 30
        const val QUERY_TIMEOUT_MS = 4_000L
        val COLUMNS = arrayOf(
            BaseColumns._ID,
            SearchManager.SUGGEST_COLUMN_TEXT_1,
            SearchManager.SUGGEST_COLUMN_RESULT_CARD_IMAGE,
            SearchManager.SUGGEST_COLUMN_PRODUCTION_YEAR,
            SearchManager.SUGGEST_COLUMN_DURATION,
            SearchManager.SUGGEST_COLUMN_INTENT_DATA,
            SearchManager.SUGGEST_COLUMN_SHORTCUT_ID,
        )
    }
}
