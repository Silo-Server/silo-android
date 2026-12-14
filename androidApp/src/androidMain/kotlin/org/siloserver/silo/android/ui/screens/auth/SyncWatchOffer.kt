package org.siloserver.silo.android.ui.screens.auth

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
internal fun SyncWatchOfferDialog(offer: SyncWatchOffer, sync: PhoneSync, profiles: ActiveProfileStore) {
    if (!offer.pending) return
    // Sign-in can complete after the last foreground refresh.
    var ready by remember(sync) { mutableStateOf(false) }
    LaunchedEffect(sync) {
        try {
            sync.reload()
            ready = true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Leave the offer pending while the local vault is unavailable.
        }
    }
    if (!ready) return
    val state by sync.state.collectAsState()
    val panel by sync.panelRequest.collectAsState()
    val profile by profiles.activeProfile.collectAsState()
    if (state.enabled || panel != null) {
        LaunchedEffect(offer) { offer.finish() }
        return
    }
    if (profile?.isChild != false || state.pending || !state.canEnroll) return
    AlertDialog(
        onDismissRequest = offer::finish,
        title = { Text(stringResource(CommonR.string.sync_title)) },
        text = { Text(stringResource(CommonR.string.sync_offerAfterWatch)) },
        confirmButton = {
            TextButton(onClick = { offer.finish(); sync.showPanel() }) {
                Text(stringResource(CommonR.string.companion_continue))
            }
        },
        dismissButton = {
            TextButton(onClick = offer::finish) { Text(stringResource(CommonR.string.companion_offerNotNow)) }
        },
    )
}
