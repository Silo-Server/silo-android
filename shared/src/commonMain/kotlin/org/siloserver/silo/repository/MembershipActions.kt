package org.siloserver.silo.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collect
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.apiv2.CATALOG_ITEMS_BATCH_LIMIT
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.repository.port.MembershipPort

/** Shared per-field intent ownership. No transport bypasses the durable port. */
class MembershipActions(private val port: MembershipPort?, private val identity: IdentityTransitionBarrier) {
    data class Key(val itemId: String, val kind: MembershipPort.Kind)
    data class Intent(val key: Key, val present: Boolean, val generation: Long, val revision: Long)
    data class Action(val intent: Intent, val command: MembershipPort.Command? = null,
        val completion: MembershipPort.Completion? = null, val busy: Boolean = false,
        val baseline: Intent? = null) {
        val confirmed: Boolean get() = completion?.mayPublish == true && completion.disposition in setOf(
            MembershipPort.Disposition.ACKNOWLEDGED, MembershipPort.Disposition.RECONCILED)
    }
    private val mutableActions = MutableStateFlow<Map<Key, Action>>(emptyMap())
    val actions = mutableActions.asStateFlow()
    val generation get() = identity.generation
    private val mutableLegacyNotice = MutableStateFlow(false)
    val legacyNotice = mutableLegacyNotice.asStateFlow()
    private val mutableUnconfirmedAttempts = MutableSharedFlow<Intent>(extraBufferCapacity = 16)

    /**
     * The viewer's own attempts ([perform], [checkStatus]) that finished without
     * confirmation, including one whose caller was cancelled. Commands restored by
     * [restorePending] never appear here, so a notice raised from this flow answers
     * something the viewer just did. NOT_CLAIMED is left out: another sender owns the
     * command and its result arrives through [restorePending].
     */
    val unconfirmedAttempts: SharedFlow<Intent> = mutableUnconfirmedAttempts.asSharedFlow()

    init {
        identity.installGate { mutableActions.value = emptyMap(); mutableLegacyNotice.value = false }
    }

    fun begin(itemId: String, kind: MembershipPort.Kind, present: Boolean): Intent {
        val key = Key(itemId, kind)
        val previous = mutableActions.value[key]
        // Repeating an unresolved choice checks it; it never blindly repeats that mutation.
        if (previous != null && current(previous.intent) && !previous.confirmed && previous.completion?.disposition != MembershipPort.Disposition.PAUSED && previous.intent.present == present) {
            return previous.intent
        }
        val intent = Intent(key, present, generation.value, kotlin.random.Random.nextLong())
        mutableActions.update { it + (key to Action(intent, baseline = it[key]?.baseline)) }
        return intent
    }

    fun current(intent: Intent): Boolean = generation.value == intent.generation &&
        mutableActions.value[intent.key]?.intent == intent

    fun readWitnesses(): Set<Intent> = mutableActions.value.values.mapNotNull { it.baseline }.toSet()

    fun confirmed(intent: Intent): Boolean = current(intent) && mutableActions.value[intent.key]?.confirmed == true

    suspend fun perform(intent: Intent) {
        if (!current(intent)) return
        val prior = mutableActions.value[intent.key] ?: return
        if (prior.busy || prior.confirmed) return
        update(intent) { it.copy(busy = true) }
        try {
            val activePort = checkNotNull(port) { "Membership storage is unavailable" }
            val authority = checkNotNull(activePort.captureAuthority()) { "Sign in to change membership" }
            if (!current(intent) || authority.scope.identityGeneration != intent.generation) return
            val existing = prior.command
            val command = existing ?: withContext(NonCancellable) {
                // Preserve the exact durable witness if cancellation arrives after Room commits.
                activePort.record(authority, intent.key.itemId, intent.key.kind, intent.present).also { recorded ->
                    update(intent) { it.copy(command = recorded) }
                }
            }
            coroutineContext.ensureActive()
            val completion = if (existing == null) activePort.send(command) else activePort.reconcile(command)
            update(intent) { it.copy(completion = completion, busy = false) }
        } catch (cancelled: CancellationException) {
            update(intent) { it.copy(busy = false, completion = MembershipPort.Completion(MembershipPort.Disposition.NEEDS_RECONCILIATION, false)) }
            reportIfUnconfirmed(intent)
            throw cancelled
        } catch (_: Throwable) {
            update(intent) { it.copy(busy = false, completion = MembershipPort.Completion(MembershipPort.Disposition.NEEDS_RECONCILIATION, false)) }
        } finally {
            update(intent) { it.copy(busy = false) }
        }
        reportIfUnconfirmed(intent)
    }

