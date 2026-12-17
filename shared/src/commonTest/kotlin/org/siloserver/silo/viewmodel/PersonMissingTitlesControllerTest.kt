package org.siloserver.silo.viewmodel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.catalog.Person
import org.siloserver.silo.model.feature.RequestsAccess
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.PersonMissingTitle
import org.siloserver.silo.model.request.PersonMissingTitles
import org.siloserver.silo.model.request.PersonMissingTitlesCapability
import org.siloserver.silo.model.request.RequestActionHold
import org.siloserver.silo.model.request.RequestDiscoverySection
import org.siloserver.silo.model.request.RequestMediaDetail
import org.siloserver.silo.model.request.RequestMediaPage
import org.siloserver.silo.model.request.RequestMediaResult
import org.siloserver.silo.model.request.RequestOutcome
import org.siloserver.silo.model.request.RequestReason
import org.siloserver.silo.model.request.RequestState
import org.siloserver.silo.model.request.RequestStatus
import org.siloserver.silo.model.request.RequestDisplayState
import org.siloserver.silo.model.request.RequestsDiscoverResponse
import org.siloserver.silo.model.request.RequestsFeatureStatus
import org.siloserver.silo.model.request.RequestsListResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.RequestsApi
import org.siloserver.silo.network.apiv2.PageInfo
import org.siloserver.silo.repository.RequestDetailCache
import org.siloserver.silo.repository.RequestsRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The Not in library list pages by cursor as the grid scrolls. */
@OptIn(ExperimentalCoroutinesApi::class)
class PersonMissingTitlesControllerTest {

    /**
     * The repository checks held titles and request pages run on the main
     * thread; tests share its scheduler, so `advanceTimeBy` moves them too.
     */
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private data class Read(val mediaType: String?, val cursor: String?)

    /**
     * Serves [pages] in order, each page's cursor naming the next; [failNext]
     * fails one read, and [refuseCursors] refuses that many cursor reads in a
     * row with `400 invalid_cursor`.
     */
    private class PagedApi(
        private val pages: Map<String?, List<List<Int>>>,
        var capability: PersonMissingTitlesCapability = PersonMissingTitlesCapability(state = "available", allowed = true),
        var reason: String = "",
    ) : RequestsApi {
        val reads = mutableListOf<Read>()
        var capabilityFails = false
        /** Answers the capability probe in place of [capability] while set. */
        var capabilityAnswer: ApiResult<PersonMissingTitlesCapability>? = null
        var capabilityReads = 0
        /** Later pages answer `403` with [forbidError]: the profile lost access. */
        var forbidCursors = false
        var forbidError = "forbidden"
        var mineReads = 0
        /** Holds every read of a title's request detail until completed. */
        var detailGate: CompletableDeferred<Unit>? = null
        /** Answers the title's request detail while set; otherwise the read fails. */
        var detailAnswer: ApiResult<RequestMediaDetail>? = null
        /** Answers the next detail reads, in order, ahead of [detailAnswer]. */
        val detailQueue = ArrayDeque<ApiResult<RequestMediaDetail>>()
        var detailReads = 0
        var statusReads = 0
        /** Holds every requests-status read until completed. */
        var statusGate: CompletableDeferred<Unit>? = null
        /** Holds the next requests-status reads, one gate each, ahead of [statusGate]. */
        val statusGates = ArrayDeque<CompletableDeferred<Unit>>()
        /** The account may use requests (`allowed`); the server switch is [requestsEnabled]. */
        var allowed = true
        var failNext = false
        var refuseCursors = 0
        var requestsEnabled = true
        var statusFails = false
        var creates = 0
        /** Holds every list read until completed. */
        var listGate: CompletableDeferred<Unit>? = null
        /** Holds the next create until completed, then answers it with [createAnswer]. */
        var createGate: CompletableDeferred<Unit>? = null
        var createAnswer: ApiResult<MediaRequest> = ApiResult.NetworkError(IllegalStateException("unused"))
        /** Answers a read of one request while set; otherwise the read fails. */
        var getAnswer: ApiResult<MediaRequest>? = null
        /** Holds every read of one request until completed. */
        var getGate: CompletableDeferred<Unit>? = null

        override suspend fun personMissingTitles(
            personId: Long,
            mediaType: String?,
            cursor: String?,
            limit: Int?,
        ): ApiResult<PersonMissingTitles> {
            reads += Read(mediaType, cursor)
            listGate?.await()
            if (failNext) {
                failNext = false
                return ApiResult.NetworkError(IllegalStateException("offline"))
            }
            if (cursor != null && forbidCursors) return ApiResult.Error(403, forbidError, "Requests are blocked for this profile.")
            if (cursor != null && refuseCursors > 0) {
                refuseCursors -= 1
                return ApiResult.Error(400, "invalid_cursor", "The cursor no longer applies.")
            }
            val filterPages = pages.getValue(mediaType)
            val index = cursor?.removePrefix("$mediaType-")?.toInt() ?: 0
            val next = (index + 1).takeIf { it < filterPages.size }
            return ApiResult.Success(
                PersonMissingTitles(
                    tmdbLinked = true,
                    items = filterPages[index].map { id ->
                        PersonMissingTitle(
                            RequestMediaResult(
                                mediaType = mediaType ?: "movie",
                                tmdbId = id,
                                title = "T$id",
                                request = RequestState(requestable = reason.isEmpty(), reason = reason),
                            ),
                        )
                    },
                    page = PageInfo(hasMore = next != null, nextCursor = next?.let { "$mediaType-$it" }),
                ),
            )
        }

        override suspend fun personMissingTitlesCapability(): ApiResult<PersonMissingTitlesCapability> {
            capabilityReads += 1
            capabilityAnswer?.let { return it }
            return if (capabilityFails) ApiResult.NetworkError(IllegalStateException("offline")) else ApiResult.Success(capability)
        }

        override suspend fun status(): ApiResult<RequestsFeatureStatus> {
            statusReads += 1
            val gate = statusGates.removeFirstOrNull() ?: statusGate
            gate?.await()
            return statusAnswer()
        }

        private fun statusAnswer(): ApiResult<RequestsFeatureStatus> = if (statusFails) {
            ApiResult.NetworkError(IllegalStateException("offline"))
        } else {
            ApiResult.Success(
                RequestsFeatureStatus(
                    requestsEnabled = requestsEnabled,
                    allowed = allowed,
                    state = when {
                        !requestsEnabled -> "disabled"
                        !allowed -> "forbidden"
                        else -> "available"
                    },
                ),
            )
        }
        override suspend fun discover() = ApiResult.Success(RequestsDiscoverResponse())
        override suspend fun discoverRow(rowKey: String, page: Int) =
            ApiResult.Success(RequestDiscoverySection(key = rowKey, title = rowKey, page = page))
        override suspend fun search(query: String, mediaType: String?, page: Int) = ApiResult.Success(RequestMediaPage())
        override suspend fun detail(mediaType: String, tmdbId: Int): ApiResult<RequestMediaDetail> {
            detailReads += 1
            detailGate?.await()
            return detailQueue.removeFirstOrNull() ?: detailAnswer ?: unused()
        }
        override suspend fun create(request: CreateMediaRequest): ApiResult<MediaRequest> {
            creates += 1
            createGate?.await()
            return createAnswer
        }
        override suspend fun mine(status: String?, outcome: String?, limit: Int?, offset: Int?): ApiResult<RequestsListResponse> {
            mineReads += 1
            return ApiResult.Success(RequestsListResponse(mine))
        }
        /** The viewer's own requests. */
        var mine: List<MediaRequest> = emptyList()
        override suspend fun removeFailed(id: String): ApiResult<Unit> = ApiResult.Success(Unit)
        override suspend fun get(id: String): ApiResult<MediaRequest> {
            getGate?.await()
            return getAnswer ?: unused()
        }
        override suspend fun cancel(id: String): ApiResult<MediaRequest> = unused()

        private fun <T> unused(): ApiResult<T> = ApiResult.NetworkError(IllegalStateException("unused"))
    }

