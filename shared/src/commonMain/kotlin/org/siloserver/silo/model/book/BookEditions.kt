package org.siloserver.silo.model.book

import org.siloserver.silo.model.audiobook.AudiobookMetadata
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.model.ebook.EbookMetadata
import org.siloserver.silo.model.ebook.MediaRelatedContent

/** Whether this is a book's page, whose files are on its [BookDetail.editions]. */
val ItemDetail.isBook: Boolean get() = isBookItemType(type)

/** The edition [id] names, or null once the book no longer has it. An action uses this one: it never falls back to another. */
fun ItemDetail.edition(id: String?): BookEdition? = book?.editions?.firstOrNull { it.contentId == id }

/**
 * The edition the page shows: [selectedId], else the one the main button opens,
 * else the first. For showing only; see [edition].
 */
fun ItemDetail.shownEdition(selectedId: String?): BookEdition? =
    edition(selectedId) ?: edition(playContentId) ?: book?.editions?.firstOrNull()

/**
 * What a book's page shows: its open edition. Without one, before the server
 * answered or when the book has none the person may open, the book itself in
 * the shape of its format, with nothing to play.
 */
fun ItemDetail.bookPage(selectedId: String?): ItemDetail =
    shownEdition(selectedId)?.let(::asEdition)
        ?: copy(type = book?.format?.takeIf { it.isNotBlank() } ?: BookFormats.AUDIOBOOK)

/** The edition that the button for the format other than [open]'s opens, or null when there is none to open. */
fun ItemDetail.otherFormat(open: BookEdition): BookEdition? =
    edition(if (open.isAudiobook) book?.playContentIds?.ebook else book?.playContentIds?.audiobook)

/**
 * Whether the book's cover is a square one. The server names no shape, but a
 * book takes its cover from one of its editions, and an audiobook's is square.
 * The two are the same picture, stored beside that edition.
 */
val ItemDetail.hasSquareBookCover: Boolean
    get() = posterUrl?.artworkFolder()?.let { cover ->
        book?.editions.orEmpty().any { it.isAudiobook && it.posterUrl?.artworkFolder() == cover }
    } == true

private fun String.artworkFolder(): String = substringBefore('?').substringBeforeLast('/')

/**
 * This book as the page of one of its [edition]s: an audiobook's or ebook's
 * detail, under the edition's own ID, with its files, chapters and progress and
 * the book's title, text and cover. The book's page is one answer, so switching
 * editions, and opening a saved page offline, needs no other request.
 */
fun ItemDetail.asEdition(edition: BookEdition): ItemDetail {
    val editionYear = edition.year?.takeIf { it > 0 }
    val related = book?.related ?: MediaRelatedContent()
    return copy(
        contentId = edition.contentId,
        type = edition.format,
        workId = contentId,
        playContentId = null,
        year = editionYear ?: year,
        // The book's date is that of the edition it is described by.
        releaseDate = releaseDate.takeIf { editionYear == null || it?.startsWith("$editionYear-") == true },
        runtime = (edition.durationSeconds ?: 0) / 60,
        versions = edition.fileVersions(),
        playbackVariants = emptyList(),
        userData = LeafItemUserData(
            played = edition.played,
            isInProgress = edition.progressRatio != null,
            positionSeconds = edition.positionSeconds,
            durationSeconds = edition.durationSeconds?.toDouble().takeIf { edition.isAudiobook },
            lastFileId = edition.lastReadFileId,
        ),
        audiobook = AudiobookMetadata(
            authors = book?.authors.orEmpty(),
            narrators = edition.narrators,
            publisher = edition.publisher,
            totalDurationSeconds = edition.durationSeconds,
            series = book?.series,
            related = related,
        ).takeIf { edition.isAudiobook },
        ebook = EbookMetadata(
            authors = book?.authors.orEmpty(),
            publisher = edition.publisher,
            series = book?.series,
            related = related,
        ).takeIf { edition.isEbook },
    )
}

/**
 * The edition's files as the players and pages take them. An audiobook's are
 * the parts of one recording, each with its own chapters: the server counts
 * chapter times from the start of the first file, a [FileVersion] from its own.
 */
private fun BookEdition.fileVersions(): List<FileVersion> {
    var offset = 0.0
    return files.mapIndexed { index, file ->
        val start = offset
        val duration = file.durationSeconds?.toDouble()
            // One file is as long as the edition; of several, an unknown length stays unknown.
            ?: durationSeconds?.toDouble()?.takeIf { isAudiobook && files.size == 1 }
            ?: 0.0
        offset += duration
        FileVersion(
            fileId = file.fileId,
            fileName = file.fileName,
            filePath = file.filePath,
            container = file.container,
            fileSize = file.fileSize,
            duration = duration,
            chapters = chapters.filter { it.fileId == file.fileId }.map { chapter ->
                VersionChapter(
                    index = chapter.index,
                    title = chapter.title.orEmpty(),
                    startSeconds = (chapter.startSeconds - start).coerceAtLeast(0.0),
                    endSeconds = (chapter.endSeconds - start).coerceAtLeast(0.0),
                )
            },
            presentationKind = AUDIOBOOK_PART.takeIf { isAudiobook },
            presentationPartIndex = (index + 1).takeIf { isAudiobook },
            presentationPartTotal = files.size.takeIf { isAudiobook },
        )
    }
}

private const val AUDIOBOOK_PART = "audiobook_part"

/** This book with [change] applied to one edition; other editions, and a book without it, stay as they are. */
fun ItemDetail.withEdition(id: String, change: (BookEdition) -> BookEdition): ItemDetail {
    val details = book ?: return this
    return copy(book = details.copy(editions = details.editions.map { if (it.contentId == id) change(it) else it }))
}

/** This edition marked finished, or not: either way nobody is part way through it. */
fun BookEdition.withFinished(finished: Boolean): BookEdition = copy(played = finished, positionSeconds = null, progressRatio = null)

/** An ebook read to [progress], 0 to 1. */
fun BookEdition.withReadProgress(progress: Double): BookEdition =
    copy(progressRatio = progress.coerceIn(0.0, 1.0).takeIf { it > 0 && !played })

/**
 * The edition where [userData] says the person is, which can be newer than the
 * server's answer: the position the player just reported, or one from offline.
 */
fun BookEdition.withUserData(userData: LeafItemUserData?): BookEdition {
    if (userData == null) return this
    val position = userData.positionSeconds?.takeIf { it > 0 }
    val length = durationSeconds?.toDouble()?.takeIf { it > 0 } ?: userData.durationSeconds?.takeIf { it > 0 }
    return copy(
        played = userData.played,
        positionSeconds = position,
        progressRatio = if (position == null || length == null) null else (position / length).coerceIn(0.0, 1.0),
    )
}
