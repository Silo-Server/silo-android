package org.siloserver.silo.common.settings

import org.siloserver.silo.common.diagnostics.SiloLog
import org.siloserver.silo.common.store.AccountScopedKeys
import org.siloserver.silo.domain.settings.ProfileSettingsQueue
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingValueChange
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.PROFILE_VERIFICATION_REQUIRED
import org.siloserver.silo.network.api.SettingsApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/**
 * The server scope a queued write addresses. It travels with the op, so a
 * retry or a late drain sends it to the same scope it was authored for.
 */
sealed interface SettingWriteScope {
    /** `profile_device`: this device only. */
    data object Device : SettingWriteScope

    /**
     * `profile`: every device on the profile.
     *
     * [clearDevice] also deletes this device's own row once the profile write
     * has landed, so the value just saved is the one that resolves here — a
     * stale device row would otherwise keep winning over it.
     *
     * A key whose profile scope a later manifest revision added
     * ([SettingsContractRevision.storesPerProfile]) goes to this device
     * instead, clearing nothing, on a server below that revision, which
     * refuses `scope=profile`. The choice is made at send time, like the
     * text-opacity gate: while the revision is unknown the write is held and
     * retried rather than guessed.
     */
    data class Profile(
        val clearDevice: Boolean = false,
    ) : SettingWriteScope
}

interface ServerSettingsFlusher {
    /**
     * Queue one write at [scope] (this device unless stated). Values arrive as
     * the store's plain strings and are encoded to the contract's JSON type on
     * the wire.
     *
     * Pending work retains its captured [authority]. Retries converge the
     * desired value; API v2 does not replay mutation receipts and can advance
     * revision on each attempt. A saved account's queue is also in the
     * [SettingsWriteJournal]: it waits there while another profile is in use,
     * and writes to this device's own values survive the app being closed.
     *
     * [serverUrl] is the server the value was authored against. This flusher
     * is application-scoped and its requests are relative — they go to
     * whichever server is active when they are sent — so an op that outlives
     * a server switch has to be identified by its origin, not just by
     * (profileId, key). See [ServerSettingsFlusher] implementations for what
     * happens to an op whose origin is no longer active.
     */
    fun enqueue(
        profileId: String,
        key: String,
        value: String,
        serverUrl: String,
        authority: AuthScopeSnapshot? = null,
        scope: SettingWriteScope = SettingWriteScope.Device,
    )

    /**
     * Queue clearing the device-scoped value, so the setting inherits again.
     *
     * [onlyWhereStoredPerProfile] clears it only where the server stores
     * [key] per profile ([SettingsContractRevision.storesPerProfile]): on an
     * older server the device row is the only value there is, so the clear is
     * dropped. Decided at send time; while the revision is unknown the clear
     * is held and retried.
     */
    fun enqueueDelete(
        profileId: String,
        key: String,
        serverUrl: String,
        authority: AuthScopeSnapshot? = null,
        onlyWhereStoredPerProfile: Boolean = false,
    )

    /**
     * Cancel any in-flight debounce, drain every pending op, and suspend
     * until each one has been ack'd (or errored). Mirrors the iOS
     * `PlayerSettings.flushPendingDeviceSettings()` semantics —
     * re-entrant calls coalesce, and the second caller waits for the
     * first to finish. Ops that fail transiently stay queued for retry. Held
     * changes to the whole profile are left alone ([releaseHeld]).
     */
    suspend fun flushNow()

    /**
     * The setting keys [ownerKey] ([settingsOwnerKey]) still has unsent (or failed-and-requeued)
     * writes for, read after a [flushNow] has drained what it could.
     *
     * A caller that pulls server state right after pushing needs this: a
     * transiently failed PUT stays queued and `flushNow` returns normally, so
     * the server answers the following read from the value the write has not
     * landed on yet. Applying that answer verbatim would put the old value back
     * over the edit the user just made.
     *
     * Defaults to empty so an implementation that never queues anything need
     * not answer.
     */
    fun pendingKeys(ownerKey: String): Set<String> = emptySet()

    /** What each profile's server doesn't have, by [settingsOwnerKey]. */
    val unsaved: StateFlow<Map<String, UnsavedSettings>> get() = NothingUnsaved

    /** Brings back what [authority]'s profile left unsent, in an earlier run or before a profile switch, without sending it. */
    fun restore(authority: AuthScopeSnapshot) = Unit

    /**
     * Lets [ownerKey]'s held changes to [keys] be sent again. A held change to
     * the whole profile waits for this or for a newer edit, also of a setting
     * it was saved together with: another device may have saved a newer value
     * meanwhile, which only the viewer can decide to replace.
     */
    fun releaseHeld(ownerKey: String, keys: Set<String>, authority: AuthScopeSnapshot?) = Unit

    /**
     * Drops [ownerKey]'s held changes to [keys] once [readServer] has read what
     * replaces them, then runs [show] with the keys that were dropped. A change
     * edited again meanwhile is kept. False, with nothing dropped, when
     * [readServer] answers false or another profile is active by then. Reads
     * nothing when nothing is held.
     */
    suspend fun discardHeld(
        ownerKey: String,
        keys: Set<String>,
        readServer: suspend () -> Boolean,
        show: suspend (dropped: Set<String>) -> Unit,
    ): Boolean = false

    /** Forgets that the server refused [keys] of [ownerKey]'s profile. */
    fun dismissRefused(ownerKey: String, keys: Set<String>) = Unit
}

private val NothingUnsaved = MutableStateFlow(emptyMap<String, UnsavedSettings>())

/** Whose settings a write belongs to: one server, saved account and profile. */
internal fun settingsOwnerKey(profileId: String, serverUrl: String, authority: AuthScopeSnapshot?): String =
    AccountScopedKeys.identity(serverUrl, authority?.accountId, profileId)

private sealed class PendingOp {
    /** The server this op was authored against; it may not still be active. */
    abstract val serverUrl: String
    abstract val authority: AuthScopeSnapshot?

    /** Out of automatic retries since it was made ([UnsavedSettings.held]). */
    abstract val held: Boolean

    fun hold(): PendingOp = when (this) {
        is Set -> copy(held = true, released = false)
        is Delete -> copy(held = true)
    }

    /**
     * Held, and not sent by itself: another device can have saved a newer
     * value for the whole profile since. A device's own row has no other writer.
     */
    val waitsForViewer: Boolean
        get() = held && this is Set && scope is SettingWriteScope.Profile && !released

