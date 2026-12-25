package org.siloserver.silo.repository.port

import kotlin.time.Instant
import org.siloserver.silo.model.ebook.EbookReaderProgress
import org.siloserver.silo.network.DeviceMoment

/** A page turned to here, [at] a moment of this device: CFI [location] and [progress], 0 to 1. */
data class EbookTurn(val fileId: Int, val location: String, val progress: Double, val at: DeviceMoment)

/** A place in a file of an ebook. */
data class EbookPlace(
    val location: String,
    val progress: Double,
    /** When the server saved it, by the server. Null for a page turned to here that it has not shown yet. */
    val serverTimeMs: Long? = null,
)

/** Where an ebook was left, in each of its files, by file ID. */
data class EbookPlaces(
    val byFile: Map<Int, EbookPlace> = emptyMap(),
    /** The file it was read in last, whichever device that was on. */
    val lastFileId: Int? = null,
    /** The last page turned to here, while the server may not have it. */
    val waiting: EbookTurn? = null,
) {
    val last: EbookPlace? get() = byFile[lastFileId]
}

/**
 * These places once the server has answered with [server]'s. It is the last one,
 * unless the page [EbookPlaces.waiting] here was turned to later. When it has
 * none, only that page is left: the ebook was marked unread. [serverTimeOf] puts
 * a moment of this device on the server's clock.
 */
fun EbookPlaces.answeredWith(server: EbookReaderProgress, serverTimeOf: (DeviceMoment) -> Long): EbookPlaces {
    val (fileId, place) = server.place ?: (null to null)
    val turn = waiting?.takeIf { place?.serverTimeMs == null || serverTimeOf(it.at) > place.serverTimeMs }
    val known = if (fileId != null && place != null) byFile + (fileId to place) else emptyMap()
    return if (turn == null) EbookPlaces(known, fileId)
    else EbookPlaces(known + (turn.fileId to EbookPlace(turn.location, turn.progress)), turn.fileId, turn)
}

private val EbookReaderProgress.place: Pair<Int, EbookPlace>?
    get() {
        val file = fileId ?: return null
        val at = location?.takeIf { it.isNotBlank() } ?: return null
        return file to EbookPlace(at, progress.coerceIn(0.0, 1.0), updatedAt.toEpochMsOrNull() ?: return null)
    }

/** How far someone read an ebook here, [atMs] by the server's clock. */
data class LocalReading(val progress: Double, val atMs: Long)

/** Whether something done here at [atMs], by the server's clock, is newer than the server's [serverTime], an ISO time. Without one, it is. */
internal fun isNewerPlace(atMs: Long, serverTime: String?): Boolean = atMs > (serverTime.toEpochMsOrNull() ?: return true)

/** An ISO time from the server, or null when it sent none. */
fun String?.toEpochMsOrNull(): Long? = this?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }
