package org.siloserver.silo.issues

import org.siloserver.silo.model.server.ServerEntry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.apiv2.*

/** Each authenticated profile owns a separate scope. Old UI callbacks keep the cancelled scope. */
class IssueStore(
    private val tokens: TokenManager,
    activeEntry: StateFlow<ServerEntry?>,
    private val barrier: IdentityTransitionBarrier,
    access: AccessChangeSignals,
    api: IssuesApi,
    catalog: CatalogV2Api,
    scope: CoroutineScope,
) {
    private val current = MutableStateFlow<IssueSession?>(null)
    private val _available = MutableStateFlow<IssueSession?>(null)
    val available = _available.asStateFlow()

    init {
        scope.launch {
            val identities = activeEntry.map { Triple(it?.id, it?.accountId, it?.profileId) }.distinctUntilChanged()
            val settled = barrier.transitions
                .map { it.phase == IdentityTransitionPhase.DID_CHANGE }.onStart { emit(true) }
            combine(identities, settled, access.revision) { identity, ready, _ -> identity.takeIf { ready } }
                .collectLatest { identity ->
                    current.value = null
                    _available.value = null
                    if (identity?.third.isNullOrBlank() || tokens.hasTemporaryScope()) return@collectLatest
                    val owner = tokens.captureProfileScope() ?: return@collectLatest
                    if (owner.serverId != identity.first || owner.accountId != identity.second ||
                        owner.profileId != identity.third) return@collectLatest
                    coroutineScope {
                        val session = IssueSession(owner, api, catalog, this)
                        current.value = session
                        session.refresh()
                        session.enabled.collect { enabled -> _available.value = session.takeIf { enabled == true } }
                    }
                }
        }
    }

    fun foreground() = current.value?.refresh()

    /** Keep a cold push pending until the capability for this identity answers. */
    suspend fun awaitAccess(): Boolean {
        val owner = tokens.captureProfileScope() ?: return false
        if (tokens.hasTemporaryScope()) return false
        val generation = barrier.generation.value
        val session = combine(current, barrier.generation) { session, now -> session to now }
            .first { (session, now) -> now != generation || session?.owns(owner) == true || !owner.stillOwns(tokens) }
            .first ?: return false
        if (!session.owns(owner) || generation != barrier.generation.value) return false
        return combine(current, session.enabled, session.state, available) { live, enabled, screen, shown ->
            when {
                live !== session || enabled == false -> false
                shown === session && screen?.busy != true -> true
                else -> null
            }
        }.filterNotNull().first() && owner.stillOwns(tokens)
    }
}

enum class IssueError { Load, Missing, Unavailable, Invalid, Quota, Later, Conflict, ReopenConflict, Submit, Action }
enum class IssueAction { Comment, Resolve, Reopen, Withdraw }

data class IssueList(
    val filter: String? = null,
    val items: List<IssueReport> = emptyList(),
    val cursor: String? = null,
    val seen: Set<String> = emptySet(),
) {
    internal fun append(page: IssuePage): IssueList {
        val visited = if (cursor == null) seen else seen + cursor
        val next = page.page.nextCursor?.takeIf { page.page.hasMore && it.isNotBlank() && it !in visited }
        // A receipt on a later page supersedes previously visible details.
        val reports = (items + page.items).associateBy { it.id }.values.toList()
        return copy(items = reports, cursor = next, seen = visited)
    }
}

data class IssueState(
    val draft: IssueDraft? = null,
    val list: IssueList? = null,
    val reportId: String? = null,
    val report: IssueReport? = null,
    val comment: String = "",
    val confirming: Boolean = false,
    val busy: Boolean = false,
    val error: IssueError? = null,
    val commentsSupported: Boolean = false,
)