    /**
     * [deviceWroteAfter]: this device wrote its own value for the key after
     * this revision-gated profile save was made, while the revision was still
     * unknown. If the save then resolves to this device's row it would put
     * the older value back over that write, so it is dropped there.
     */
    data class Set(
        val value: String,
        override val serverUrl: String,
        override val authority: AuthScopeSnapshot?,
        val scope: SettingWriteScope = SettingWriteScope.Device,
        val deviceWroteAfter: Boolean = false,
        override val held: Boolean = false,
        /** The viewer asked to send it again. Not in the journal, so after a profile switch it waits again. */
        val released: Boolean = false,
        /** Completed once the server has answered for good; see [DefaultServerSettingsFlusher.save]. */
        val answer: CompletableDeferred<ProfileSettingsQueue.Save>? = null,
        /** From [DefaultServerSettingsFlusher.saveTogether]. A newer value for the same setting takes it over. */
        val group: SettingWriteGroup? = null,
    ) : PendingOp()

    /**
     * Always this device's row: nothing deletes a profile-scoped value.
     * [profileGated] as `onlyWhereStoredPerProfile` in
     * [ServerSettingsFlusher.enqueueDelete].
     *
     * [replacedSet] is the unsent device write this revision-gated clear took
     * the slot of. Where the server keeps the key per device only, the clear
     * is dropped and the device row stays the value, so that write is sent
     * instead of being lost.
     */
    data class Delete(
        override val serverUrl: String,
        override val authority: AuthScopeSnapshot?,
        val profileGated: Boolean = false,
        val replacedSet: Set? = null,
        override val held: Boolean = false,
        /**
         * The whole-profile value already saved, which this device's row hides
         * until this clear lands. For showing only: it is never sent again.
         */
        val savedValue: String? = null,
    ) : PendingOp()

    /** Whether sending this op deletes the device row for its key. */
    val clearsDevice: Boolean
        get() = this is Delete || ((this as? Set)?.scope as? SettingWriteScope.Profile)?.clearDevice == true
}

/**
 * One queue slot. A profile write and a device write for the same key are
 * separate intents (saving to the profile while a device row is being
 * cleared, say), so the level is part of the identity. [owner]
 * ([settingsOwnerKey]) keeps one profile's writes from ever being taken for
 * another's: profile ids repeat across servers and accounts.
 */
private data class PendingKey(val owner: String, val profileId: String, val key: String, val profileLevel: Boolean)

private fun PendingOp.toJournal(slot: PendingKey): JournaledSettingWrite = when (this) {
    is PendingOp.Set -> JournaledSettingWrite(
        key = slot.key,
        profileLevel = slot.profileLevel,
        value = value,
        clearDevice = (scope as? SettingWriteScope.Profile)?.clearDevice == true,
        deviceWroteAfter = deviceWroteAfter,
        held = held,
        group = group,
    )
    is PendingOp.Delete -> JournaledSettingWrite(
        key = slot.key,
        profileLevel = slot.profileLevel,
        profileGated = profileGated,
        replacedValue = replacedSet?.value,
        held = held,
    )
}

private fun JournaledSettingWrite.toOp(authority: AuthScopeSnapshot): PendingOp {
    val serverUrl = authority.serverUrl
    return if (value != null) {
        PendingOp.Set(
            value = value,
            serverUrl = serverUrl,
            authority = authority,
            scope = if (profileLevel) SettingWriteScope.Profile(clearDevice) else SettingWriteScope.Device,
            deviceWroteAfter = deviceWroteAfter,
            held = held,
            group = group,
        )
    } else {
        PendingOp.Delete(
            serverUrl = serverUrl,
            authority = authority,
            profileGated = profileGated,
            replacedSet = replacedValue?.let { PendingOp.Set(it, serverUrl, authority) },
            held = held,
        )
    }
}

/** What became of one send. */
private sealed interface Sent {
    /** Nothing is left to send: it landed, or it can never be sent. */
    data object Settled : Sent

    data object Refused : Sent

    /** Its profile isn't the active one. It stays in the journal until it is. */
    data object Parked : Sent

    data class Retry(val op: PendingOp) : Sent
}

/**
 * Application-scoped desired-state queue. Only the latest pending value per
 * key survives a drain. Transient failures receive bounded retries, then the
 * op is held: it stays queued and shows as unsaved. The next trigger tries a
 * device value again, but a value for the whole profile waits until the
 * viewer tries it again, edits it or edits a setting it was saved together
 * with, because it could replace a newer one from
 * another device. No stored receipt replay or cross-client ordering guarantee.
 *
 * With a [journal], a saved account's op is only ever sent as the profile that
 * made it: after a profile switch, it waits in the journal and is read back
 * under the scope active then. A device value waits there across a restart
 * too. A value for the whole profile is lost when the app's process ends. The
 * journal is keyed by the saved account, which a sign-out deletes, so nothing
 * crosses to another sign-in. An op of any other scope is dropped when that
 * scope is replaced.
 */