    /** Explicit recovery never submits a mutation, including a not-yet-sent command. */
    suspend fun checkStatus(intent: Intent) {
        val command = mutableActions.value[intent.key]?.takeIf { current(intent) && !it.busy }?.command ?: return
        val activePort = port ?: return
        update(intent) { it.copy(busy = true) }
        try {
            val completion = activePort.reconcile(command)
            update(intent) { it.copy(completion = completion, busy = false) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            update(intent) { it.copy(completion = MembershipPort.Completion(MembershipPort.Disposition.NEEDS_RECONCILIATION, false)) }
        } finally { update(intent) { it.copy(busy = false) } }
        restorePending()
        reportIfUnconfirmed(intent)
    }

    private fun reportIfUnconfirmed(intent: Intent) {
        val action = mutableActions.value[intent.key]
        if (current(intent) && action != null && !action.busy && !action.confirmed &&
            action.completion?.disposition != MembershipPort.Disposition.NOT_CLAIMED) {
            mutableUnconfirmedAttempts.tryEmit(intent)
        }
    }

    suspend fun read(itemId: String, kind: MembershipPort.Kind): ApiResult<Boolean> {
        val activePort = port ?: return ApiResult.Error(0, "unavailable", "Membership storage is unavailable")
        val key = Key(itemId, kind)
        val witness = mutableActions.value[key]
        val authority = activePort.captureAuthority() ?: return ApiResult.Error(0, "identity_changed", "Sign in to read membership")
        val result = activePort.read(authority, itemId, kind)
        if (!acceptRead(key, witness, authority.scope.identityGeneration, result.getOrNull())) {
            return ApiResult.Error(0, "state_changed", "Membership changed while loading")
        }
        return result
    }

    /**
     * One owner and one snapshot of pending choices for the entire read, including later chunks.
     * True when the server answered every chunk, even if a newer choice won over some flags.
     */
    suspend fun readFavorites(
        itemIds: List<String>,
        stillCurrent: () -> Boolean,
        onResolved: (Map<String, Boolean>) -> Unit,
    ): Boolean {
        val activePort = port ?: return false
        val witnesses = mutableActions.value
        val authority = activePort.captureAuthority() ?: return false
        val owner = authority.scope.identityGeneration
        for (ids in itemIds.chunked(CATALOG_ITEMS_BATCH_LIMIT)) {
            coroutineContext.ensureActive()
            if (generation.value != owner || !stillCurrent()) return false
            val flags = activePort.readFavorites(authority, ids).getOrNull() ?: return false
            coroutineContext.ensureActive()
            if (!stillCurrent()) return false
            val accepted = flags.filter { (id, present) ->
                val key = Key(id, MembershipPort.Kind.FAVORITE)
                acceptRead(key, witnesses[key], owner, present)
            }
            if (accepted.isNotEmpty()) onResolved(accepted)
        }
        return true
    }

    /** Reconcile every observer's baseline without replacing a newer read, acknowledgement or intent. */
    private fun acceptRead(key: Key, witness: Action?, owner: Long, present: Boolean?): Boolean {
        while (true) {
            val states = mutableActions.value
            val action = states[key]
            if (generation.value != owner || action?.intent != witness?.intent || action?.baseline != witness?.baseline) return false
            val baseline = action?.baseline ?: return true
            if (present == null) return true
            val next = action.copy(baseline = baseline.copy(present = present, revision = kotlin.random.Random.nextLong()))
            if (mutableActions.compareAndSet(states, states + (key to next))) return true
        }
    }

    suspend fun observeChanges() {
        port?.changes?.collect { restorePending() }
    }

    /** Restore a bounded set of unresolved witnesses; no old login is assigned to a command. */
    suspend fun restorePending() {
        val activePort = port ?: return
        val authority = activePort.captureAuthority() ?: return
        // Room invalidations include worker acknowledgements, so existing UI witnesses
        // can complete even when another sender won the exact claim.
        for (action in mutableActions.value.values.toList()) {
            if (!current(action.intent) || action.busy || action.confirmed) continue
            val projection = activePort.projection(authority, action.intent.key.itemId, action.intent.key.kind) ?: continue
            val command = action.command
            if (command != null && command.id == projection.commandId) {
                val disposition = projection.disposition ?: continue
                update(action.intent) { it.copy(completion = MembershipPort.Completion(disposition,
                    disposition in setOf(MembershipPort.Disposition.ACKNOWLEDGED, MembershipPort.Disposition.RECONCILED))) }
            }
        }
        val pending = activePort.pending(authority)
        if (generation.value != authority.scope.identityGeneration) return
        for (command in pending) {
            val key = Key(command.itemId, command.kind)
            val projection = activePort.projection(authority, command.itemId, command.kind) ?: continue
            if (projection.commandId != command.id || generation.value != authority.scope.identityGeneration) continue
            val intent = Intent(key, command.present, generation.value, kotlin.random.Random.nextLong())
            mutableActions.update { states ->
                if (states.containsKey(key)) {
                    val existing = states.getValue(key)
                    if (existing.command == null && !existing.busy && existing.completion != null &&
                        existing.intent.present == command.present && existing.intent.generation == authority.scope.identityGeneration) {
                        states + (key to existing.copy(command = command))
                    } else states
                } else states + (key to Action(intent, command,
                    MembershipPort.Completion(projection.disposition ?: MembershipPort.Disposition.NEEDS_RECONCILIATION, false)))
            }
        }
        val retained = activePort.hasLegacyQuarantine()
        if (generation.value == authority.scope.identityGeneration) mutableLegacyNotice.value = retained
    }

    fun dismissLegacyNotice() { mutableLegacyNotice.value = false }

    private fun update(intent: Intent, transform: (Action) -> Action) {
        mutableActions.update { states ->
            val action = states[intent.key]
            if (generation.value != intent.generation || action?.intent != intent) states
            else {
                val changed = transform(action)
                states + (intent.key to if (changed.confirmed && !action.confirmed) changed.copy(baseline = changed.intent) else changed)
            }
        }
    }
}

/** This state with one membership field set: what a confirmed [MembershipActions.Action.baseline] shows on a card. */
fun MediaItemUserState.withMembership(kind: MembershipPort.Kind, present: Boolean): MediaItemUserState = when (kind) {
    MembershipPort.Kind.FAVORITE -> copy(isFavorite = present)
    MembershipPort.Kind.WATCHLIST -> copy(inWatchlist = present)
    MembershipPort.Kind.NOT_INTERESTED -> if (notInterested == null) this else copy(notInterested = present)
}
