package org.siloserver.silo.model.request

/**
 * Presentation policy shared by the mobile and TV request surfaces: TMDB
 * image URL building and card routing. Status copy lives with
 * [RequestDisplayState] and [RequestProgress].
 */

fun requestPosterUrl(path: String?): String? = requestImageUrl(path, "w500")

fun requestBackdropUrl(path: String?): String? = requestImageUrl(path, "w780")

private fun requestImageUrl(path: String?, size: String): String? {
    val value = path?.takeIf { it.isNotBlank() } ?: return null
    return when {
        value.startsWith("http://") || value.startsWith("https://") -> value
        value.startsWith("/") -> "https://image.tmdb.org/t/p/$size$value"
        else -> value
    }
}

/**
 * The one routing rule for request cards: a card whose status reads "In
 * library" opens the real item; everything else opens the request detail, so
 * the user can always see state and reason. That includes a title in the
 * library with an active request, such as a series with missing seasons coming.
 */
fun RequestMediaResult.libraryItemToOpen(): String? =
    RequestDisplayState.of(availability, request)?.libraryItemToOpen(libraryContentId)

/** Same rule for the user's own request records. */
fun MediaRequest.libraryItemToOpen(): String? =
    RequestDisplayState.of(this).libraryItemToOpen(libraryContentId)

/**
 * A playable result also belongs in Requests if the viewer can add a version
 * or manage active work. Only detail knows which seasons a playable series
 * lacks, so preserve that route when season requests are supported.
 */
fun List<RequestMediaResult>.visibleRequestResults(status: RequestsFeatureStatus?): List<RequestMediaResult> =
    filter { result ->
        when {
            result.availability != RequestAvailability.Available -> true
            status?.selectionsSupported != true -> false
            result.mediaType != RequestMediaType.Movie && result.mediaType != RequestMediaType.Series -> false
            else -> status.versionsSupported || result.request.requestable || !result.request.status.isNullOrBlank() ||
                (result.mediaType == RequestMediaType.Series && status.seasonsSupported)
        }
    }