class DefaultServerSettingsFlusher(
    private val settingsApi: SettingsApi,
    private val scope: CoroutineScope,
    private val debounceMs: Long = 750,
    /**
     * The server requests currently address. Null (no active server, e.g.
     * mid-logout) is rejected by the production authority check below.
     */
    private val getServerUrl: suspend () -> String? = { null },
    private val getAuthScope: (suspend () -> AuthScopeSnapshot?)? = null,
    /**
     * The connected server's settings manifest revision, for writes whose
     * accepted shape depends on it. Share the app's instance so the settings
     * UI and the flusher agree on what the server supports.
     */
    private val contractRevision: SettingsContractRevision =
        SettingsContractRevision({ settingsApi.getContractCapabilities() }, getServerUrl, { settingsApi.getContractKeys() }),
    private val journal: SettingsWriteJournal? = null,
    /** Runs when a value has been stored for the whole profile, before anyone waiting on it hears. */
    private val onProfileValueSaved: suspend (key: String, authority: AuthScopeSnapshot?) -> Unit = { _, _ -> },
) : ServerSettingsFlusher, ProfileSettingsQueue {

    private val lock = Any()
    // Insertion-ordered: the drain sends in the order intents were made.
    private val pending = LinkedHashMap<PendingKey, PendingOp>()
    // Taken by the running drain and not settled yet. Still in the journal.
    private val inFlight = LinkedHashMap<PendingKey, PendingOp>()
    private val restoredOwners = mutableSetOf<String>()
    private val _unsaved = MutableStateFlow<Map<String, UnsavedSettings>>(emptyMap())
    override val unsaved: StateFlow<Map<String, UnsavedSettings>> = _unsaved.asStateFlow()
    private var flushJob: Job? = null
    private var retryJob: Job? = null
    private var retryAttempts: Int = 0
    private val flushMutex = Mutex()

    override fun enqueue(
        profileId: String,
        key: String,
        value: String,
        serverUrl: String,
        authority: AuthScopeSnapshot?,
        scope: SettingWriteScope,
    ) {
        enqueueSet(profileId, key, PendingOp.Set(value, serverUrl, authority, scope))
    }

    private fun enqueueSet(profileId: String, key: String, op: PendingOp.Set) = synchronized(lock) {
        val owner = settingsOwnerKey(profileId, op.serverUrl, op.authority)
        val composite = PendingKey(owner, profileId, key, profileLevel = op.scope is SettingWriteScope.Profile)
        scheduleDebounced(composite, op.authority) { existing ->
            val next = op.keepingDeviceClearOf(existing).keepingGroupOf(existing ?: inFlight[composite])
            // Identical pending intent may coalesce only under the same owner.
            if (existing is PendingOp.Set && !existing.deviceWroteAfter && next.answer == null &&
                existing.value == next.value && existing.scope == next.scope &&
                existing.serverUrl == next.serverUrl && existing.authority == next.authority
            ) {
                existing.copy(held = false)
            } else {
                next
            }
        }
        // The viewer just acted on what they saved together, so none of it waits for them any more.
        val group = (pending[composite] as? PendingOp.Set)?.group ?: return@synchronized
        for (ops in listOf(inFlight, pending)) {
            for (entry in ops) {
                val (slot, other) = entry
                if (slot.owner == owner && other is PendingOp.Set && other.held && other.group?.id == group.id) entry.setValue(other.copy(held = false))
            }
        }
        changedLocked(owner)
    }

    override fun enqueueDelete(
        profileId: String,
        key: String,
        serverUrl: String,
        authority: AuthScopeSnapshot?,
        onlyWhereStoredPerProfile: Boolean,
    ) {
        val owner = settingsOwnerKey(profileId, serverUrl, authority)
        scheduleDebounced(PendingKey(owner, profileId, key, profileLevel = false), authority) { existing ->
            val replaced = (existing as? PendingOp.Delete)?.replacedSet ?: existing as? PendingOp.Set
            val keep = onlyWhereStoredPerProfile && replaced != null &&
                replaced.serverUrl == serverUrl && replaced.authority == authority
            PendingOp.Delete(serverUrl, authority, onlyWhereStoredPerProfile, replacedSet = replaced.takeIf { keep })
        }
    }

    /**
     * A profile save that replaces an unsent one from the same owner still
     * owes that one's device clear. The store drops its local marker when it
     * queues the first save, so a second edit inside the debounce (or during
     * a retry) arrives with clearDevice=false; losing the flag would leave
     * the stale device row outranking the value just saved. A device intent
     * in between already removed the flag from the queued op, so carrying it
     * over never undoes one.
     */
    private fun PendingOp.Set.keepingDeviceClearOf(previous: PendingOp?): PendingOp.Set {
        val profile = scope as? SettingWriteScope.Profile ?: return this
        if (profile.clearDevice || previous == null || !previous.clearsDevice) return this
        if (previous.serverUrl != serverUrl || previous.authority != authority) return this
        return copy(scope = profile.copy(clearDevice = true))
    }

    /** A newer value for one of the settings saved together still goes out with the rest, so none is stored without it. */
    private fun PendingOp.Set.keepingGroupOf(previous: PendingOp?): PendingOp.Set {
        if (group != null || previous !is PendingOp.Set || previous.authority != authority) return this
        return copy(group = previous.group)
    }

    /**
     * A revision-gated clear that took the slot of a device write it never
     * saw queued — that write was in flight, or held for retry, when the
     * clear was enqueued — keeps it as [PendingOp.Delete.replacedSet], under
     * the same rule as [enqueueDelete] (same server and owner). Otherwise a
     * clear that resolves to a no-op (below the key's revision) would settle
     * the slot and lose the write.
     */
    private fun PendingOp.keepingReplacedSetOf(failed: PendingOp): PendingOp {
        val delete = this as? PendingOp.Delete ?: return this
        if (!delete.profileGated || delete.replacedSet != null) return this
        val set = (failed as? PendingOp.Delete)?.replacedSet ?: failed as? PendingOp.Set ?: return this
        if (set.scope != SettingWriteScope.Device) return this
        if (set.serverUrl != delete.serverUrl || set.authority != delete.authority) return this
        return delete.copy(replacedSet = set)
    }

    private fun scheduleDebounced(
        composite: PendingKey,
        authority: AuthScopeSnapshot?,
        op: (PendingOp?) -> PendingOp,
    ) {
        synchronized(lock) {
            // First, so the new op takes over what an unsent one still owes.
            restoreLocked(authority)
            val next = op(pending.remove(composite))
            if (composite.profileLevel) {
                // A profile save that clears this device's row supersedes a
                // device write queued before it: that row is going away.
                if (next.clearsDevice) pending.remove(composite.copy(profileLevel = false))
            } else {
                // A device intent made after a profile save keeps the profile
                // value but must not be undone by that save's device clear.
                // A revision-gated clear is not one yet: below its revision it
                // leaves the device row alone, so it supersedes nothing.
                val profileKey = composite.copy(profileLevel = true)
                val gated = next is PendingOp.Delete && next.profileGated
                if (!gated) pending[profileKey]?.let { queued ->
                    val kept = queued.supersededByDeviceIntent(composite.key)
                    if (kept == null) pending.remove(profileKey) else pending[profileKey] = kept
                }
            }
            // Re-inserted at the end, so the drain sends it after the intents
            // it superseded or followed.
            pending[composite] = next
            changedLocked(composite.owner) { it.copy(refused = it.refused - composite.key) }
            // Fresh user activity re-arms the retry budget.
            retryAttempts = 0
            retryJob?.cancel()
            retryJob = null
            flushJob?.cancel()
            flushJob = scope.launch {
                delay(debounceMs)
                // Once admitted, a newer enqueue must not cancel an active send.
                scope.launch { drainAndFlush() }
            }
        }
    }

    override fun pendingKeys(ownerKey: String): Set<String> = synchronized(lock) {
        (inFlight.keys + pending.keys).filter { it.owner == ownerKey }.map { it.key }.toSet()
    }

    // ---- What is unsaved, on disk and on screen ------------------------

    override fun restore(authority: AuthScopeSnapshot) = synchronized(lock) { restoreLocked(authority) }

    /** Queues what [authority]'s profile left in the journal, ahead of anything newer. */
    private fun restoreLocked(authority: AuthScopeSnapshot?) {
        val profileId = authority?.takeIf { it.isJournaled }?.profileId ?: return
        val owner = settingsOwnerKey(profileId, authority.serverUrl, authority)
        if (!restoredOwners.add(owner)) return
        val saved = journal?.read(owner).orEmpty()
        if (saved.isEmpty()) return
        val newer = LinkedHashMap(pending)
        pending.clear()
        for (write in saved) {
            val slot = PendingKey(owner, profileId, write.key, write.profileLevel)
            if (slot !in newer && slot !in inFlight) pending[slot] = write.toOp(authority)
        }
        pending.putAll(newer)
        changedLocked(owner)
    }

    private val AuthScopeSnapshot.isJournaled: Boolean
        get() = journal != null && !accountId.isNullOrBlank() && !profileId.isNullOrBlank() && credentialGenerationId == null

    /** Writes [owner]'s journal and publishes what it has unsaved, after its ops changed. */
    private fun changedLocked(owner: String, update: (UnsavedSettings) -> UnsavedSettings = { it }) {
        val ops = LinkedHashMap(inFlight.filterKeys { it.owner == owner })
        ops += pending.filterKeys { it.owner == owner }
        // An owner that isn't restored has ops in the journal that aren't here.
        if (owner in restoredOwners) journal?.write(owner, ops.map { (slot, op) -> op.toJournal(slot) })
        val held = ops.filterValues { it.held }.keys.mapTo(mutableSetOf()) { it.key }
        _unsaved.update { all ->
            val next = update(all[owner] ?: UnsavedSettings()).copy(held = held)
            if (next == UnsavedSettings()) all - owner else all + (owner to next)
        }
    }

    override fun releaseHeld(ownerKey: String, keys: Set<String>, authority: AuthScopeSnapshot?) = synchronized(lock) {
        parkHeldLocked(authority)
        restoreLocked(authority)
        for (entry in pending) {
            val (slot, op) = entry
            if (slot.owner == ownerKey && slot.key in keys && op is PendingOp.Set && op.held) entry.setValue(op.copy(released = true))
        }
    }

    override suspend fun discardHeld(
        ownerKey: String,
        keys: Set<String>,
        readServer: suspend () -> Boolean,
        show: suspend (dropped: Set<String>) -> Unit,
    ): Boolean {
        val held = synchronized(lock) {
            (inFlight + pending).filter { (slot, op) -> slot.owner == ownerKey && slot.key in keys && op.held }
        }
        if (held.isEmpty()) return true
        // Outside the mutex: a profile switch and a sign-out wait for it.
        if (!readServer()) return false
        return flushMutex.withLock {
            if (getAuthScope != null && getAuthScope.invoke()?.ownerKey != ownerKey) return@withLock false
            val dropped = synchronized(lock) {
                // Only what was held when the viewer chose this: an edit made during the read replaced its op.
                val same = held.filter { (slot, op) -> pending[slot] == op }.keys
                pending.keys.removeAll(same)
                changedLocked(ownerKey)
                same.mapTo(mutableSetOf()) { it.key }
            }
            show(dropped)
            true
        }
    }

    private val AuthScopeSnapshot.ownerKey: String get() = settingsOwnerKey(profileId.orEmpty(), serverUrl, this)

    /** Leaves held ops of a scope other than [active] to the journal, which gives them back under their owner's next scope. */
    private fun parkHeldLocked(active: AuthScopeSnapshot?) {
        if (getAuthScope == null) return
        val gone = pending.filter { (slot, op) -> op.waitsForViewer && !op.isOwnedBy(active, slot.profileId) }.keys
        pending.keys.removeAll(gone)
        for (owner in gone.mapTo(mutableSetOf()) { it.owner }) {
            restoredOwners -= owner
            changedLocked(owner)
        }
    }

    private fun PendingOp.isOwnedBy(scope: AuthScopeSnapshot?, profileId: String): Boolean {
        val owner = authority ?: return false
        return owner.isSameIdentityAs(scope) && owner.profileId == scope?.profileId &&
            owner.profileToken == scope?.profileToken && owner.serverUrl == serverUrl && owner.profileId == profileId
    }

    override fun dismissRefused(ownerKey: String, keys: Set<String>) = synchronized(lock) {
        changedLocked(ownerKey) { it.copy(refused = it.refused - keys) }
    }

    override suspend fun save(
        key: String,
        value: String,
        clearDevice: Boolean,
        owner: AuthScopeSnapshot,
    ): ProfileSettingsQueue.Save {
        val profileId = owner.profileId ?: return ProfileSettingsQueue.Save.REFUSED
        val answer = CompletableDeferred<ProfileSettingsQueue.Save>()
        enqueueSet(
            profileId, key,
            PendingOp.Set(value, owner.serverUrl, owner, SettingWriteScope.Profile(clearDevice), answer = answer),
        )
        flushNow()
        return if (answer.isCompleted) answer.await() else ProfileSettingsQueue.Save.WAITING
    }

    override suspend fun saveTogether(
        values: Map<String, String>,
        clearDevice: Boolean,
        owner: AuthScopeSnapshot,
    ): ProfileSettingsQueue.Save {
        val profileId = owner.profileId ?: return ProfileSettingsQueue.Save.REFUSED
        val id = UUID.randomUUID().toString()
        val ops = values.entries.withIndex().associate { (position, entry) ->
            entry.key to PendingOp.Set(
                entry.value, owner.serverUrl, owner, SettingWriteScope.Profile(clearDevice),
                answer = CompletableDeferred(), group = SettingWriteGroup(id, position),
            )
        }
        // One step, so no drain takes some of them without the others.
        synchronized(lock) { ops.forEach { (key, op) -> enqueueSet(profileId, key, op) } }
        flushNow()
        val answers = ops.values.mapNotNull { it.answer }.filter { it.isCompleted }.map { it.await() }
        return when {
            ProfileSettingsQueue.Save.REFUSED in answers -> ProfileSettingsQueue.Save.REFUSED
            answers.size == ops.size -> ProfileSettingsQueue.Save.SAVED
            else -> ProfileSettingsQueue.Save.WAITING
        }
    }

    override fun unsavedValues(owner: AuthScopeSnapshot, keys: Collection<String>): Map<String, String> = synchronized(lock) {
        restoreLocked(owner)
        (inFlight + pending).entries
            .filter { (slot, _) -> slot.owner == owner.ownerKey && slot.profileLevel && slot.key in keys }
            .mapNotNull { (slot, op) ->
                val value = when (op) {
                    is PendingOp.Set -> op.value
                    is PendingOp.Delete -> op.savedValue
                }
                value?.let { slot.key to it }
            }
            .toMap()
    }

    override suspend fun stores(owner: AuthScopeSnapshot, key: String): Boolean? =
        contractRevision.storesKey(owner.serverUrl, key)

    override suspend fun flushNow() {
        synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
            retryJob?.cancel()
            retryJob = null
            retryAttempts = 0
        }
        // A caller that stops waiting (a closed screen, a timeout) must not
        // cancel the drain halfway: a write it had taken would never be sent.
        scope.async { drainAndFlush() }.await()
    }

    private suspend fun drainAndFlush() {
        flushMutex.withLock {
            // Ops that failed transiently in this drain. Kept out of
            // `pending` until the loop below finishes, or the loop would
            // retry them immediately and spin.
            //
            // Only the LATEST outcome per key may live here. A later pass of
            // the drain loop that settles a newer op for the same key —
            // whether it landed or the contract refused it — must evict the
            // older failed entry, or the re-queue below would resurrect a
            // superseded value and `scheduleRetry` would replay it over the
            // newer one. The post-loop `composite !in pending` guard cannot
            // catch that case: the very pass that sent the newer op already
            // cleared `pending`.
            val retryable = LinkedHashMap<PendingKey, PendingOp>()
            // When each retryable op failed, and when a device-level op was
            // last handled per (profile, key), counted per op rather than per
            // pass: a device intent handled after a profile save failed is
            // newer than that save, even later in the same snapshot.
            val failedAt = HashMap<PendingKey, Int>()
            val deviceHandledAt = HashMap<PendingKey, Int>()
            var sequence = 0
            fun deviceWroteSinceFailure(composite: PendingKey): Boolean =
                composite.profileLevel &&
                    (deviceHandledAt[composite.copy(profileLevel = false)] ?: 0) > (failedAt[composite] ?: 0)
            while (true) {
                val active = getAuthScope?.invoke()
                val snapshot: Map<PendingKey, PendingOp> = synchronized(lock) {
                    parkHeldLocked(active)
                    restoreLocked(active)
                    val sendable = pending.filterValues { !it.waitsForViewer }
                    pending.keys.removeAll(sendable.keys)
                    inFlight.putAll(sendable)
                    sendable
                }
                if (snapshot.isEmpty()) break
                // A newer op settles the slot, so it also takes over the
                // device clear an older failed save there still owed.
                fun takingOver(composite: PendingKey, queued: PendingOp): PendingOp {
                    val failedEarlier = retryable[composite]
                    return when {
                        failedEarlier == null -> queued
                        queued is PendingOp.Set && !deviceWroteSinceFailure(composite) ->
                            queued.keepingDeviceClearOf(failedEarlier)
                        // A revision-gated clear enqueued while the device
                        // write it replaces was on the wire never saw it in
                        // the queue; it still owes that write where the
                        // clear turns out to be a no-op.
                        queued is PendingOp.Delete -> queued.keepingReplacedSetOf(failedEarlier)
                        else -> queued
                    }
                }
                // What failed earlier goes out again beside a newer change to
                // a setting it was saved together with, and after what the
                // device wrote before that change.
                val sending = LinkedHashMap<PendingKey, PendingOp>()
                for ((composite, queued) in snapshot) {
                    val group = (queued as? PendingOp.Set)?.group
                    for ((slot, failed) in retryable) {
                        if (failed !is PendingOp.Set || group == null || failed.group?.id != group.id || slot in snapshot) continue
                        val deviceWrote = deviceWroteSinceFailure(slot) || slot.copy(profileLevel = false) in sending
                        val again = failed.copy(held = false)
                        val left = if (deviceWrote) again.supersededByDeviceIntent(slot.key) else again
                        if (left != null) sending[slot] = left
                    }
                    sending[composite] = queued
                }
                // A profile switch goes back to the journal.
                if (sending.size > snapshot.size) {
                    synchronized(lock) {
                        inFlight.putAll(sending)
                        sending.keys.mapTo(HashSet()) { it.owner }.forEach { changedLocked(it) }
                    }
                }
                val sentTogether = HashMap<PendingKey, Sent>()
                sending.forEach { (composite, queued) ->
                    sequence += 1
                    if (!composite.profileLevel) deviceHandledAt[composite] = sequence
                    val op = takingOver(composite, queued)
                    val group = (op as? PendingOp.Set)?.group
                    if (group != null && composite !in sentTogether) {
                        val ops = sending.filterKeys { it.owner == composite.owner }
                            .mapNotNull { (slot, other) -> (takingOver(slot, other) as? PendingOp.Set)?.let { slot to it } }
                            .filter { (_, other) -> other.group?.id == group.id }
                            .sortedBy { (_, other) -> other.group?.position }
                            .toMap()
                        // Otherwise the rest of it is already saved or refused.
                        if (ops.size > 1) sentTogether += flushTogether(ops)
                    }
                    val sent = sentTogether[composite] ?: flushOne(composite, op)
                    val retry = (sent as? Sent.Retry)?.op
                    settle(composite, op, sent)
                    if (retry != null) {
                        // Moved to the end, so the retries go out in the
                        // order their ops were made: a newer profile save
                        // keeping an older one's slot would be requeued ahead
                        // of a device write made between them, and below its
                        // revision both write the device row.
                        retryable.remove(composite)
                        retryable[composite] = retry
                        failedAt[composite] = sequence
                    } else {
                        retryable.remove(composite)
                    }
                }
            }
            if (retryable.isEmpty()) {
                synchronized(lock) { retryAttempts = 0 }
                return
            }
            val attempt = synchronized(lock) {
                val exhausted = retryAttempts >= MAX_AUTO_RETRIES
                // Only what was enqueued during the flush is newer: an older
                // failed device write requeued just above a profile save is not.
                val enqueuedDuringFlush = pending.keys.toSet()
                for ((composite, op) in retryable) {
                    val newerDeviceIntent = deviceWroteSinceFailure(composite) ||
                        (composite.profileLevel && composite.copy(profileLevel = false) in enqueuedDuringFlush)
                    val newer = pending[composite]
                    if (newer != null) {
                        // A newer op enqueued during the flush wins over the
                        // failed one — it is newer content with its own id —
                        // but still owes the failed one's device clear.
                        if (!newerDeviceIntent && newer is PendingOp.Set) {
                            pending[composite] = newer.keepingDeviceClearOf(op)
                        } else if (newer is PendingOp.Delete) {
                            pending[composite] = newer.keepingReplacedSetOf(op)
                        }
                        continue
                    }
                    val kept = if (newerDeviceIntent) op.supersededByDeviceIntent(composite.key) else op
                    if (kept != null) pending[composite] = if (exhausted) kept.hold() else kept
                }
                inFlight.clear()
                retryable.keys.map { it.owner }.toSet().forEach { changedLocked(it) }
                if (exhausted) {
                    // Out of automatic retries: the ops stay queued. The next
                    // enqueue or flushNow (app foreground, player exit) tries
                    // a device value again; a profile value waits.
                    null
                } else {
                    ++retryAttempts
                }
            }
            if (attempt != null) scheduleRetry(attempt)
        }
    }

    /** Takes [op]'s result out of [inFlight], the journal and what shows as unsaved. */
    private fun settle(composite: PendingKey, op: PendingOp, sent: Sent) = synchronized(lock) {
        if (sent is Sent.Retry) inFlight[composite] = sent.op else inFlight.remove(composite)
        // Its journal entry stays, and is read again once its profile is active.
        if (sent == Sent.Parked) restoredOwners.remove(composite.owner)
        if (sent == Sent.Refused) (op as? PendingOp.Set)?.answer?.complete(ProfileSettingsQueue.Save.REFUSED)
        // Refusing an older value says nothing about the newer one that waits.
        val refused = sent == Sent.Refused && composite.key !in pendingKeys(composite.owner)
        changedLocked(composite.owner) { if (refused) it.copy(refused = it.refused + composite.key) else it }
    }

    /**
     * What is left of an unsent profile-level op once this device has written
     * its own value for the key after it (the toggle turned on mid-flight, or
     * a later edit made once the revision was known): null when nothing is.
     *
     * - A profile save keeps its profile write but must not delete the newer
     *   device value, so it drops its device clear.
     * - A profile save the server can only take on this device (revision
     *   known to be below its minimum) targets the very row the newer write
     *   owns; sending it later would put the older value back, so it goes.
     *   While the revision is unknown it is marked instead, and [flushSet]
     *   drops it if it resolves to this device's row.
     * - A clear left over from a landed profile save goes too.
     */
    private fun PendingOp.supersededByDeviceIntent(key: String): PendingOp? {
        if (this is PendingOp.Delete) return null
        val set = this as? PendingOp.Set ?: return this
        val profile = set.scope as? SettingWriteScope.Profile ?: return this
        val gated = PlaybackSettingsKeys.profileScopeMinimumRevision(key) != null
        if (gated && contractRevision.storesPerProfile(serverUrl, key) == false) return null
        val marked = if (gated) set.copy(deviceWroteAfter = true) else set
        return if (profile.clearDevice) marked.copy(scope = profile.copy(clearDevice = false)) else marked
    }

    private fun scheduleRetry(attempt: Int) {
        synchronized(lock) {
            retryJob?.cancel()
            retryJob = scope.launch {
                delay(retryDelayMs(attempt))
                // Once admitted, a newer enqueue must not cancel an active send.
                scope.launch { drainAndFlush() }
            }
        }
    }

    /**
     * Sends one op. A retry keeps the same captured authority, and can
     * increment revision again.
     */
    private suspend fun flushOne(slot: PendingKey, op: PendingOp): Sent {
        val key = slot.key
        if (getAuthScope != null && !op.isOwnedBy(getAuthScope.invoke(), slot.profileId)) return park(op)
        val active = runCatching { getServerUrl() }.getOrNull()
        if (active != null && active != op.serverUrl) {
            // The user switched servers while this op was queued. Requests are
            // relative, so sending it now would address the NEW server with a
            // value authored for the old one — and a restored or cloned server
            // can recognize the same profile id, so it would land rather than
            // fail. Dropping it also keeps a stale op from being revived by a
            // later enqueue once the original server is active again.
            SiloLog.w(
                CATEGORY, TAG,
                "dropping $key: queued for ${op.serverUrl}, active server is now $active",
            )
            return Sent.Settled
        }
        if (key !in REMOTE_KEYS) {
            // Local-only keys (granular subtitle.* fields, pre-contract
            // strays) have no server row; the canonical API would refuse
            // them as unknown_setting, so they never leave the device.
            SiloLog.w(CATEGORY, TAG, "dropping $key: not a server-stored key in the generated contract")
            return Sent.Settled
        }
        return try {
            // Null while the manifest is unknown: held and retried. False: the
            // server lacks the key and would refuse it as unknown_setting.
            when (contractRevision.storesKey(op.serverUrl, key)) {
                null -> retryLater(op, "flush", key, "settings manifest unknown")
                false -> {
                    SiloLog.w(CATEGORY, TAG, "dropping $key: the server's settings manifest lacks it")
                    Sent.Settled
                }
                true -> when (op) {
                    is PendingOp.Set -> flushSet(slot, op)
                    is PendingOp.Delete -> flushDeleteOrReplacedSet(slot, op)
                }
            }
        } catch (t: Throwable) {
            // Includes cancellation of a superseded flush: the op goes back
            // into the queue and the next trigger replays it, so a torn-down
            // flush never loses a write.
            retryLater(op, "flush", key, "threw: $t")
        }
    }

    /**
     * Sends the [ops] of one [SettingWriteGroup] in one write, so none is
     * stored without the others. A server that can't do that gets them in
     * order, and the rest only once those before are stored. Their keys must
     * not depend on the server's manifest revision.
     */
    private suspend fun flushTogether(ops: Map<PendingKey, PendingOp.Set>): Map<PendingKey, Sent> {
        val (first, op) = ops.entries.first()
        val current = (getAuthScope == null || op.isOwnedBy(getAuthScope.invoke(), first.profileId)) &&
            runCatching { getServerUrl() }.getOrNull().let { it == null || it == op.serverUrl }
        // When it isn't, flushOne decides what becomes of each.
        if (current) {
            val name = ops.keys.joinToString { it.key }
            try {
                val batches = contractRevision.batchesWrites(op.serverUrl)
                    ?: return ops.mapValues { (_, each) -> retryLater(each, "put", name, "settings contract unknown") }
                if (batches) putTogether(ops, name)?.let { return it }
            } catch (t: Throwable) {
                return ops.mapValues { (_, each) -> retryLater(each, "put", name, "threw: $t") }
            }
        }
        val sent = LinkedHashMap<PendingKey, Sent>()
        for ((slot, each) in ops) {
            sent[slot] = when (val before = sent.values.lastOrNull()) {
                null, Sent.Settled, Sent.Parked -> flushOne(slot, each)
                is Sent.Retry -> Sent.Retry(each)
                Sent.Refused -> before
            }
        }
        return sent
    }

    /** Null when this server's storage can't take one write for all of them. */
    private suspend fun putTogether(ops: Map<PendingKey, PendingOp.Set>, name: String): Map<PendingKey, Sent>? {
        val changes = ops.flatMap { (slot, op) ->
            val value = encodeSettingWireValue(slot.key, op.value).takeUnless { it is JsonNull }
            listOfNotNull(
                SettingValueChange(slot.key, SettingScope.PROFILE, value),
                SettingValueChange(slot.key, SettingScope.PROFILE_DEVICE, null).takeIf { op.clearsDevice },
            )
        }
        val (first, op) = ops.entries.first()
        return when (val result = settingsApi.putValues(changes, first.profileId, op.authority)) {
            is ApiResult.Success -> {
                // As in flushSet, what follows a save must not send it again.
                synchronized(lock) {
                    inFlight.keys.removeAll(ops.keys)
                    changedLocked(first.owner)
                }
                for ((slot, each) in ops) {
                    runCatching { onProfileValueSaved(slot.key, each.authority) }
                        .onFailure { SiloLog.w(CATEGORY, TAG, "after saving ${slot.key}: $it") }
                    each.answer?.complete(ProfileSettingsQueue.Save.SAVED)
                }
                ops.mapValues { Sent.Settled }
            }
            is ApiResult.Error ->
                if (result.code == NOT_IMPLEMENTED) null else ops.mapValues { (slot, each) -> answered(slot, each, "put", result) }
            is ApiResult.NetworkError ->
                ops.mapValues { (_, each) -> retryLater(each, "put", name, "network error: ${result.exception}") }
        }
    }

    private suspend fun flushSet(slot: PendingKey, op: PendingOp.Set): Sent {
        val key = slot.key
        val encoded = encodeSettingWireValue(key, op.value)
        if (encoded == null) {
            SiloLog.w(CATEGORY, TAG, "dropping $key: ${op.value} does not encode as the contract type")
            return Sent.Settled
        }
        val wire = gateForServerRevision(key, encoded, op.serverUrl)
            ?: return retryLater(op, "put", key, "settings manifest revision unknown")
        val target = resolveScope(op.scope, key, op.serverUrl)
            ?: return retryLater(op, "put", key, "settings manifest revision unknown")
        if (op.deviceWroteAfter && target.identity == SettingScopeIdentity.profileDevice()) {
            SiloLog.w(CATEGORY, TAG, "dropping $key: a newer device write owns the row this save falls back to")
            return Sent.Settled
        }
        // The contract spells "no language" for a whole profile as no row.
        val clearsProfileRow = wire is JsonNull && key in NULLABLE_LANGUAGE_KEYS && target.identity == SettingScopeIdentity.profile()
        val result = if (clearsProfileRow) {
            settingsApi.deleteValue(key = key, scope = target.identity, profileId = slot.profileId, authority = op.authority)
                .let { if (it is ApiResult.Error && it.code == 404) ApiResult.Success(Unit) else it }
        } else {
            settingsApi.putValue(
                key = key,
                scope = target.identity,
                value = wire,
                profileId = slot.profileId,
                authority = op.authority,
            )
        }
        return when (result) {
            // The device row goes only after the profile value has landed, so
            // a failure in between never leaves this device on the old
            // profile value. A failed clear retries only the clear: replaying
            // the landed PUT could put this value back over a newer one saved
            // from another device meanwhile. That holds when the clear throws
            // too (a cancelled flush), so it is caught here rather than in
            // flushOne, which would requeue the whole save. And it holds when
            // the app closes during the clear or what follows a save throws, so
            // the save leaves the queue first.
            is ApiResult.Success -> {
                val clear = if (target.clearDevice) PendingOp.Delete(op.serverUrl, op.authority, savedValue = op.value) else null
                synchronized(lock) {
                    if (clear != null) inFlight[slot] = clear else inFlight.remove(slot)
                    changedLocked(slot.owner)
                }
                if (target.identity == SettingScopeIdentity.profile()) {
                    runCatching { onProfileValueSaved(key, op.authority) }
                        .onFailure { SiloLog.w(CATEGORY, TAG, "after saving $key: $it") }
                }
                val sent = if (clear != null) {
                    try {
                        flushDelete(slot, clear)
                    } catch (t: Throwable) {
                        retryLater(clear, "delete", key, "threw: $t")
                    }
                } else {
                    Sent.Settled
                }
                if (sent == Sent.Settled) op.answer?.complete(ProfileSettingsQueue.Save.SAVED)
                sent
            }
            is ApiResult.Error -> answered(slot, op, "put", result)
            is ApiResult.NetworkError -> retryLater(op, "put", key, "network error: ${result.exception}")
        }
    }

    private class ResolvedScope(val identity: SettingScopeIdentity, val clearDevice: Boolean)

    /**
     * The scope [scope] means for [key] on the server at [serverUrl], or null
     * while that depends on a manifest revision not known yet. A profile write
     * the server cannot take at profile scope yet stays on this device, as
     * before.
     */
    private suspend fun resolveScope(scope: SettingWriteScope, key: String, serverUrl: String): ResolvedScope? {
        val device = ResolvedScope(SettingScopeIdentity.profileDevice(), clearDevice = false)
        if (scope !is SettingWriteScope.Profile) return device
        val perProfile = contractRevision.storesPerProfileKey(serverUrl, key) ?: return null
        return if (perProfile) ResolvedScope(SettingScopeIdentity.profile(), scope.clearDevice) else device
    }

    /**
     * [encoded] in the shape the server at [serverUrl] accepts, or null when
     * that depends on a manifest revision not known yet.
     *
     * Decided here, at send time, rather than at enqueue: a value queued
     * before the revision was known has to reach a revision-14 server whole,
     * because a PUT replaces the stored object and a stripped one would reset
     * the textOpacity stored there. While the revision is unknown the write is
     * held — kept queued and retried like a transient failure — because both
     * alternatives lose data: sent whole, a server below 14 rejects it as a
     * contract error, the op is dropped and the next refresh reverts every
     * field in it; sent stripped, it can reset a revision-14 server's value.
     */
    private suspend fun gateForServerRevision(key: String, encoded: JsonElement, serverUrl: String): JsonElement? {
        if (key != SettingKeys.PLAYBACK_SUBTITLE_APPEARANCE) return encoded
        if (encoded !is JsonObject || SubtitleAppearance.TEXT_OPACITY_FIELD !in encoded) return encoded
        val revision = contractRevision.revisionFor(serverUrl) ?: return null
        return SubtitleAppearance.wireObjectForRevision(encoded, revision)
    }

    /**
     * Sends a queued clear, or below its revision the device write it
     * replaced: there the device row is the only value, so that write still
     * has to land or the next refresh puts the old server value back.
     */
    private suspend fun flushDeleteOrReplacedSet(slot: PendingKey, op: PendingOp.Delete): Sent {
        val key = slot.key
        val replaced = op.replacedSet
        if (replaced != null && op.profileGated) {
            val perProfile = contractRevision.storesPerProfileKey(op.serverUrl, key)
                ?: return retryLater(op, "delete", key, "settings manifest revision unknown")
            // A failed write retries inside this clear, so the next attempt
            // checks the revision again rather than writing the device row
            // after the server has started storing the key per profile.
            if (!perProfile) {
                val sent = flushSet(slot, replaced)
                return if (sent is Sent.Retry) Sent.Retry(op) else sent
            }
        }
        return flushDelete(slot, op)
    }

    private suspend fun flushDelete(slot: PendingKey, op: PendingOp.Delete): Sent {
        val key = slot.key
        if (op.profileGated) {
            val perProfile = contractRevision.storesPerProfileKey(op.serverUrl, key)
                ?: return retryLater(op, "delete", key, "settings manifest revision unknown")
            if (!perProfile) {
                // The server keeps this key per device only: the device row
                // is the value, so there is nothing to clear.
                return Sent.Settled
            }
        }
        return when (
            val result = settingsApi.deleteValue(
                key = key,
                scope = SettingScopeIdentity.profileDevice(),
                profileId = slot.profileId,
                authority = op.authority,
            )
        ) {
            is ApiResult.Success -> Sent.Settled
            is ApiResult.Error ->
                if (result.code == 404) {
                    // Nothing stored at this scope — the reset is already
                    // true, e.g. an earlier attempt landed before its
                    // response did.
                    Sent.Settled
                } else {
                    answered(slot, op, "delete", result)
                }
            is ApiResult.NetworkError -> retryLater(op, "delete", key, "network error: ${result.exception}")
        }
    }

    /** What [error], the answer to [op], means for it. */
    private suspend fun answered(slot: PendingKey, op: PendingOp, verb: String, error: ApiResult.Error): Sent {
        val detail = "${error.code} ${error.error}: ${error.message}"
        if (error.error == IDENTITY_CHANGED) {
            // Not the server's answer: the profile changed while this was on its way.
            val stillOwned = getAuthScope == null || op.isOwnedBy(getAuthScope.invoke(), slot.profileId)
            return if (stillOwned) retryLater(op, verb, slot.key, detail) else park(op)
        }
        // The profile's PIN has to be entered again. That is no answer about the value either.
        if (isTransientHttp(error.code) || error.error == PROFILE_VERIFICATION_REQUIRED) return retryLater(op, verb, slot.key, detail)
        SiloLog.w(CATEGORY, TAG, "$verb ${slot.key} failed ($detail); refused")
        return Sent.Refused
    }

    /** Keeps [op] for the profile that made it, when it has a journal to wait in. */
    private fun park(op: PendingOp): Sent = if (op.authority?.isJournaled == true) Sent.Parked else Sent.Settled

    private fun retryLater(op: PendingOp, verb: String, key: String, detail: String): Sent {
        SiloLog.w(CATEGORY, TAG, "$verb $key failed ($detail); kept queued for retry")
        return Sent.Retry(op)
    }

    private companion object {
        const val TAG = "ServerSettingsFlusher"
        val CATEGORY = DiagnosticsLogCategory.NETWORK

        val REMOTE_KEYS: Set<String> = SettingKeys.REMOTE.toSet()

        /**
         * Network, server and throttling failures retain desired state. The
         * transport handles scoped auth refresh; a remaining 401 is a session
         * that ended, not an answer about the value. Invalid key/value/scope
         * and stale authority are terminal.
         */
        fun isTransientHttp(code: Int): Boolean = isTransientSettingsWrite(code) || code == 401

        /** How the API client reports a request whose account or profile stopped being the active one. */
        const val IDENTITY_CHANGED = "identity_changed"

        const val NOT_IMPLEMENTED = 501
        const val MAX_AUTO_RETRIES = 5
        const val RETRY_BASE_DELAY_MS = 1_000L
        const val RETRY_MAX_DELAY_MS = 60_000L

        fun retryDelayMs(attempt: Int): Long =
            (RETRY_BASE_DELAY_MS shl (attempt - 1).coerceIn(0, 6))
                .coerceAtMost(RETRY_MAX_DELAY_MS)
    }
}

