package org.siloserver.silo.android.auto

import kotlinx.coroutines.flow.MutableStateFlow
import org.siloserver.silo.android.ui.navigation.hasSingleOpenTile
import org.siloserver.silo.common.audiobook.AudiobookListener
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.common.profiles.ProfileSelectionPrompt
import org.siloserver.silo.common.profiles.profileSelectionPrompt
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager

/** Whether the car may show this phone's library now, by the rules the phone's own screens follow. */
class CarAccess(
    private val tokens: TokenManager,
    private val launchPreferences: ProfileLaunchPreferences,
    private val servers: ServerRegistry,
) {
    sealed interface State {
        data class Ready(val listener: AudiobookListener) : State
        data object SignedOut : State

        /** Profile Selection wants an answer, which only the phone can give. */
        data object NeedsProfile : State
    }

    /** Set once the phone's own screens have applied the launch rule in this process. */
    @Volatile
    var phoneOpened = false

    /** The phone shows Who's Watching, which keeps the last profile signed in until another is chosen. */
    val phoneIsChoosing = MutableStateFlow(false)

    /**
     * Something has played since the car connected. That is use of the profile until the car
     * is gone: a driver who paused can't answer Who's Watching to play on.
     */
    @Volatile
    var usedInCar = false

    /** Whether Silo wants to know who is watching before it shows or plays anything. */
    fun awaitsProfile(): Boolean {
        if (phoneIsChoosing.value) return true
        if (usedInCar) return false
        val prompt = profileSelectionPrompt(
            selectionRequired = if (phoneOpened) {
                launchPreferences.requiresSelectionAfterBackground()
            } else {
                launchPreferences.requiresSelectionAtLaunch()
            },
            savedAccounts = servers.accounts.value.size,
            onlyProfileNeedsNoChoice = servers.hasSingleOpenTile(),
        )
        return prompt != ProfileSelectionPrompt.None
    }

    /** [isPlaying]: a book playing now is use of the profile, so a pocketed phone doesn't lock it. */
    suspend fun state(isPlaying: Boolean): State {
        val serverId = tokens.getCurrentServerId()
        val accountId = tokens.getCurrentAccountId()
        if (serverId == null || accountId == null || tokens.getAccessToken().isNullOrBlank()) return State.SignedOut
        val profileId = tokens.getProfileId()?.takeIf { it.isNotBlank() } ?: return State.NeedsProfile
        // Changing account moves it while the last account's book still plays, so that isn't use of this one.
        if (phoneIsChoosing.value || !isPlaying && awaitsProfile()) return State.NeedsProfile
        return State.Ready(AudiobookListener(serverId, accountId, profileId))
    }
}
