package org.siloserver.silo.issues

import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.model.playback.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.network.*
import org.siloserver.silo.network.apiv2.*
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class IssueSessionTest {
    private val owner = AuthScopeSnapshot("server", "profile", "https://example.invalid", "proof", identityGeneration = 1)
    private var live = owner
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = live
    }
    private val allowed = """{"state":"available","allowed":true,"categories":["audio","future","other","video"],
        "comments_supported":true,"shared_with_tracker":true,"tracker_categories":["audio"]}"""
    private val report = """{"id":"report","issue_id":"group","category":"video","status":"open","receipt":false,
        "target":{"kind":"movie","title":"Movie"},"created_at":"today","updated_at":"today","version":null,
        "comments_shared_with_tracker":true,"description":"original"}"""
    private val disabled = """{"type":"/capability_disabled","title":"Off","status":409}"""
    private val movie = IssueSubject(IssueTarget("movie", "9007199254740993"), "Movie")

    private fun TestScope.client(handler: MockRequestHandler, expected: () -> AuthScopeSnapshot = { owner }): HttpClient {
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { request ->
                assertEquals(expected(), request.attributes[AuthScopeAttributeKey])
                handler(request)
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        backgroundScope.coroutineContext[kotlinx.coroutines.Job]!!.invokeOnCompletion { client.close() }
        return client
    }

    private fun TestScope.session(handler: MockRequestHandler): IssueSession {
        val client = client(handler)
        val gate = ApiV2Gate.Unrestricted
        return IssueSession(owner, IssuesApi(client, gate, tokens), CatalogV2Api(client, gate, tokens), backgroundScope)
            .also { it.refresh(); runCurrent() }
    }

    @Test fun inactiveServerRemovalRenewsTheOwnerAndColdLinkWaitsForTheMatchingProbe() = runTest {
        val barrier = DefaultIdentityTransitionBarrier()
        val entry = MutableStateFlow(ServerEntry(owner.serverId, owner.serverUrl, profileId = owner.profileId))
        val first = CompletableDeferred<Unit>()
        var reads = 0
        val client = client({
            if (++reads == 1) first.await()
            respond(allowed)
        }, expected = { live })
        val gate = ApiV2Gate.Unrestricted
        val store = IssueStore(tokens, entry, barrier, AccessChangeSignals(), IssuesApi(client, gate, tokens),
            CatalogV2Api(client, gate, tokens), backgroundScope)
        val pending = async { store.awaitAccess() }
        runCurrent()
        advanceTimeBy(31_000)
        assertFalse(pending.isCompleted)
        first.complete(Unit)
        runCurrent()
        assertTrue(pending.await())
        val old = assertNotNull(store.available.value)
        barrier.changing(IdentityTransitionKind.SERVER_REMOVE, { IdentityTransitionTarget("inactive", false) }) {
            live = owner.copy(identityGeneration = owner.identityGeneration + 1)
        }
        runCurrent()
        val fresh = assertNotNull(store.available.value)
        assertNotSame(old, fresh)
        assertTrue(fresh.owns(live))
        old.open(listOf(movie))
        runCurrent()
        assertNull(old.state.value)
        assertEquals(2, reads)
    }

    @Test fun playerUsesTheEffectiveFileAndRejectsUnstartedAndOfflineTargets() {
        val player = object : IssuePlayer {
            override val contentId = "episode-2"
            override val contentType = "episode"
            override val title = "Second"
            override val sessionId = "session"
            override val mediaFileId = 12
            override val playbackPlan = PlaybackExecutionPlan("plan", delivery = PlaybackDelivery.ORIGINAL_HTTP,
                routeFamily = PlaybackRouteFamily.PLATFORM_NATIVE, effectiveMediaFileId = 18)
            override var streamUrl = "/video"
            override var position = 84.25
            override var awaitingFirstFrame = true
            override val isPaused = false
            override val isLoading = false
            override val isNextUpTransitioning = false
        }
        assertNull(player.playingSubject(10))
        player.awaitingFirstFrame = false
        val frozen = assertNotNull(player.playingSubject(10))
        player.position = 89.0
        player.streamUrl = "file:///download"
        assertNull(player.playingSubject(10))
        assertEquals(IssueTarget("episode", "episode-2"), frozen.target)
        assertEquals(IssuePlayback("18", 84250, "session", 10), frozen.playback)
    }

    @Test fun freshDisclosureAndStableBodyAcrossLostResponse() = runTest {
        val answers = CompletableDeferred<Unit>()
        var probes = 0
        val sent = mutableListOf<JsonObject>()
        val session = session { request ->
            if (request.method == HttpMethod.Get) {
                if (++probes == 2) answers.await()
                respond(allowed)
            } else {
                sent += SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                if (sent.size < 3) throw kotlinx.io.IOException("response lost")
                respond(report, HttpStatusCode.Created)
            }
        }
        val playing = movie.copy(playback = IssuePlayback("43", 754322, "owned", -250))
        session.open(listOf(playing))
        runCurrent()
        assertNull(session.state.value?.draft?.status)
        session.submit()
        assertTrue(sent.isEmpty())
        answers.complete(Unit)
        runCurrent()
        val status = assertNotNull(session.state.value?.draft?.status)
        assertEquals(listOf("audio", "other", "video"), status.choices)
        assertTrue(status.shares("audio"))
        assertFalse(status.shares("video"))
        session.edit { copy(category = "audio", text = "  delay ") }
        session.submit()
        session.submit()
        runCurrent()
        session.edit { copy(text = "delay") }
        session.submit()
        runCurrent()
        assertEquals(2, sent.size)
        assertEquals(sent.first(), sent.last())
        val body = sent.first()
        assertEquals("43", body["media_file_id"]?.jsonPrimitive?.content)
        assertEquals(754322L, body["position_ms"]?.jsonPrimitive?.long)
        assertEquals("owned", body["playback_session_id"]?.jsonPrimitive?.content)
        assertEquals(-250, body["client_observations"]?.jsonObject?.get("subtitle_delay_ms")?.jsonPrimitive?.int)
        session.edit { copy(text = "changed") }
        session.submit()
        runCurrent()
        assertNotEquals(body["submission_id"], sent.last()["submission_id"])
        assertEquals("report", session.state.value?.draft?.sent)
    }

    @Test fun lateProbeCannotInterruptAComment() = runTest {
        val delayedStatus = CompletableDeferred<Unit>()
        val comment = CompletableDeferred<Unit>()
        var statuses = 0
        var writes = 0
        var reads = 0
        val session = session { request ->
            when (request.url.encodedPath) {
                "/api/v2/issues/status" -> {
                    if (++statuses > 1) delayedStatus.await()
                    respond(allowed)
                }
                "/api/v2/issues/report/comments" -> {
                    writes++
                    assertTrue(request.attributes[SingleAttemptAttributeKey])
                    assertEquals(Json.parseToJsonElement("""{"body":"hello","tracker_disclosure_shown":true}"""),
                        Json.parseToJsonElement(request.body.toByteArray().decodeToString()))
                    comment.await()
                    throw kotlinx.io.IOException("uncertain")
                }
                "/api/v2/issues/report" -> {
                    reads++
                    respond(if (reads == 1) report else report.replace("\"receipt\":false", "\"receipt\":true"))
                }
                else -> error("unexpected call")
            }
        }
        session.view("report")
        runCurrent()
        session.refresh()
        session.comment(" hello  ")
        session.act(IssueAction.Comment)
        runCurrent()
        delayedStatus.complete(Unit)
        runCurrent()
        assertTrue(session.state.value!!.busy)
        assertEquals(1, reads)
        comment.complete(Unit)
        runCurrent()
        val screen = session.state.value!!
        assertEquals(1, writes)
        assertEquals(2, reads)
        assertTrue(screen.report!!.receipt)
        assertNull(screen.report.target)
        assertTrue(screen.report.description.isEmpty())
        assertFalse(screen.commentsSupported)
        assertTrue(screen.comment.isEmpty())
    }

    @Test fun disabledBeatsAnEarlierStatusAndAStaleDraftNeverSends() = runTest {
        val waiting = CompletableDeferred<Unit>()
        var probes = 0
        val session = session { request ->
            if (request.url.encodedPath.endsWith("/status")) {
                if (++probes == 2) waiting.await()
                respond(allowed)
            } else {
                assertEquals(HttpMethod.Get, request.method)
                respond(disabled, HttpStatusCode.Conflict)
            }
        }
        session.refresh()
        runCurrent()
        session.reports()
        runCurrent()
        waiting.complete(Unit)
        runCurrent()
        assertEquals(false, session.enabled.value)
        assertNull(session.state.value)
        session.refresh()
        runCurrent()
        session.open(listOf(movie))
        runCurrent()
        session.edit { copy(category = "video") }
        live = owner.copy(profileId = "another")
        session.submit()
        runCurrent()
        assertEquals(false, session.enabled.value)
        assertNull(session.state.value)
    }

    @Test fun unicodeVersionsAndOpaqueTargets() {
        val emoji = "🎞".repeat(2000)
        assertTrue(validIssueText(emoji))
        assertFalse(validIssueText(emoji + "x"))
        assertFalse(validIssueText("a\u0000b"))
        val status = IssueStatus("available", true, listOf("other", "video"))
        val draft = IssueDraft(IssueSubject(IssueTarget("season", "90210-S03"), "Season"),
            category = "other", text = " ", status = status)
        assertFalse(draft.valid)
        val season = draft.copy(text = "order").submission(null)
        assertEquals("90210-S03", season.target.contentId)
        assertNull(season.file)
        val files = listOf(FileVersion(42), FileVersion(43, presentationPartIndex = 2, presentationPartTotal = 2))
        val detail = ItemDetail("9007199254740993", "movie", title = "Movie", versions = files)
        assertNull(detail.issueSubject(99).selectedFileId)
        assertNull(detail.copy(versions = files.take(1)).issueSubject(42).selectedFileId)
        assertEquals("43", detail.issueSubject(43).selectedFileId)
        assertFalse(draft.copy(file = "42", text = "note").valid)
    }

    @Test fun repeatedCursorAndOperationSpecificQuotas() {
        fun page(next: String?) = IssuePage(emptyList(), PageInfo(true, next))
        val list = IssueList().append(page("a")).append(page("b"))
        assertNull(list.append(page("a")).cursor)
        assertNull(list.append(page(null)).cursor)
        val limited = ApiResult.Error(429, "rate_limited", "")
        assertEquals(IssueError.Quota, limited.failure(creating = true))
        assertEquals(IssueError.Later, limited.failure(action = IssueAction.Comment))
        assertEquals(IssueError.Later, limited.copy(error = "issue_retry_later").failure(creating = true))
    }
}
