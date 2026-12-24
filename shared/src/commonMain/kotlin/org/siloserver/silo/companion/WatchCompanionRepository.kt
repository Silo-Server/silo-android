package org.siloserver.silo.companion

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.WatchCompanionCapability
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.CompanionAnswer
import org.siloserver.silo.network.apiv2.WatchCompanionApi

/**
 * The Watch Companion's client and what the server offers this profile.
 * The capability is read again once its answer is a minute old, and never
 * carried to another account or profile. A server without the feature answers
 * 404, which reads as nothing offered.
 */
class WatchCompanionRepository(
    val api: WatchCompanionApi,
    /** The interface language, which the server translates recaps into. */
    val appLanguage: () -> String,
    private val nowMs: () -> Long,
) {
    private class Known(val owner: AuthScopeSnapshot, val capability: WatchCompanionCapability, val atMs: Long)

    private val mutex = Mutex()
    private var known: Known? = null

    /** What the server offers [owner]; null when nothing is, or it could not be asked yet. */
    suspend fun capability(owner: AuthScopeSnapshot): WatchCompanionCapability? = mutex.withLock {
        val cached = known?.takeIf { it.owner.isSameIdentityAs(owner) && it.owner.profileId == owner.profileId }
        if (cached != null && nowMs() - cached.atMs < FRESH_MS) return@withLock cached.capability.offered()
        when (val result = api.capability(owner)) {
            is ApiResult.Success -> {
                known = Known(owner, result.data, nowMs())
                result.data.offered()
            }
            // A refusal is an answer; a lost connection leaves the last one standing.
            is ApiResult.Error -> if (result.code in 400..499) {
                known = null
                null
            } else {
                cached?.capability?.offered()
            }
            is ApiResult.NetworkError -> cached?.capability?.offered()
        }
    }

    private val asking = Mutex()

    /** When each server takes requests again. Its limit is the account's, so another profile waits too. */
    private val refusedUntilMs = mutableMapOf<String, Long>()

    /**
     * Runs [send], which asks for a recap: one at a time in the whole app, and
     * not before the wait the server last asked for is over.
     */
    internal suspend fun ask(
        owner: AuthScopeSnapshot,
        send: suspend () -> CompanionAnswer<RecapSection>,
    ): CompanionAnswer<RecapSection> = asking.withLock {
        refusedUntilMs[owner.serverId]?.let { delay(it - nowMs()) }
        send().also { answer ->
            val wait = answer.retryAfterSeconds?.takeIf { answer.isTransient } ?: return@also
            refusedUntilMs[owner.serverId] = nowMs() + wait * 1_000L
        }
    }

    private fun WatchCompanionCapability.offered(): WatchCompanionCapability? =
        takeIf { state == AVAILABLE && (justSaid || recaps) }

    private companion object {
        const val AVAILABLE = "available"
        const val FRESH_MS = 60_000L
    }
}