/** Main dispatcher only. The form, list and detail share one modal and one active operation. */
class IssueSession internal constructor(
    private val owner: AuthScopeSnapshot,
    private val api: IssuesApi,
    private val catalog: CatalogV2Api,
    private val scope: CoroutineScope,
) {
    internal val enabled = MutableStateFlow<Boolean?>(null)
    private val _state = MutableStateFlow<IssueState?>(null)
    val state = _state.asStateFlow()
    private var status: IssueStatus? = null
    private var probe: Job? = null
    private var operation: Job? = null
    private var previous: IssueSubmission? = null
    private var filter: String? = null
    var fromList = false
        private set

    fun owns(identity: AuthScopeSnapshot?) = owner.matches(identity, OwnerPolicy.PROFILE)

    private fun disable() {
        probe?.cancel()
        enabled.value = false
        status = null
        dismiss()
    }

    private fun refused(result: ApiResult<*>): Boolean {
        if (result is ApiResult.Error && (result.error == "identity_changed" ||
                (result.code == 409 && result.error == "capability_disabled"))) {
            disable()
            return true
        }
        return false
    }

    internal fun refresh() {
        if (!scope.isActive) return
        val draft = _state.value?.draft
        val checkingDraft = draft != null && draft.sent == null
        val atStart = operation
        if (operation?.isActive == true && _state.value?.busy == true) return
        if (checkingDraft) update { copy(draft = draft.copy(status = null), busy = true, error = null) }
        probe?.cancel()
        probe = scope.launch {
            val result = api.status(owner)
            ensureActive()
            if (refused(result)) return@launch
            val answer = result.getOrNull()
            if (answer == null && checkingDraft && !result.isAccessRefusal()) {
                update { copy(busy = false, error = IssueError.Load) }
                return@launch
            }
            if (answer?.available != true) {
                disable()
                return@launch
            }
            status = answer
            enabled.value = true
            if (checkingDraft) {
                update {
                    copy(draft = draft.copy(status = answer, category = draft.category?.takeIf { it in answer.choices }),
                        busy = false, error = null)
                }
                if (draft.subject.fetchFiles) select(draft.subject)
            } else if (operation !== atStart) {
                // A foreground probe must never cancel a write or replay its editor.
                return@launch
            } else if (_state.value?.reportId != null) {
                detail(checkNotNull(_state.value?.reportId), _state.value?.comment.orEmpty())
            } else if (_state.value?.list != null) {
                reports(filter)
            }
        }
    }

    private inline fun update(block: IssueState.() -> IssueState) {
        _state.value = _state.value?.block()
    }

    fun dismiss() {
        if (_state.value?.draft != null) probe?.cancel()
        operation?.cancel()
        previous = null
        fromList = false
        _state.value = null
    }

    fun back() {
        when {
            _state.value?.confirming == true -> confirm(false)
            _state.value?.reportId != null && fromList -> reports(filter)
            else -> dismiss()
        }
    }

    fun open(subjects: List<IssueSubject>) {
        val choices = subjects.filter { it.supported }
        if (enabled.value != true || choices.isEmpty() || _state.value != null || !scope.isActive) return
        _state.value = IssueState(draft = IssueDraft(choices.first(), choices))
        refresh()
    }

    fun select(subject: IssueSubject) {
        val screen = _state.value ?: return
        val draft = screen.draft ?: return
        if (screen.busy || subject !in draft.subjects) return
        update { copy(draft = draft.copy(subject = subject, file = subject.selectedFileId), error = null) }
        // A range can include an episode whose files the series hero never loaded.
        if (!subject.fetchFiles) return
        update { copy(busy = true) }
        operation = scope.launch {
            val result = catalog.itemDetail(subject.target.contentId, owner = owner)
            if (refused(result)) return@launch
            val detail = result.getOrNull()?.takeIf { it.type == subject.target.kind }
            val loaded = detail?.issueSubject()?.copy(title = subject.title)
            if (loaded == null) {
                update { copy(busy = false, error = if (result.isAccessRefusal()) IssueError.Unavailable else IssueError.Load) }
            } else {
                val choices = draft.subjects.map { if (it == subject) loaded else it }
                update { copy(busy = false, draft = draft.copy(subject = loaded, subjects = choices, file = null)) }
            }
        }
    }

    fun edit(transform: IssueDraft.() -> IssueDraft) {
        update {
            if (busy) this else copy(draft = draft?.transform(), error = error.takeIf { draft?.subject?.fetchFiles == true })
        }
    }

    fun submit() {
        val screen = _state.value ?: return
        val draft = screen.draft ?: return
        if (screen.busy || !draft.valid || draft.sent != null) return
        val body = draft.submission(previous)
        previous = body
        update { copy(busy = true, error = null) }
        operation = scope.launch {
            val result = api.create(owner, body)
            if (refused(result)) return@launch
            val id = result.getOrNull()?.id
            update {
                copy(busy = false, draft = draft.copy(sent = id),
                    error = if (id == null) result.failure(creating = true) else null)
            }
        }
    }

    fun retry() {
        val screen = _state.value ?: return
        if (screen.busy) return
        when {
            screen.draft?.status != null && screen.draft.subject.fetchFiles -> select(screen.draft.subject)
            screen.draft != null -> refresh()
            screen.reportId != null -> detail(screen.reportId, screen.comment)
            screen.list != null -> load(screen.list)
        }
    }

    fun reports(statusFilter: String? = null) {
        if (enabled.value != true) return
        dismiss()
        filter = statusFilter
        load(IssueList(filter))
    }

    fun more() {
        val screen = _state.value ?: return
        if (!screen.busy && screen.list?.cursor != null) load(screen.list)
    }

    private fun load(list: IssueList) {
        _state.value = IssueState(list = list, busy = true)
        operation = scope.launch {
            val result = api.list(owner, list.filter, list.cursor)
            if (refused(result)) return@launch
            val page = result.getOrNull()
            _state.value = when {
                page != null -> IssueState(list = list.append(page))
                result.isAccessRefusal() -> IssueState(list = IssueList(filter), error = IssueError.Load)
                else -> IssueState(list = list, error = IssueError.Load)
            }
        }
    }

    fun view(id: String) {
        if (!safeReportId(id) || enabled.value != true || _state.value?.busy == true) return
        val returnToList = _state.value?.list != null
        dismiss()
        fromList = returnToList
        detail(id)
    }

    private fun detail(id: String, comment: String = "") {
        operation?.cancel()
        _state.value = IssueState(reportId = id, busy = true)
        operation = scope.launch { read(id, comment) }
    }

    private suspend fun read(id: String, comment: String, actionError: IssueError? = null) {
        val result = api.report(owner, id)
        if (refused(result)) return
        val report = result.getOrNull()
        val canComment = report?.receipt == false && status?.comments == true
        _state.value = IssueState(
            reportId = id, report = report, commentsSupported = canComment,
            comment = if (canComment || (report == null && !result.isAccessRefusal())) comment else "",
            error = when {
                report != null -> actionError
                result.isAccessRefusal() -> IssueError.Missing
                else -> IssueError.Load
            },
        )
    }

    fun comment(text: String) = update { if (busy) this else copy(comment = text, error = null) }
    fun confirm(show: Boolean) = update { copy(confirming = show) }

    fun act(action: IssueAction) {
        val screen = _state.value ?: return
        val report = screen.report ?: return
        if (screen.busy || (report.receipt && action != IssueAction.Withdraw)) return
        val text = screen.comment.trim()
        when (action) {
            IssueAction.Comment -> if (!screen.commentsSupported || text.isEmpty() || !validIssueText(screen.comment)) return
            IssueAction.Resolve -> if (report.status != "open") return
            IssueAction.Reopen -> if (report.status !in setOf("resolved", "dismissed")) return
            IssueAction.Withdraw -> if (!screen.confirming) return
        }
        update { copy(confirming = false, busy = true, error = null) }
        operation = scope.launch {
            val id = report.id
            val result = when (action) {
                IssueAction.Comment -> api.comment(owner, id, text, report.sharedComments)
                IssueAction.Resolve, IssueAction.Reopen -> api.change(owner, id, action == IssueAction.Reopen)
                IssueAction.Withdraw -> api.withdraw(owner, id)
            }
            if (refused(result)) return@launch
            if (action == IssueAction.Withdraw &&
                (result is ApiResult.Success || result is ApiResult.Error && result.code == 404)) {
                filter = if (fromList) filter else null
                fromList = false
                load(IssueList(filter))
                return@launch
            }
            // Reconcile even an uncertain comment by reading. Never replay the POST.
            val error = if (result is ApiResult.Success) null else result.failure(action = action)
            val keep = action != IssueAction.Comment || (result is ApiResult.Error && result.code in 400..499)
            _state.value = IssueState(reportId = id, busy = true)
            read(id, if (keep) screen.comment else "", error)
        }
    }
}

internal fun ApiResult<*>.failure(creating: Boolean = false, action: IssueAction? = null): IssueError {
    if (this is ApiResult.Error) when (code) {
        403, 404, 410 -> return if (creating) IssueError.Unavailable else IssueError.Missing
        422 -> return IssueError.Invalid
        409 -> return if (action == IssueAction.Reopen) IssueError.ReopenConflict else IssueError.Conflict
        429 -> return if (error != "issue_retry_later" && (creating || action == IssueAction.Reopen)) {
            IssueError.Quota
        } else IssueError.Later
    }
    return if (creating) IssueError.Submit else IssueError.Action
}
