package org.siloserver.silo.tv.profiles

import org.siloserver.silo.common.settings.AdvisoryAgeStore
import org.siloserver.silo.common.settings.CardPresentationStore
import org.siloserver.silo.common.settings.EpisodeSpoilerStore
import org.siloserver.silo.common.settings.LibraryPlaybackPrefsStore
import org.siloserver.silo.common.settings.OverlayPrefsStore
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.common.settings.TitleArtStore
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.tv.watchnext.WatchNextSeeder

/**
 * Drops the active profile and everything cached for it, so the next profile
 * starts clean. Shared by Switch Profile and every Profile Selection path
 * (launch, return to Silo, server switch) so they all leave the same state.
 */
class TvActiveProfileReset(
    private val profileRepository: ProfileRepository,
    private val libraryPlaybackPrefsStore: LibraryPlaybackPrefsStore,
    private val overlayPrefsStore: OverlayPrefsStore,
    private val cardPresentationStore: CardPresentationStore,
    private val seekIntervalStore: SeekIntervalStore,
    private val titleArtStore: TitleArtStore,
    private val episodeSpoilerStore: EpisodeSpoilerStore,
    private val watchNextSeeder: WatchNextSeeder,
    private val advisoryAgeStore: AdvisoryAgeStore? = null,
) {
    suspend fun clearActiveProfile() {
        // The profile id and its PIN proof go together, so a protected
        // profile asks for its PIN again.
        profileRepository.clearProfile()
        clearProfileCaches()
    }

    /**
     * Only what this device cached for the profile. Sign-out uses this on its
     * own: its scoped logout already cleared the signed-out login's profile,
     * and clearing "the active profile" afterwards could reach whoever became
     * active meanwhile.
     */
    fun clearProfileCaches() {
        // Library/overlay prefs are per-profile — drop the caches
        // so the next profile's prefs don't ghost-render the
        // previous user's rows. Parity with the Settings
        // switch-profile path.
        libraryPlaybackPrefsStore.clear()
        overlayPrefsStore.clear()
        cardPresentationStore.clear()
        seekIntervalStore.clear()
        titleArtStore.clear()
        episodeSpoilerStore.clear()
        advisoryAgeStore?.clear()
        // Clear the previous profile's Watch Next rows before
        // landing on the picker; the new profile will re-seed
        // when it is selected.
        watchNextSeeder.clear()
    }
}
