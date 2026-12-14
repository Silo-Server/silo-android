package org.siloserver.silo.android.ui.screens.auth

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.PhoneSyncState
import org.siloserver.silo.common.sync.SyncEntry
import org.siloserver.silo.common.sync.AccountAccess
import org.siloserver.silo.android.ui.screens.settings.SettingsNavigationRow
import org.siloserver.silo.android.ui.screens.settings.SettingsSectionCard
import org.siloserver.silo.model.profile.ActiveProfileStore

internal class SyncWatchOffer(context: Context) {
    private val preferences = context.getSharedPreferences("sync_offer", Context.MODE_PRIVATE)
    var pending by mutableStateOf(preferences.getBoolean("watched", false) && !preferences.getBoolean("shown", false))
        private set

    fun watched() {
        if (pending || preferences.getBoolean("shown", false)) return
        preferences.edit().putBoolean("watched", true).apply()
        pending = true
    }

    fun finish() {
        preferences.edit().putBoolean("shown", true).remove("watched").apply()
        pending = false
    }
}

@Composable
internal fun rememberSyncWatchOffer(): SyncWatchOffer {
    val context = LocalContext.current.applicationContext
    return remember(context) { SyncWatchOffer(context) }
}

@Composable
internal fun SyncAccountActions(offer: SyncWatchOffer, sync: PhoneSync, profiles: ActiveProfileStore, enabled: Boolean) {
    val profile by profiles.activeProfile.collectAsState()
    val state by sync.state.collectAsState()
    var ready by remember(sync) { mutableStateOf(false) }
    LaunchedEffect(sync) {
        try {
            sync.reload()
            ready = true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Keep local account management usable while the vault is unavailable.
        }
    }
    if (!ready || profile?.isChild != false) return
    LaunchedEffect(state.enabled) { if (state.enabled && offer.pending) offer.finish() }
    SettingsSectionCard {
        if (offer.pending && state.canOfferSync(profile?.isChild)) {
            val only = state.savedLogins.singleOrNull()
            SettingsNavigationRow(
                label = stringResource(CommonR.string.sync_turnOn),
                description = listOfNotNull(only?.let { "${it.name} · ${it.server}" },
                    stringResource(CommonR.string.sync_description)).joinToString("\n"),
                enabled = enabled,
                onClick = {
                    offer.finish()
                    sync.showPanel(SyncEntry.Enroll, login = only)
                },
            )
            SettingsNavigationRow(
                label = stringResource(CommonR.string.companion_offerNotNow),
                enabled = enabled, showChevron = false, onClick = offer::finish,
            )
        }
        for (account in state.accounts) {
            val action = when (state.access[account]) {
                AccountAccess.Offline -> CommonR.string.sync_introOffline
                AccountAccess.Approval -> CommonR.string.sync_approval
                AccountAccess.ChangedKey -> CommonR.string.sync_serverKeyChanged
                AccountAccess.SignIn -> CommonR.string.sync_introSignIn
                AccountAccess.Waiting -> CommonR.string.common_signIn
                else -> when {
                    account in state.unverified -> CommonR.string.sync_introSignIn
                    account in state.pendingProfiles -> CommonR.string.sync_profilePending
                    else -> continue
                }
            }
            SettingsNavigationRow(
                label = "${account.name} · ${account.server}", description = stringResource(action),
                enabled = enabled, onClick = { sync.showPanel(SyncEntry.Accounts, account = account) },
            )
        }
        SettingsNavigationRow(
            label = stringResource(CommonR.string.sync_title),
            enabled = enabled, onClick = { sync.showPanel(SyncEntry.Accounts) },
        )
    }
}

internal fun PhoneSyncState.canOfferSync(child: Boolean?) =
    child == false && !enabled && !pending && !deletePending && !recoveryPending &&
        accounts.isEmpty() && savedLogins.isNotEmpty() && canEnroll