/**
 * The nullable language-tag keys, where the store spells "no preference" as
 * the empty string but the contract spells it as JSON null (the server's
 * language_tag validator rejects `""`).
 *
 * The generated bindings classify boolean/int/double keys only, so these two
 * groups are named here until the generator grows the remaining type sets.
 */
private val NULLABLE_LANGUAGE_KEYS: Set<String> = setOf(
    SettingKeys.CATALOG_METADATA_LANGUAGE,
    SettingKeys.PLAYBACK_AUDIO_LANGUAGE,
    SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE,
    SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE,
)

/**
 * Nullable integer keys, where the contract's null means "no cap" and the
 * local store has to spell that as some in-band value. Zero is chosen because
 * the contract's range (100..200000) cannot hold it, so it can never collide
 * with a real cap — but it is not a value the server would accept, so it is
 * translated to JSON null rather than sent.
 */
private val NULLABLE_INT_KEYS: Set<String> = setOf(
    SettingKeys.PLAYBACK_MAX_BITRATE_KBPS,
    SettingKeys.PLAYBACK_CELLULAR_MAX_BITRATE_KBPS,
)

/** Keys whose store-side string is itself a JSON object document. */
private val SETTING_OBJECT_KEYS: Set<String> = setOf(
    SettingKeys.PLAYBACK_SUBTITLE_APPEARANCE,
    SettingKeys.PLAYBACK_SUBTITLE_BRIGHTNESS,
)

