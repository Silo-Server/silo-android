package org.siloserver.silo.android.profiles

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import org.siloserver.silo.android.ui.navigation.hasLocalDownloadsForScope
import org.siloserver.silo.android.ui.navigation.hasSingleOpenTile
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.profiles.ProfileAwayTracker
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.common.profiles.profileSelectionPrompt
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager

/**
 * What Silo does when a return calls for Profile Selection. The app's window
 * and the video's both act on it, and either can be the only one open, so it is
 * decided once for both. Until then both stay covered
 * ([ProfileAwayTracker.selectionRequired]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ProfileReturnDecision(
    private val awayTracker: ProfileAwayTracker,
    private val launchPreferences: ProfileLaunchPreferences,
    private val registry: ServerRegistry,
    private val tokenManager: TokenManager,
    private val downloadStorage: DownloadStorage,
    private val reachabilityMonitor: ServerReachabilityMonitor,
    scope: CoroutineScope,
) {
    /**
     * What to do about the return, set only while one calls for a decision.
     * The app acts on it and then calls [ProfileAwayTracker.onSelectionHandled].
     * Decided only while a window watches; with none, the app's next launch
     * decides.
     */
    val decision: StateFlow<ProfileLaunchAction?> = awayTracker.selectionRequired
        .mapLatest { required -> if (required) action() else null }
        .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null)

    /** How many of the app's windows act on [decision]. Main thread only. */
    var appWindows = 0

    /** Returns once Silo really asks. With no app window left, a profile that stays open lifts the cover here. */
    suspend fun awaitQuestion() {
        decision.first { action ->
            val asks = action == ProfileLaunchAction.AskWhoIsWatching || action == ProfileLaunchAction.AskWhichAccount
            if (action != null && !asks && appWindows == 0) awayTracker.onSelectionHandled()
            asks
        }
    }

    /** The open profile has downloads here, and its server can't be used: a launch opens on them then. */
    suspend fun hasDownloadsWithoutServer(): Boolean {
        val server = registry.activeEntry.value
        val profileId = tokenManager.getProfileId()
        return withContext(Dispatchers.IO) {
            hasLocalDownloadsForScope(downloadStorage, server?.id, server?.accountId, profileId) &&
                !reachabilityMonitor.retryNow().canUseServer
        }
    }

    private suspend fun action(): ProfileLaunchAction {
        // Signed out: nothing to replace.
        if (tokenManager.getAccessToken().isNullOrBlank()) return ProfileLaunchAction.KeepProfile
        val offlineWithDownloads = hasDownloadsWithoutServer()
        // Re-check after the wait, as silo-apple's return policy does.
        return profileLaunchAction(
            // With one account saved, one tile with no PIN never asks
            // (multi-account spec §4.2).
            prompt = profileSelectionPrompt(
                selectionRequired = launchPreferences.requiresSelectionAfterBackground(),
                savedAccounts = registry.accounts.value.size,
                onlyProfileNeedsNoChoice = registry.hasSingleOpenTile(),
            ),
            startsOfflineOnDownloads = offlineWithDownloads,
        )
    }
}
