package org.siloserver.silo.android.ui.metadata

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.siloserver.silo.common.R.string as S
import org.siloserver.silo.common.i18n.*
import org.siloserver.silo.model.metadata.MetadataTranslationJob
import org.siloserver.silo.network.*
import org.siloserver.silo.network.apiv2.*
import org.siloserver.silo.domain.settings.CatalogLanguageRevision
import org.siloserver.silo.repository.port.CatalogCacheScope

data class MetadataTarget(
    val id: String,
    val type: String,
    val title: String,
    val library: String? = null,
    val series: String? = null,
    val card: Boolean = false,
    val children: List<MetadataTarget> = emptyList(),
) {
    val matchable get() = type == "movie" || type == "series"
    fun slots(stills: Boolean) = when {
        matchable -> listOf("poster", "backdrop", "logo")
        type == "season" -> listOf("poster", "backdrop")
        type == "episode" && stills -> listOf("still")
        else -> emptyList()
    }
    val supported get() = id.isNotBlank() && (matchable || !card && type in setOf("season", "episode"))
}

internal data class MetadataChange(val target: MetadataTarget, val newId: String?) {
    fun replacement(id: String, library: String?) = newId?.takeIf {
        it.isNotBlank() && it != id && id == target.id &&
            (target.library == null || library == target.library)
    }
}

internal val LocalManagement = compositionLocalOf<Management?> { null }
internal val LocalLibrary = compositionLocalOf<String?> { null }
internal val LocalSeries = compositionLocalOf<String?> { null }

internal enum class Action(val title: Int) {
    Menu(S.curation_manageMenuTitle), Fix(S.curation_fixMatchTitle), Artwork(S.curation_chooseArtworkTitle),
    Edit(S.curation_editMetadataTitle), Refresh(S.curation_refreshMetadataTitle)
}

internal class ManagementViewModel(
    registry: ServerRegistry,
    barrier: IdentityTransitionBarrier,
    tokens: TokenManager,
    signals: AccessChangeSignals,
    api: MetadataCurationApi,
    revision: CatalogLanguageRevision,
) : ViewModel() {
    var management by mutableStateOf<Management?>(null)
        private set

    init {
        viewModelScope.launch {
            val identities = registry.activeEntry.map { entry ->
                Triple(entry?.id, entry?.accountId, entry?.profileId)
            }.distinctUntilChanged()
            val settled = barrier.transitions.map { it.phase == IdentityTransitionPhase.DID_CHANGE }
                .onStart { emit(true) }
            combine(identities, settled, signals.revision) { identity, ready, accessRevision ->
                identity.takeIf { ready } to accessRevision
            }.collectLatest { (identity, accessRevision) ->
                management = null
                val profile = identity?.third?.takeIf(String::isNotBlank) ?: return@collectLatest
                val owner = tokens.snapshotCurrentScope() ?: return@collectLatest
                if (owner.serverId != identity.first || owner.profileId != profile ||
                    owner.accountId != identity.second || tokens.hasTemporaryScope()) return@collectLatest
                val session = api.connect(owner) ?: return@collectLatest
                if (signals.revision.value != accessRevision) return@collectLatest
                coroutineScope {
                    management = Management(session, this, revision)
                    try {
                        awaitCancellation()
                    } finally {
                        management = null
                    }
                }
            }
        }
    }
}

