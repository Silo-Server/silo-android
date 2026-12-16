package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.PhoneSyncState
import org.siloserver.silo.common.sync.SavedSyncLogin
import org.siloserver.silo.common.sync.reviewNewLogin
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.ProfileRepository

/** Outlive the Login destination and rotation without persisting account details. */
internal class SyncLoginOffer : ViewModel() {
    var candidate by mutableStateOf<SyncLoginCandidate?>(null)
}

internal data class SyncLoginCandidate(
    val localId: String, val serverId: String, val userId: String, val sessionId: String? = null,
) {
    override fun toString() = "SyncLoginCandidate"

    companion object {
        fun from(account: AccountEntry?, previous: Set<String>, sessionId: String? = null): SyncLoginCandidate? {
            val user = account?.serverUserId?.takeIf { it.isNotBlank() } ?: return null
            if (account.needsSignIn || account.localAccountId in previous) return null
            return SyncLoginCandidate(account.localAccountId, account.serverId, user, sessionId)
        }
    }

    fun matches(account: AccountEntry?) = account != null && !account.needsSignIn &&
        account.localAccountId == localId && account.serverId == serverId && account.serverUserId == userId

    fun review(state: PhoneSyncState, child: Boolean?): SavedSyncLogin? {
        if (child != false || state.deletePending || state.recoveryPending || state.unavailable ||
            !state.canEnroll || (!state.enabled && !state.canOfferSync(child))) return null
        // PhoneSync excludes shared tablet logins and accounts already on the list.
        return state.savedLogins.singleOrNull { it.localId == localId }
    }
}

@Composable
internal fun SyncLoginOfferHost(
    candidate: SyncLoginCandidate?,
    registry: ServerRegistry,
    profiles: ProfileRepository,
    sync: PhoneSync,
    watchOffer: SyncWatchOffer,
    home: Boolean,
    onConsumed: () -> Unit,
) {
    val account by registry.activeAccount.collectAsState()
    val server by registry.activeEntry.collectAsState()
    val panel by sync.panelRequest.collectAsState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val profileId = account?.profileId
    val slot = account?.localAccountId
    val entry = server
    if (candidate != null && (!candidate.matches(account) || entry?.id != candidate.serverId || panel != null)) {
        LaunchedEffect(candidate) { onConsumed() }
        return
    }
    if (!home || panel != null || lifecycle != Lifecycle.State.RESUMED || entry == null ||
        profileId.isNullOrBlank() || slot == null || candidate == null && watchOffer.launchShown) return

    LaunchedEffect(candidate, profileId, slot, entry.url, entry.verifiedServerId) {
        try {
            if (candidate == null) {
                sync.reload()
                if (!sync.state.value.canOfferSync(child = false)) return@LaunchedEffect
            }
            val viewer = profiles.getActiveProfile()
            if (viewer != null && viewer.id == profileId && !viewer.isChild) {
                val review = candidate?.let { sync.reviewNewLogin(entry, it.userId, it.localId, it.sessionId) }
                val current = registry.activeAccount.value
                val state = sync.state.value
                if (current?.localAccountId == slot && current.profileId == profileId &&
                    registry.activeEntry.value?.url == entry.url && profiles.getActiveProfileId() == profileId &&
                    sync.panelRequest.value == null) {
                    if (candidate != null && review != null && candidate.matches(current)) {
                        candidate.review(state, false)?.let { sync.showLoginOffer(review, it, state.enabled) }
                    } else if (candidate == null && !watchOffer.launchShown && state.canOfferSync(viewer.isChild)) {
                        sync.offerEnrollment()
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A failed profile or vault read must never interrupt sign-in.
        }
        if (candidate != null) onConsumed()
    }
}
