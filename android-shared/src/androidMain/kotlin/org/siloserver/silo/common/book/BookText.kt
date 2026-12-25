package org.siloserver.silo.common.book

import android.content.res.Resources
import kotlin.math.roundToInt
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.audiobook.AudiobookText
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.book.BookCard
import org.siloserver.silo.model.book.BookEdition
import org.siloserver.silo.model.book.BookFormats
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.ebook.ebookFormatDisplayName
import org.siloserver.silo.player.trackLanguageDisplayName

/** The words for a book and its editions, on cards and pages of the phone and TV apps. */
object BookText {

    /**
     * What is left of the edition a card opens, or how much of it is read, once
     * it is begun; else its length or pages. Null when the server knows neither.
     */
    fun cardStatus(resources: Resources, book: BookCard): String? = status(
        resources, book.format, book.durationSeconds, book.pageCount, book.progressRatio,
    )

    /** "Audiobook and ebook": the formats a book has, for screen readers. */
    fun formats(resources: Resources, formats: List<String>): String? = when {
        BookFormats.AUDIOBOOK in formats && BookFormats.EBOOK in formats -> resources.getString(CommonR.string.detail_books_bothFormats)
        BookFormats.AUDIOBOOK in formats -> resources.getString(CommonR.string.detail_type_audiobook)
        BookFormats.EBOOK in formats -> resources.getString(CommonR.string.detail_type_ebook)
        else -> null
    }

    /** What tells an edition from the others: who reads it or who published it, else its title, else its format. */
    fun editionName(resources: Resources, edition: BookEdition): String {
        val own = if (edition.isAudiobook) {
            AudiobookText.people(resources, edition.narrators.map { it.name }, visible = 2)
        } else {
            edition.publisher
        }
        return own?.takeIf { it.isNotBlank() }
            ?: edition.title?.takeIf { it.isNotBlank() }
            ?: resources.getString(if (edition.isAudiobook) CommonR.string.detail_type_audiobook else CommonR.string.detail_type_ebook)
    }

    /**
     * The line under an edition's name: length, publisher and year, or file
     * formats, pages and year, then its progress. A language only where the
     * book's editions differ in it.
     */
    fun editionLine(resources: Resources, edition: BookEdition, editions: List<BookEdition>): String {
        val languages = editions.mapNotNull { it.language?.takeIf(String::isNotBlank) }.distinct()
        val language = edition.language?.takeIf { it.isNotBlank() && languages.size > 1 }
            ?.let { trackLanguageDisplayName(it, LocaleFormat.interfaceLocale()) }
        val year = edition.year?.takeIf { it > 0 }?.let { LocaleFormat.integer(it) }
        val facts = if (edition.isAudiobook) {
            listOf(
                edition.durationSeconds?.let { AudiobookText.runtime(resources, it.toDouble()) },
                edition.publisher,
                year,
            )
        } else {
            listOf(fileFormats(edition), pages(resources, edition.pageCount), year)
        }
        return (facts + language + progress(resources, edition))
            .filterNot { it.isNullOrBlank() }
            .joinToString(" · ")
    }

    /** What is left of an audiobook, or how much of an ebook is read; null unless it is part way. */
    fun progress(resources: Resources, edition: BookEdition): String? =
        edition.progressRatio?.takeIf { it > 0 }
            ?.let { status(resources, edition.format, edition.durationSeconds, null, it) }

    /** "EPUB, MOBI": the formats of an ebook's files, each once. */
    fun fileFormats(edition: BookEdition): String =
        edition.files
            .map { FileVersion(fileId = it.fileId, fileName = it.fileName, container = it.container).ebookFormatDisplayName() }
            .distinct()
            .joinToString(", ")

    /** 1 to 99: a started book is not at 0, nor an unfinished one at 100. */
    fun partWayPercent(ratio: Double): Int = (ratio * 100).roundToInt().coerceIn(1, 99)

    fun pages(resources: Resources, count: Int?): String? = count?.takeIf { it > 0 }?.let {
        resources.getQuantityString(CommonR.plurals.reader_book_pageCount, it, it, LocaleFormat.integer(it))
    }

    private fun status(resources: Resources, format: String, durationSeconds: Int?, pageCount: Int?, ratio: Double?): String? {
        val begun = ratio?.takeIf { it > 0 }
        if (format == BookFormats.AUDIOBOOK) {
            val length = durationSeconds?.takeIf { it > 0 }?.toDouble() ?: return null
            if (begun == null) return AudiobookText.runtime(resources, length).takeIf { it.isNotEmpty() }
            return AudiobookText.timeLeft(resources, (length * (1 - begun)).coerceAtLeast(1.0))
        }
        if (begun != null) {
            return resources.getString(CommonR.string.detail_books_percentRead, LocaleFormat.integer(partWayPercent(begun)))
        }
        return pages(resources, pageCount)
    }
}
