package org.siloserver.silo.android.onboarding

import android.content.Context
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.onboarding.setupReferrerAddressOrNull

/**
 * The server a setup link handed over through Google Play: the Welcome page's
 * Play link carries `v=1&server=…&code=…` as the install referrer
 * (silo-server setup codes). Read at most once per install, on a first launch
 * with no server saved. Only the server is used; the referrer is never logged.
 *
 * Installs from elsewhere (sideloads, other stores) have no referrer and
 * answer null, as does a private server's link, which carries nothing.
 */
class PlayInstallReferrer(private val context: Context) {

    private val prefs = context.getSharedPreferences("play_install_referrer", Context.MODE_PRIVATE)

    /** The referrer's server, or null; marks the referrer read once Play gave a final answer. */
    suspend fun serverOnce(): String? {
        if (prefs.getBoolean(KEY_READ, false)) return null
        val answer = withTimeoutOrNull(TIMEOUT_MS) { readReferrer() } ?: return null
        // A missing Play Store or an unsupported one is final; a busy or
        // disconnected service is tried again on the next launch.
        if (answer.final) prefs.edit().putBoolean(KEY_READ, true).apply()
        return setupReferrerAddressOrNull(answer.referrer)
    }

    private class Answer(val referrer: String?, val final: Boolean)

    private suspend fun readReferrer(): Answer = suspendCancellableCoroutine { cont ->
        val client = runCatching { InstallReferrerClient.newBuilder(context).build() }.getOrNull()
        if (client == null) {
            cont.resume(Answer(null, final = true))
            return@suspendCancellableCoroutine
        }
        cont.invokeOnCancellation { runCatching { client.endConnection() } }
        runCatching {
            client.startConnection(object : InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(responseCode: Int) {
                    val answer = when (responseCode) {
                        InstallReferrerClient.InstallReferrerResponse.OK ->
                            Answer(runCatching { client.installReferrer.installReferrer }.getOrNull(), final = true)
                        InstallReferrerClient.InstallReferrerResponse.FEATURE_NOT_SUPPORTED,
                        InstallReferrerClient.InstallReferrerResponse.DEVELOPER_ERROR,
                        -> Answer(null, final = true)
                        else -> Answer(null, final = false)
                    }
                    runCatching { client.endConnection() }
                    if (cont.isActive) cont.resume(answer)
                }

                override fun onInstallReferrerServiceDisconnected() {
                    if (cont.isActive) cont.resume(Answer(null, final = false))
                }
            })
        }.onFailure { if (cont.isActive) cont.resume(Answer(null, final = false)) }
    }

    private companion object {
        const val KEY_READ = "read"
        const val TIMEOUT_MS = 5_000L
    }
}
