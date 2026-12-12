package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestActionHold
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.RequestAttention
import org.siloserver.silo.model.request.RequestDisplayState
import org.siloserver.silo.model.request.RequestFollowEvent
import org.siloserver.silo.model.request.RequestMediaDetail
import org.siloserver.silo.model.request.RequestMediaResult
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.model.request.RequestOutcome
import org.siloserver.silo.model.request.RequestProgress
import org.siloserver.silo.model.request.RequestReason
import org.siloserver.silo.model.request.RequestState
import org.siloserver.silo.model.request.RequestUnconfirmedToken
import org.siloserver.silo.model.request.requestReasonText
import org.siloserver.silo.model.request.requestStatusWithDetail
import org.siloserver.silo.model.request.applyingFollow
import org.siloserver.silo.model.request.applyingFollowUpdate
import org.siloserver.silo.model.request.toRequestState
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.repository.RequestDetailCache
import org.siloserver.silo.repository.RequestsRepository

/**
 * The single primary action on a request detail page, computed from server
 * state on every read so the button never disagrees with the server. The UI
 * renders exactly one button whose label and action vary by case, so TV focus
 * stays put as it morphs.
 */
sealed interface RequestPrimaryAction {
    data object Loading : RequestPrimaryAction
    /** The one-tap request. */
    data object Request : RequestPrimaryAction
    /** Submit in flight: same button, relabeled. */
    data object Submitting : RequestPrimaryAction
    /** A request exists (or the title is blocked); not interactive. */
    data class Status(val state: RequestDisplayState) : RequestPrimaryAction
    /** Already in the library: the button opens the item. */
    data class OpenInLibrary(val contentId: String) : RequestPrimaryAction

    val isInteractive: Boolean get() = this == Request || this is OpenInLibrary
}

