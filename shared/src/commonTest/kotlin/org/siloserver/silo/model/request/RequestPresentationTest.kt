package org.siloserver.silo.model.request

import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RequestPresentationTest {

    @Test
    fun onlyBuiltinRequestFieldsAndAnonymousNumbersUseCatalogText() {
        val folder = RequestOptionLabels("Library folder")
        assertEquals(UiText.Key(SharedString.RequestLibraryFolder), folder.caption)
        assertEquals(UiText.Key(SharedString.RequestQualityProfile), RequestOptionLabels("Quality profile").caption)
        assertEquals(UiText.Key(SharedString.RequestFolderNumber, listOf("12")), folder.choice("Folder 12"))
        assertEquals(UiText.Key(SharedString.RequestDestinationNumber, listOf("3")), folder.destination("Destination 3"))
        assertEquals(UiText.Raw("Destination 3D"), folder.destination("Destination 3D"))
        assertEquals(UiText.Raw("Folder 2 IMAX"), folder.choice("Folder 2 IMAX"))
        assertEquals(UiText.Raw("Folder 2"), RequestOptionLabels("Quality profile").choice("Folder 2"))
        val custom = RequestOptionLabels("Library folder backup")
        assertEquals(UiText.Raw("Library folder backup"), custom.caption)
        assertEquals(UiText.Raw("Folder 2"), custom.choice("Folder 2"))
    }

    @Test
    fun librarySearchKeepsOnlyPlayableHitsThatMayHaveRequestActions() {
        val owned = result(availability = RequestAvailability.Available)
        val missing = result()
        val series = owned.copy(mediaType = RequestMediaType.Series)
        val pending = owned.copy(request = RequestState(status = RequestStatus.Pending))
        val matches = listOf(owned, missing, series, pending)
        val status = RequestsFeatureStatus(requestsEnabled = true, selectionsSupported = true)
        assertEquals(listOf(missing, pending), matches.visibleRequestResults(status))
        assertEquals(matches, matches.visibleRequestResults(status.copy(versionsSupported = true)))
        assertEquals(listOf(missing), matches.visibleRequestResults(status.copy(selectionsSupported = false)))
        // Search only knows a series is present. Detail checks which seasons are missing.
        assertEquals(listOf(missing, series, pending), matches.visibleRequestResults(status.copy(seasonsSupported = true)))
        val requestable = series.copy(request = RequestState(requestable = true))
        assertEquals(listOf(requestable), listOf(requestable).visibleRequestResults(status))
    }

    @Test
    fun `poster url builds tmdb w500 path for relative paths`() {
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", requestPosterUrl("/poster.jpg"))
    }

    @Test
    fun `backdrop url builds tmdb w780 path for relative paths`() {
        assertEquals("https://image.tmdb.org/t/p/w780/backdrop.jpg", requestBackdropUrl("/backdrop.jpg"))
    }

    @Test
    fun `image urls pass through absolute urls and reject blanks`() {
        assertEquals("https://example.com/p.jpg", requestPosterUrl("https://example.com/p.jpg"))
        assertEquals("http://example.com/p.jpg", requestPosterUrl("http://example.com/p.jpg"))
        assertEquals("relative.jpg", requestPosterUrl("relative.jpg"))
        assertNull(requestPosterUrl(null))
        assertNull(requestPosterUrl("   "))
    }

    @Test
    fun `cards open the library only when their status reads in library`() {
        val inLibrary = result(availability = RequestAvailability.Available).copy(libraryContentId = "item-1")
        assertEquals("item-1", inLibrary.libraryItemToOpen())
        // A series in the library with missing seasons on the way opens the request.
        val seasonsComing = inLibrary.copy(request = RequestState(status = RequestStatus.Downloading, state = RequestUserState.Approved))
        assertNull(seasonsComing.libraryItemToOpen())
        val landed = request(status = RequestStatus.Completed).copy(state = RequestUserState.Available, libraryContentId = "item-2")
        assertEquals("item-2", landed.libraryItemToOpen())
        assertNull(landed.copy(state = RequestUserState.Processing).libraryItemToOpen())
    }

    private fun result(
        availability: String = RequestAvailability.Missing,
        requestStatus: String? = null,
        requestable: Boolean = false,
        reason: String = "",
    ): RequestMediaResult = RequestMediaResult(
        mediaType = RequestMediaType.Movie,
        tmdbId = 1,
        title = "Stub",
        availability = availability,
        request = RequestState(status = requestStatus, requestable = requestable, reason = reason),
    )

    private fun request(
        status: String = RequestStatus.Pending,
        outcome: String = RequestOutcome.Active,
        targets: List<RequestTarget> = emptyList(),
    ): MediaRequest = MediaRequest(
        id = "request-1",
        mediaType = RequestMediaType.Movie,
        tmdbId = 1,
        title = "Stub",
        status = status,
        outcome = outcome,
        targets = targets,
        createdAt = "2026-06-12T00:00:00Z",
        updatedAt = "2026-06-12T00:00:00Z",
    )
}
