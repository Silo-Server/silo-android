package org.siloserver.silo.companion

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.model.companion.RecapRequest
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.WatchCompanionCapability
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.CompanionAnswer
import org.siloserver.silo.network.apiv2.WatchCompanionApi

/**
 * The Watch Companion's client and what the server offers this profile.
 * An admin can turn it on and off at any time. That it is on is read again once
 * the answer is a minute old, and its reads say sooner when it no longer is.
 * That it is off is never kept: nothing else would say that it is on again. No
 * answer is carried to another account or profile. A server without the feature
 * answers 404, which reads as nothing offered.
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

    /** What the server offers [owner]; null when nothing is. An error means it could not be asked yet. */
    suspend fun capability(owner: AuthScopeSnapshot): CompanionAnswer<WatchCompanionCapability?> = mutex.withLock {
        val cached = known?.takeIf { it.owner.isSameIdentityAs(owner) && it.owner.profileId == owner.profileId }
        if (cached != null && nowMs() - cached.atMs < FRESH_MS) return@withLock answer(cached.capability)
        val result = api.capability(owner)
        when {
            result is ApiResult.Success -> {
                val offered = result.data.offered()
                known = offered?.takeIf { it.recaps }?.let { Known(owner, it, nowMs()) }
                answer(offered)
            }
            // A busy server or a lost connection leaves the last offer standing. That there was none may be over.
            CompanionAnswer(result).isTransient ->
                cached?.capability?.let(::answer) ?: CompanionAnswer(result)
            // A refusal is an answer.
            else -> {
                known = null
                answer(null)
            }
        }
    }

    /** The server said that it is off since it was last asked. */
    fun forgetCapability() {
        known = null
    }

    private fun answer(offered: WatchCompanionCapability?) = CompanionAnswer(ApiResult.Success(offered))

    private val asking = Mutex()

    /** When each server takes requests again. Its limit is the account's, so another profile waits too. */
    private val refusedUntilMs = mutableMapOf<String, Long>()

    /**
     * Asks for a recap of [contentId], if [grants] holds the viewer's
     * permission for [key]. Nothing else in the app does. One request goes out
     * at a time; within the wait the server last asked for, it counts as
     * refused. [prepare] says what to send, or null when it can't be now.
     */
    internal suspend fun ask(
        owner: AuthScopeSnapshot,
        contentId: String,
        grants: RecapGrants,
        key: RecapKey,
        prepare: suspend () -> RecapRequest?,
    ): CompanionAnswer<RecapSection> = asking.withLock {
        val waitMs = (refusedUntilMs[owner.serverId] ?: 0L) - nowMs()
        if (waitMs > 0) return@withLock notSent(retryAfterSeconds = ((waitMs + 999) / 1_000).toInt())
        if (!grants.allows(key)) return@withLock notSent(retryAfterSeconds = 0)
        val request = prepare() ?: return@withLock notSent(retryAfterSeconds = 0)
        // Taken last, so whatever cancels the wait or the preparation leaves it for the next try.
        if (!grants.take(key)) return@withLock notSent(retryAfterSeconds = 0)
        val answer = api.requestRecap(owner, contentId, request)
        (answer.result as? ApiResult.Success)?.let { grants.onAnswer(key, it.data.need(), it.data.language) }
        answer.retryAfterSeconds?.takeIf { answer.isTransient }?.let { refusedUntilMs[owner.serverId] = nowMs() + it * 1_000L }
        answer
    }

    private fun notSent(retryAfterSeconds: Int) =
        CompanionAnswer<RecapSection>(ApiResult.Error(429, NOT_SENT, "Not sent."), retryAfterSeconds)

    private fun WatchCompanionCapability.offered(): WatchCompanionCapability? =
        takeIf { state == AVAILABLE && (justSaid || recaps) }

    internal companion object {
        const val NOT_SENT = "not_sent"
        private const val AVAILABLE = "available"
        private const val FRESH_MS = 60_000L
    }
}