data class RequestDetailUiState(
    val detail: RequestMediaDetail? = null,
    /** False while the page shows a cached or provisional first frame. */
    val hasFreshDetail: Boolean = false,
    /** The signed-in user's own record for this title: stage timestamps, targets, and the id to cancel. */
    val record: MediaRequest? = null,
    val isLoading: Boolean = false,
    val error: UiText? = null,
    val isSubmitting: Boolean = false,
    /**
     * A create for this title, from this page or another surface, got no usable
     * answer: the action stays held while [RequestsRepository.submissionHolds] holds it.
     */
    val isSubmissionUnconfirmed: Boolean = false,
    val isCancelling: Boolean = false,
    /** A cancel was sent without a usable answer; Cancel stays hidden until the request changes, or the hold lapses. */
    val isCancelUnconfirmed: Boolean = false,
    /** Inline message near the action for a failed create or cancel. */
    val actionErrorMessage: RequestActionMessage? = null,
    /** The server takes follows (`follow_supported`). */
    val followSupported: Boolean = false,
    /** A follow or unfollow is in flight; the action keeps its place and label. */
    val isFollowPending: Boolean = false,
    /** Confirms the last follow or unfollow, in the slot the action error uses. */
    val followNotice: RequestActionMessage? = null,
    /** Bumped when the server accepts a new request, for the success haptic. */
    val submittedCount: Int = 0,
) {
    val primaryAction: RequestPrimaryAction
        get() {
            val detail = detail ?: return RequestPrimaryAction.Loading
            // The same state as the title's card: a title in the library opens
            // only when no active request says otherwise.
            val state = RequestDisplayState.of(detail.availability, detail.request)
            state?.libraryItemToOpen(detail.libraryContentId)?.let { return RequestPrimaryAction.OpenInLibrary(it) }
            if (isSubmitting) return RequestPrimaryAction.Submitting
            if (isSubmissionUnconfirmed) {
                return RequestPrimaryAction.Status(RequestDisplayState.Unavailable(RequestUnconfirmedToken))
            }
            // A failed or declined request no longer blocks a new one: when the
            // server calls the title requestable, the status shows on the card
            // and progress, and the action stays Request (Again).
            val endedButRequestable = state is RequestDisplayState.NeedsAttention && detail.request.requestable
            if (state != null && !endedButRequestable) return RequestPrimaryAction.Status(state)
            // The title annotation drops a request whose download finished but
            // hasn't reached the library, and would offer a duplicate request;
            // the user's own record still knows it's on the way.
            activeRecordState?.let { return RequestPrimaryAction.Status(it) }
            return RequestPrimaryAction.Request
        }

    /**
     * The user's own request for this title that ended without landing (failed
     * or declined), when that's the latest word on it.
     */
    val endedRequest: MediaRequest?
        get() = currentOwnRecord?.takeIf { RequestDisplayState.of(it) is RequestDisplayState.NeedsAttention }

    /**
     * Stage-track state for a request that exists: the user's record when they
     * have one, otherwise the title annotation. Null for a title nobody has
     * requested.
     */
    val progress: RequestProgress?
        get() {
            val own = currentOwnRecord
            if (own != null && (activeRecordState != null || endedRequest?.id == own.id || detail?.request?.requestId == own.id)) {
                return RequestProgress.of(own)
            }
            val detail = detail ?: return null
            return RequestProgress.of(detail.availability, detail.request)
                ?.takeUnless { it.display is RequestDisplayState.Unavailable }
        }

    /** Cancel is the requester's action, offered while the request is still pending. */
    val canCancel: Boolean
        get() {
            val record = record ?: return false
            if (isCancelling || isCancelUnconfirmed) return false
            return RequestDisplayState.of(record).isCancelable
        }

    /**
     * Someone else's open request: the viewer can ask to hear when the title
     * lands instead of requesting it again (the web's "Notify me when
     * available"). Not for the requester, or a title in the library or one
     * that can be requested.
     */
    val canFollow: Boolean
        get() {
            val detail = detail ?: return false
            if (!followSupported) return false
            val request = detail.request
            if (request.requestable || request.requestedByViewer || request.reason != RequestReason.AlreadyRequested) return false
            val state = RequestDisplayState.of(detail.availability, request)
            return state != null && state != RequestDisplayState.InLibrary && state !is RequestDisplayState.Unavailable
        }

    /** The viewer will hear when the title becomes available. */
    val isFollowing: Boolean
        get() = detail?.request?.following == true

    /** The follow action's label (the web's wording). */
    val followActionTitle: UiText
        get() = UiText.Key(if (isFollowing) SharedString.RequestFollowStop else SharedString.RequestFollowStart)

    /** The follow confirmation, while the follow action is on the page and no error replaces it. */
    val shownFollowNotice: RequestActionMessage?
        get() = followNotice?.takeIf { canFollow && actionErrorMessage == null }

    /** Recommendations this client can route (movies and series). */
    val recommendations: List<RequestMediaResult>
        get() = detail?.recommendations.orEmpty().filter {
            it.mediaType == RequestMediaType.Movie || it.mediaType == RequestMediaType.Series
        }

    /** Where the title stands, in the slot a library title uses for its eyebrow. */
    val eyebrow: UiText?
        get() {
            val display = progress?.display ?: return UiText.Key(SharedString.RequestEyebrowNotInLibrary)
            return if (display == RequestDisplayState.InLibrary) null else UiText.Key(SharedString.RequestEyebrowRequested)
        }

    /** The primary action's label. */
    val primaryActionTitle: UiText
        get() = when (val action = primaryAction) {
            RequestPrimaryAction.Loading -> UiText.Raw("")
            RequestPrimaryAction.Request ->
                UiText.Key(if (endedRequest == null) SharedString.RequestActionRequest else SharedString.RequestActionRequestAgain)
            RequestPrimaryAction.Submitting -> UiText.Key(SharedString.RequestActionRequesting)
            is RequestPrimaryAction.OpenInLibrary -> UiText.Key(SharedString.RequestActionOpenInLibrary)
            is RequestPrimaryAction.Status -> progress
                ?.takeIf { action.state == it.display && action.state != RequestDisplayState.Pending }
                ?.longText
                ?: action.state.statusTitle()
        }

    /** The hint under a plain Request button. */
    val showsRequestHint: Boolean
        get() = actionErrorMessage == null && primaryAction == RequestPrimaryAction.Request && endedRequest == null

    /** Whether the status card belongs on the page. */
    val showsStatus: Boolean
        get() = progress?.let { it.display != RequestDisplayState.InLibrary } == true

    /**
     * The user's record while it's still the latest word on the title. A failed
     * or declined one stops counting once the title is in the library or
     * another request for it is under way.
     */
    private val currentOwnRecord: MediaRequest?
        get() {
            val record = record ?: return null
            val detail = detail
            if (record.outcome == RequestOutcome.Active || detail == null) return record
            if (RequestDisplayState.of(detail.availability, detail.request) == RequestDisplayState.InLibrary) return null
            val current = detail.request.requestId
            if (current != null && current != record.id) return null
            return record
        }

    /** The status button's label, which has room to say more than a caption. */
    private fun RequestDisplayState.statusTitle(): UiText = when (this) {
        RequestDisplayState.Pending -> UiText.Key(SharedString.RequestTitlePending)
        RequestDisplayState.OnTheWay -> UiText.Key(SharedString.RequestTitleOnTheWay)
        RequestDisplayState.InLibrary -> UiText.Key(SharedString.RequestTitleInLibrary)
        is RequestDisplayState.NeedsAttention -> {
            val title = UiText.Key(
                if (attention == RequestAttention.Declined) SharedString.RequestTitleDeclined else SharedString.RequestTitleFailed,
            )
            requestReasonText(reason)?.let { requestStatusWithDetail(title, it) } ?: title
        }
        is RequestDisplayState.Unavailable -> requestReasonText(reason) ?: UiText.Key(SharedString.RequestTitleUnavailable)
    }

    private val activeRecordState: RequestDisplayState?
        get() {
            val record = record?.takeIf { it.outcome == RequestOutcome.Active } ?: return null
            return RequestDisplayState.of(record).takeIf {
                it == RequestDisplayState.Pending || it == RequestDisplayState.OnTheWay
            }
        }
}