    private fun TestScope.controller(api: PagedApi, feature: RequestsFeatureStore? = null) =
        PersonMissingTitlesController(backgroundScope, RequestsRepository(api), personId = 7L, requestsFeature = feature)

    private val PersonMissingTitlesState.ids get() = items.map { it.result.tmdbId }

    private fun record(id: String, tmdbId: Int) = MediaRequest(
        id = id, mediaType = "movie", tmdbId = tmdbId, title = "T$tmdbId", status = RequestStatus.Pending,
        outcome = RequestOutcome.Active, createdAt = "2026-12-01T00:00:00Z", updatedAt = "2026-12-01T00:00:00Z",
    )

    @Test
    fun followsNextCursorAndStopsAtTheLastPage() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1, 2), listOf(3, 4), listOf(5))))
        val missing = controller(api)

        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertEquals(listOf(1, 2), missing.state.value.ids)
        assertTrue(missing.state.value.hasMore)

        missing.loadMore()
        runCurrent()
        missing.loadMore()
        runCurrent()
        assertEquals(listOf(1, 2, 3, 4, 5), missing.state.value.ids)
        assertFalse(missing.state.value.hasMore)

        missing.loadMore() // The last page has no cursor: nothing left to read.
        runCurrent()
        assertEquals(listOf(Read(null, null), Read(null, "null-1"), Read(null, "null-2")), api.reads)
    }

    @Test
    fun aFailedLaterPageKeepsTheTitlesAndRetriesTheSameCursor() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1, 2), listOf(3))))
        val missing = controller(api)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        api.failNext = true
        missing.loadMore()
        runCurrent()
        val failed = missing.state.value
        assertEquals(listOf(1, 2), failed.ids)
        assertTrue(failed.pagingFailed)
        assertFalse(failed.failed) // Not the whole-list error: the titles stay.

        missing.loadMore() // Scrolling does not hammer a failed page; the retry does.
        runCurrent()
        assertEquals(2, api.reads.size)

        missing.retry()
        runCurrent()
        assertEquals(listOf(1, 2, 3), missing.state.value.ids)
        assertFalse(missing.state.value.pagingFailed)
        assertEquals(Read(null, "null-1"), api.reads.last())
    }

    @Test
    fun aFilterChangeRestartsFromTheFirstPage() = runTest {
        val api = PagedApi(
            mapOf(
                null to listOf(listOf(1), listOf(2)),
                "series" to listOf(listOf(10), listOf(11)),
            ),
        )
        val missing = controller(api)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        // A cursor is bound to its filter, so the new filter reads without one.
        missing.select("series")
        runCurrent()
        assertEquals(listOf(10), missing.state.value.ids)
        missing.loadMore()
        runCurrent()
        assertEquals(listOf(10, 11), missing.state.value.ids)
        assertEquals(listOf(Read(null, null), Read("series", null), Read("series", "series-1")), api.reads)

        // Picking the filter in force reads nothing.
        missing.select("series")
        runCurrent()
        assertEquals(3, api.reads.size)

        // A pick while the library view shows waits for the list to show again.
        missing.show(PersonFilmographyView.InLibrary)
        missing.select(null)
        runCurrent()
        assertEquals(3, api.reads.size)
        assertEquals(null, missing.state.value.mediaType)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertEquals(Read(null, null), api.reads.last())
        assertEquals(listOf(1), missing.state.value.ids)
    }

    @Test
    fun aProfileBlockedFromRequestsGetsNoToggle() = runTest {
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val allowed = controller(PagedApi(mapOf(null to listOf(listOf(1)))))
        val blocked = controller(
            PagedApi(
                mapOf(null to listOf(listOf(1))),
                capability = PersonMissingTitlesCapability(state = "available", allowed = false),
            ),
        )
        runCurrent()
        assertTrue(allowed.state.value.showsToggle(linked))
        // Without a TMDB ID there are no credits to list.
        assertFalse(allowed.state.value.showsToggle(linked.copy(tmdbId = " ")))
        // The list answers 403 for this profile, so the view is not offered.
        assertFalse(blocked.state.value.showsToggle(linked))
    }

    @Test
    fun anInvalidCursorRestartsTheListOnceThenOffersTheRetry() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1, 2), listOf(3))))
        val missing = controller(api)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        // Access or the TMDB link changed: the server refuses the cursor, so read from the top.
        api.refuseCursors = 1
        missing.loadMore()
        runCurrent()
        assertEquals(listOf(Read(null, null), Read(null, "null-1"), Read(null, null)), api.reads)
        assertEquals(listOf(1, 2), missing.state.value.ids)
        assertFalse(missing.state.value.pagingFailed)
        missing.loadMore()
        runCurrent()
        assertEquals(listOf(1, 2, 3), missing.state.value.ids)

        // Refused again straight after the restart: no loop, the tail offers a retry.
        val again = PagedApi(mapOf(null to listOf(listOf(1, 2), listOf(3))))
        val looping = controller(again)
        looping.show(PersonFilmographyView.Missing)
        runCurrent()
        again.refuseCursors = 2
        looping.loadMore()
        runCurrent()
        looping.loadMore()
        runCurrent()
        assertEquals(listOf(Read(null, null), Read(null, "null-1"), Read(null, null), Read(null, "null-1")), again.reads)
        assertTrue(looping.state.value.pagingFailed)
        assertEquals(listOf(1, 2), looping.state.value.ids)

        // That cursor is refused for good: Retry reads from the top instead of resending it.
        looping.retry()
        runCurrent()
        assertEquals(Read(null, null), again.reads.last())
        assertFalse(looping.state.value.pagingFailed)
        assertEquals(listOf(1, 2), looping.state.value.ids)
    }

    @Test
    fun requestsOffComesFromTheRequestsStatusNotTheCards() = runTest {
        // Every title already has a request, so no card reads requests_disabled.
        val api = PagedApi(mapOf(null to listOf(listOf(1, 2))), reason = RequestReason.AlreadyRequested)
        api.requestsEnabled = false
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        val off = missing.state.value
        assertTrue(off.requestsOff)
        // The request page answers 409 while requests are off: cards don't open it.
        assertFalse(off.requestsOn)
    }

    @Test
    fun cardsStayInertUntilTheRequestsStatusIsKnown() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.statusFails = true
        val feature = RequestsFeatureStore(RequestsRepository(api))
        val missing = controller(api, feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        val unknown = missing.state.value
        assertFalse(unknown.requestsOn)
        assertFalse(unknown.requestsOff) // Not known to be off either: no note.
        missing.request(unknown.items.single())
        runCurrent()
        assertEquals(0, api.creates)

        api.statusFails = false
        feature.refresh()
        runCurrent()
        assertTrue(missing.state.value.requestsOn)
        missing.request(missing.state.value.items.single())
        runCurrent()
        assertEquals(1, api.creates)
    }

    @Test
    fun requestsTurningOnReloadsTheCardsReadWhileTheyWereOff() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))), reason = RequestReason.RequestsDisabled)
        api.requestsEnabled = false
        val feature = RequestsFeatureStore(RequestsRepository(api))
        val missing = controller(api, feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertFalse(missing.state.value.items.single().result.request.requestable)

        // An admin turns requests on; the foreground check probes again.
        api.requestsEnabled = true
        feature.refresh()
        runCurrent()
        assertEquals(listOf(Read(null, null), Read(null, null)), api.reads)
    }

    @Test
    fun aRequestThatLandsDuringAReloadStaysOnItsCard() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1)), "movie" to listOf(listOf(1))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        val title = missing.state.value.items.single()

        api.createGate = CompletableDeferred()
        api.createAnswer = ApiResult.Success(
            MediaRequest(
                id = "r1", mediaType = "movie", tmdbId = 1, title = "T1",
                status = "pending", outcome = "active", createdAt = "", updatedAt = "",
            ),
        )
        missing.request(title)
        runCurrent()
        // The viewer switches to Movies while the request is out; that read answers late.
        api.listGate = CompletableDeferred()
        missing.select("movie")
        runCurrent()
        api.createGate!!.complete(Unit)
        runCurrent()
        api.listGate!!.complete(Unit)
        runCurrent()

        val card = missing.state.value.items.single().result.request
        assertFalse(card.requestable)
        assertEquals("r1", card.requestId)
    }

    @Test
    fun aTapSendsTheRequestWithoutReadingTheViewersRequests() = runTest {
        // The server's duplicate check is the authority: a title imported and
        // later removed reads like a download still on its way, and must stay
        // requestable.
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        missing.request(missing.state.value.items.single())
        runCurrent()
        assertEquals(1, api.creates)
        assertEquals(0, api.mineReads)
    }

    @Test
    fun anAccountDeniedRequestsGetsInertCardsButNoServerWideNote() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.allowed = false
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        val denied = missing.state.value
        assertFalse(denied.requestsOn)
        // Requests are on for the server; only this account can't use them.
        assertFalse(denied.requestsOff)
    }

    @Test
    fun aTitleTheRequestPageSentWithoutAnAnswerStaysHeldInTheGrid() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val repository = RequestsRepository(api)
        val missing = PersonMissingTitlesController(
            backgroundScope, repository, personId = 7L, requestsFeature = RequestsFeatureStore(RequestsRepository(api)),
        )
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        // The request page's create timed out, and the viewer came back here.
        repository.holdSubmission(RequestDetailCache.Key("movie", 1))
        runCurrent()
        val title = missing.state.value.items.single()
        assertTrue(missing.state.value.isRequesting(title))
        missing.request(title)
        runCurrent()
        assertEquals(0, api.creates)

        advanceTimeBy(RequestActionHold.Lifetime)
        runCurrent()
        assertFalse(missing.state.value.isRequesting(title))
        assertTrue(repository.submissionHolds.value.held.isEmpty())
    }

    @Test
    fun anUnconfirmedRequestHoldsItsTitleUntilTheHoldLapses() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        // The send timed out: the server may still be creating the request, so
        // the reload right after can read the title as requestable.
        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        missing.request(missing.state.value.items.single())
        runCurrent()
        assertTrue(missing.state.value.items.single().result.request.requestable)
        missing.request(missing.state.value.items.single())
        runCurrent()
        assertEquals(1, api.creates)

        advanceTimeBy(RequestActionHold.Lifetime)
        runCurrent()
        missing.request(missing.state.value.items.single())
        runCurrent()
        assertEquals(2, api.creates)
    }

    @Test
    fun aDetailReadThatNeverAnswersStillLetsTheHoldLapse() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        api.detailGate = CompletableDeferred()
        missing.request(missing.state.value.items.single())
        runCurrent()
        assertTrue(missing.state.value.isRequesting(missing.state.value.items.single()))

        advanceTimeBy(RequestActionHold.Lifetime)
        runCurrent()
        assertFalse(missing.state.value.isRequesting(missing.state.value.items.single()))
    }

    @Test
    fun aRefusedRequestShowsWhatTheTitlesDetailSays() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1, 2))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        api.createAnswer = ApiResult.Error(409, "conflict", "Already requested or available.")

        // Someone else's request is waiting: the card shows it.
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(
                mediaType = "movie", tmdbId = 1, title = "T1",
                request = RequestState(status = RequestStatus.Pending, requestable = false, requestId = "r9"),
            ),
        )
        missing.request(missing.state.value.items[0])
        runCurrent()
        val pending = missing.state.value.items[0].result
        assertEquals(RequestDisplayState.Pending, RequestDisplayState.of(pending.availability, pending.request))

        // The detail still offers Request (a series the library holds under
        // the same TVDB ID): the card shows the title as in the library.
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(mediaType = "movie", tmdbId = 2, title = "T2", request = RequestState(requestable = true)),
        )
        missing.request(missing.state.value.items[1])
        runCurrent()
        val held = missing.state.value.items[1].result
        assertFalse(held.request.requestable)
        assertEquals(RequestDisplayState.InLibrary, RequestDisplayState.of(held.availability, held.request))
        assertEquals(2, api.detailReads)
    }

    @Test
    fun aRefusedRequestStaysBusyUntilItsDetailReadAndYieldsToANewerEvent() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val repository = RequestsRepository(api)
        val missing = PersonMissingTitlesController(
            backgroundScope, repository, personId = 7L, requestsFeature = RequestsFeatureStore(RequestsRepository(api)),
        )
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        api.createAnswer = ApiResult.Error(409, "conflict", "Already requested or available.")
        api.detailGate = CompletableDeferred()
        missing.request(missing.state.value.items.single())
        runCurrent()

        // Still busy while the detail read is out: a second tap sends nothing.
        val title = missing.state.value.items.single()
        assertTrue(missing.state.value.isRequesting(title))
        missing.request(title)
        runCurrent()
        assertEquals(1, api.creates)

        // A request lands for the title meanwhile; the older read must not undo it.
        api.createAnswer = ApiResult.Success(
            MediaRequest(
                id = "r2", mediaType = "movie", tmdbId = 1, title = "T1", status = RequestStatus.Pending, outcome = RequestOutcome.Active,
                createdAt = "2026-12-01T00:00:00Z", updatedAt = "2026-12-01T00:00:00Z",
            ),
        )
        repository.create(CreateMediaRequest(mediaType = "movie", tmdbId = 1, title = "T1"))
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(mediaType = "movie", tmdbId = 1, title = "T1", request = RequestState(requestable = true)),
        )
        api.detailGate!!.complete(Unit)
        runCurrent()
        val card = missing.state.value.items.single()
        assertFalse(missing.state.value.isRequesting(card))
        assertEquals("r2", card.result.request.requestId)
        assertEquals(RequestDisplayState.Pending, RequestDisplayState.of(card.result.availability, card.result.request))
    }

    @Test
    fun aRefusedRequestWhoseDetailCannotBeReadOnlyStopsOfferingRequest() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        api.createAnswer = ApiResult.Error(409, "conflict", "Already requested or available.")

        missing.request(missing.state.value.items.single())
        runCurrent()
        val card = missing.state.value.items.single().result
        assertFalse(card.request.requestable)
        // A duplicate request and a title in the library refuse alike: no badge.
        assertEquals(RequestDisplayState.Unavailable(null), RequestDisplayState.of(card.availability, card.request))
    }

    @Test
    fun aHoldChecksAtGrowingIntervalsAndNotWhileRequestsAreOff() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        lateinit var feature: RequestsFeatureStore
        val repository = RequestsRepository(api, requestsAccess = { feature.access.value })
        feature = RequestsFeatureStore(repository)
        val missing = PersonMissingTitlesController(backgroundScope, repository, personId = 7L, requestsFeature = feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        missing.request(missing.state.value.items.single())
        runCurrent()

        assertEquals(0, api.detailReads)
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(1, api.detailReads)
        advanceTimeBy(3.seconds)
        runCurrent()
        assertEquals(2, api.detailReads)

        // Requests turned off: nothing to confirm until they're back.
        api.requestsEnabled = false
        feature.refresh()
        runCurrent()
        advanceTimeBy(40.seconds)
        runCurrent()
        assertEquals(2, api.detailReads)
    }

    @Test
    fun aRequestTheRequestPageSentWithoutAnAnswerShowsOnTheGridCardOnceConfirmed() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val repository = RequestsRepository(api)
        val missing = PersonMissingTitlesController(
            backgroundScope, repository, personId = 7L, requestsFeature = RequestsFeatureStore(repository),
        )
        missing.show(PersonFilmographyView.Missing)
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(mediaType = "movie", tmdbId = 1, title = "T1", request = RequestState(requestable = true)),
        )
        val page = RequestDetailViewModel(repository, "movie", 1)
        runCurrent()

        // The page's create times out, but the server committed it: the
        // page's own re-read already shows the request.
        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(
                mediaType = "movie", tmdbId = 1, title = "T1",
                request = RequestState(status = RequestStatus.Pending, requestable = false, requestId = "r1", requestedByViewer = true),
            ),
        )
        api.getAnswer = ApiResult.Success(record("r1", tmdbId = 1))
        page.submitRequest()
        runCurrent()
        advanceTimeBy(2.seconds)
        runCurrent()

        // The grid's card shows the request rather than offering Request again.
        val card = missing.state.value.items.single()
        assertEquals("r1", card.result.request.requestId)
        assertFalse(card.result.request.requestable)
        assertFalse(missing.state.value.isRequesting(card))
        assertEquals(1, api.creates)
    }

    @Test
    fun aTitleTheGridHoldsIsBusyOnARequestPageOpenedMeanwhile() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val repository = RequestsRepository(api)
        val missing = PersonMissingTitlesController(
            backgroundScope, repository, personId = 7L, requestsFeature = RequestsFeatureStore(repository),
        )
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        missing.request(missing.state.value.items.single())
        runCurrent()

        // The detail still reads as requestable: the server may not have committed yet.
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(mediaType = "movie", tmdbId = 1, title = "T1", request = RequestState(requestable = true)),
        )
        val page = RequestDetailViewModel(repository, "movie", 1)
        runCurrent()
        assertTrue(page.uiState.value.isSubmissionUnconfirmed)
        assertNotEquals(RequestPrimaryAction.Request, page.uiState.value.primaryAction)
    }

    @Test
    fun someoneElsesRequestFoundByTheCheckStopsTheCardOfferingRequest() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        missing.request(missing.state.value.items.single())
        runCurrent()

        // Another account's request landed: the server names no request to this viewer.
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(
                mediaType = "movie", tmdbId = 1, title = "T1",
                request = RequestState(status = RequestStatus.Pending, requestable = false, reason = RequestReason.AlreadyRequested),
            ),
        )
        advanceTimeBy(2.seconds)
        runCurrent()
        val card = missing.state.value.items.single()
        assertFalse(card.result.request.requestable)
        assertFalse(missing.state.value.isRequesting(card))
    }

    @Test
    fun aRecordLookupThatOutlastsTheHoldStillLeavesTheCardRequested() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        missing.request(missing.state.value.items.single())
        runCurrent()

        // The detail shows the viewer's request; reading its record never answers.
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(
                mediaType = "movie", tmdbId = 1, title = "T1",
                request = RequestState(status = RequestStatus.Pending, requestable = false, requestId = "r1", requestedByViewer = true),
            ),
        )
        api.getGate = CompletableDeferred()
        advanceTimeBy(RequestActionHold.Lifetime + 1.seconds)
        runCurrent()
        val card = missing.state.value.items.single()
        assertFalse(card.result.request.requestable)
        assertEquals("r1", card.result.request.requestId)
        assertFalse(missing.state.value.isRequesting(card))
    }

    @Test
    fun aHoldThatSettlesWhileTheListReloadsStaysOnItsCard() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        missing.request(missing.state.value.items.single())
        runCurrent()

        // A refresh goes out and answers late, with the title as it read before the request.
        api.listGate = CompletableDeferred()
        missing.refresh()
        runCurrent()
        // Meanwhile the check finds another account's request, which names no record to this viewer.
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(
                mediaType = "movie", tmdbId = 1, title = "T1",
                request = RequestState(status = RequestStatus.Pending, requestable = false, reason = RequestReason.AlreadyRequested),
            ),
        )
        advanceTimeBy(2.seconds)
        runCurrent()
        api.listGate!!.complete(Unit)
        runCurrent()

        val card = missing.state.value.items.single()
        assertFalse(card.result.request.requestable)
        assertEquals(RequestReason.AlreadyRequested, card.result.request.reason)
        assertFalse(missing.state.value.isRequesting(card))
    }

    @Test
    fun aHoldSettledBeforeAReadDoesNotOverrideWhatTheReadShows() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        missing.request(missing.state.value.items.single())
        runCurrent()
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(
                mediaType = "movie", tmdbId = 1, title = "T1",
                request = RequestState(status = RequestStatus.Pending, requestable = false, reason = RequestReason.AlreadyRequested),
            ),
        )
        advanceTimeBy(2.seconds)
        runCurrent()
        assertFalse(missing.state.value.items.single().result.request.requestable)

        // That request was declined since: a refresh started after the settlement shows Request again.
        missing.refresh()
        runCurrent()
        assertTrue(missing.state.value.items.single().result.request.requestable)
    }

    @Test
    fun aRequestPageReadsAgainWhenItsOwnRecordIsRemoved() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val repository = RequestsRepository(api)
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(mediaType = "movie", tmdbId = 1, title = "T1", request = RequestState(requestable = true)),
        )
        api.mine = listOf(record("r1", tmdbId = 1).copy(status = RequestStatus.Failed, outcome = RequestOutcome.Failed))
        val page = RequestDetailViewModel(repository, "movie", 1)
        runCurrent()
        val shown = page.uiState.value.record!!

        // Removed from My Requests while this page sits in the back stack.
        repository.removeFailed(shown)
        runCurrent()
        assertEquals(null, page.uiState.value.record)
    }

    @Test
    fun aConfirmedCreateShowsOnAnOpenRequestPageEvenWhenItsRefreshFails() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val repository = RequestsRepository(api)
        api.detailAnswer = ApiResult.Success(
            RequestMediaDetail(mediaType = "movie", tmdbId = 1, title = "T1", request = RequestState(requestable = true)),
        )
        val page = RequestDetailViewModel(repository, "movie", 1)
        runCurrent()
        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        page.submitRequest()
        runCurrent()

        // The check reads the viewer's request; every read after it fails.
        api.detailAnswer = null
        api.detailQueue += ApiResult.Success(
            RequestMediaDetail(
                mediaType = "movie", tmdbId = 1, title = "T1",
                request = RequestState(status = RequestStatus.Pending, requestable = false, requestId = "r1", requestedByViewer = true),
            ),
        )
        api.getAnswer = ApiResult.Success(record("r1", tmdbId = 1))
        advanceTimeBy(2.seconds)
        runCurrent()
        val state = page.uiState.value
        assertFalse(state.isSubmissionUnconfirmed)
        assertEquals("r1", state.record?.id)
        assertEquals(RequestPrimaryAction.Status(RequestDisplayState.Pending), state.primaryAction)
    }

    @Test
    fun aHeldTitleIsCheckedOnceWithTwoPersonPagesOpen() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val repository = RequestsRepository(api)
        val feature = RequestsFeatureStore(repository)
        val first = PersonMissingTitlesController(backgroundScope, repository, personId = 7L, requestsFeature = feature)
        val second = PersonMissingTitlesController(backgroundScope, repository, personId = 7L, requestsFeature = feature)
        first.show(PersonFilmographyView.Missing)
        second.show(PersonFilmographyView.Missing)
        runCurrent()

        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        first.request(first.state.value.items.single())
        runCurrent()
        assertTrue(second.state.value.isRequesting(second.state.value.items.single()))

        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(1, api.detailReads)
    }

    @Test
    fun refreshAsksForTheCapabilityAgainAfterAFailedProbe() = runTest {
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.capabilityFails = true
        val missing = controller(api)
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))

        api.capabilityFails = false
        missing.refresh()
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))
    }

    @Test
    fun aServerErrorDuringTheCapabilityProbeIsAskedAgainOnRefresh() = runTest {
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.capabilityAnswer = ApiResult.Error(502, "", "Bad gateway")
        val missing = controller(api)
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))

        api.capabilityAnswer = null
        missing.refresh()
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))
    }

    @Test
    fun refreshAsksForTheRequestsStatusWhileItIsUnknown() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.statusFails = true
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertFalse(missing.state.value.requestsOn)

        api.statusFails = false
        missing.refresh()
        runCurrent()
        assertTrue(missing.state.value.requestsOn)
    }

    @Test
    fun aForbiddenPageDropsTheListAndHidesTheToggle() = runTest {
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val api = PagedApi(mapOf(null to listOf(listOf(1), listOf(2))))
        val missing = controller(api)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))

        // A household manager blocked requests for this profile meanwhile.
        api.forbidCursors = true
        missing.loadMore()
        runCurrent()
        val blocked = missing.state.value
        assertFalse(blocked.showsToggle(linked))
        assertTrue(blocked.items.isEmpty())
        assertEquals(PersonFilmographyView.InLibrary, blocked.view)
    }

    @Test
    fun losingRequestAccessAsksForTheCapabilityAgain() = runTest {
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        val missing = controller(api, feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        // The server switch goes off: the list still reads, so browsing stays.
        api.requestsEnabled = false
        feature.refresh()
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))
        assertEquals(listOf(1), missing.state.value.ids)

        // This profile is blocked: the capability now says so.
        api.requestsEnabled = true
        feature.refresh()
        runCurrent()
        api.allowed = false
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = false)
        feature.refresh()
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))
        assertTrue(missing.state.value.items.isEmpty())

        // Unblocked: getting requests back asks for the capability again,
        // and the toggle waits for an answer.
        api.allowed = true
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = true)
        api.capabilityAnswer = ApiResult.Error(503, "", "Unavailable")
        feature.refresh()
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))
        api.capabilityAnswer = null
        missing.refresh()
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))

        // Blocked again; pull to refresh asks a refusing capability again.
        api.allowed = false
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = false)
        feature.refresh()
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = true)
        missing.refresh()
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))
    }

    @Test
    fun requestsComingBackOnKeepTheListWhenCollectedEagerly() = runTest {
        // Collected eagerly (as on the main dispatcher), a status change must
        // never read for a moment as this profile being denied.
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val eager = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.requestsEnabled = false
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = PersonMissingTitlesController(eager, RequestsRepository(api), personId = 7L, requestsFeature = feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertEquals(listOf(1), missing.state.value.ids)

        api.requestsEnabled = true
        feature.refresh()
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))
        assertEquals(PersonFilmographyView.Missing, missing.state.value.view)
        assertEquals(listOf(1), missing.state.value.ids)
    }

    @Test
    fun aBlockThatLeavesTheRequestsStatusAloneDropsTheListOnReturnOrReopen() = runTest {
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        // The server switch stays off throughout, so the status never changes.
        api.requestsEnabled = false
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = controller(api, feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertEquals(listOf(1), missing.state.value.ids)

        // Blocked while the app was in the background.
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = false)
        feature.refreshAfterReturnToForeground()
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))
        assertTrue(missing.state.value.items.isEmpty())

        // Unblocked, and the list read again; then blocked while it sat in
        // the background of the page: reopening it checks.
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = true)
        feature.refreshAfterReturnToForeground()
        runCurrent()
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertEquals(listOf(1), missing.state.value.ids)
        missing.show(PersonFilmographyView.InLibrary)
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = false)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))
        assertTrue(missing.state.value.items.isEmpty())
    }

    @Test
    fun aReturnThatChangesTheRequestsStatusAsksForTheCapabilityOnce() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.requestsEnabled = false
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        // Collected eagerly, so each check runs as soon as it is asked for.
        val eager = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val missing = PersonMissingTitlesController(eager, RequestsRepository(api), personId = 7L, requestsFeature = feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        val reads = api.capabilityReads

        // Blocked while away, and the status shows it: one check, not two.
        api.requestsEnabled = true
        api.allowed = false
        feature.refreshAfterReturnToForeground()
        runCurrent()
        assertEquals(reads + 1, api.capabilityReads)
    }

    @Test
    fun goingFromRequestsSwitchedOffToBlockedDropsTheList() = runTest {
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.requestsEnabled = false
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = controller(api, feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))
        assertEquals(listOf(1), missing.state.value.ids)

        // Straight from the server switch to this profile being blocked.
        api.requestsEnabled = true
        api.allowed = false
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = false)
        feature.refresh()
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))
        assertTrue(missing.state.value.items.isEmpty())
    }

    @Test
    fun refreshAndOpeningTheListReadTheRequestsStatusAgain() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = controller(api, feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertTrue(missing.state.value.requestsOn)

        // Requests went off on the server since the app last asked.
        api.requestsEnabled = false
        missing.refresh()
        runCurrent()
        assertFalse(missing.state.value.requestsOn)

        api.requestsEnabled = true
        missing.show(PersonFilmographyView.InLibrary)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertTrue(missing.state.value.requestsOn)
    }

    @Test
    fun aReopenedListWaitsForTheRequestsStatusBeforeItsCardsAct() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = controller(api, feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertTrue(missing.state.value.requestsOn)
        missing.show(PersonFilmographyView.InLibrary)

        // Reopened: the titles show at once, but act only once the status answers.
        api.statusGate = CompletableDeferred()
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertEquals(listOf(1), missing.state.value.ids)
        assertFalse(missing.state.value.requestsOn)
        missing.request(missing.state.value.items.single())
        runCurrent()
        assertEquals(0, api.creates)
        api.statusGate!!.complete(Unit)
        runCurrent()
        assertTrue(missing.state.value.requestsOn)

        // A failed check keeps them off and offers the retry.
        api.statusGate = null
        api.statusFails = true
        missing.show(PersonFilmographyView.InLibrary)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertFalse(missing.state.value.requestsOn)
        assertTrue(missing.state.value.requestsCheckFailed)
        api.statusFails = false
        missing.retryRequestsCheck()
        runCurrent()
        assertTrue(missing.state.value.requestsOn)
        assertFalse(missing.state.value.requestsCheckFailed)
    }

    @Test
    fun aFirstOpenWaitsForTheRequestsStatusBeforeItsCardsAct() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = controller(api, feature)
        runCurrent()

        // The app heard "on" earlier; the list answers before the new status read.
        api.statusGate = CompletableDeferred()
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertEquals(listOf(1), missing.state.value.ids)
        assertFalse(missing.state.value.requestsOn)
        missing.request(missing.state.value.items.single())
        runCurrent()
        assertEquals(0, api.creates)
        api.statusGate!!.complete(Unit)
        runCurrent()
        assertTrue(missing.state.value.requestsOn)
    }

    /** A list read once, reopened while the requests status can't be read. */
    private fun TestScope.reopenedWithAFailedStatusCheck(api: PagedApi, feature: RequestsFeatureStore): PersonMissingTitlesController {
        val missing = controller(api, feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        missing.show(PersonFilmographyView.InLibrary)
        api.statusFails = true
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertTrue(missing.state.value.requestsCheckFailed)
        api.statusFails = false
        return missing
    }

    @Test
    fun aNewAnswerAboutRequestsAccessClearsAFailedStatusCheck() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = reopenedWithAFailedStatusCheck(api, feature)

        // Another read hears that requests went off, then on again.
        api.requestsEnabled = false
        feature.refresh()
        runCurrent()
        assertFalse(missing.state.value.requestsCheckFailed)
        api.requestsEnabled = true
        feature.refresh()
        runCurrent()
        assertTrue(missing.state.value.requestsOn)
    }

    @Test
    fun aDroppedListForgetsAFailedStatusCheck() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1), listOf(2))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = reopenedWithAFailedStatusCheck(api, feature)

        // The profile lost the list: the next page answers 403.
        api.forbidCursors = true
        missing.loadMore()
        runCurrent()
        assertEquals(PersonFilmographyView.InLibrary, missing.state.value.view)
        assertFalse(missing.state.value.requestsCheckFailed)
        assertFalse(missing.state.value.requestsChecking)
    }

    @Test
    fun aReturnToTheAppThatReadsTheStatusClearsAFailedStatusCheck() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = reopenedWithAFailedStatusCheck(api, feature)

        // Back online on return, with requests still on: the status answers unchanged.
        feature.refreshAfterReturnToForeground()
        runCurrent()
        assertFalse(missing.state.value.requestsCheckFailed)
        assertTrue(missing.state.value.requestsOn)
    }

    @Test
    fun aReturnToTheAppLeavesTheListsOwnStatusCheckWaiting() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = controller(api, feature)
        runCurrent()

        // The return's status read goes out first; the list opens while it is out and sends its own.
        val sentBeforeOpen = CompletableDeferred<Unit>()
        val sentForOpen = CompletableDeferred<Unit>()
        api.statusGates.addLast(sentBeforeOpen)
        api.statusGates.addLast(sentForOpen)
        backgroundScope.launch { feature.refreshAfterReturnToForeground() }
        runCurrent()
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertTrue(missing.state.value.requestsChecking)

        // The earlier read answers unchanged: the cards still wait for the open's own read.
        sentBeforeOpen.complete(Unit)
        runCurrent()
        assertTrue(missing.state.value.requestsChecking)
        assertFalse(missing.state.value.requestsOn)
        sentForOpen.complete(Unit)
        runCurrent()
        assertTrue(missing.state.value.requestsOn)
    }

    @Test
    fun aReturnToTheAppWhoseStatusReadFailsAsksForNothingMore() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        controller(api, feature)
        runCurrent()
        val probes = api.capabilityReads

        api.statusFails = true
        feature.refreshAfterReturnToForeground()
        runCurrent()
        assertEquals(probes, api.capabilityReads)
    }

    @Test
    fun goingFromBlockedToRequestsSwitchedOffAsksARefusingCapabilityAgain() = runTest {
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.allowed = false
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = false)
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = controller(api, feature)
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))

        // Unblocked while the server switch went off: the list is browsable again.
        api.allowed = true
        api.requestsEnabled = false
        api.capability = PersonMissingTitlesCapability(state = "available", allowed = true)
        feature.refreshAfterReturnToForeground()
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))
        assertTrue(missing.state.value.requestsOff)
    }

    @Test
    fun aListRefusedForThisProfileReadsTheRequestsStatusAgain() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1), listOf(2))))
        val repository = RequestsRepository(api)
        val feature = RequestsFeatureStore(repository, backgroundScope)
        feature.refresh()
        val missing = PersonMissingTitlesController(backgroundScope, repository, personId = 7L, requestsFeature = feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertEquals(RequestsAccess.On, feature.access.value)

        // Blocked meanwhile: the next page is refused, which the profile menu and search hear about too.
        api.allowed = false
        api.forbidCursors = true
        api.forbidError = "permission_denied"
        missing.loadMore()
        runCurrent()
        assertEquals(RequestsAccess.Denied, feature.access.value)
        assertEquals(PersonFilmographyView.InLibrary, missing.state.value.view)
    }

    @Test
    fun retryReloadsAFailedListWhileTheStatusCheckHasFailed() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1)), "series" to listOf(listOf(2))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        val missing = reopenedWithAFailedStatusCheck(api, feature)
        api.statusFails = true
        api.failNext = true
        missing.select("series")
        runCurrent()
        assertTrue(missing.state.value.failed)

        missing.retry()
        runCurrent()
        assertEquals(listOf(2), missing.state.value.ids)
        assertTrue(missing.state.value.requestsCheckFailed)
    }

    @Test
    fun aPageOpenedWithRequestsKnownOffAsksForTheCapabilityOnce() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.allowed = false
        val feature = RequestsFeatureStore(RequestsRepository(api))
        feature.refresh()
        controller(api, feature)
        runCurrent()
        assertEquals(1, api.capabilityReads)
    }

    @Test
    fun theFirstRequestsStatusAnswerAfterThePageOpensIsNoAccessChange() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.allowed = false
        api.statusGate = CompletableDeferred()
        controller(api, RequestsFeatureStore(RequestsRepository(api)))
        runCurrent()
        assertEquals(1, api.capabilityReads)

        api.statusGate!!.complete(Unit)
        runCurrent()
        assertEquals(1, api.capabilityReads)
    }

    @Test
    fun theRequestsStatusIsAskedOnceWhileAnAskIsOut() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        api.statusGate = CompletableDeferred()
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        runCurrent()
        missing.refresh()
        runCurrent()
        assertEquals(1, api.statusReads)
        api.statusGate!!.complete(Unit)
        runCurrent()
        assertTrue(missing.state.value.requestsOn)
    }

    @Test
    fun aRecheckThatFailsAfterLosingRequestAccessHidesTheListUntilItAnswers() = runTest {
        val linked = Person(id = 7, name = "Emilia Clarke", tmdbId = "1223786")
        val api = PagedApi(mapOf(null to listOf(listOf(1))))
        val feature = RequestsFeatureStore(RequestsRepository(api))
        val missing = controller(api, feature)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        assertEquals(listOf(1), missing.state.value.ids)

        // This profile is blocked, and the recheck of the list's capability fails.
        api.capabilityAnswer = ApiResult.Error(503, "", "Unavailable")
        api.allowed = false
        feature.refresh()
        runCurrent()
        assertFalse(missing.state.value.showsToggle(linked))
        assertTrue(missing.state.value.items.isEmpty())

        // Each refresh asks again until the server answers.
        val reads = api.capabilityReads
        missing.refresh()
        runCurrent()
        assertEquals(reads + 1, api.capabilityReads)
        assertFalse(missing.state.value.showsToggle(linked))

        api.capabilityAnswer = null
        missing.refresh()
        runCurrent()
        assertTrue(missing.state.value.showsToggle(linked))
    }

    @Test
    fun anUnconfirmedRequestKeepsTheCardsOnScreen() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1, 2), listOf(3))))
        val missing = controller(api, RequestsFeatureStore(RequestsRepository(api)))
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        missing.loadMore()
        runCurrent()
        val readsBefore = api.reads.size

        api.createAnswer = ApiResult.NetworkError(IllegalStateException("timeout"))
        missing.request(missing.state.value.items.last())
        runCurrent()
        assertEquals(listOf(1, 2, 3), missing.state.value.ids)
        assertFalse(missing.state.value.isLoading)

        advanceTimeBy(RequestActionHold.Lifetime)
        runCurrent()
        assertEquals(listOf(1, 2, 3), missing.state.value.ids)
        assertEquals(readsBefore, api.reads.size)
    }

    @Test
    fun repeatedPagesWithNothingNewStopAtTheRetry() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1), listOf(1), listOf(1), listOf(1), listOf(2))))
        val missing = controller(api)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        repeat(3) {
            missing.loadMore()
            runCurrent()
        }
        assertTrue(missing.state.value.pagingFailed)
        assertEquals(listOf(1), missing.state.value.ids)
    }

    @Test
    fun aLastPageWithNothingNewEndsThePagingWithoutARetry() = runTest {
        // The third page in a row with nothing new is also the last one.
        val api = PagedApi(mapOf(null to listOf(listOf(1), listOf(1), listOf(1), listOf(1))))
        val missing = controller(api)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()

        repeat(3) {
            missing.loadMore()
            runCurrent()
        }
        val ended = missing.state.value
        assertEquals(listOf(1), ended.ids)
        assertFalse(ended.hasMore)
        assertFalse(ended.pagingFailed)
    }

    @Test
    fun aPageWithNothingNewStillAdvancesThePaging() = runTest {
        val api = PagedApi(mapOf(null to listOf(listOf(1, 2), listOf(1), listOf(3))))
        val missing = controller(api)
        missing.show(PersonFilmographyView.Missing)
        runCurrent()
        val before = missing.state.value.pagesRead

        missing.loadMore()
        runCurrent()
        // Nothing new to show, but the grid must still see the page land to ask for the next.
        assertEquals(listOf(1, 2), missing.state.value.ids)
        assertTrue(missing.state.value.pagesRead > before)
        assertTrue(missing.state.value.hasMore)

        missing.loadMore()
        runCurrent()
        assertEquals(listOf(1, 2, 3), missing.state.value.ids)
    }
}
