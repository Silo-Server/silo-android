package org.siloserver.silo.tv.ui.screens.profiles

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.pairing.PairingAdvertisement
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.api.PinRequestApi
import org.siloserver.silo.network.api.PinRequestStarted
import org.siloserver.silo.network.api.PinRequestStatus

/** A phone entered the right PIN. [scope] is the identity that asked. */
class TvPhonePinAnswer(val profileToken: String, val scope: AuthScopeSnapshot)

/**
 * Lets a phone answer the open PIN prompt: asks the server for a code to show
 * beside the keypad, tells phones on this network, and waits.
 *
 * It never reports an error. Whatever fails, the prompt is the ordinary one.
 */
class TvPhonePin(
    private val api: PinRequestApi,
    private val captureScope: suspend () -> AuthScopeSnapshot?,
    /** The verified identity of the saved server, which phones match; null announces nothing. */
    private val identityOf: suspend (serverId: String) -> String?,
    /** Returns the token [stopAnnouncing] takes, or null when the TV already announces something else. */
    private val announce: (PairingAdvertisement) -> Long?,
    private val stopAnnouncing: (Long) -> Unit,
    private val deviceName: () -> String,
    /** Outlives the prompt, so leaving it neither waits for nor drops the server's cancel. */
    private val cleanup: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Counts the time the TV sleeps, as the code's expiry does. */
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    /** A session has one request, so an abandoned start must not land after the next one and replace it. */
    private val starting = Mutex()

    /**
     * Waits until a phone opens [profileId], replacing the request whenever it
     * ends. Null when this server takes no PINs from phones. Cancelling it
     * withdraws the code and the announcement.
     *
     * [keypadUse] starts with a value and emits on every key press, which puts
     * off telling the phones nearby. It is true while the server checks a typed
     * PIN, and they aren't told then.
     */
    suspend fun awaitAnswer(
        profileId: String,
        keypadUse: Flow<Boolean>,
        showCode: (verificationUri: String?) -> Unit,
    ): TvPhonePinAnswer? {
        while (true) {
            val scope = captureScope() ?: return null
            val capability = api.capability(scope.serverUrl)
            if (capability is ApiResult.Success) {
                if (!capability.data.isAvailable) return null
                when (val started = start(scope, profileId)) {
                    is ApiResult.Success -> {
                        val request = started.data
                        try {
                            showCode(request.verificationUri)
                            awaitToken(scope, request, keypadUse)?.let { return TvPhonePinAnswer(it, scope) }
                        } finally {
                            showCode(null)
                            cleanup.launch { api.cancel(scope, request.id) }
                        }
                        delay(REPLACE_PAUSE_MS)
                    }
                    else -> delay(started.retryPause() ?: return null)
                }
            } else {
                delay(capability.retryPause() ?: return null)
            }
        }
    }

    private suspend fun start(scope: AuthScopeSnapshot, profileId: String): ApiResult<PinRequestStarted> {
        var abandoned = false
        val pending = cleanup.async {
            starting.withLock {
                if (abandoned) null else api.start(scope, profileId, deviceName(), DEVICE_PLATFORM)
            }
        }
        var answered = false
        try {
            return checkNotNull(pending.await()).also { answered = true }
        } finally {
            if (!answered) {
                abandoned = true
                cleanup.launch { (pending.await() as? ApiResult.Success)?.let { api.cancel(scope, it.data.id) } }
            }
        }
    }

    /** The profile token, or null when the request ended without one. */
    private suspend fun awaitToken(
        scope: AuthScopeSnapshot,
        request: PinRequestStarted,
        keypadUse: Flow<Boolean>,
    ): String? = coroutineScope {
        val announcing = launch { announceWhileIdle(scope, request.id, keypadUse) }
        try {
            poll(scope, request)
        } finally {
            announcing.cancel()
        }
    }

    private suspend fun poll(scope: AuthScopeSnapshot, request: PinRequestStarted): String? {
        val deadline = nowMillis() + request.expiresInSeconds * 1_000
        var wait = request.pollAfterSeconds
        while (true) {
            delay(minOf(wait.coerceIn(1, MAX_POLL_SECONDS) * 1_000, deadline - nowMillis()))
            // Also when the TV slept through the wait, which delay() doesn't notice.
            if (nowMillis() >= deadline) return null
            // An answer that never comes must not keep an expired code on screen.
            when (val answer = withTimeoutOrNull(deadline - nowMillis()) { api.poll(scope, request.id) } ?: return null) {
                is ApiResult.Success -> {
                    wait = answer.data.pollAfterSeconds
                    if (answer.data.status == PinRequestStatus.APPROVED) return answer.data.profileToken?.takeIf { it.isNotBlank() }
                    if (answer.data.status != PinRequestStatus.PENDING) return null
                }
                is ApiResult.Error -> {
                    if (answer.code == 404 || answer.code == 401 || answer.code == 403) return null
                    wait = answer.retryAfterSeconds ?: request.pollAfterSeconds
                }
                // The code may still be good: keep it up until it expires.
                is ApiResult.NetworkError -> wait = request.pollAfterSeconds
            }
        }
    }

    /** Someone using the remote doesn't need a card on every phone in the house. */
    private suspend fun announceWhileIdle(scope: AuthScopeSnapshot, requestId: String, keypadUse: Flow<Boolean>) {
        var identity: String? = null
        keypadUse.collectLatest { checkingTypedPin ->
            if (checkingTypedPin) return@collectLatest
            delay(ANNOUNCE_AFTER_MS)
            val server = identity ?: identityOf(scope.serverId)?.also { identity = it } ?: return@collectLatest
            val token = announce(PairingAdvertisement.pin(server, requestId)) ?: return@collectLatest
            try {
                awaitCancellation()
            } finally {
                stopAnnouncing(token)
            }
        }
    }

    /** How long to wait before asking again, or null when the server's answer is final. */
    private fun ApiResult<*>.retryPause(): Long? = when (this) {
        is ApiResult.Success -> 0
        is ApiResult.NetworkError -> RETRY_PAUSE_MS
        is ApiResult.Error ->
            if (code == 429 || code >= 500) maxOf(RETRY_PAUSE_MS, (retryAfterSeconds ?: 0) * 1_000) else null
    }

    private companion object {
        const val DEVICE_PLATFORM = "android-tv"
        const val ANNOUNCE_AFTER_MS = 3_000L
        const val REPLACE_PAUSE_MS = 5_000L
        const val RETRY_PAUSE_MS = 15_000L
        const val MAX_POLL_SECONDS = 30L
    }
}
