@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.android.auto

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.StringRes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.siloserver.silo.android.R as AppR
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookSessions
import org.siloserver.silo.common.R
import org.siloserver.silo.common.audiobook.AudiobookListener
import org.siloserver.silo.common.audiobook.LastPlayedAudiobook
import org.siloserver.silo.common.audiobook.LastPlayedAudiobookStore
import org.siloserver.silo.common.downloads.DownloadMetadataStore
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.i18n.AppLocales
import org.siloserver.silo.common.i18n.sectionTitle
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogQueryGroup
import org.siloserver.silo.model.catalog.CatalogQueryRule
import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.model.navigation.isAudiobookLikeLibraryType
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.SectionRepository
import java.text.Normalizer

/**
 * The lists Android Auto shows (silo-apple `CarPlayController`): Home, Library,
 * Downloads and, with more than one audiobook library, Libraries.
 *
 * Every id says what it lists, so any list can be read again after the process
 * died. Android Auto asks for a whole list at once and Media3 cuts it at 256 KB,
 * so long ones open on letters or end with a way on to their next part.
 */
class CarBrowseTree(
    private val appContext: Context,
    private val sections: SectionRepository,
    private val catalog: CatalogRepository,
    private val personal: PersonalDataRepository,
    private val downloads: DownloadMetadataStore,
    private val storage: DownloadStorage,
    private val lastPlayed: LastPlayedAudiobookStore,
    private val sessions: AudiobookSessions,
    private val artwork: CarArtwork,
    private val auth: AuthRepository,
) {
    /** The server didn't answer; the list offers Retry instead. */
    private class Unreachable : Exception()

    // The app language can change while the service lives.
    private val text: Context get() = AppLocales.wrap(appContext)

    val root: MediaItem = folder(ROOT, "Silo", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED) // i18n-ignore: product name

    suspend fun children(id: String, listener: AudiobookListener): List<MediaItem> {
        val path = id.split('/').map(Uri::decode)
        if (path[0] == RETRY) return children(path[1], listener)
        return try {
            if (path[0] == MORE) list(path[2], listener, part = path[1].toInt()) else list(id, listener, part = 0)
        } catch (_: Unreachable) {
            val book = lastPlayed.get(listener)?.takeIf { path[0] == HOME }
            listOfNotNull(book?.let(::resume), retry(id))
        }
    }

    private suspend fun list(id: String, listener: AudiobookListener, part: Int): List<MediaItem> {
        val path = id.split('/').map(Uri::decode)
        return when (path[0]) {
            ROOT -> tabs()
            HOME -> home(listener)
            LIBRARY -> library()?.let(::libraryMenu) ?: noLibrary()
            LIBRARIES -> audiobookLibraries().map { folder(id(LIBRARY_MENU, it.id), it.name) }
            LIBRARY_MENU -> libraryMenu(path[1].toInt())
            DOWNLOADS -> downloaded(listener).part(id, part, ::downloadRow)
            CHAPTERS -> chapters()
            ROW -> sectionBooks(id, part, path[1].toInt(), path[2])
            BOOKS -> allBooks(id, part, path[1].toInt(), path.getOrNull(2))
            SAVED -> browse(id, part, path[1].toInt(), source = path[2])
            NAMES -> names(id, part, path[1].toInt(), path[2], path.getOrNull(3))
            NAMED -> browse(id, part, path[1].toInt(), rule = CatalogQueryRule(field = path[2], op = "is", value = path[3]))
            COLLECTIONS -> collections(id, part, path[1].toInt())
            COLLECTION -> collectionBooks(id, part, path[1].toInt(), path[2])
            else -> return emptyList()
        }.ifEmpty { message(if (path[0] == DOWNLOADS) R.string.downloads_empty_title else R.string.rowPage_empty) }
    }

    /** Books matching [query], for the car's search and voice. */
    suspend fun search(query: String): List<MediaItem> {
        val found = try {
            catalog.browse(source = "query", query = query, mediaType = AUDIOBOOK, limit = MAX_ROWS).orUnreachable()
        } catch (_: Unreachable) {
            return emptyList()
        }
        return found.items.filter { isAudiobookItemType(it.type) }.map { it.row(null) }
    }

    // ---- Tabs ----

    private suspend fun tabs(): List<MediaItem> = buildList {
        add(tab(HOME, R.string.tab_home, AppR.drawable.ic_car_home))
        add(tab(LIBRARY, R.string.library_libraryTab, AppR.drawable.ic_car_library))
        add(tab(DOWNLOADS, R.string.tab_downloads, AppR.drawable.ic_car_downloads))
        val libraries = try {
            audiobookLibraries()
        } catch (_: Unreachable) {
            // Not a reason to hide the other three.
            emptyList()
        }
        if (libraries.size > 1) add(tab(LIBRARIES, R.string.library_libraries, AppR.drawable.ic_car_libraries))
    }

    private suspend fun home(listener: AudiobookListener): List<MediaItem> {
        val library = library() ?: return noLibrary()
        val owner = sections.captureLibrarySectionAuthority() ?: throw Unreachable()
        val rows = sections.getLibrarySections(library, owner).orUnreachable().sections
            .map { it to it.items.filter { item -> isAudiobookItemType(item.type) } }
            .filter { (_, items) -> items.isNotEmpty() }
        val listsInProgress = rows.any { (row, _) -> row.sectionType == "continue_watching" }
        return buildList {
            if (chapters().isNotEmpty()) add(folder(CHAPTERS, string(R.string.detail_audiobook_chapters)))
            // Only when the server lists nothing in progress, as on Apple: a last book missing
            // from its row is usually finished, and would start over from the beginning.
            if (!listsInProgress) lastPlayed.get(listener)?.let { add(resume(it)) }
            for ((row, items) in rows) {
                val title = text.sectionTitle(row)
                items.take(BOOKS_PER_ROW).mapTo(this) { it.row(library, group = title) }
                if (row.totalCount > BOOKS_PER_ROW) {
                    add(folder(id(ROW, library, row.id), string(R.string.detail_more), group = title))
                }
            }
        }
    }

    private fun libraryMenu(library: Int): List<MediaItem> = listOf(
        folder(id(BOOKS, library), string(R.string.topBar_audiobooks)),
        folder(id(NAMES, library, "author"), string(R.string.detail_audiobook_authors)),
        folder(id(NAMES, library, "narrator"), string(R.string.detail_audiobook_narrators)),
        folder(id(NAMES, library, "series"), string(R.string.detail_audiobook_series)),
        folder(id(COLLECTIONS, library), string(R.string.library_collections)),
        folder(id(SAVED, library, "watchlist"), string(R.string.detail_audiobook_wantToListen)),
        folder(id(SAVED, library, "favorites"), string(R.string.personal_favorites_title)),
    )

    private suspend fun audiobookLibraries(): List<UserLibrary> =
        personal.listUserLibraries().orUnreachable().filter { isAudiobookLikeLibraryType(it.type) }

    /** The library Home and Library show: the last book's, else the first. */
    private suspend fun library(): Int? {
        val ids = audiobookLibraries().map { it.id }
        return sessions.active.value?.request?.libraryId?.toIntOrNull()?.takeIf { it in ids } ?: ids.firstOrNull()
    }

    // ---- Lists ----

    private suspend fun allBooks(id: String, part: Int, library: Int, letters: String?): List<MediaItem> {
        // Null from a server that can't count titles by letter.
        val index = catalog.catalogLetters(libraryId = library, mediaType = AUDIOBOOK).orUnreachable()
        if (index == null || index.total <= MAX_ROWS) return browse(id, part, library, sort = "title")
        if (letters == null) {
            return letterGroups(index.letters.map { it.letter to it.count }).map { group ->
                folder(id(BOOKS, library, group), group.label())
            }
        }
        // One letter can go on for several parts; letters listed together all fit in one.
        return letters.flatMap { browse(id, part, library, sort = "title", letter = it.toString()) }
    }

    private suspend fun names(id: String, part: Int, library: Int, kind: String, letters: String?): List<MediaItem> {
        val names = buildList {
            var next: CatalogContinuationV2? = null
            do {
                val page = catalog.getAudiobookGroups(library, groupBy = kind, continuation = next, limit = MAX_ROWS).orUnreachable()
                page.groups.mapTo(this) { it.name }
                next = page.continuation
            } while (next != null && size < MAX_NAMES)
        }
        if (names.size > MAX_ROWS && letters == null) {
            val counts = names.groupingBy { it.initial() }.eachCount().toList().sortedBy { it.first }
            return letterGroups(counts).map { folder(id(NAMES, library, kind, it), it.label()) }
        }
        return names.filter { letters == null || it.initial() in letters }
            .part(id, part) { folder(id(NAMED, library, kind, it), it) }
    }

    private suspend fun collections(id: String, part: Int, library: Int): List<MediaItem> =
        sections.getLibraryCollections(library).orUnreachable()
            .part(id, part) { folder(id(COLLECTION, library, it.id), it.name, picture = artwork.uriFor(it.posterUrl)) }

    private suspend fun browse(
        id: String,
        part: Int,
        library: Int,
        source: String = "query",
        sort: String? = null,
        letter: String? = null,
        rule: CatalogQueryRule? = null,
    ): List<MediaItem> = books(id, part, library) { next ->
        catalog.browse(
            source = source,
            libraryId = library,
            mediaType = AUDIOBOOK,
            sort = sort,
            order = sort?.let { "asc" },
            namePrefix = letter,
            continuation = next,
            limit = MAX_ROWS,
            queryGroups = listOfNotNull(rule?.let { CatalogQueryGroup(rules = listOf(it)) }),
        )
    }

    private suspend fun sectionBooks(id: String, part: Int, library: Int, section: String): List<MediaItem> {
        val owner = sections.captureLibrarySectionAuthority() ?: throw Unreachable()
        return books(id, part, library) { sections.getSectionCatalogItems(library, section, owner, it) }
    }

    private suspend fun collectionBooks(id: String, part: Int, library: Int, collection: String): List<MediaItem> =
        books(id, part, library) {
            sections.getLibraryCollectionItems(collection, it, limit = MAX_ROWS, mediaType = AUDIOBOOK, libraryId = library)
        }

    /**
     * Page [part] of a server list. The server's own mark for a page doesn't
     * outlive the process, so an id has only the number and the pages before it
     * are read again.
     */
    private suspend fun books(
        id: String, part: Int, library: Int, read: suspend (CatalogContinuationV2?) -> ApiResult<CatalogResponse>,
    ): List<MediaItem> {
        var page = read(null).orUnreachable()
        repeat(part) { page = read(page.continuation ?: return emptyList()).orUnreachable() }
        return page.items.filter { isAudiobookItemType(it.type) }.distinctBy { it.contentId }.map { it.row(library) }
            .withMore(id, part, page.continuation != null)
    }

    private fun <T> List<T>.part(id: String, part: Int, row: (T) -> MediaItem): List<MediaItem> =
        drop(part * MAX_ROWS).take(MAX_ROWS).map(row).withMore(id, part, size > (part + 1) * MAX_ROWS)

    private fun List<MediaItem>.withMore(id: String, part: Int, more: Boolean): List<MediaItem> =
        if (more) this + folder(id(MORE, part + 1, id), string(R.string.detail_more)) else this

    /** Only books whose file is still there: another would play from the server, on the driver's mobile data. */
    private suspend fun downloaded(listener: AudiobookListener): List<DownloadSidecar> = withContext(Dispatchers.IO) {
        val (server, account, profile) = listener
        downloads.listSidecars(server, account, profile)
            .filter { it.record.statusEnum() == DownloadStatus.Completed && isAudiobookItemType(it.mediaType) }
            .filter { storage.exists(server, account, profile, it.record.mediaFileId) }
            .distinctBy { it.record.contentId }
            .sortedBy { it.title }
    }

    private fun downloadRow(download: DownloadSidecar): MediaItem {
        val cover = artwork.uriForDownload(download.offlinePosterPath) ?: artwork.uriFor(download.posterUrl)
        return book(download.record.contentId, null, download.title, download.author, cover, null)
    }

    private fun chapters(): List<MediaItem> {
        val book = sessions.active.value ?: return emptyList()
        return book.player.uiState.value.chapters.mapIndexed { index, chapter ->
            val title = chapter.title.ifBlank { text.getString(R.string.detail_audiobook_chapter, "${index + 1}") }
            playable(id(CHAPTER, book.request.contentId, index), MediaMetadata.Builder().setTitle(title), MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER)
        }
    }

    private fun resume(last: LastPlayedAudiobook): MediaItem = book(
        last.contentId, last.libraryId, last.title, last.author, artwork.uriFor(last.coverUrl), null, string(R.string.detail_resume),
    )

    private fun retry(list: String): MediaItem = folder(
        id(RETRY, list), string(R.string.common_retry), subtitle = string(R.string.settings_profilePrefs_unreachable),
    )

    private fun noLibrary() = message(R.string.library_noLibrariesOfType_audiobooks)

    // ---- Rows ----

    private fun SectionItem.row(library: Int, group: String? = null) =
        book(contentId, library, title, null, artwork.uriFor(posterUrl), progress(positionSeconds, durationSeconds), group)

    private fun BrowseItem.row(library: Int?) =
        book(contentId, library, title, null, artwork.uriFor(posterUrl), progress(positionSeconds, durationSeconds), null)

    private fun progress(position: Double?, duration: Double?): Double? =
        if (position != null && duration != null && duration > 0) (position / duration).coerceIn(0.0, 1.0) else null

    private fun book(
        contentId: String, library: Int?, title: String, author: String?, cover: Uri?, progress: Double?, group: String? = null,
    ): MediaItem {
        val extras = Bundle()
        group?.let { extras.putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) }
        if (progress != null && progress > 0) {
            extras.putInt(
                MediaConstants.EXTRAS_KEY_COMPLETION_STATUS,
                MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED,
            )
            extras.putDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE, progress)
        }
        val metadata = MediaMetadata.Builder().setTitle(title).setArtist(author).setSubtitle(author)
            .setArtworkUri(cover).setExtras(extras)
        return playable(id(BOOK, contentId, library ?: ""), metadata, MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
    }

    private fun playable(id: String, metadata: MediaMetadata.Builder, type: Int): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(metadata.setIsPlayable(true).setIsBrowsable(false).setMediaType(type).build())
        .build()

    private fun tab(id: String, @StringRes title: Int, icon: Int): MediaItem = folder(
        id, string(title),
        picture = Uri.parse("android.resource://${appContext.packageName}/drawable/${appContext.resources.getResourceEntryName(icon)}"),
    )

    private fun folder(
        id: String,
        title: String,
        type: Int = MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS,
        subtitle: String? = null,
        picture: Uri? = null,
        group: String? = null,
    ): MediaItem {
        val extras = Bundle()
        group?.let { extras.putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) }
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setIsBrowsable(true).setIsPlayable(false)
                .setMediaType(type).setArtworkUri(picture).setExtras(extras).build(),
        ).build()
    }

    /** A list with only words in it: Android Auto shows nothing of its own for an empty one. */
    private fun message(@StringRes words: Int): List<MediaItem> = listOf(
        MediaItem.Builder().setMediaId(NOTHING).setMediaMetadata(
            MediaMetadata.Builder().setTitle(string(words)).setIsBrowsable(true).setIsPlayable(false).build(),
        ).build(),
    )

    private fun string(@StringRes id: Int): String = text.getString(id)

    private suspend fun <T> ApiResult<T>.orUnreachable(): T {
        if (this is ApiResult.Success) return data
        // Reading a list never ends the phone's sign-in, as it is tied to one listener. Asking for the
        // account does if the server no longer accepts it, and then the car says so instead of Retry.
        if (this is ApiResult.Error && code == 401) auth.getCurrentUser()
        throw Unreachable()
    }

    companion object {
        const val ROOT = "root"
        const val HOME = "home"
        const val LIBRARY = "library"
        const val LIBRARIES = "libraries"
        const val DOWNLOADS = "downloads"
        const val CHAPTERS = "chapters"
        const val CHAPTER = "chapter"
        const val BOOK = "book"
        private const val LIBRARY_MENU = "menu"
        private const val ROW = "row"
        private const val BOOKS = "books"
        private const val SAVED = "saved"
        private const val NAMES = "names"
        private const val NAMED = "named"
        private const val COLLECTIONS = "collections"
        private const val COLLECTION = "collection"
        private const val RETRY = "retry"
        private const val MORE = "more"
        private const val NOTHING = "nothing"
        private const val AUDIOBOOK = "audiobook"

        /** Rows a car can be relied on to show; longer lists open on letters or go on in parts. */
        private const val MAX_ROWS = 100
        private const val MAX_NAMES = 5_000
        private const val BOOKS_PER_ROW = 10

        private fun id(vararg parts: Any): String = parts.joinToString("/") { Uri.encode(it.toString()) }

        /** Runs of letters with at most [MAX_ROWS] titles each, unless one letter alone has more. */
        private fun letterGroups(counts: List<Pair<String, Int>>): List<String> {
            val groups = mutableListOf<String>()
            var total = 0
            for ((letter, count) in counts) {
                if (groups.isEmpty() || total + count > MAX_ROWS) {
                    groups += letter
                    total = count
                } else {
                    groups[groups.lastIndex] = groups.last() + letter
                    total += count
                }
            }
            return groups
        }

        private fun String.label(): String = if (length > 1) "${first()} – ${last()}" else this

        /** A to Z, or `#` for anything else, as the server's letter index files titles. */
        private fun String.initial(): String {
            val first = Normalizer.normalize(trim(), Normalizer.Form.NFD).firstOrNull()?.uppercaseChar()
            return if (first != null && first in 'A'..'Z') first.toString() else "#"
        }
    }
}
