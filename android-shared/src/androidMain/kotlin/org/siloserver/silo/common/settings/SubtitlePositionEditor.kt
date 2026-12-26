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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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

/**
 * Moves the subtitles: shows each step at once and saves the last one a moment
 * after the viewer stops, one save at a time. When a save fails, the text goes
 * back to where it was last saved, unless it has been moved again since.
 */
class SubtitlePositionEditor(
    private val store: PlayerSettingsStore,
    private val scope: CoroutineScope,
    private val saveDelayMs: Long = 400,
) {
    /** Moved to but not known to be stored; null while the stored position is what shows. */
    private val draft = MutableStateFlow<SubtitlePlacement?>(null)

    private val stored: StateFlow<SubtitlePlacement> = store.subtitleAppearanceFlow
        .map { it.placement }
        .stateIn(scope, SharingStarted.Eagerly, SubtitlePlacement.DEFAULT)

    /** Where the subtitles are shown now. */
    val placement: StateFlow<SubtitlePlacement> = combine(draft, stored) { moved, saved -> moved ?: saved }
        .stateIn(scope, SharingStarted.Eagerly, SubtitlePlacement.DEFAULT)

    val supported: StateFlow<Boolean> = store.subtitleFreePositionSupportedFlow
        .stateIn(scope, SharingStarted.Eagerly, false)

    private val _saveFailed = MutableStateFlow(false)

    /** The last move couldn't be saved. The next one, or [dismissSaveFailed], clears it. */
    val saveFailed: StateFlow<Boolean> = _saveFailed.asStateFlow()

    /**
     * The last save handed to the store, and what was there before it. The
     * whole appearance: once anything else in it changes, a refusal is no
     * longer about this move.
     */
    private class Save(val saved: SubtitleAppearance, val previous: SubtitleAppearance)

    private var lastSave: Save? = null
    private var pendingSave: Job? = null
    private val saves = Mutex()

    init {
        // The store accepts a change at once and sends it later, so a server's
        // refusal arrives here. Offline isn't one: that change waits and is sent.
        scope.launch {
            store.unsavedSettingsFlow
                .map { PlaybackSettingsKeys.SubtitleAppearance in it.refused }
                .distinctUntilChanged()
                .collect { refused -> if (refused) lastSave?.let { undo(it) } }
        }
    }

    /** [appearance] with the subtitles where they are being moved to. */
    fun shownOn(appearance: SubtitleAppearance): SubtitleAppearance =
        draft.value?.let(appearance::withPlacement) ?: appearance

    fun move(change: (SubtitlePlacement) -> SubtitlePlacement) {
        if (!supported.value) return
        val current = draft.value ?: stored.value
        val next = change(current)
        _saveFailed.value = false
        if (next == current) return
        draft.value = next
        pendingSave?.cancel()
        pendingSave = scope.launch {
            delay(saveDelayMs)
            withContext(NonCancellable) { saveDraft() }
        }
    }

    fun reset() = move { SubtitlePlacement.DEFAULT }

    /** A preset from an app that only knows those. It replaces any free position, also a move not saved yet. */
    fun usePreset(position: SubtitlePositionPreset) {
        draft.value = SubtitlePlacement.ofPreset(position)
        flush()
    }

    /** Saves a move still waiting. Started at once, so a screen that is closing doesn't lose it. */
    fun flush() {
        pendingSave?.cancel()
        pendingSave = null
        if (draft.value == null) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { saveDraft() } }
    }

    fun dismissSaveFailed() {
        _saveFailed.value = false
    }

    private suspend fun saveDraft() = saves.withLock {
        val moved = draft.value ?: return@withLock
        try {
            store.updateSubtitleAppearance { current ->
                current.withPlacement(moved).also { if (it != current) lastSave = Save(it, current) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (draft.compareAndSet(moved, null)) _saveFailed.value = true
            return@withLock
        }
        // Shown from the store from here, once it has caught up.
        withTimeoutOrNull(STORE_CATCH_UP_MS) { stored.first { it.x == moved.x && it.y == moved.y } }
        draft.compareAndSet(moved, null)
    }

    private suspend fun undo(save: Save) = saves.withLock {
        lastSave = null
        // Moved again since: that move gets its own answer.
        if (draft.value != null) return@withLock
        var undone = false
        runCatching {
            store.updateSubtitleAppearance { current ->
                undone = current == save.saved
                if (undone) save.previous else current
            }
        }
        if (undone) _saveFailed.value = true
    }

    private companion object {
        const val STORE_CATCH_UP_MS = 1_000L
    }
}
