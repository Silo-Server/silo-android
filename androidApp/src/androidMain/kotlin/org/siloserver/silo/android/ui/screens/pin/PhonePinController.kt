package org.siloserver.silo.android.ui.screens.pin

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.PinRequestStatus
import org.siloserver.silo.network.api.PinRequestSummary
import org.siloserver.silo.network.api.PinRequestVerdict

/** One TV's request, however this phone came to it: a nearby card, or a scanned code. */
interface PhonePinRequest {
    suspend fun lookup(): ApiResult<PinRequestSummary>
    suspend fun verify(pin: String): ApiResult<PinRequestVerdict>
}

sealed interface PhonePinStep {
    data object Loading : PhonePinStep

    /** The keypad. [error] is about the last try. */
    data class Entry(val error: PhonePinError? = null) : PhonePinStep
    data object Checking : PhonePinStep

    /** The keypad waits out a lockout. */
    data class Limited(val minutes: Int) : PhonePinStep

    /** Too many lookups; nothing is known about the request yet. */
    data object LookupLimited : PhonePinStep
    data object Offline : PhonePinStep
    data object Failed : PhonePinStep
    data object Ended : PhonePinStep
    data object Done : PhonePinStep
}

enum class PhonePinError { Wrong, LimitedLater, RequestFailed }

data class PhonePinUi(
    val step: PhonePinStep,
    val profileName: String = "",
    val deviceName: String = "",
    /** Bumped on each refused try, so the entry clears and the dots shake. */
    val errorCount: Int = 0,
)

/**
 * The one PIN keypad this phone shows for a TV. It outlives screens and never
 * touches the phone's own server, account or profile. Main thread only.
 */
class PhonePinController(
    private val scope: CoroutineScope,
    /** Counts the time the phone sleeps, as the server's lockout does. */
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private val _ui = MutableStateFlow<PhonePinUi?>(null)

    /** Null while no TV is being answered. */
    val ui: StateFlow<PhonePinUi?> = _ui.asStateFlow()

    private var request: PhonePinRequest? = null

    /** Whatever is in flight. Cancelled by every new request and by [close], so a late answer changes nothing. */
    private var job: Job? = null

    /**
     * Shows the keypad for what [find] returns, replacing any earlier request.
     * [find] returns null when the request is handled elsewhere, which closes it.
     */
    fun open(find: suspend () -> PhonePinRequest?) {
        request = null
        _ui.value = PhonePinUi(PhonePinStep.Loading)
        launchStep {
            val found = find()
            if (found == null) {
                close()
            } else {
                request = found
                lookUp(found)
            }
        }
    }

    /** A link that can't be read: the same words as for a code that is over. */
    fun openUnreadable() {
        close()
        _ui.value = PhonePinUi(PhonePinStep.Ended)
    }

    fun submit(pin: String) {
        val current = request ?: return
        if (_ui.value?.step !is PhonePinStep.Entry) return
        show(PhonePinStep.Checking)
        launchStep {
            when (val answer = current.verify(pin)) {
                is ApiResult.Success -> when {
                    answer.data.valid -> show(PhonePinStep.Done)
                    answer.data.status == PinRequestStatus.FAILED -> show(PhonePinStep.Failed)
                    else -> refuse(PhonePinError.Wrong)
                }
                is ApiResult.Error -> when (answer.code) {
                    404 -> show(PhonePinStep.Ended)
                    422 -> refuse(PhonePinError.Wrong)
                    429 -> answer.retryAfterSeconds?.let { waitOut(current, it) } ?: refuse(PhonePinError.LimitedLater)
                    else -> refuse(PhonePinError.RequestFailed)
                }
                // Never sent again by itself: each check counts towards the lockout.
                is ApiResult.NetworkError -> refuse(PhonePinError.RequestFailed)
            }
        }
    }

    fun tryAgain() {
        val current = request ?: return
        show(PhonePinStep.Loading)
        launchStep { lookUp(current) }
    }

    fun close() {
        job?.cancel()
        job = null
        request = null
        _ui.value = null
    }

    private suspend fun waitOut(current: PhonePinRequest, seconds: Long) {
        val until = nowMillis() + seconds * 1_000
        _ui.update { it?.copy(errorCount = it.errorCount + 1) }
        while (true) {
            val left = until - nowMillis()
            if (left <= 0) break
            val minutes = ((left + 59_999) / 60_000).toInt().coerceAtLeast(1)
            show(PhonePinStep.Limited(minutes))
            // delay() stands still while the phone sleeps, so read the clock
            // again soon after it wakes.
            delay(minOf(left, 1_000))
        }
        // The request may have ended during the wait.
        lookUp(current)
    }

    private suspend fun lookUp(current: PhonePinRequest) {
        when (val answer = current.lookup()) {
            is ApiResult.Success -> _ui.update {
                it?.copy(
                    step = when (answer.data.status) {
                        PinRequestStatus.PENDING -> PhonePinStep.Entry()
                        PinRequestStatus.APPROVED -> PhonePinStep.Done
                        PinRequestStatus.FAILED -> PhonePinStep.Failed
                        else -> PhonePinStep.Ended
                    },
                    profileName = answer.data.profileName,
                    deviceName = answer.data.deviceName,
                )
            }
            is ApiResult.Error -> show(
                when (answer.code) {
                    404, 422 -> PhonePinStep.Ended
                    429 -> PhonePinStep.LookupLimited
                    else -> PhonePinStep.Offline
                },
            )
            is ApiResult.NetworkError -> show(PhonePinStep.Offline)
        }
    }

    private fun refuse(error: PhonePinError) =
        _ui.update { it?.copy(step = PhonePinStep.Entry(error), errorCount = it.errorCount + 1) }

    private fun show(step: PhonePinStep) = _ui.update { it?.copy(step = step) }

    private fun launchStep(block: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch { block() }
    }
}
