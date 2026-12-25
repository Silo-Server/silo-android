package org.siloserver.silo.companion

import kotlinx.coroutines.delay
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.WatchCompanionRead
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.CompanionAnswer

/** Why a recap has no text to show, once nothing more is on its way. */
sealed interface RecapFailure {
    /** The server writes no recaps: the [library] is off, or nobody can write them now. */
    data class Off(val library: Boolean) : RecapFailure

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
    (result as? ApiResult.Error)?.code == 409 -> RecapFailure.Off(library = result.error == "capability_disabled")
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
 * It always reads first, sends one request at a time, waits as long as the
 * server says, and reads again before it asks again. It asks only for what
 * [grants] allows. Anything else a read says is missing counts as failed until
 * the viewer asks: a writer that is gone, a refusal, or a recap that only
 * turned up now. Cancelling the caller, as closing the surface does, ends
 * everything.
 */
internal class RecapFollower(
    private val grants: RecapGrants,
    private val read: suspend () -> CompanionAnswer<WatchCompanionRead>,
    private val ask: suspend (RecapKind) -> CompanionAnswer<RecapSection>,
    private val onRead: (WatchCompanionRead) -> Unit,
    /** Called again for as long as reads say so. */
    private val onFailed: (RecapKind, RecapFailure.Failed) -> Unit,
    private val onTranslationFailed: (RecapKind) -> Unit,
    /** Nothing more comes for any of them. */
    private val onReadFailed: (RecapFailure) -> Unit,
) {
    suspend fun follow(kinds: List<RecapKind>) {
        var failedReads = 0
        while (true) {
            val answer = read()
            val data = (answer.result as? ApiResult.Success)?.data
            if (data == null) {
                if (!answer.isTransient || ++failedReads > MAX_RETRIES) {
                    kinds.forEach { grants.revoke(RecapKey(it)) }
                    onReadFailed(answer.asRecapFailure())
                    return
                }
                delay(waitMs(answer.retryAfterSeconds, failedReads))
                continue
            }
            failedReads = 0
            onRead(data)

            val needs = kinds.associateWith { data.section(it).need() }
            // For all of them before the first request: this read is the one that says what each may ask for.
            val allowed = needs.filter { (kind, need) -> grants.onRead(RecapKey(kind), need) }.keys
            var waitMs: Long? = null
            fun waitFor(ms: Long) {
                waitMs = maxOf(waitMs ?: 0L, ms)
            }
            for ((kind, need) in needs) {
                when (need) {
                    RecapNeed.Nothing -> continue
                    RecapNeed.Writing, RecapNeed.Translating -> {
                        waitFor(POLL_MS)
                        continue
                    }
                    RecapNeed.Failed -> {
                        fail(kind, need, RecapFailure.Failed(data.section(kind)?.retryAfterSeconds ?: 0))
                        continue
                    }
                    RecapNeed.Recap, RecapNeed.Translation -> Unit
                }
                if (kind !in allowed) {
                    fail(kind, need, RecapFailure.Failed(retryAfterSeconds = 0))
                    continue
                }
                val asked = ask(kind)
                val sent = (asked.result as? ApiResult.Success)?.data
                val failure = asked.asRecapFailure()
                when {
                    sent != null && sent.need() == RecapNeed.Failed ->
                        fail(kind, need, RecapFailure.Failed(sent.retryAfterSeconds ?: 0))
                    // A stored answer needs no wait: the next read shows it.
                    sent != null -> waitFor(if (sent.need() == RecapNeed.Nothing) 0L else waitMs(asked.retryAfterSeconds, attempt = 0))
                    failure is RecapFailure.Failed -> fail(kind, need, failure)
                    // Neither the title nor the library is there for the other recaps either.
                    else -> {
                        kinds.forEach { grants.revoke(RecapKey(it)) }
                        onReadFailed(failure)
                        return
                    }
                }
            }
            delay(waitMs ?: return)
        }
    }

    private fun fail(kind: RecapKind, need: RecapNeed, failure: RecapFailure.Failed) {
        grants.revoke(RecapKey(kind))
        if (need == RecapNeed.Translation) onTranslationFailed(kind) else onFailed(kind, failure)
    }

    internal companion object {
        /** How often a read asks again while the server writes. */
        const val POLL_MS = 3_000L

        /** How many more times a read goes out after a busy or lost answer. */
        const val MAX_RETRIES = 2

        /** The server's own wait, else a poll, else one that doubles with each failure. */
        fun waitMs(retryAfterSeconds: Int?, attempt: Int): Long = when {
            retryAfterSeconds != null -> maxOf(retryAfterSeconds, 1) * 1_000L
            attempt == 0 -> POLL_MS
            else -> 1_000L shl (attempt - 1)
        }
    }
}
