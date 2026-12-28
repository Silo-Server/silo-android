package org.siloserver.silo.common.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset

/** Where the subtitles go and whose choice that is: one device's view of one profile on one server. */
data class OwnedSubtitlePlacement(
    val owner: String,
    val placement: SubtitlePlacement,
    /** The server holds a move for this device, also one that says nothing. */
    val hasRow: Boolean = placement.isMoved,
)

/** What couldn't be done with the subtitle position. */
enum class SubtitlePositionFailure {
    /** A move or a preset wasn't saved. */
    Save,

    /** A preset was saved, but the subtitles are still moved. */
    Clear,
    Reset,
}

/**
 * Moves the subtitles: shows each step at once and saves the last one a moment
 * after the viewer stops. Also picks their preset, which ends a move. One save
 * at a time, in the order they were made. The app has one editor, shared by
 * the player and the settings, so a save and its answer outlive the screen.
 *
 * A move is, in order: a draft, shown but not stored; stored on this device,
 * which queues it for the server; then accepted, or refused. A draft belongs
 * to the profile and server it was made on. It is dropped rather than saved
 * when another one is active by then. The stored place is the only thing to go
 * back to: for a draft the store didn't take, what is stored; for a move the
 * server refused, what the server has, as soon as it can be read.
 */
class SubtitlePositionEditor(
    private val store: PlayerSettingsStore,
    private val scope: CoroutineScope,
) {
    private data class Draft(val owner: String, val placement: SubtitlePlacement)

    /** Moved to but not known to be stored; null while the stored place is what shows. */
    private val draft = MutableStateFlow<Draft?>(null)

    private val stored: StateFlow<OwnedSubtitlePlacement?> = store.subtitlePlacementFlow
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Where the subtitles are shown now. */
    val placement: StateFlow<SubtitlePlacement> = combine(draft, stored, ::shown)
        .stateIn(scope, SharingStarted.Eagerly, SubtitlePlacement())

    val supported: StateFlow<Boolean> = store.subtitlePlaceSupportedFlow
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Whether there is a move for [reset] to undo. */
    val canReset: StateFlow<Boolean> = combine(placement, stored) { shown, saved -> shown.isMoved || saved?.hasRow == true }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Whose last change failed, and how. */
    private val failed = MutableStateFlow<Pair<String, SubtitlePositionFailure>?>(null)

    /** What went wrong with the last change. The next one, or [dismissFailure], clears it. */
    val failure: StateFlow<SubtitlePositionFailure?> = combine(failed, stored) { failed, saved ->
        failed?.takeIf { it.first == saved?.owner }?.second
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** What a refusal by the server means: it arrives long after the change it is about. */
    private var lastChange = Change.Move

    private enum class Change { Move, Preset, Reset }

    private var pendingSave: Job? = null
    private val saves = Mutex()

    init {
        // The store accepts a change at once and sends it later, so a server's
        // refusal arrives here. Offline isn't one: that change waits and is sent.
        scope.launch {
            store.unsavedSettingsFlow.collect { if (PlaybackSettingsKeys.SubtitlePlace in it.refused) undoRefused() }
        }
    }

    private fun shown(draft: Draft?, stored: OwnedSubtitlePlacement?): SubtitlePlacement = when {
        stored == null -> SubtitlePlacement()
        draft?.owner == stored.owner -> draft.placement
        else -> stored.placement
    }

    fun move(change: (SubtitlePlacement) -> SubtitlePlacement) {
        if (!supported.value) return
        val owner = stored.value?.owner ?: return
        val current = shown(draft.value, stored.value)
        val next = change(current)
        failed.value = null
        if (next == current) return
        lastChange = Change.Move
        draft.value = Draft(owner, next)
        pendingSave?.cancel()
        pendingSave = scope.launch {
            delay(SAVE_DELAY_MS)
            withContext(NonCancellable) { saveDraft() }
        }
    }

    /** Back to the preset. */
    fun reset() {
        if (!supported.value) return
        change(Change.Reset, { it.unmoved() }) { owner, placement -> store.moveSubtitles(owner, placement) }
    }

    /**
     * Uses [preset] and drops the move, also one not saved yet. [keepMove]
     * leaves it, for a preset picked for subtitles that can't be moved.
     */
    fun usePreset(preset: SubtitlePositionPreset, keepMove: Boolean = false) {
        if (keepMove) flush()
        change(Change.Preset, { if (keepMove) it.copy(position = preset) else SubtitlePlacement(preset) }) { owner, _ ->
            store.pickSubtitlePreset(owner, preset, keepMove)
        }
    }

    /** Shows [next] and saves it with [save] right away, after the saves under way. */
    private fun change(
        kind: Change,
        next: (SubtitlePlacement) -> SubtitlePlacement,
        save: suspend (String, SubtitlePlacement) -> Boolean,
    ) {
        val owner = stored.value?.owner ?: return
        pendingSave?.cancel()
        pendingSave = null
        failed.value = null
        lastChange = kind
        val changed = Draft(owner, next(shown(draft.value, stored.value)))
        draft.value = changed
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { saves.withLock { save(changed) { save(owner, changed.placement) } } }
        }
    }

    /** Saves a move still waiting. Started at once, so a screen that is closing doesn't lose it. */
    fun flush() {
        if (pendingSave?.isActive != true) return
        pendingSave?.cancel()
        pendingSave = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { saveDraft() } }
    }

    fun dismissFailure() {
        failed.value = null
    }

    private suspend fun saveDraft() = saves.withLock {
        val moved = draft.value ?: return@withLock
        save(moved) { store.moveSubtitles(moved.owner, moved.placement) }
    }

    private suspend fun save(shown: Draft, write: suspend () -> Boolean) {
        val landed = try {
            write()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (draft.compareAndSet(shown, null)) {
                failed.value = shown.owner to
                    if (lastChange == Change.Reset) SubtitlePositionFailure.Reset else SubtitlePositionFailure.Save
            }
            return
        }
        // Shown from the store from here, once it has caught up.
        if (landed) {
            withTimeoutOrNull(STORE_CATCH_UP_MS) {
                stored.first { it?.owner != shown.owner || it.placement == shown.placement }
            }
        }
        draft.compareAndSet(shown, null)
    }

    /** Shows what the server has again, unless the subtitles were changed since. */
    private suspend fun undoRefused() {
        val (owner, failure) = saves.withLock {
            // Changed again since: that change gets its own answer.
            if (draft.value != null) return
            // Another save may have replaced the refused one while this waited for it.
            val refused = store.unsavedSettingsFlow.first().refused
            if (PlaybackSettingsKeys.SubtitlePlace !in refused) return
            val failure = when (lastChange) {
                Change.Move -> SubtitlePositionFailure.Save
                Change.Reset -> SubtitlePositionFailure.Reset
                Change.Preset ->
                    if (PlaybackSettingsKeys.SubtitleAppearance in refused) SubtitlePositionFailure.Save else SubtitlePositionFailure.Clear
            }
            (stored.value?.owner ?: return) to failure
        }
        failed.value = owner to failure
        // Reads from the server, so no save waits for it.
        scope.launch {
            try {
                store.undoRefusedSubtitlePlace(owner)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The next sync shows what the server has.
            }
        }
    }

    private companion object {
        const val SAVE_DELAY_MS = 400L
        const val STORE_CATCH_UP_MS = 1_000L
    }
}