/**
 * Encodes the store's string spelling of a value as the JSON type the
 * contract declares for [key], classified by the generated
 * [SettingKeys.BOOLEAN_KEYS]/[SettingKeys.INT_KEYS]/[SettingKeys.DOUBLE_KEYS]
 * sets. Returns null when the string cannot be that type — a client bug the
 * server would reject with `invalid_value`, so the caller drops it loudly
 * instead of retrying it forever.
 */
internal fun encodeSettingWireValue(key: String, raw: String): JsonElement? = when {
    key in SettingKeys.BOOLEAN_KEYS -> raw.toBooleanStrictOrNull()?.let(::JsonPrimitive)
    key in NULLABLE_INT_KEYS ->
        raw.toLongOrNull()?.let { if (it <= 0L) JsonNull else JsonPrimitive(it) }
    key in SettingKeys.INT_KEYS || key in PlaybackSettingsKeys.NumberChoiceKeys -> raw.toLongOrNull()?.let(::JsonPrimitive)
    key in SettingKeys.DOUBLE_KEYS -> raw.toDoubleOrNull()?.let(::JsonPrimitive)
    key in SETTING_OBJECT_KEYS ->
        runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
    key in NULLABLE_LANGUAGE_KEYS && raw.isEmpty() -> JsonNull
    else -> JsonPrimitive(raw)
}

/**
 * Whether a failed settings write may succeed if sent again: network, server
 * and throttling failures. Invalid key, value or scope and stale authority are
 * terminal.
 */
internal fun isTransientSettingsWrite(code: Int): Boolean =
    code >= 500 || code == 408 || code == 429
