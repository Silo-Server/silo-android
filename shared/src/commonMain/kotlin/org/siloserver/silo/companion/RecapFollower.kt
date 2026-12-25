package org.siloserver.silo.companion

import kotlinx.coroutines.delay
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.RecapState
import org.siloserver.silo.model.companion.WatchCompanionRead
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.CompanionAnswer

/** Why a recap has no text to show, once nothing more is on its way. */
sealed interface RecapFailure {
    /** The library, or the server, writes no recaps. */
    data object Off : RecapFailure

    /** The title, the file or the profile is no longer the viewer's: nothing known of it may stay on screen. */
    data object AccessLost : RecapFailure

    /** It could not be written. The viewer may ask again after [retryAfterSeconds]; null when asking again cannot help. */
    data class Failed(val retryAfterSeconds: Int?) : RecapFailure
}

/** Whether the server may answer the same call later: it is busy, or the connection was lost. */
internal val CompanionAnswer<*>.isTransient: Boolean
    get() = when (val r = result) {
        is ApiResult.Success -> false
        is ApiResult.NetworkError -> true
        is ApiResult.Error -> r.code == 408 || r.code == 429 || r.code in 500..599
    }

/** Whether the server, or a profile switch, took the title away. */
internal val CompanionAnswer<*>.isAccessLost: Boolean
    get() = (result as? ApiResult.Error)?.let { it.code in setOf(401, 403, 404) || it.error == "identity_changed" } == true

internal fun CompanionAnswer<*>.asRecapFailure(): RecapFailure = when {
    isAccessLost -> RecapFailure.AccessLost
    (result as? ApiResult.Error)?.code == 409 -> RecapFailure.Off
    isTransient -> RecapFailure.Failed(retryAfterSeconds ?: 0)
    else -> RecapFailure.Failed(retryAfterSeconds = null)
}

internal fun WatchCompanionRead.section(kind: RecapKind): RecapSection? = when (kind) {
    RecapKind.Previously -> previously
    RecapKind.LastSeason -> lastSeason
    RecapKind.SoFar -> soFar
    RecapKind.Episode -> null
}

/**
 * Brings the recaps of an opened surface to an end: ready, failed or off.
 *
 * It always reads first, asks only for what the read says nobody is writing,
 * sends one request at a time, waits as long as the server says, and reads
 * again before it asks again. Each recap, and each translation, is accepted
 * once: if a later read says nothing is being written after all, its writer is
 * gone and it counts as failed until the viewer asks again. That holds for So
 * far too when its point has moved since: playback on another device moves it
 * all the time, and each point would be another paid request. Cancelling the
 * caller, as closing the surface does, ends everything.
 */
internal class RecapFollower(
    private val read: suspend () -> CompanionAnswer<WatchCompanionRead>,
    private val ask: suspend (RecapKind) -> CompanionAnswer<RecapSection>,
    private val onRead: (WatchCompanionRead) -> Unit,
    private val onFailed: (RecapKind, RecapFailure) -> Unit,
    private val onTranslationFailed: (RecapKind) -> Unit,
    private val onReadFailed: (RecapFailure) -> Unit,
) {
    private enum class Need { Nothing, Poll, Recap, Translation, Failed }

    private fun RecapSection.need(): Need = when (status) {
        RecapState.NotStarted -> Need.Recap
        RecapState.Preparing -> Need.Poll
        RecapState.Failed -> Need.Failed
        RecapState.Empty, RecapState.Off -> Need.Nothing
        RecapState.Ready -> when (translation?.status) {
            RecapState.NotStarted -> Need.Translation
            RecapState.Preparing -> Need.Poll
            else -> Need.Nothing
        }
    }

    suspend fun follow(kinds: List<RecapKind>) {
        val accepted = mutableSetOf<Pair<RecapKind, Need>>()
        val refusals = mutableMapOf<RecapKind, Int>()
        val settled = mutableSetOf<RecapKind>()
        var failedReads = 0
        while (true) {
            val answer = read()
            val data = (answer.result as? ApiResult.Success)?.data
            if (data == null) {
                if (!answer.isTransient || ++failedReads > MAX_RETRIES) {
                    onReadFailed(answer.asRecapFailure())
                    return
                }
                delay(waitMs(answer.retryAfterSeconds, failedReads))
                continue
            }
            failedReads = 0
            onRead(data)

            var waitMs: Long? = null
            fun waitFor(ms: Long) {
                waitMs = maxOf(waitMs ?: 0L, ms)
            }
            for (kind in kinds) {
                if (kind in settled) continue
                val section = data.section(kind) ?: continue
                when (val need = section.need()) {
                    Need.Nothing -> Unit
                    Need.Poll -> waitFor(POLL_MS)
                    Need.Failed -> {
                        settled += kind
                        onFailed(kind, RecapFailure.Failed(section.retryAfterSeconds ?: 0))
                    }
                    Need.Recap, Need.Translation -> {
                        fun fail(failure: RecapFailure) {
                            settled += kind
                            if (need == Need.Recap) onFailed(kind, failure) else onTranslationFailed(kind)
                        }
                        if (kind to need in accepted) {
                            fail(RecapFailure.Failed(retryAfterSeconds = 0))
                            continue
                        }
                        val asked = ask(kind)
                        val sent = (asked.result as? ApiResult.Success)?.data
                        if (sent != null) {
                            accepted += kind to need
                            // A stored answer needs no wait: the next read shows it.
                            val done = sent.need() == Need.Nothing || sent.need() == Need.Failed
                            waitFor(if (done) 0L else waitMs(asked.retryAfterSeconds, attempt = 0))
                        } else if (asked.isAccessLost) {
                            onFailed(kind, RecapFailure.AccessLost)
                            return
                        } else {
                            val tries = (refusals[kind] ?: 0) + 1
                            refusals[kind] = tries
                            if (asked.isTransient && tries <= MAX_RETRIES) {
                                waitFor(waitMs(asked.retryAfterSeconds, tries))
                                // A busy server is busy for the next recap too: wait before asking for it.
                                break
                            } else {
                                fail(asked.asRecapFailure())
                            }
                        }
                    }
                }
            }
            delay(waitMs ?: return)
        }
    }

    internal companion object {
        /** How often a read asks again while the server writes. */
        const val POLL_MS = 3_000L

        /** How many more times a call goes out after a busy or lost answer. */
        const val MAX_RETRIES = 2

        /** The server's own wait, else a poll, else one that doubles with each failure. */
        fun waitMs(retryAfterSeconds: Int?, attempt: Int): Long = when {
            retryAfterSeconds != null -> maxOf(retryAfterSeconds, 1) * 1_000L
            attempt == 0 -> POLL_MS
            else -> 1_000L shl (attempt - 1)
        }
    }
}