class RequestDetailViewModel(
    private val repository: RequestsRepository,
    private val mediaType: String,
    private val tmdbId: Int,
    private val featureStore: RequestsFeatureStore? = null,
    private val holdLifetime: Duration = RequestActionHold.Lifetime,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : ViewModel() {

    private val cache = repository.cache
    private val key = RequestDetailCache.Key(mediaType, tmdbId)

    private val _uiState: MutableStateFlow<RequestDetailUiState>
    val uiState: StateFlow<RequestDetailUiState>

    private var cancelHold: RequestActionHold? = null
    private var reloadJob: Job? = null
    /** The broadcast of this page's own last create or cancel; that action re-reads itself. */
    private var ownEventSequence: Long? = null

    init {
        // First frame from what the app already knows: the finished page when
        // this title was read before, the tapped card or record otherwise, and
        // the status from the user's own records. load() refreshes all of it.
        val detail = cache.firstFrameDetail(key)
        _uiState = MutableStateFlow(
            RequestDetailUiState(
                detail = detail,
                record = cache.ownRecord(key),
                isLoading = detail == null,
                // Another surface (the person page's grid) may hold the title.
                isSubmissionUnconfirmed = key in repository.submissionHolds.value.held,
                followSupported = featureStore?.followSupported?.value == true,
            ),
        )
        uiState = _uiState.asStateFlow()
        load()
        featureStore?.let { store ->
            viewModelScope.launch {
                store.followSupported.collect { supported -> _uiState.update { it.copy(followSupported = supported) } }
            }
        }
        viewModelScope.launch {
            // A follow from another page for this title or one of its recommendations.
            repository.lastFollow.drop(1).filterNotNull().collect { event ->
                _uiState.update { state ->
                    val detail = state.detail ?: return@update state
                    val own = event.mediaType == mediaType && event.tmdbId == tmdbId
                    state.copy(
                        detail = detail.copy(
                            request = if (own) detail.request.applyingFollow(event) else detail.request,
                            recommendations = detail.recommendations.applyingFollowUpdate(event),
                        ),
                    )
                }
            }
        }
        viewModelScope.launch {
            // The repository holds an unconfirmed create, from this page or
            // another surface, until its check settles it or the hold lapses.
            // What the check read applies before Request can show again, so a
            // failed refresh after it still shows the request.
            repository.submissionHolds.collect { holds ->
                val holding = key in holds.held
                val wasHolding = _uiState.value.isSubmissionUnconfirmed
                if (holding == wasHolding) return@collect
                if (holding) {
                    _uiState.update { it.copy(isSubmissionUnconfirmed = true) }
                    return@collect
                }
                val settlement = holds.settled[key]
                _uiState.update { state ->
                    val request = settlement?.request ?: return@update state.releasingSubmissionHold()
                    state.copy(
                        detail = state.detail?.copy(request = request),
                        record = settlement.record ?: state.record,
                    ).releasingSubmissionHold()
                }
                reloadJob?.cancel()
                reloadJob = viewModelScope.launch { fetch(ownMaxAge = Duration.ZERO) }
            }
        }
        viewModelScope.launch {
            // Another surface mutated this title (a cancel from My Requests while
            // this page sits in the back stack).
            repository.lastUpdate.drop(1).filterNotNull().collect { event ->
                // The broadcast can arrive after this page's own action has
                // already re-read; it must not trigger a second read.
                if (event.sequence == ownEventSequence) return@collect
                val record = event.record
                val state = _uiState.value
                if (record.mediaType != mediaType || record.tmdbId != tmdbId) return@collect
                // This page's own action re-reads when it finishes; a held
                // create re-reads once its hold settles, and a record the
                // page already shows needs no read, unless it was removed.
                if (state.isSubmitting || state.isCancelling || state.isSubmissionUnconfirmed) return@collect
                if (!event.removed && state.record == record) return@collect
                reloadJob?.cancel()
                reloadJob = viewModelScope.launch { fetch() }
            }
        }
    }

    fun load() {
        viewModelScope.launch { fetch() }
    }

    /**
     * Reads the title, then the user's records for it. [ownMaxAge]
     * lets a recent read of the user's requests stand in; settling an uncertain
     * action passes zero so it sees the server's latest.
     */
    private suspend fun fetch(ownMaxAge: Duration = RequestsRepository.MineFreshness) {
        _uiState.update { it.copy(isLoading = it.detail == null, error = null) }
        when (val fresh = repository.detail(mediaType, tmdbId)) {
            is ApiResult.Success -> {
                _uiState.update { it.copy(detail = fresh.data, hasFreshDetail = true) }
                // The user's list keeps its previous value on failure, so a
                // slow list never blocks the page.
                val own = loadOwnRecords(ownMaxAge)
                _uiState.update { state ->
                    var next = state
                    if (own != null) {
                        next = next.copy(record = RequestDetailCache.currentRecord(own))
                        // A timed-out cancel can still land after this read;
                        // only a changed or missing request settles it.
                        cancelHold?.let { hold ->
                            if (hold.isSettled(own.firstOrNull { it.id == hold.requestId })) {
                                cancelHold = null
                                next = next.releasingCancelHold()
                            }
                        }
                    }
                    next.copy(isLoading = false)
                }
            }
            is ApiResult.Error, is ApiResult.NetworkError -> _uiState.update {
                it.copy(
                    isLoading = false,
                    error = fresh.errorText(SharedString.RequestDetailLoadFailed).takeIf { _ -> it.detail == null },
                )
            }
        }
    }

    /**
     * The user's requests for this title, from a read of their list no older
     * than [maxAge]; null when the read fails, so the page keeps what it has.
     * The list has no per-title filter, so a recent read stands in for a new one.
     */
    private suspend fun loadOwnRecords(maxAge: Duration): List<MediaRequest>? {
        if (repository.ensureMine(maxAge) !is ApiResult.Success) return null
        return repository.mine.value.filter { it.mediaType == mediaType && it.tmdbId == tmdbId }
    }

    /** One tap, no confirmation dialog: the button is the confirmation. */
    fun submitRequest() {
        val state = _uiState.value
        val detail = state.detail ?: return
        if (state.isSubmitting || state.primaryAction != RequestPrimaryAction.Request) return
        _uiState.update { it.copy(isSubmitting = true, actionErrorMessage = null) }
        viewModelScope.launch {
            val result = repository.create(detail.toCreateMediaRequest())
            if (result is ApiResult.Success) ownEventSequence = repository.lastUpdate.value?.sequence
            when {
                result is ApiResult.Success -> {
                    // The server's answer stands even if the re-read below fails,
                    // so Request can't come back for a request that exists.
                    _uiState.update { it.applyingOwn(result.data).copy(submittedCount = it.submittedCount + 1) }
                    // Re-read so the page reflects the server's state, not a local
                    // guess. Still submitting meanwhile, so this page's own
                    // broadcast doesn't trigger a second read.
                    fetch()
                    _uiState.update { it.copy(isSubmitting = false) }
                }
                RequestMutationFailure.isUncertain(result) -> {
                    // Never resend: the repository holds the title, here and
                    // on every other surface, until its check shows the
                    // request or the hold lapses.
                    repository.holdSubmission(key)
                    _uiState.update {
                        it.copy(isSubmitting = false, isSubmissionUnconfirmed = true, actionErrorMessage = RequestActionMessage.UnconfirmedSubmit)
                    }
                }
                else -> _uiState.update {
                    it.copy(isSubmitting = false, actionErrorMessage = RequestActionMessage.failure(result, SharedString.RequestSubmitFailed))
                }
            }
        }
    }

    fun cancel() {
        val state = _uiState.value
        val record = state.record ?: return
        if (!state.canCancel) return
        _uiState.update { it.copy(isCancelling = true, actionErrorMessage = null) }
        viewModelScope.launch {
            val result = repository.cancel(record.id)
            if (result is ApiResult.Success) ownEventSequence = repository.lastUpdate.value?.sequence
            when {
                result is ApiResult.Success -> {
                    _uiState.update { it.applyingOwn(result.data) }
                    fetch()
                    _uiState.update { it.copy(isCancelling = false) }
                }
                RequestMutationFailure.isUncertain(result) -> {
                    // Never resend: hold Cancel until the request changes, or the hold lapses.
                    holdCancel(record)
                    _uiState.update {
                        it.copy(isCancelling = false, isCancelUnconfirmed = true, actionErrorMessage = RequestActionMessage.UnconfirmedCancel)
                    }
                    fetch(ownMaxAge = Duration.ZERO)
                }
                else -> _uiState.update {
                    it.copy(isCancelling = false, actionErrorMessage = RequestActionMessage.failure(result, SharedString.RequestCancelFailed))
                }
            }
        }
    }

    /**
     * Follows or unfollows the title. Both calls are idempotent, so a failure
     * just says so and leaves the action where it was; the user can press again.
     */
    fun toggleFollow() {
        val state = _uiState.value
        if (!state.canFollow || state.isFollowPending) return
        val follow = !state.isFollowing
        _uiState.update { it.copy(isFollowPending = true, actionErrorMessage = null, followNotice = null) }
        viewModelScope.launch {
            val result: ApiResult<*> = if (follow) repository.follow(mediaType, tmdbId) else repository.unfollow(mediaType, tmdbId)
            if (result is ApiResult.Success) {
                // The repository's broadcast patches the page too; applying it
                // here as well keeps the answer when that broadcast is dropped.
                val event = RequestFollowEvent(mediaType, tmdbId, following = follow, state = result.data as? RequestState, sequence = 0)
                _uiState.update { current ->
                    current.copy(
                        isFollowPending = false,
                        detail = current.detail?.let { it.copy(request = it.request.applyingFollow(event)) },
                        followNotice = if (follow) RequestActionMessage.Followed else RequestActionMessage.Unfollowed,
                    )
                }
                return@launch
            }
            _uiState.update {
                it.copy(isFollowPending = false, actionErrorMessage = RequestActionMessage.failure(result, SharedString.RequestFollowFailed))
            }
            when {
                // The feature went off: hide the action rather than let it fail again.
                RequestActionMessage.isCapabilityOff(result) -> featureStore?.refresh()
                // The request ended (or was never there): show what the title is now.
                result is ApiResult.Error && result.error == "conflict" -> fetch(ownMaxAge = Duration.ZERO)
            }
        }
    }

    private fun holdCancel(request: MediaRequest) {
        val hold = RequestActionHold(request, timeSource, holdLifetime)
        cancelHold = hold
        viewModelScope.launch {
            delay(holdLifetime)
            if (cancelHold !== hold) return@launch
            cancelHold = null
            _uiState.update { it.releasingCancelHold() }
            fetch(ownMaxAge = Duration.ZERO)
        }
    }

    /** The page as the server's answer to the user's own create or cancel leaves it. */
    private fun RequestDetailUiState.applyingOwn(record: MediaRequest): RequestDetailUiState = copy(
        record = record,
        detail = detail?.copy(request = record.toRequestState()),
    )

    private fun RequestDetailUiState.releasingCancelHold(): RequestDetailUiState = copy(
        isCancelUnconfirmed = false,
        actionErrorMessage = actionErrorMessage.takeUnless { it == RequestActionMessage.UnconfirmedCancel },
    )

    private fun RequestDetailUiState.releasingSubmissionHold(): RequestDetailUiState = copy(
        isSubmissionUnconfirmed = false,
        actionErrorMessage = actionErrorMessage.takeUnless { it == RequestActionMessage.UnconfirmedSubmit },
    )

    private fun RequestMediaDetail.toCreateMediaRequest(): CreateMediaRequest = CreateMediaRequest(
        mediaType = mediaType,
        tmdbId = tmdbId,
        tvdbId = tvdbId,
        imdbId = imdbId,
        title = title,
        year = year,
        overview = overview,
        posterPath = posterPath,
        backdropPath = backdropPath,
    )
}
