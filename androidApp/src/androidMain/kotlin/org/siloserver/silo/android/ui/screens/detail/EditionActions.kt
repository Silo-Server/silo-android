package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.catalog.ItemDetail

/**
 * What the buttons of an audiobook's or ebook's page hand over: [page] itself,
 * the edition on screen. It has the files; its book has none, and its ID must
 * never reach a player, the reader or a download.
 */
internal class EditionActions(
    private val page: ItemDetail,
    private val onPlay: (contentId: String, fromStart: Boolean, startPosition: Double?) -> Unit,
    private val onRead: (contentId: String, fileId: Int?) -> Unit,
) {
    /** Without a position the player picks the newest place, and the file it is in. */
    fun play(fromStart: Boolean = false, startPosition: Double? = null) = onPlay(page.contentId, fromStart, startPosition)

    /** Only a file someone [picked] is named. Otherwise the reader opens the one read last, which it asks for itself. */
    fun read(fileId: Int?, picked: Boolean) = onRead(page.contentId, fileId.takeIf { picked })

    /** What a download on a book's page saves; null elsewhere, where the page's own title is meant. */
    val download: ItemDetail? get() = page.takeIf { it.book != null }
}
