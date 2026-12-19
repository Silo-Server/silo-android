package org.siloserver.silo.repository

import org.siloserver.silo.issues.IssueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.network.AccessChangeSignals
import org.siloserver.silo.network.TokenManager

/**
 * Catches an access change made while the app was in the background.
 *
 * The events sockets are the only source of [AccessChangeSignals.reportAccessChanged],
 * and they close when the app stops. The server compares each connection with
 * the policy its own ticket was minted under, so a connection opened after the
 * change never reports it. When the app returns to the foreground, this check
 * fetches the library list and reports an access change when the set of
 * libraries differs from the cached list the screens were built from.
 *
 * It also re-reads the server's Requests capability, so turning Requests off
 * while the app was in the background hides its entry points on return.
 *
 * It sees only changes to which libraries are visible and whether Requests is
 * available. Other policy changes (maturity limits, playback quality) still
 * surface when the affected screen next loads.
 */
class ForegroundAccessCheck(
    private val personalDataRepository: PersonalDataRepository,
    private val accessChanges: AccessChangeSignals,
    private val requestsFeatureStore: RequestsFeatureStore,
    private val tokenManager: TokenManager,
    private val issues: IssueStore? = null,
) {
    suspend fun afterReturnToForeground() {
        coroutineScope {
            launch {
                // A failed library check mustn't cancel the Requests check beside it.
                try {
                    if (personalDataRepository.libraryListChangedSinceCached()) accessChanges.reportAccessChanged()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The next return to the foreground tries again.
                }
            }
            launch {
                // Ask the server only while someone is signed in: the store
                // probes without waiting for the shell's first probe. A failed
                // token read skips this check rather than cancelling the
                // library check beside it or crashing the foreground scope.
                try {
                    if (!tokenManager.getAccessToken().isNullOrBlank()) {
                        issues?.foreground()
                        requestsFeatureStore.refreshAfterReturnToForeground()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The next return to the foreground tries again.
                }
            }
        }
    }
}
