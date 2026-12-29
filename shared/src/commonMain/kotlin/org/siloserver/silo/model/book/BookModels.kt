package org.siloserver.silo.model.book

import kotlinx.serialization.Transient
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import org.siloserver.silo.model.ebook.MediaPerson
import org.siloserver.silo.model.ebook.MediaRelatedContent
import org.siloserver.silo.model.ebook.MediaSeriesGroup

/*
 * A book is one title in the catalog (item type "book") without files of its
 * own. The audiobooks and ebooks people have of it are its editions, items with
 * their own IDs. BookIds.kt decides which of the two IDs a call gets.
 */

/** The formats of a book's editions, spelled as their item types are. */
object BookFormats {
    const val AUDIOBOOK = "audiobook"
    const val EBOOK = "ebook"
}

/**
 * What a card says about its book: the formats of the editions the viewer may
 * see, and the length and progress of the one the card's `play_content_id` names.
 */
@Serializable
data class BookCard(
    val formats: List<String> = emptyList(),
    /** Format of the edition that opens; the members below describe that edition. */
    val format: String = "",
    @SerialName("duration_seconds") val durationSeconds: Int? = null,
    @SerialName("page_count") val pageCount: Int? = null,
    /** Absent unless the edition is part way, and on a finished book. */
    @SerialName("progress_ratio") val progressRatio: Double? = null,
    /** Beside an ebook, the audiobook for whoever can't open that; see [asAudiobook]. */
    val audiobook: BookCardAudiobook? = null,
) {
    val hasAudiobook: Boolean get() = BookFormats.AUDIOBOOK in formats
    val hasEbook: Boolean get() = BookFormats.EBOOK in formats
}

/** The audiobook of a card that describes an ebook. */
@Serializable
data class BookCardAudiobook(
    @SerialName("content_id") val contentId: String,
    @SerialName("duration_seconds") val durationSeconds: Int? = null,
    @SerialName("progress_ratio") val progressRatio: Double? = null,
)

/** What the page of a book shows besides what every item has. */
@Serializable
data class BookDetail(
    val formats: List<String> = emptyList(),
    val format: String = "",
    @SerialName("duration_seconds") val durationSeconds: Int? = null,
    @SerialName("page_count") val pageCount: Int? = null,
    @SerialName("progress_ratio") val progressRatio: Double? = null,
    @SerialName("play_content_ids") val playContentIds: BookPlayContentIds = BookPlayContentIds(),
    val authors: List<MediaPerson> = emptyList(),
    /** Everyone who reads one of the editions; an edition names its own. */
    val narrators: List<MediaPerson> = emptyList(),
    val series: MediaSeriesGroup? = null,
    val related: MediaRelatedContent = MediaRelatedContent(),
    /** Audiobooks first. */
    val editions: List<BookEdition> = emptyList(),
)

/** The edition each format's button opens; null when the viewer can open none. */
@Serializable
data class BookPlayContentIds(
    val audiobook: String? = null,
    val ebook: String? = null,
)

/** An audiobook or ebook on the page of its book. */
@Serializable
data class BookEdition(
    @SerialName("content_id") val contentId: String,
    val format: String,
    /** Only when it is not the book's title. */
    val title: String? = null,
    val narrators: List<MediaPerson> = emptyList(),
    val publisher: String? = null,
    val year: Int? = null,
    val language: String? = null,
    val isbn: String? = null,
    val asin: String? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("poster_thumbhash") val posterThumbhash: String? = null,
    @SerialName("duration_seconds") val durationSeconds: Int? = null,
    @SerialName("page_count") val pageCount: Int? = null,
    /** An audiobook's play one after the other; an ebook's are formats of one text. Empty: it cannot be opened. */
    val files: List<BookEditionFile> = emptyList(),
    /** On one timeline over all [files]. */
    val chapters: List<BookChapter> = emptyList(),
    val played: Boolean = false,
    @SerialName("progress_ratio") val progressRatio: Double? = null,
    /** On the timeline of [chapters]; audiobooks only. */
    @SerialName("position_seconds") val positionSeconds: Double? = null,
    @SerialName("last_used_at") val lastUsedAt: String? = null,
    /** The file of an ebook its place is in, once that was asked for; the server names it apart from the page. */
    @Transient val lastReadFileId: Int? = null,
) {
    val isAudiobook: Boolean get() = format == BookFormats.AUDIOBOOK
    val isEbook: Boolean get() = format == BookFormats.EBOOK
}

@Serializable
data class BookEditionFile(
    @Serializable(with = FileIdSerializer::class)
    @SerialName("file_id") val fileId: Int,
    @SerialName("file_name") val fileName: String? = null,
    @SerialName("file_path") val filePath: String? = null,
    val container: String? = null,
    @SerialName("file_size") val fileSize: Long = 0,
    @SerialName("duration_seconds") val durationSeconds: Int? = null,
)

@Serializable
data class BookChapter(
    /** Counts from 0 over all files. */
    val index: Int = 0,
    /** Null when the file does not name it: show `index + 1`. */
    val title: String? = null,
    @SerialName("start_seconds") val startSeconds: Double = 0.0,
    @SerialName("end_seconds") val endSeconds: Double = 0.0,
    @Serializable(with = FileIdSerializer::class)
    @SerialName("file_id") val fileId: Int,
)

/** API v2 sends IDs as decimal strings; a saved page keeps them as sent. */
internal object FileIdSerializer : KSerializer<Int> {
    override val descriptor = PrimitiveSerialDescriptor("BookFileId", PrimitiveKind.STRING)
    override fun deserialize(decoder: Decoder): Int {
        val value = decoder.decodeString()
        return value.takeIf { id -> id.isNotEmpty() && id.all { it in '0'..'9' } }?.toIntOrNull()?.takeIf { it > 0 }
            ?: throw SerializationException("A file ID is not a positive decimal string.")
    }
    override fun serialize(encoder: Encoder, value: Int) = encoder.encodeString(value.toString())
}