internal class Management(
    val api: MetadataCurationApi.Session,
    private val scope: CoroutineScope,
    private val revision: CatalogLanguageRevision,
) {
    var panel by mutableStateOf<Panel?>(null)
    var notice by mutableStateOf<UiText?>(null)
    val changes = MutableSharedFlow<MetadataChange>()
    val foreground = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val running = mutableStateMapOf<Pair<String, Boolean>, UiText>()
    // Access is already verified. Only the editor and artwork need the
    // server's feature flags. Cancel their shared read with this session.
    var capabilities by mutableStateOf<CurationCapabilities?>(null)
        private set
    private val capabilityRead = scope.async { api.capabilities().also { capabilities = it } }
    suspend fun awaitCapabilities() = capabilityRead.await()
    val stills get() = capabilities?.stills == true
    fun artwork(target: MetadataTarget) = api.admin && target.slots(stills).isNotEmpty()

    fun open(target: MetadataTarget) {
        if (target.supported && panel == null) panel = Panel(this, target)
    }

    suspend fun changed(target: MetadataTarget, newId: String? = null) {
        if (!api.current()) return
        val owner = api.owner
        // Reuse the revision that evicts localized detail, seasons and episodes,
        // rejects old warm-up writes and refreshes Home, Libraries and For You.
        revision.changed(CatalogCacheScope(owner.serverId, owner.profileId.orEmpty(), owner.accountId.orEmpty()))
        changes.emit(MetadataChange(target, newId))
    }

    fun track(target: MetadataTarget, job: RefreshJob) = trackJob(target, false) {
        var current = job
        while (!current.finished) {
            current = poll(current.retryAfterMillis) { api.job(job.id) }
        }
        if (current.success) {
            changed(target, current.result?.detail ?: current.result?.refreshed)
            uiText(S.curation_refreshed, target.title)
        } else uiText(S.curation_refreshFailed)
    }

    fun track(target: MetadataTarget, job: MetadataTranslationJob) = trackJob(target, true) {
        var current = job
        while (current.status in setOf("pending", "queued", "running", "processing")) {
            current = poll(3_000) { api.translation(job) }
                ?: return@trackJob uiText(S.curation_endTranslation)
        }
        changed(target)
        val editor = panel
        if (current.status == "completed" && editor?.target?.id == target.id && editor.action == Action.Edit) {
            if (!editor.busy && editor.draft?.dirty == false) {
                val latest = api.detail(target.id, target.library)
                if (editor === panel && !editor.busy && editor.draft?.dirty == false) {
                    editor.draft = MetadataDraft(latest, capabilities?.slotLocks != false)
                }
            }
            if (editor.draft?.dirty == true) editor.error = uiText(S.curation_translated, target.title)
        }
        if (current.status == "completed") uiText(S.curation_translated, target.title)
        else uiText(S.curation_translationFailed)
    }

    private suspend fun <T> poll(interval: Long, read: suspend () -> T): T {
        var backoff = interval
        while (api.current()) {
            delay(backoff)
            try {
                return read()
            } catch (e: CurationException) {
                val error = e.failure as? ApiResult.Error
                if (error != null && error.code < 500 && error.code != 429) {
                    if (!api.current()) throw CancellationException()
                    notice = e.userMessage()
                    // The job was accepted. Resume reading its status on return
                    // without resending the original operation.
                    foreground.first()
                    backoff = interval
                } else {
                    backoff = (backoff * 2).coerceAtMost(60_000L)
                }
            }
        }
        throw CancellationException()
    }

    private fun trackJob(target: MetadataTarget, translation: Boolean, work: suspend () -> UiText) {
        val key = target.id to translation
        running[key] = uiText(if (translation) S.curation_translating else S.curation_refreshing, target.title)
        scope.launch {
            val slow = launch {
                delay(60_000)
                running[key] = uiText(S.curation_stillRunning, target.title)
            }
            try {
                val message = work()
                if (api.current()) notice = message
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (api.current()) notice = e.userMessage()
            } finally {
                slow.cancel()
                running.remove(key)
            }
        }
    }
}

internal fun Exception.userMessage(): UiText {
    if (this is ImageError) return uiText(label)
    val failure = (this as? CurationException)?.failure
    return failure?.errorText(S.status_errorGeneric) ?: uiText(S.status_errorGeneric)
}

internal class Panel(val management: Management, val target: MetadataTarget) {
    val api get() = management.api
    var action by mutableStateOf(Action.Menu)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<UiText?>(null)
    var draft by mutableStateOf<MetadataDraft?>(null)
    var discard by mutableStateOf(false)
    var artworkSlot by mutableStateOf<String?>(null)
    var pendingUploadSlot: String? = null
    var images by mutableStateOf<CurationImages?>(null)
    var artworkDetail by mutableStateOf<kotlinx.serialization.json.JsonObject?>(null)
    val match = MatchForm(target)

    fun close() {
        if (busy) return
        if (draft?.dirty == true) discard = true else management.panel = null
    }

    suspend fun attempt(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        try {
            if (api.current() && management.panel === this) work()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = e.userMessage()
        } finally {
            busy = false
        }
    }

    suspend fun saved(message: Int, id: String? = null, affected: MetadataTarget = target) {
        management.changed(affected, id)
        management.notice = uiText(message)
        management.panel = null
    }

    suspend fun refresh(mode: String) = attempt {
        val job = api.refresh(target.id, target.library, mode)
        management.track(target, job)
        management.panel = null
    }
}

@Composable
internal fun OnMetadataChange(onChange: (MetadataChange) -> Unit) {
    val management = LocalManagement.current
    val latest by rememberUpdatedState(onChange)
    LaunchedEffect(management) { management?.changes?.collect { latest(it) } }
}
