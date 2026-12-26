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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset

/** A subtitle appearance and whose it is: one device's view of one profile on one server. */
data class OwnedSubtitleAppearance(val owner: String, val appearance: SubtitleAppearance)

/**
 * Moves the subtitles: shows each step at once and saves the last one a moment
 * after the viewer stops, one save at a time. The app has one, shared by the
 * player and the settings, so a save and its answer outlive the screen.
 *
 * A move is, in order: a draft, shown but not stored; stored on this device,
 * which queues it for the server; then accepted, or refused. A draft belongs
 * to the profile and server it was made on. It is dropped rather than saved
 * when another one is active by then. The stored position is the only thing to
 * go back to: for a draft the store didn't take, what is stored; for a move the
 * server refused, what the server has, as soon as it can be read.
 */
class SubtitlePositionEditor(
    private val store: PlayerSettingsStore,
    private val scope: CoroutineScope,
) {
    private data class Draft(val owner: String, val placement: SubtitlePlacement)

    /** Moved to but not known to be stored; null while the stored position is what shows. */
    private val draft = MutableStateFlow<Draft?>(null)

    private val stored: StateFlow<OwnedSubtitleAppearance?> = store.ownedSubtitleAppearanceFlow
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Where the subtitles are shown now. */
    val placement: StateFlow<SubtitlePlacement> = combine(draft, stored, ::shown)
        .stateIn(scope, SharingStarted.Eagerly, SubtitlePlacement.DEFAULT)

    val supported: StateFlow<Boolean> = store.subtitleFreePositionSupportedFlow
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Whose last move couldn't be saved. */
    private val failedOwner = MutableStateFlow<String?>(null)

    /** The last move couldn't be saved. The next one, or [dismissSaveFailed], clears it. */
    val saveFailed: StateFlow<Boolean> = combine(failedOwner, stored) { failed, saved -> failed != null && failed == saved?.owner }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * What the last move stored. The whole appearance: once anything else in
     * it changes, a refusal is no longer about this move.
     */
    private var lastMove: OwnedSubtitleAppearance? = null
    private var pendingSave: Job? = null
    private var recovery: Job? = null
    private val saves = Mutex()

    init {
        // The store accepts a change at once and sends it later, so a server's
        // refusal arrives here. Offline isn't one: that change waits and is sent.
        scope.launch {
            store.unsavedSettingsFlow.collect { if (it.refusedAppearance) undoRefusedMove() }
        }
    }

    private fun shown(draft: Draft?, stored: OwnedSubtitleAppearance?): SubtitlePlacement = when {
        stored == null -> SubtitlePlacement.DEFAULT
        draft?.owner == stored.owner -> draft.placement
        else -> stored.appearance.placement
    }

    fun move(change: (SubtitlePlacement) -> SubtitlePlacement) {
        if (!supported.value) return
        val owner = stored.value?.owner ?: return
        val current = shown(draft.value, stored.value)
        val next = change(current)
        failedOwner.value = null
        if (next == current) return
        draft.value = Draft(owner, next)
        pendingSave?.cancel()
        pendingSave = scope.launch {
            delay(SAVE_DELAY_MS)
            withContext(NonCancellable) { saveDraft() }
        }
    }

    /** Back to the usual place. Any server can store that, so an older preset can always be undone. */
    fun reset() = if (supported.value) move { SubtitlePlacement.DEFAULT } else usePreset(SubtitlePositionPreset.Bottom)

    /** A preset from an app that only knows those. It replaces any free position, also a move not saved yet. */
    fun usePreset(position: SubtitlePositionPreset) {
        val owner = stored.value?.owner ?: return
        draft.value = Draft(owner, SubtitlePlacement(position))
        flush()
    }

    /** Saves a move still waiting. Started at once, so a screen that is closing doesn't lose it. */
    fun flush() {
        pendingSave?.cancel()
        pendingSave = null
        if (draft.value == null) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { saveDraft() } }
    }

    /**
     * Turns "Only on This Device" on or off. That decides where a save goes, so
     * a move made before it is saved first. Dropped when another profile or
     * server is active by then.
     */
    fun setDeviceOnly(enabled: Boolean) {
        val owner = stored.value?.owner ?: return
        pendingSave?.cancel()
        pendingSave = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            saveDraft()
            store.setSubtitleDeviceOverrideEnabled(enabled, owner)
        }
    }

    fun dismissSaveFailed() {
        failedOwner.value = null
    }

    private suspend fun saveDraft() = saves.withLock {
        val moved = draft.value ?: return@withLock
        var saved: SubtitleAppearance? = null
        val landed = try {
            store.updateSubtitleAppearanceOf(moved.owner) { current ->
                current.withPlacement(moved.placement).sanitized().also {
                    if (it != current) lastMove = OwnedSubtitleAppearance(moved.owner, it)
                    saved = it
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (draft.compareAndSet(moved, null)) failedOwner.value = moved.owner
            return@withLock
        }
        // Shown from the store from here, once it has caught up.
        if (landed) {
            withTimeoutOrNull(STORE_CATCH_UP_MS) {
                stored.first { it?.owner != moved.owner || it.appearance.placement == saved?.placement }
            }
        }
        draft.compareAndSet(moved, null)
    }

    /** Shows what the server has again, unless the subtitles were moved or restyled since. */
    private suspend fun undoRefusedMove() {
        val owner = saves.withLock {
            // Moved again since: that move gets its own answer.
            val move = lastMove?.takeIf { draft.value == null && stored.value == it } ?: return
            // Another save may have replaced the refused one while this waited for it.
            if (!store.unsavedSettingsFlow.first().refusedAppearance) return
            lastMove = null
            move.owner
        }
        failedOwner.value = owner
        // Reads from the server, so no save or switch waits for it.
        recovery?.cancel()
        recovery = scope.launch {
            try {
                store.undoRefusedSubtitleAppearance(owner)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The next sync shows what the server has.
            }
        }
    }

    private val UnsavedSettings.refusedAppearance: Boolean get() = PlaybackSettingsKeys.SubtitleAppearance in refused

    private companion object {
        const val SAVE_DELAY_MS = 400L
        const val STORE_CATCH_UP_MS = 1_000L
    }
}
