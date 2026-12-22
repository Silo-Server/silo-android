package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Clock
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
import org.siloserver.silo.model.request.RequestDraft
import org.siloserver.silo.model.request.PendingRequestSettings
import org.siloserver.silo.model.request.RequestAvailability
import org.siloserver.silo.model.request.RequestStatus
import org.siloserver.silo.model.request.UnconfirmedRequestAction
import org.siloserver.silo.model.request.applyingTitleState
import org.siloserver.silo.model.request.isUnread
import org.siloserver.silo.model.request.toCreateMediaRequest
import org.siloserver.silo.model.request.unnamedSeasons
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
import org.siloserver.silo.model.request.RequestOffer
import org.siloserver.silo.model.request.RequestOutcome
import org.siloserver.silo.model.request.RequestProgress
import org.siloserver.silo.model.request.RequestReason
import org.siloserver.silo.model.request.RequestSelection
import org.siloserver.silo.model.request.RequestState
import org.siloserver.silo.model.request.RequestUnconfirmedToken
import org.siloserver.silo.model.request.requestReasonText
import org.siloserver.silo.model.request.requestStatusWithDetail
import org.siloserver.silo.model.request.applyingFollow
import org.siloserver.silo.model.request.applyingFollowUpdate
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.repository.RequestDetailCache
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.util.IsoDate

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
    val draft: RequestDraft? = null,
    val records: List<MediaRequest> = emptyList(),
    val settingsSupported: Boolean = false,
    val selectionsSupported: Boolean = false,
    val hasOptions: Boolean = false,
    val optionsOpen: Boolean = false,
    val optionsLoading: Boolean = false,
    /** The signed-in user's own record for this title: stage timestamps, targets, and the id to cancel. */
    val record: MediaRequest? = null,
    val isLoading: Boolean = false,
    val error: UiText? = null,
    val isSubmitting: Boolean = false,
    val isCancelling: Boolean = false,
    /** Creates, saves and cancels sent without a usable answer. Each holds back only its own selection. */
    val unconfirmed: List<UnconfirmedRequestAction> = emptyList(),
    /** Why the last action failed, until the next one. */
    val failure: RequestActionMessage? = null,
    /** The server takes follows (`follow_supported`). */
    val followSupported: Boolean = false,
    /** A follow or unfollow is in flight; the action keeps its place and label. */
    val isFollowPending: Boolean = false,
    /** Confirms the last follow or unfollow, in the slot the action error uses. */
    val followNotice: RequestActionMessage? = null,
    /** Bumped when the server accepts a new request, for the success haptic. */
    val submittedCount: Int = 0,
) {
    val busy get() = isSubmitting || optionsLoading || isCancelling || isFollowPending

    /** A create or settings save whose outcome is unknown can't be sent again yet. */
    val isSubmissionUnconfirmed: Boolean get() = unconfirmed.any { it !is UnconfirmedRequestAction.Cancel && it.held }

    /** Inline message near the action: the last failure, otherwise what is still unconfirmed. */
    val actionErrorMessage: RequestActionMessage?
        get() = failure ?: when {
            unconfirmed.any { it is UnconfirmedRequestAction.Cancel } -> RequestActionMessage.UnconfirmedCancel
            unconfirmed.isNotEmpty() -> RequestActionMessage.UnconfirmedSubmit
            else -> null
        }

    val canConfirmOptions: Boolean
        get() = !busy && optionsOpen && detail != null && draft != null && !isHeld(draft) &&
            draft.applyTo(detail.toCreateMediaRequest()) != null

    /** Whether confirming [draft] would repeat an action that may still land. */
    private fun isHeld(draft: RequestDraft): Boolean = unconfirmed.any {
        it.held && when (it) {
            is UnconfirmedRequestAction.Create -> draft.editingId == null && it.covers(draft.version, draft.seasons.ifEmpty { null })
            is UnconfirmedRequestAction.Edit -> draft.editingId == it.id
            is UnconfirmedRequestAction.Cancel -> false
        }
    }

    /** Whether a cancel of request [id] may still land. */
    fun isCancelHeld(id: String): Boolean = unconfirmed.any { it is UnconfirmedRequestAction.Cancel && it.hold.requestId == id }

    /** The dialog is open on the title's offer, not on a saved request's settings. */
    internal val showsOffer: Boolean get() = optionsOpen && draft != null && draft.editingId == null

    fun canEdit(id: String): Boolean =
        settingsSupported && !isCancelHeld(id) &&
            draft?.titleOffer?.selections?.any { it.id == id && it.requestedByViewer && it.status == RequestStatus.Pending } == true &&
            records.any { it.id == id && it.status == RequestStatus.Pending && it.isActive && it.targets.isEmpty() }

    val primaryAction: RequestPrimaryAction
        get() = titleAction.let {
            if (it == RequestPrimaryAction.Request && isOneTapHeld) RequestPrimaryAction.Status(Unconfirmed) else it
        }

    /** The one-tap request is the automatic plan; a series with options opens them instead of sending anything. */
    private val isOneTapHeld: Boolean
        get() = !(hasOptions && detail?.mediaType == RequestMediaType.Series) &&
            unconfirmed.any { it is UnconfirmedRequestAction.Create && it.held && it.covers(version = null, seasons = null) }

    /** [primaryAction] for the title alone, whatever is still unconfirmed. */
    internal val titleAction: RequestPrimaryAction
        get() {
            val detail = detail ?: return RequestPrimaryAction.Loading
            // The same state as the title's card: a title in the library opens
            // only when no active request says otherwise.
            val state = RequestDisplayState.of(detail.availability, detail.request)
            if (selectionsSupported && detail.availability == RequestAvailability.Available && !detail.libraryContentId.isNullOrBlank()) {
                return RequestPrimaryAction.OpenInLibrary(detail.libraryContentId)
            }
            state?.libraryItemToOpen(detail.libraryContentId)?.let { return RequestPrimaryAction.OpenInLibrary(it) }
            if (isSubmitting) return RequestPrimaryAction.Submitting
            // A failed or declined request no longer blocks a new one: when the
            // server calls the title requestable, the status shows on the card
            // and progress, and the action stays Request (Again).
            val endedButRequestable = state is RequestDisplayState.NeedsAttention && detail.request.requestable
            if (state != null && !endedButRequestable && !detail.request.isUnread) return RequestPrimaryAction.Status(state)
            // The title annotation drops a request whose download finished but
            // hasn't reached the library, and would offer a duplicate request;
            // the user's own record still knows it's on the way.
            activeRecordState?.let { return RequestPrimaryAction.Status(it) }
            // The title's requests changed and it couldn't be read since: don't claim it can be requested.
            if (detail.request.isUnread) return RequestPrimaryAction.Status(Unconfirmed)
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
            if (selectionsSupported || isCancelling || isCancelHeld(record.id)) return false
            return record.canWithdraw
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
            if (selectionsSupported || !followSupported) return false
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
            // A failure newer than a completed request is another version's, which the title in the library doesn't answer.
            val isUpgrade = records.any { it.id != record.id && it.isActive && it.status == RequestStatus.Completed }
            if (!isUpgrade && RequestDisplayState.of(detail.availability, detail.request) == RequestDisplayState.InLibrary) return null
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
                when (attention) {
                    RequestAttention.Declined -> SharedString.RequestTitleDeclined
                    RequestAttention.Failed -> SharedString.RequestTitleFailed
                    RequestAttention.Closed -> SharedString.RequestTargetClosed
                },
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

    private companion object {
        val Unconfirmed = RequestDisplayState.Unavailable(RequestUnconfirmedToken)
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
                records = cache.ownRecords(key),
                isLoading = detail == null,
                followSupported = featureStore?.followSupported?.value == true,
            ),
        )
        uiState = _uiState.asStateFlow()
        load()
        featureStore?.let { store ->
            viewModelScope.launch {
                store.status.collect { status ->
                    val enabled = status?.takeIf { it.isAvailable }
                    _uiState.update {
                        it.copy(
                            hasOptions = enabled != null && (enabled.optionsSupported || enabled.versionsSupported || enabled.selectionsSupported),
                            settingsSupported = enabled?.optionsSupported == true,
                            selectionsSupported = enabled?.selectionsSupported == true,
                        )
                    }
                }
            }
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
            // A read made elsewhere answers for this page too, so it can't stay
            // on an older state or on "not confirmed". That the title is unread
            // is not an answer: this page keeps what it shows until one arrives.
            repository.titleStates.collect { event ->
                _uiState.update { state ->
                    val detail = state.detail ?: return@update state
                    val own = event.mediaType == mediaType && event.tmdbId == tmdbId
                    val known = if (own) (repository.titleState(key) ?: event.state).takeUnless { it.isUnread } else null
                    state.copy(
                        detail = detail.copy(
                            request = known ?: detail.request,
                            recommendations = detail.recommendations.applyingTitleState(event),
                        ),
                    )
                }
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
                // This page's own action re-reads when it finishes.
                if (state.isSubmitting || state.isCancelling) return@collect
                reloadJob?.cancel()
                reloadJob = viewModelScope.launch { fetch() }
            }
        }
    }

    fun load() {
        viewModelScope.launch { fetch() }
    }

    /**
     * Reads the title, then the user's records for it. Returns once the title
     * has answered: their list can be many pages long, and nothing on the page
     * waits for it. A title that can't be read doesn't keep the list from
     * settling an uncertain action. [ownMaxAge] lets a recent read of the list
     * stand in; settling an uncertain action passes zero so it sees the
     * server's latest.
     */
    private suspend fun fetch(ownMaxAge: Duration = RequestsRepository.MineFreshness) {
        _uiState.update { it.copy(isLoading = it.detail == null, error = null) }
        val title = repository.detail(mediaType, tmdbId)
        showTitle(title)
        // The next session's list isn't this page's to read.
        if (title is ApiResult.Error && title.error == "identity_changed") return
        viewModelScope.launch { readOwnRecords(ownMaxAge) }
    }

    /** The page after a read of its title; a failed one shows the newest state known. */
    private fun showTitle(read: ApiResult<RequestMediaDetail>) = _uiState.update { state ->
        if (read is ApiResult.Success) {
            val next = state.copy(detail = read.data, hasFreshDetail = true, isLoading = false)
            // A server without options takes one request per title, so the title's own state answers for it.
            if (next.hasOptions || read.data.request.isUnread || next.titleAction == RequestPrimaryAction.Request) next
            else next.copy(unconfirmed = next.unconfirmed.filterNot { it is UnconfirmedRequestAction.Create })
        } else {
            state.copy(
                detail = state.detail?.run { copy(request = repository.titleState(key) ?: request) },
                isLoading = false,
                error = read.errorText(SharedString.RequestDetailLoadFailed).takeIf { state.detail == null },
            )
        }
    }

    /**
     * The user's records for the title, and what they settle. They keep their
     * previous value when the list can't be read.
     */
    private suspend fun readOwnRecords(maxAge: Duration) {
        val own = loadOwnRecords(maxAge) ?: return
        // A timed-out action can still land after this read; only what the read shows settles it.
        val settled = if (repository.isMineComplete) _uiState.value.unconfirmed.filter { it.isSettledBy(own) } else emptyList()
        _uiState.update {
            it.copy(record = RequestDetailCache.currentRecord(own), records = own, unconfirmed = it.unconfirmed - settled.toSet())
        }
        if (settled.isEmpty()) return
        // The action may have landed after the title was read.
        showTitle(repository.refreshTitle(key))
        if (settled.any { it !is UnconfirmedRequestAction.Edit }) refreshOffer()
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

    private var optionsJob: Job? = null
    /** Reads an open offer again without disturbing it; see [refreshOffer]. */
    private var offerRefreshJob: Job? = null
    /** The request whose settings failed to load before the editor could open. */
    private var failedEditId: String? = null

    fun submitRequest() {
        val state = _uiState.value
        val detail = state.detail ?: return
        if (state.busy || state.primaryAction != RequestPrimaryAction.Request) return
        if (state.hasOptions) loadOptions(quick = mediaType == RequestMediaType.Movie)
        else submit(detail.toCreateMediaRequest())
    }

    fun openOptions() {
        val state = _uiState.value
        if (state.hasOptions && !state.busy) loadOptions()
    }

    /** Reloads what the dialog shows: the pending request being edited, or the title's options. */
    fun refreshOptions() {
        val state = _uiState.value
        val draft = state.draft
        val editingId = draft?.editingId ?: failedEditId
        when {
            state.busy -> return
            editingId != null -> loadEdit(editingId)
            // Only the offer for the picked seasons is missing: starting over would ask for every season.
            draft != null && draft.offer == null && draft.seasons.isNotEmpty() -> choosePlan(draft, draft.seasons)
            else -> openOptions()
        }
    }

    fun dismissOptions() {
        if (_uiState.value.run { isSubmitting || isCancelling || isFollowPending }) return
        optionsJob?.cancel()
        failedEditId = null
        _uiState.update { it.copy(optionsOpen = false, draft = null, optionsLoading = false) }
    }

    private fun loadOptions(quick: Boolean = false, stale: Boolean = false, explicitOnly: Boolean = false) {
        val state = _uiState.value
        val detail = state.detail ?: return
        if (featureStore?.status?.value == null) return
        optionsJob?.cancel()
        offerRefreshJob?.cancel()
        failedEditId = null
        _uiState.update { it.copy(optionsOpen = !quick, draft = null, optionsLoading = true, failure = null) }
        optionsJob = viewModelScope.launch {
            val result = repository.options(mediaType, tmdbId)
            if (result !is ApiResult.Success) {
                optionsFailed(result)
                return@launch
            }
            val draft = titleDraft(result.data, state).let {
                if (explicitOnly) it.copy(titleOffer = it.titleOffer.copy(automaticUnavailable = true)) else it
            }.copy(stale = stale)
            val defaults = draft.applyTo(detail.toCreateMediaRequest())
            if (quick && defaults != null) {
                submit(defaults, draft)
            } else {
                _uiState.update { it.copy(optionsLoading = false, draft = draft, optionsOpen = true) }
            }
        }
    }

    /** A new choice from the title's [offer], as [state] has the title. */
    private fun titleDraft(offer: RequestOffer, state: RequestDetailUiState): RequestDraft {
        val status = featureStore?.status?.value
        val detail = state.detail
        val seasons = detail?.seasons.orEmpty().filter {
            status?.seasonsSupported == true && !it.requested && it.availability != RequestAvailability.Available && it.number > 0
        }.map { it.number }
        // A playable series can still accept automatic requests for missing seasons.
        val canRequest = state.titleAction == RequestPrimaryAction.Request ||
            (detail?.mediaType == RequestMediaType.Series && detail.request.requestable && seasons.isNotEmpty())
        return RequestDraft(
            titleOffer = offer.copy(
                versions = if (status?.versionsSupported == true) offer.versions else emptyList(),
                automaticUnavailable = offer.automaticUnavailable || !canRequest,
            ),
            seasonChoices = seasons,
        )
    }

    /**
     * The open dialog lists the title's requests, so its offer is read again
     * once one of them changed. A choice in progress stays as it is and only
     * the listed requests change: if its plan no longer holds, the server
     * refuses it and [submit] asks for a fresh one. [report] says so when the
     * read fails, unless the dialog has moved on; otherwise it keeps what it has.
     */
    private fun refreshOffer(report: Boolean = false) {
        if (!_uiState.value.showsOffer) return
        offerRefreshJob?.cancel()
        offerRefreshJob = viewModelScope.launch {
            val result = repository.options(mediaType, tmdbId)
            if (result !is ApiResult.Success) {
                if (report) {
                    _uiState.update {
                        if (it.busy || !it.showsOffer) it
                        else it.copy(failure = RequestActionMessage.failure(result, SharedString.RequestDetailLoadFailed))
                    }
                }
                return@launch
            }
            _uiState.update { state ->
                val draft = state.draft?.takeIf { state.optionsOpen && it.editingId == null } ?: return@update state
                val inProgress = draft.isTouched || draft.stale || state.busy
                state.copy(draft = if (inProgress) draft.withSelections(result.data.selections) else titleDraft(result.data, state))
            }
        }
    }

    private fun RequestDraft.withSelections(selections: List<RequestSelection>) = copy(titleOffer = titleOffer.copy(selections = selections))

    /** The open dialog with [change] made to one of the requests it lists. */
    private fun RequestDetailUiState.changingSelection(id: String, change: (RequestSelection) -> RequestSelection?): RequestDetailUiState =
        copy(draft = draft?.run { withSelections(titleOffer.selections.mapNotNull { if (it.id == id) change(it) else it }) })

    private fun optionsFailed(result: ApiResult<*>) {
        _uiState.update {
            it.copy(optionsLoading = false, failure = RequestActionMessage.failure(result, SharedString.RequestDetailLoadFailed))
        }
    }

    fun editOptions(id: String) {
        val state = _uiState.value
        if (!state.busy && state.canEdit(id)) loadEdit(id)
    }

    private fun loadEdit(id: String, stale: Boolean = false) {
        val previous = _uiState.value.draft?.takeIf { it.editingId == id }
        failedEditId = null
        _uiState.update { it.copy(optionsLoading = true, draft = null, failure = null) }
        optionsJob = viewModelScope.launch {
            when (val result = repository.pendingOptions(id)) {
                is ApiResult.Success -> _uiState.update {
                    it.copy(optionsLoading = false, draft = RequestDraft(editingId = id, titleOffer = result.data, stale = stale))
                }
                else -> {
                    // Refresh still means this request, even when its editor never opened.
                    failedEditId = id
                    _uiState.update { it.copy(draft = previous) }
                    optionsFailed(result)
                }
            }
        }
    }

    fun toggleSelectionFollow(id: String) {
        val state = _uiState.value
        val selection = state.draft?.titleOffer?.selections?.find { it.id == id } ?: return
        if (!state.selectionsSupported || selection.requestedByViewer || state.busy) return
        _uiState.update { it.copy(isFollowPending = true, failure = null) }
        viewModelScope.launch {
            val result = repository.selectionFollow(id, !selection.following)
            _uiState.update { it.copy(isFollowPending = false) }
            if (result is ApiResult.Success || (result is ApiResult.Error && result.code == 409)) {
                if (result is ApiResult.Success) {
                    _uiState.update { state -> state.changingSelection(id) { it.copy(following = !selection.following) } }
                }
                refreshOffer(report = true)
            } else {
                _uiState.update { it.copy(failure = RequestActionMessage.failure(result, SharedString.RequestFollowFailed)) }
            }
        }
    }

    fun cancelSelection(id: String) {
        val state = _uiState.value
        val selection = state.draft?.titleOffer?.selections?.find { it.id == id } ?: return
        if (!state.selectionsSupported || !selection.requestedByViewer || !selection.canCancel || state.busy || state.isCancelHeld(id)) return
        _uiState.update { it.copy(isCancelling = true, failure = null) }
        viewModelScope.launch {
            val result = repository.cancelSelection(key, id)
            if (result is ApiResult.Success) {
                ownEventSequence = repository.lastUpdate.value?.sequence
                _uiState.update { state -> state.applyingOwn().changingSelection(id) { null } }
            }
            if (result is ApiResult.Success || (result is ApiResult.Error && result.code == 409)) {
                fetch(ownMaxAge = Duration.ZERO)
                _uiState.update { it.copy(isCancelling = false) }
                refreshOffer(report = true)
            } else {
                val uncertain = RequestMutationFailure.isUncertain(result)
                _uiState.update {
                    it.copy(
                        isCancelling = false,
                        failure = if (uncertain) null else RequestActionMessage.failure(result, SharedString.RequestCancelFailed),
                    )
                }
                if (uncertain) {
                    val updatedAt = repository.mine.value.find { it.id == id }?.updatedAt.orEmpty()
                    hold(UnconfirmedRequestAction.Cancel(RequestActionHold(id, updatedAt, timeSource.markNow(), holdLifetime)))
                    fetch(ownMaxAge = Duration.ZERO)
                }
            }
        }
    }

    /**
     * Switches the version and keeps the picked seasons it offers. When it
     * offers none of them, the viewer has to choose seasons again.
     */
    fun chooseVersion(version: String?) {
        val state = _uiState.value
        val draft = state.draft ?: return
        if (state.isSubmitting || (version == null && draft.titleOffer.explicitOnly)) return
        if (version == draft.version || (version != null && draft.versions.none { it.version == version })) return
        val next = draft.copy(version = version)
        val kept = draft.seasons.filter { it in next.availableSeasons }
        choosePlan(next, kept, seasonsNeeded = kept.isEmpty() && (draft.seasons.isNotEmpty() || draft.seasonsNeeded))
    }

    /** Names no season, which leaves the choice of missing ones to the server. */
    fun clearSeasons() {
        val state = _uiState.value
        val draft = state.draft ?: return
        if (state.isSubmitting || (draft.seasons.isEmpty() && !draft.seasonsNeeded)) return
        choosePlan(draft, seasons = emptyList())
    }

    fun toggleSeason(number: Int) {
        val state = _uiState.value
        val draft = state.draft ?: return
        if (state.isSubmitting || number !in draft.availableSeasons) return
        val seasons = if (number in draft.seasons) draft.seasons - number else (draft.seasons + number).sorted()
        if (seasons.size <= 200) choosePlan(draft, seasons)
    }

    /** Shows [draft] for [seasons] without its earlier settings, and reads the offer for exactly those seasons. */
    private fun choosePlan(draft: RequestDraft, seasons: List<Int>, seasonsNeeded: Boolean = false) {
        optionsJob?.cancel()
        val next = draft.copy(
            seasons = seasons, seasonsNeeded = seasonsNeeded, picks = emptyMap(),
            offer = if (seasons.isEmpty()) draft.titleOffer else null,
        )
        _uiState.update { it.copy(draft = next, optionsLoading = seasons.isNotEmpty(), failure = null) }
        if (seasons.isEmpty()) return
        optionsJob = viewModelScope.launch {
            val result = repository.options(mediaType, tmdbId, seasons)
            // Any other choice cancels this read; the listed requests may have changed meanwhile.
            if (result is ApiResult.Success) {
                _uiState.update { it.copy(draft = it.draft?.copy(offer = result.data), optionsLoading = false) }
            } else optionsFailed(result)
        }
    }

    fun pickOption(key: String, value: String) {
        val state = _uiState.value
        val draft = state.draft ?: return
        if (state.busy || draft.fields.none { it.key == key && it.choices.any { choice -> choice.value == value } }) return
        _uiState.update { it.copy(draft = draft.copy(picks = draft.picks + (key to value))) }
    }

    fun confirmOptions() {
        val state = _uiState.value
        if (!state.canConfirmOptions) return
        val detail = state.detail ?: return
        val request = state.draft?.applyTo(detail.toCreateMediaRequest()) ?: return
        submit(request, state.draft)
    }

    private fun submit(request: CreateMediaRequest, draft: RequestDraft? = null) {
        val editingId = draft?.editingId
        val action = if (editingId != null) {
            UnconfirmedRequestAction.Edit(editingId, draft.chosen)
        } else {
            UnconfirmedRequestAction.Create(
                version = request.intent?.selection,
                seasons = request.seasons,
                expectedSeasons = request.seasons?.toSet() ?: _uiState.value.detail?.unnamedSeasons(utcToday()),
                options = draft?.chosen.orEmpty(),
                earlierIds = if (repository.isMineComplete) repository.mine.value.map { it.id }.toSet() else null,
                profileId = repository.viewerProfileId.value,
            )
        }
        _uiState.update { state ->
            // Sending the same selection again takes over from the unanswered one.
            state.copy(
                isSubmitting = true, optionsLoading = false, failure = null,
                unconfirmed = state.unconfirmed.filterNot { earlier ->
                    when (earlier) {
                        is UnconfirmedRequestAction.Create -> action is UnconfirmedRequestAction.Create &&
                            earlier.version == action.version && earlier.seasons == action.seasons
                        is UnconfirmedRequestAction.Edit -> earlier.id == editingId
                        is UnconfirmedRequestAction.Cancel -> false
                    }
                },
            )
        }
        viewModelScope.launch {
            val result = if (editingId == null) repository.create(request) else repository.updateOptions(
                key, editingId, PendingRequestSettings(requireNotNull(request.optionsOffer), request.options.orEmpty()),
            )
            if (result is ApiResult.Success) ownEventSequence = repository.lastUpdate.value?.sequence
            when {
                result is ApiResult.Success -> {
                    // The server's answer stands even if the re-read below fails,
                    // so Request can't come back for a request that exists.
                    _uiState.update { it.applyingOwn().copy(submittedCount = it.submittedCount + 1, draft = null, optionsOpen = false) }
                    // Re-read so the page reflects the server's state, not a local
                    // guess. Still submitting meanwhile, so this page's own
                    // broadcast doesn't trigger a second read.
                    fetch()
                    _uiState.update { it.copy(isSubmitting = false) }
                }
                result is ApiResult.Error && result.error in setOf("validation_failed", "conflict") && _uiState.value.hasOptions -> {
                    _uiState.update { it.copy(isSubmitting = false) }
                    if (editingId != null) loadEdit(editingId, stale = true) else loadOptions(stale = true, explicitOnly = request.intent != null)
                }
                RequestMutationFailure.isUncertain(result) -> {
                    // Never resend. The dialog closes; the notice stays on the page.
                    hold(action)
                    _uiState.update { it.copy(isSubmitting = false, optionsOpen = false, draft = null) }
                    fetch(ownMaxAge = Duration.ZERO)
                }
                else -> _uiState.update {
                    it.copy(isSubmitting = false, failure = RequestActionMessage.failure(result, SharedString.RequestSubmitFailed))
                }
            }
        }
    }

    fun cancel() {
        val state = _uiState.value
        val record = state.record ?: return
        if (!state.canCancel) return
        _uiState.update { it.copy(isCancelling = true, failure = null) }
        viewModelScope.launch {
            val result = repository.cancel(key, record.id)
            if (result is ApiResult.Success) ownEventSequence = repository.lastUpdate.value?.sequence
            when {
                result is ApiResult.Success -> {
                    _uiState.update { it.applyingOwn() }
                    fetch()
                    _uiState.update { it.copy(isCancelling = false) }
                }
                RequestMutationFailure.isUncertain(result) -> {
                    // Never resend: hold Cancel until the request changes, or the hold lapses.
                    hold(UnconfirmedRequestAction.Cancel(RequestActionHold(record, timeSource, holdLifetime)))
                    _uiState.update { it.copy(isCancelling = false) }
                    fetch(ownMaxAge = Duration.ZERO)
                }
                else -> _uiState.update {
                    it.copy(isCancelling = false, failure = RequestActionMessage.failure(result, SharedString.RequestCancelFailed))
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
        _uiState.update { it.copy(isFollowPending = true, failure = null, followNotice = null) }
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
                it.copy(isFollowPending = false, failure = RequestActionMessage.failure(result, SharedString.RequestFollowFailed))
            }
            when {
                // The feature went off: hide the action rather than let it fail again.
                RequestActionMessage.isCapabilityOff(result) -> featureStore?.refresh()
                // The request ended (or was never there): show what the title is now.
                result is ApiResult.Error && result.error == "conflict" -> fetch(ownMaxAge = Duration.ZERO)
            }
        }
    }

    /**
     * Keeps [action] from being sent again until a read settles it, for at most
     * [holdLifetime]. After that a cancel is forgotten, while an unconfirmed
     * create or save only becomes possible again: its notice stays.
     */
    private fun hold(action: UnconfirmedRequestAction) {
        _uiState.update { it.copy(unconfirmed = it.unconfirmed + action) }
        viewModelScope.launch {
            delay(holdLifetime)
            if (_uiState.value.unconfirmed.none { it === action }) return@launch
            _uiState.update { state ->
                state.copy(
                    unconfirmed = state.unconfirmed.mapNotNull {
                        when {
                            it !== action -> it
                            it is UnconfirmedRequestAction.Create -> it.copy(held = false)
                            it is UnconfirmedRequestAction.Edit -> it.copy(held = false)
                            else -> null
                        }
                    },
                )
            }
            fetch(ownMaxAge = Duration.ZERO)
            if (action is UnconfirmedRequestAction.Cancel) refreshOffer()
        }
    }

    /** The date the server judges a season's air date by. */
    private fun utcToday(): String = IsoDate.fromEpochDay(Clock.System.now().toEpochMilliseconds().floorDiv(MillisPerDay))

    /**
     * The page with the user's requests as the repository has them after their
     * own create, save or cancel. The title's state comes from reading it.
     */
    private fun RequestDetailUiState.applyingOwn(): RequestDetailUiState =
        copy(record = cache.ownRecord(key), records = cache.ownRecords(key))

    private companion object {
        const val MillisPerDay = 86_400_000L
    }
}
