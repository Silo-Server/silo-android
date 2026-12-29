package org.siloserver.silo.repository

import org.siloserver.silo.model.ebook.EbookReaderProgress
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.port.EbookPlace
import org.siloserver.silo.repository.port.UserItemStatePort

/** Where someone was last in an ebook, or null for nowhere. Without [byServer] it is only what this device knows. */
data class LastEbookPlace(
    val place: EbookPlace?,
    val byServer: Boolean,
    /** Whether the server could be reached. Null when it wasn't asked, because this device knows better. */
    val reached: Boolean? = null,
)

/**
 * Where an ebook opens, for the reader and for the page that says it.
 *
 * What still waits on this device is sent first, and then the server's answer
 * counts: which of two devices was later is for the server to decide. A page
 * turned to here counts only while the server can't have it.
 */
class EbookPlaces(
    private val here: UserItemStatePort,
    private val server: EbookReaderRepository,
    /** Who is signed in, and with which profile. Null in tests with only one. */
    private val currentOwner: (suspend () -> AuthScopeSnapshot?)? = null,
    /** Tries to send what waits of an ebook, for no longer than opening it may take anyway. */
    private val sendWaiting: suspend (contentId: String) -> Unit = {},
) {
    /** The last place of [scope]'s profile, by default the one active now. Null when another one became active meanwhile. */
    suspend fun last(contentId: String, scope: AuthScopeSnapshot? = null): LastEbookPlace? {
        val owner = scope ?: currentOwner?.invoke()
        if (here.lastEbookTurn(contentId)?.waits == true) sendWaiting(contentId)
        val before = here.lastEbookTurn(contentId)
        val answer = if (before?.waits == true) null else server.getProgress(contentId, owner)
        // An answer that was asked for before a page was turned here doesn't know of it.
        val now = here.lastEbookTurn(contentId)
        // What this device stores is read for the active profile, which must have been the same all along.
        if (currentOwner != null && !owner.isStill(currentOwner.invoke())) return null
        val reached = answer?.let { it !is ApiResult.NetworkError }
        return if (answer is ApiResult.Success && now == before) LastEbookPlace(answer.data.place, byServer = true, reached)
        else LastEbookPlace(now?.place, byServer = false, reached)
    }

    private fun AuthScopeSnapshot?.isStill(current: AuthScopeSnapshot?): Boolean =
        if (this == null) current == null else isSameIdentityAs(current) && profileId == current?.profileId

    private val EbookReaderProgress.place: EbookPlace?
        get() {
            val file = fileId ?: return null
            val at = location?.takeIf { it.isNotBlank() } ?: return null
            return EbookPlace(file, at, progress.coerceIn(0.0, 1.0))
        }
}
