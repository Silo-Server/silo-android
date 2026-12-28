package org.siloserver.silo.companion

import org.siloserver.silo.model.companion.*
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.CompanionAnswer
import org.siloserver.silo.network.apiv2.CompanionReadQuery
import org.siloserver.silo.network.apiv2.WatchCompanionApi

/** A server whose answers the test sets, and a log of what reached it, in order. */
internal class FakeCompanionApi : WatchCompanionApi {
    val log = mutableListOf<String>()
    val asked = mutableListOf<Pair<String, RecapRequest>>()
    val reads = mutableListOf<CompanionReadQuery>()

    var capability: ApiResult<WatchCompanionCapability> =
        ApiResult.Success(WatchCompanionCapability(state = "available", justSaid = true, recaps = true))
    var onRead: suspend (CompanionReadQuery) -> CompanionAnswer<WatchCompanionRead> = { ok(read()) }
    var onAsk: suspend (RecapRequest) -> CompanionAnswer<RecapSection> = {
        CompanionAnswer(ApiResult.Success(RecapSection(state = "preparing")), retryAfterSeconds = 3)
    }
    var onLines: suspend (Double) -> CompanionAnswer<DialogueLines> = { ok(DialogueLines(state = "ready")) }
    var onEarlier: suspend (Boolean) -> CompanionAnswer<EarlierEpisodes> = { ok(EarlierEpisodes()) }

    var profile = "profile"

    override suspend fun captureOwner() = AuthScopeSnapshot("server", profile, "https://example.invalid", null, identityGeneration = 1)
    override suspend fun capability(owner: AuthScopeSnapshot) = capability.also { log += "capability" }

    override suspend fun read(owner: AuthScopeSnapshot, query: CompanionReadQuery): CompanionAnswer<WatchCompanionRead> {
        log += "read"
        reads += query
        return onRead(query)
    }

    override suspend fun lines(owner: AuthScopeSnapshot, contentId: String, fileId: Int, at: Double, language: String?): CompanionAnswer<DialogueLines> {
        log += "lines"
        return onLines(at)
    }

    override suspend fun earlier(
        owner: AuthScopeSnapshot, contentId: String, fileId: Int, cursor: String?,
        recapped: Boolean, appLanguage: String?, original: Boolean,
    ): CompanionAnswer<EarlierEpisodes> {
        log += "earlier"
        return onEarlier(recapped)
    }

    override suspend fun requestRecap(owner: AuthScopeSnapshot, contentId: String, request: RecapRequest): CompanionAnswer<RecapSection> {
        log += "ask:${request.kind}"
        asked += contentId to request
        return onAsk(request)
    }
}

internal fun <T> ok(value: T) = CompanionAnswer(ApiResult.Success(value))
internal fun refused(code: Int, retryAfter: Int? = null) = CompanionAnswer(ApiResult.Error(code, "refused", ""), retryAfter)

/** What every call answers once an admin has turned the Watch Companion off. */
internal fun turnedOff() = CompanionAnswer(ApiResult.Error(409, "capability_disabled", ""))

internal val NONE = RecapSection(state = "empty", reason = "nothing_earlier")
internal val OFF = RecapSection(state = "off")
internal val MISSING = RecapSection(state = "not_started")
internal val WRITING = RecapSection(state = "preparing")

internal fun episode(number: Int, season: Int = 1) = RecapEpisode("ep$season-$number", season, number, "Title $number")
internal fun ready(vararg texts: String) = RecapSection(
    state = "ready", language = "en",
    bullets = texts.mapIndexed { i, text -> RecapBullet(text, episode(i + 1), RecapLine("line", 10.0)) },
)

internal fun upTo(seconds: Int, text: String, state: String = "ready") = RecapSection(
    state = state, language = "en", upToSeconds = seconds, exact = state == "ready",
    events = listOf(RecapBullet(text, line = RecapLine("line", 10.0))),
)

internal fun read(
    previously: RecapSection = ready("One."),
    lastSeason: RecapSection = NONE,
    soFar: RecapSection? = null,
    target: CompanionTarget? = null,
) = WatchCompanionRead(target = target, previously = previously, lastSeason = lastSeason, soFar = soFar)
