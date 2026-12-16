package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CancellationException
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.PhoneSyncState
import org.siloserver.silo.common.sync.SavedSyncLogin
import org.siloserver.silo.common.sync.SyncLoginReview
import org.siloserver.silo.common.sync.reviewNewLogin
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.ProfileRepository

/** Outlive the Login destination and rotation without persisting account details. */
internal class SyncLoginOffer : ViewModel() {
    var candidate by mutableStateOf<SyncLoginCandidate?>(null)
}

internal data class SyncLoginCandidate(val localId: String, val serverId: String, val userId: String) {
    companion object {
        fun from(account: AccountEntry?, previous: Set<String>): SyncLoginCandidate? {
            val user = account?.serverUserId?.takeIf { it.isNotBlank() } ?: return null
            if (account.needsSignIn || account.localAccountId in previous) return null
            return SyncLoginCandidate(account.localAccountId, account.serverId, user)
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
    candidate: SyncLoginCandidate,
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
    val profileId = account?.profileId
    val entry = server
    if (!candidate.matches(account) || entry == null || entry.id != candidate.serverId || panel != null) {
        LaunchedEffect(candidate) { onConsumed() }
        return
    }
    if (!home) return
    if (profileId.isNullOrBlank()) {
        LaunchedEffect(candidate) { onConsumed() }
        return
    }

    var review by remember(candidate, profileId, entry.url, entry.verifiedServerId) { mutableStateOf<SyncLoginReview?>(null) }
    LaunchedEffect(candidate, profileId, entry.url, entry.verifiedServerId) {
        try {
            val viewer = profiles.getActiveProfile()
            if (viewer != null && viewer.id == profileId && !viewer.isChild) {
                val offer = sync.reviewNewLogin(entry, candidate.userId, candidate.localId)
                if (offer != null && profiles.getActiveProfileId() == profileId &&
                    candidate.review(sync.state.value, viewer.isChild) != null) {
                    review = offer
                    return@LaunchedEffect
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A failed profile or vault read must never interrupt sign-in.
        }
        onConsumed()
    }
    val offer = review ?: return
    val state by sync.state.collectAsState()
    val login = candidate.review(state, child = false)
    if (login == null) {
        LaunchedEffect(candidate) { onConsumed() }
        return
    }
    SyncLoginChoice(
        name = login.name.ifBlank { candidate.userId },
        origin = offer.address,
        enabled = state.enabled,
        onAccept = {
            onConsumed()
            val current = registry.activeAccount.value
            val latest = sync.state.value
            if (candidate.matches(current) && current?.profileId == profileId &&
                registry.activeEntry.value?.url == entry.url && sync.panelRequest.value == null &&
                latest.enabled == state.enabled && candidate.review(latest, false) == login) {
                sync.showLoginOffer(offer, login, latest.enabled)
            }
        },
        onLater = {
            watchOffer.finish()
            onConsumed()
        },
    )
}

@Composable
internal fun SyncLoginChoice(
    name: String,
    origin: String,
    enabled: Boolean,
    onAccept: () -> Unit,
    onLater: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(CommonR.string.siloSync_addLoginQuestion)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(CommonR.string.siloSync_addLoginDetail))
                Spacer(Modifier.height(16.dp))
                Text(name, style = MaterialTheme.typography.titleMedium)
                Text(origin)
            }
        },
        confirmButton = {
            Button(onClick = onAccept) {
                Text(stringResource(if (enabled) CommonR.string.siloSync_addLoginAction else CommonR.string.sync_turnOn))
            }
        },
        dismissButton = {
            TextButton(onClick = onLater) { Text(stringResource(CommonR.string.siloSync_setupLater)) }
        },
    )
}
