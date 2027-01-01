package org.siloserver.silo.android.auth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.settings.AdvisoryAgeStore
import org.siloserver.silo.common.settings.CardPresentationStore
import org.siloserver.silo.common.settings.EpisodeSpoilerStore
import org.siloserver.silo.common.settings.OverlayPrefsStore
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.common.settings.TitleArtStore
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.repository.ProfileRepository

/**
 * The phone's profile switch, shared by the profile switcher, the picker and Settings.
 *
 * Settings writes wait in the flusher's debounce for a moment, and the flusher
 * drops a write once its profile is no longer active. So the pending writes are
 * pushed first, while the profile they were made on is still the active one.
 * A playing audiobook or Live TV channel ends then too: the server refuses its
 * last position and its stop once the profile is gone.
 * Then the profile is closed, as on iPhone: whoever holds the phone at Who's
 * Watching has to choose a profile, and enter its PIN, to get back in. The
 * shell is left and the per-profile caches are dropped, or the next profile
 * keeps rendering, and writing back, the previous one's values.
 */
class ProfileSwitchTeardown(
    private val profileRepository: ProfileRepository,
    private val playerSettingsStore: PlayerSettingsStore,
    private val overlayPrefsStore: OverlayPrefsStore,
    private val activeProfileStore: ActiveProfileStore,
    private val cardPresentationStore: CardPresentationStore,
    private val seekIntervalStore: SeekIntervalStore,
    private val titleArtStore: TitleArtStore,
    private val episodeSpoilerStore: EpisodeSpoilerStore,
    private val flushTimeoutMs: Long = FLUSH_TIMEOUT_MS,
    private val advisoryAgeStore: AdvisoryAgeStore? = null,
) {
    private val _switching = MutableStateFlow(false)

    /** True while a switch is pushing settings; the shell shows progress and blocks input. */
    val switching: StateFlow<Boolean> = _switching.asStateFlow()

    /**
     * Push pending settings and [endPlayback], close the profile, then call
     * [leaveShell] and drop per-profile state.
     *
     * The first step is bounded: against an unreachable server each request can
     * wait out a connect timeout, and the switch must not hang on that. A write
     * still unsent when the bound passes stays queued under the old profile,
     * as it would have without this flush.
     *
     * The profile that closes is the one open when this was called. A
     * notification can open another account or profile during the wait: that
     * one stays open, on its own screens, and this returns false.
     *
     * A request made while a switch is already running is ignored, so a
     * second tap during the push cannot open a second profile picker.
     * Returns whether this call performed the switch.
     */
    suspend fun switchProfile(endPlayback: suspend () -> Unit = {}, leaveShell: () -> Unit): Boolean {
        if (!_switching.compareAndSet(expect = false, update = true)) return false
        try {
            val opened = profileRepository.captureIdentityScope()
            withTimeoutOrNull(flushTimeoutMs) {
                launch { endPlayback() }
                playerSettingsStore.flushPendingDeviceSettings()
            }
            // The profile id and its PIN proof go together, so a protected
            // profile asks for its PIN again. Before the picker opens, or it
            // loads its list under an identity that is about to change. Off the
            // main thread, because it also deletes the diagnostics log.
            val wasOpen = withContext(Dispatchers.IO) { profileRepository.closeProfile(opened) }
            if (!wasOpen || !profileRepository.isAccountOpenWithoutProfile(opened)) return false
            // Navigate before clearing the caches: clearing them while the shell
            // is still composed repaints it with default cards behind the picker.
            leaveShell()
            clearProfileCaches()
        } finally {
            _switching.value = false
        }
        return true
    }

    /**
     * Changes straight to a profile already chosen, without the picker: ends
     * playback and pushes pending settings as the profile that closes, drops
     * its per-profile state, then runs [open]. The caller covers the shell
     * first, because dropping that state repaints its cards.
     *
     * Returns what [open] did, or false when a switch was already running.
     */
    suspend fun openProfile(endPlayback: suspend () -> Unit, open: suspend () -> Boolean): Boolean {
        if (!_switching.compareAndSet(expect = false, update = true)) return false
        try {
            withTimeoutOrNull(flushTimeoutMs) {
                launch { endPlayback() }
                playerSettingsStore.flushPendingDeviceSettings()
            }
            clearProfileCaches()
            return open()
        } finally {
            _switching.value = false
        }
    }

    private fun clearProfileCaches() {
        overlayPrefsStore.clear()
        activeProfileStore.reset()
        cardPresentationStore.clear()
        seekIntervalStore.clear()
        titleArtStore.clear()
        episodeSpoilerStore.clear()
        advisoryAgeStore?.clear()
    }

    private companion object {
        const val FLUSH_TIMEOUT_MS = 5_000L
    }
}
