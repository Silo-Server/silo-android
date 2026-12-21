package org.siloserver.silo.common.sync

import java.io.IOException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SyncDepartureTest {
    private val own = random(16).b64()
    private val ownKey = random(16).b64()
    private val peerKey = random(16).b64()
    private val start = stamp(1_000)
    private val member = SyncAccount("a", "1", "Home", "Jamie")
    private val edit = emptyBody.set("server_id", "a").set("account_id", "1").set("device_kid", ownKey)
        .set("address", "https://home.test").set("tls_pin", random().b64()).set("server_name", "Home")
        .set("name", "Jamie").set("at", start).set("person_key", SyncSigningKey.seed().b64())
    private val doc = initialList(own, "Phone", start).applyAccount(edit, own)
    private val login = emptyBody.set("server", "local").set("account", "saved").set("login", "marker").set("join", start)
    private val state = emptyBody.set("id", own).set("record", "record")
        .with("doc" to doc, "accounts" to emptyBody.with("a/1" to login))
    private val binding = random().b64()
    private fun tv(id: String, server: String, join: String = start) = emptyBody.set("id", id).set("kind", "tv").with(
        "tv_device_ids" to listOf(id).asStrings(), "servers" to listOf(server).asStrings(),
        "tv_bindings" to JsonArray(listOf(emptyBody.set("server_id", server).set("account_id", "1")
            .set("binding", binding).set("join_id", join))))
    private fun JsonObject.restart() = toString().encodeToByteArray().json()
    private fun JsonObject.job() = objects("departures").single().set("auth", "Bearer synthetic")

    private inner class Server {
        var offline = false
        var deny = false
        var logout = false
        var requests = 0
        var secondPages = 0
        var brokenPage: JsonObject? = null
        val keys = mutableMapOf(UUID.randomUUID().toString() to ownKey, UUID.randomUUID().toString() to peerKey)
        val sessions = mutableMapOf("manual" to emptyBody.set("id", "manual").set("device_id", "old"),
            "paired" to emptyBody.set("id", "paired").set("device_id", "new").set("binding", binding))
        val route = SyncRoute("https://home.test", "a", true, null, SyncTransport { call ->
            requests++
            val path = call.url.encodedPath.substringAfter("/api/v2/auth/")
            fun rows(items: Collection<JsonObject>, field: String = "items") = SyncResponse(emptyBody.with(field to JsonArray(items.toList())), 200, null)
            when {
                path == "device/preapprovals" -> rows(emptyList())
                path == "sessions" -> {
                    if (offline) throw IOException()
                    val body = when (call.url.queryParameter("cursor")) {
                        null -> sessionPage(listOf(emptyBody.set("id", "unrelated")), "opaque+/=")
                        "opaque+/=" -> {
                            secondPages++
                            brokenPage ?: sessionPage(sessions.values)
                        }
                        else -> error("Invalid session cursor")
                    }
                    SyncResponse(body, 200, null)
                }
                path == "keys" -> rows(keys.map { (id, kid) -> emptyBody.set("kind", "device").set("kid", kid).set("id", id) }, "devices")
                else -> {
                    when {
                        path.startsWith("sessions/") -> check(sessions.remove(path.substringAfterLast("/")) != null)
                        path.startsWith("keys/devices/") -> {
                            if (deny) throw SyncProblem(403, "permission_denied", null)
                            check(keys.remove(path.substringAfterLast("/")) != null)
                        }
                        path == "logout" -> logout = true
                        else -> error(path)
                    }
                    SyncResponse(emptyBody, 204, null)
                }
            }
        })
    }

    @Test
    fun missingJoinStampMatchesTvAndSavedLoginAndNeverAnActualRejoin() {
        val server = doc.server("a")!!
        val row = JsonObject(server.account("1")!! - "added_at")
        val old = doc.replaceRow("servers", server.with("accounts" to JsonArray(listOf(row)))) { it.str("server_id") }
            .replaceRow("devices", tv("new", "a", EARLIEST).with("inbox" to emptyBody.set("id", "reader")))
        val saved = state.with("doc" to old, "accounts" to emptyBody.with("a/1" to login.set("join", EARLIEST)))
        val queued = saved.requestLeave(member, stamp(2_000)).restart()
        assertEquals(EARLIEST, queued.job().str("join_id"))
        assertEquals(listOf(binding), queued.job().stringList("bindings"))
        val removal = queued.book().value("removed").objects("accounts").single()
        assertEquals(EARLIEST, removal.objects("tv_notices").single().str("join_id"))
        assertEquals(listOf(member), queued.with("doc" to doc).book().members())
    }

    @Test
    fun mixedPairingHistoryKeepsAmbiguousManualLoginAndPendingReceipt() = runTest {
        for (includeNew in listOf(false, true)) {
            var base = doc.with("removed" to doc.value("removed").replaceRow("devices", tv("old", "b")))
            if (includeNew) base = base.replaceRow("devices", tv("new", "a"))
            val queued = state.with("doc" to base).requestLeave(member, stamp(2_000)).restart()
            val job = queued.job()
            assertEquals(listOf("old"), job.stringList("legacy_ids"))
            val server = Server()
            val pending = server.route.finishDeparture(job, true, {}) { true }
            assertFalse(pending.departureComplete())
            assertFalse(server.logout)
            assertTrue("manual" in server.sessions)
            assertEquals(!includeNew, "paired" in server.sessions)
            assertEquals(if (includeNew) 2 else 1, server.secondPages)
            assertTrue(queued.pendingSignOuts().single().televisions)
            assertTrue(queued.book().pagePending(emptyList()).isNotEmpty())
        }
    }

    @Test
    fun offlineRemovalAddsNewPeerKeysAndBindingsOnConflictBeforeLogout() = runTest {
        val queued = state.requestLeave(member, stamp(2_000)).restart()
        val old = queued.job().set("created", stamp(System.currentTimeMillis() - 61_000))
        val server = Server()
        assertEquals(old, server.route.finishDeparture(old, queued.published(old), {}) { true })
        assertEquals(0, server.requests)
        val peer = newDevice(random(16).b64(), "Other", start)
            .with("keys" to JsonArray(listOf(emptyBody.set("server_id", "a").set("account_id", "1").set("kid", peerKey))))
        val remote = doc.replaceRow("devices", peer).replaceRow("devices", tv("new", "a"))
        val merged = queued.with("doc" to remote).departures(queued.book()).restart()
        val published = merged.with("doc" to merged.book(), "edits" to noItems)
        val job = published.job()
        assertEquals(setOf(ownKey, peerKey), job.stringList("keys").toSet())
        assertEquals(setOf(binding), job.stringList("bindings").toSet())
        server.offline = true
        val pending = server.route.finishDeparture(job, published.published(job), {}) { true }
        assertFalse(server.logout)
        assertEquals(2, server.keys.size)
        server.offline = false
        val finished = server.route.finishDeparture(pending.restart(), true, {}) { true }
        assertTrue(finished.departureComplete())
        assertTrue(server.logout)
        assertTrue(server.keys.isEmpty())
        assertEquals(setOf("manual"), server.sessions.keys)
    }

    @Test
    fun keyRefusalStillAttemptsIndependentLogoutWithoutPublishingSuccess() = runTest {
        val job = state.requestLeave(member, stamp(2_000)).job()
        val server = Server().apply { deny = true }
        val pending = server.route.finishDeparture(job, true, {}) { true }
        assertTrue(server.logout)
        assertFalse(pending.departureComplete())
        assertFalse("keys_done" in pending)
    }

    @Test
    fun removingTvIncludesUnlistedServerAndRequiresReviewWithoutBinding() = runTest {
        val removed = doc.replaceRow("devices", tv("old", "b")).withoutDevice("old", stamp(2_000))
        val record = removed.value("removed").objects("devices").single()
        assertEquals(listOf("a"), record.pendingTvServers(removed))
        assertTrue(removed.pendingCleanup())
        assertTrue(removed.pagePending(emptyList()).isNotEmpty())
        val server = Server()
        assertFailsWith<IllegalStateException> { endVerifiedSessions(server.route, emptyMap(), emptySet(), setOf("old")) }
        assertTrue("manual" in server.sessions)
        assertFailsWith<IllegalStateException> { endVerifiedSessions(server.route, emptyMap(), emptySet(), unknownTv = true) }
    }

    @Test
    fun exactBindingOnSavedServerWithoutMembershipRemainsRemovableAfterRestart() = runTest {
        val list = initialList(own, "Phone", start)
        val removed = list.replaceRow("devices", tv("new", "a", EARLIEST)).withoutDevice("new", stamp(2_000)).restart()
        val record = removed.value("removed").objects("devices").single()
        val server = Server()
        server.sessions["manual"] = server.sessions.getValue("manual").set("device_id", "new")
        assertTrue(state.with("doc" to removed).pendingSignOuts().single().televisions)
        val marks = record.settleTvSessions(removed, emptyBody) { target ->
            assertEquals("a/1", target.key())
            server.route to emptyMap()
        }
        assertEquals(setOf("manual"), server.sessions.keys)
        assertEquals(setOf("a/binding/$binding"), marks.keys)
        val paid = record.with("settled" to marks)
        assertEquals(marks, paid.settleTvSessions(removed, marks) { error("already paid") })
        val unrelated = list.replaceRow("devices", tv("new", "a")).withoutDevice("new", stamp(2_000))
        val old = unrelated.value("removed").objects("devices").single()
        assertTrue(old.settleTvSessions(unrelated, emptyBody) { error("membership required") }.isEmpty())
    }

    @Test
    fun tvRemovalChecksLaterPagesAndNeverUsesAPreviousJoinToClearTheCurrentOne() = runTest {
        for (join in listOf(start, stamp(500))) {
            val removed = doc.replaceRow("devices", tv("new", "a", join)).withoutDevice("new", stamp(2_000)).restart()
            val record = removed.value("removed").objects("devices").single()
            val server = Server()
            server.sessions["manual"] = server.sessions.getValue("manual").set("device_id", "new")
            val marks = record.settleTvSessions(removed, emptyBody) { server.route to emptyMap() }
            assertTrue("manual" in server.sessions)
            if (join == start) {
                assertEquals(2, server.secondPages)
                assertFalse("paired" in server.sessions)
                assertTrue("a/new" in marks && "a/binding/$binding" in marks)
            } else {
                assertEquals(1, server.secondPages)
                assertTrue("paired" in server.sessions)
                assertTrue(marks.isEmpty())
            }
        }
    }

    @Test
    fun incompleteSessionPagesBlockBothRemovalReceipts() = runTest {
        val base = doc.replaceRow("devices", tv("new", "a"))
        val job = state.with("doc" to base).requestLeave(member, stamp(2_000)).restart().job()
        val removed = base.withoutDevice("new", stamp(2_000))
        val record = removed.value("removed").objects("devices").single()
        val item = emptyBody.set("id", "paired").set("binding", binding)
        val items = emptyBody.with("items" to JsonArray(listOf(item)))
        val more = emptyBody.with("has_more" to JsonPrimitive(true))
        for (broken in listOf(
            items, items.with("page" to more), items.with("page" to more.set("next_cursor", "   ")),
            items.with("page" to more.set("next_cursor", 1)), sessionPage(listOf(item), "opaque+/="),
            items.with("page" to more.set("has_more", "false")), sessionPage(emptyList(), "next"),
            sessionPage(listOf(item), "next").with("page" to more.with("has_more" to JsonPrimitive(false)).set("next_cursor", "next")),
            sessionPage(listOf(emptyBody)), JsonObject(sessionPage(emptyList()) - "items"),
        )) {
            val server = Server().apply { brokenPage = broken }
            val pending = server.route.finishDeparture(job, true, {}) { true }
            assertFalse("tv_done" in pending)
            assertFalse(server.logout)
            val marks = record.settleTvSessions(removed, emptyBody) { server.route to emptyMap() }
            assertTrue(marks.isEmpty())
            assertTrue("paired" in server.sessions)
        }
    }

    @Test
    fun laterServerFloorPreservesOnlyActualDepartureReceiptInEitherOrder() {
        val both = doc.applyAccount(edit.set("account_id", "2").set("person_key", SyncSigningKey.seed().b64()), own)
        val first = both.withoutAccount("a", "1", stamp(2_000))
        val receipt = first.value("removed").objects("accounts").single().set("server_signout_at", stamp(2_100))
        val confirmed = first.with("removed" to first.value("removed").replaceRow("accounts", receipt))
        val last = confirmed.withoutAccount("a", "2", stamp(3_000))
        for (merged in listOf(last, mergeOffline(confirmed, last), mergeOffline(last, confirmed))) {
            val old = merged.value("removed").member("accounts", "a/1")!!
            assertEquals(stamp(3_000), old.str("at"))
            assertEquals(stamp(2_000), old.departureAt())
            assertEquals(stamp(2_100), old.str("server_signout_at"))
            assertFalse(old.owesSignOut())
        }
        val new = last.applyAccount(last.fenceJoin(edit.set("at", stamp(4_000)).set("person_key", SyncSigningKey.seed().b64())), own)
            .withoutAccount("a", "1", stamp(5_000)).value("removed").member("accounts", "a/1")!!
        assertNull(new["departure_at"])
        assertNull(new["server_signout_at"])
        assertTrue(new.owesSignOut())
    }

    private fun player(id: String, uid: String, time: String) = emptyBody.set("id", id)
        .set("account_id", uid).set("added_at", time).with("servers" to listOf("a").asStrings())

    private fun JsonObject.importCopy(remote: JsonObject): JsonObject =
        adopt(emptyBody.set("id", own).with("doc" to remote), book().members().toSet()).restart()

    @Test
    fun offlineImportFindsLateGrantAndWaitsForRedemptionBeforeLogout() = runTest {
        val both = doc.applyAccount(edit.set("account_id", "2").set("person_key", SyncSigningKey.seed().b64()), own)
        val offline = JsonObject(state - "record").with("doc" to both).requestLeave(member, stamp(2_000))
        val local = offline.replaceRow("departures", offline.job().set("apps_done", stamp(2_100)))
        val late = player("late", "1", stamp(3_000))
        val kept = player("kept", "2", stamp(3_000))
        val merged = local.importCopy(both.replaceRow("apps", late).replaceRow("apps", kept))
        assertEquals(listOf("kept"), merged.book().objects("apps").map { it.str("id") })
        assertEquals("2", merged.book().members().single().accountId)
        assertFalse("apps_done" in merged.job())
        assertTrue(merged.pendingSignOuts().single().players)
        val server = Server()
        val device = UUID.randomUUID()
        val live = mutableListOf<JsonObject>()
        suspend fun finish(saved: JsonObject): JsonObject = server.route.finishDeparture(saved.job(), true, {}) {
            val grant = saved.book().value("removed").objects("apps").single().objects("revocations").single()
            assertEquals("late", grant.str("id"))
            assertEquals("a/1", grant.accountKey())
            !settleApp(grant, { live }, { id ->
                assertEquals(device, id)
                live.removeAll { it.str("id") == id.toString() }
            }).appPending()
        }
        val waiting = finish(merged)
        assertFalse(waiting.departureComplete())
        assertFalse(server.logout)
        assertTrue(ownKey in server.keys.values)
        live += emptyBody.set("id", device.toString()).set("kid", "late").set("kind", "app")
            .set("enrolled_by", "grant").set("status", "active")
        val restarted = merged.replaceRow("departures", waiting).restart()
        assertTrue(finish(restarted).departureComplete())
        assertTrue(server.logout)
        assertTrue(live.isEmpty())
        assertFalse(ownKey in server.keys.values)
    }

    @Test
    fun offlineImportScopesGrantsByMembershipAcrossRejoinInEitherOrder() {
        val removed = doc.withoutAccount("a", "1", stamp(2_000))
        val joined = removed.applyAccount(removed.fenceJoin(edit.set("at", stamp(3_000))
            .set("person_key", SyncSigningKey.seed().b64())), own)
        val stale = doc.replaceRow("apps", player("old", "1", stamp(5_000)))
        val current = joined.replaceRow("apps", player("new", "1", stamp(4_000)))
            .replaceRow("apps", JsonObject(player("legacy", "1", start) - "account_id"))
        // An earlier client could save the removal and still keep the offline grant.
        val orphan = mergeOffline(stale, removed).restart()
        assertNull(orphan.server("a")?.account("1"))
        assertEquals("old", orphan.objects("apps").single().str("id"))
        val accountOnly = orphan.with("removed" to orphan.value("removed").with("servers" to noItems))
        val serverOnly = orphan.with("removed" to orphan.value("removed").with("accounts" to noItems))
        val cases = listOf(stale, accountOnly, serverOnly).flatMap { listOf(it to current, current to it) } +
            listOf(removed to stale, stale to removed)
        val imports = cases.map { (left, right) ->
            emptyBody.set("id", own).with("doc" to left).importCopy(right).book()
        }
        val expected = cases.map { (left, right) ->
            if (removed == left || removed == right) emptySet() else setOf("legacy", "new")
        }
        assertEquals(expected, imports.map { result -> result.objects("apps").map { it.str("id") }.toSet() })
        for (result in imports) {
            val grant = result.value("removed").objects("apps").single().objects("revocations").single()
            assertEquals("old", grant.str("id"))
            assertEquals("a/1", grant.accountKey())
            assertTrue(grant.appPending())
        }
    }

    @Test
    fun equalDisplayNamesKeepSeparateSignOutsAndCombineOnlyTheSameMember() {
        val first = state.requestLeave(member, stamp(2_000)).job()
        val second = first.set("id", "second").set("account_id", "2")
        val both = state.with("departures" to JsonArray(listOf(first, second))).pendingSignOuts()
        assertEquals(2, both.size)
        assertEquals(both.first(), both.last())
        val tvOnly = first.set("id", "third").set("keys_done", start).set("logout_done", start)
            .with("bindings" to listOf(binding).asStrings())
        val row = state.with("departures" to JsonArray(listOf(first, tvOnly))).pendingSignOuts().single()
        assertTrue(row.keys && row.logout && row.televisions)
    }

    @Test
    fun resettingKeysWaitsForPublishedAppRevocationsIncludingMissingRecords() {
        val app = emptyBody.set("id", "player").set("account_id", "1").with("servers" to listOf("a").asStrings())
        val published = doc.replaceRow("apps", app).withoutApp(app, stamp(2_000))
        val local = state.with("doc" to published).restart()
        for (source in listOf(local, local.set("unavailable", 1))) {
            assertFailsWith<SyncExitPending> { source.detached(keepKeys = false, stop = true) }
            assertTrue(source.detached().book().value("removed").objects("apps").single()
                .objects("revocations").single().appPending())
        }
        val history = published.value("removed")
        val record = history.objects("apps").single()
        val paid = record.objects("revocations").single().set("settled_at", stamp(3_000))
        val done = history.replaceRow("apps", record.with("revocations" to JsonArray(listOf(paid))))
        val reset = state.with("doc" to published.with("removed" to done)).detached(keepKeys = false)
        assertTrue(reset.book().members().isEmpty())
    }

    @Test
    fun interruptedDetachRetriesOnlyTheDepartedMembershipCleanup() = runTest {
        for (afterCheckpoint in listOf(false, true)) {
            var saved = state.requestLeave(member, stamp(2_000)).job()
            var login: String? = "marker"
            var signOuts = 0
            var cleanups = 0
            suspend fun attempt(interrupt: Boolean) = saved.detachDeparture(
                login = { login }, capture = { error("already captured") },
                detach = {
                    signOuts++
                    login = null
                    if (!afterCheckpoint && interrupt) throw kotlinx.coroutines.CancellationException()
                    true
                },
                forgetProfiles = { join ->
                    assertEquals(start, join)
                    if (interrupt) throw IOException()
                    cleanups++
                },
                save = { saved = it.restart() },
            )
            if (afterCheckpoint) assertFailsWith<IOException> { attempt(true) }
            else assertFailsWith<kotlinx.coroutines.CancellationException> { attempt(true) }
            assertEquals(afterCheckpoint, "login_detached" in saved)
            assertFalse("detached" in saved)
            login = "replacement"
            attempt(false)
            attempt(false)
            assertEquals("replacement", login)
            assertEquals(1, signOuts)
            assertEquals(1, cleanups)
            assertTrue("detached" in saved)
        }
    }

    @Test
    fun firstDepartureSnapshotKeepsOriginalAuthorityWhenLoginIsReplacedBeforeDetach() = runTest {
        val saved = state.requestLeave(member, stamp(2_000)).withDepartureAuthority { job ->
            assertEquals("marker", job.value("saved").str("login"))
            job.set("auth", "Bearer original").set("refresh", "original-refresh").set("address", "https://home.test")
        }.restart()
        assertNull(saved.pendingSignOuts().single().recovery)
        var job = saved.objects("departures").single()
        assertEquals("original-refresh", job.str("refresh"))
        job.detachDeparture({ "replacement" }, { error("replacement capture") }, { error("replacement logout") },
            { join -> assertEquals(start, join) }) { job = it }
        assertTrue("detached" in job)
        assertEquals("Bearer original", job.str("auth"))
        val server = Server()
        val done = server.route.finishDeparture(job, true, {}) { true }
        assertTrue(server.logout && done.departureComplete())
    }

    @Test
    fun missingAuthorityRequiresManualCleanupAndServerEvidenceOnTheReplacementLogin() = runTest {
        val player = emptyBody.set("id", "player").set("account_id", "1").with("servers" to listOf("a").asStrings())
        val base = doc.replaceRow("apps", player).replaceRow("devices", tv("new", "a"))
        val pending = state.with("doc" to base).requestLeave(member, stamp(2_000))
        var job = pending.objects("departures").single().set("detached", stamp())
        job.detachDeparture({ "replacement" }, { error("replacement capture") }, { error("replacement logout") },
            { join -> assertEquals(start, join) }) { job = it }
        val saved = pending.replaceRow("departures", job).restart()
        assertFalse("auth" in job || "detached" in job)
        assertEquals(job.fingerprint(), saved.pendingSignOuts().single().recovery)
        val current = emptyBody.set("id", "new").set("created_at", stamp(3_000)).with("current" to JsonPrimitive(true))
        val prior = emptyBody.set("id", "old").set("created_at", stamp(1_000)).with("current" to JsonPrimitive(false))
        val knownKey = emptyBody.set("kid", ownKey).set("status", "active")
        var other: JsonObject? = null
        var held = false
        var approval = false
        var session = current
        val headers = mapOf("Authorization" to "Bearer replacement")
        val route = SyncRoute("https://home.test", "a", true, null, SyncTransport { request ->
            assertEquals("GET", request.method)
            assertEquals("Bearer replacement", request.header("Authorization"))
            val body = when (request.url.encodedPath.substringAfter("/api/v2/auth/")) {
                "device/preapprovals" -> emptyBody.with("items" to if (approval)
                    JsonArray(listOf(emptyBody.set("binding", binding))) else noItems)
                "sessions" -> {
                    val page = if (request.url.queryParameter("cursor") == null) {
                        sessionPage(listOf(session), if (other == null) null else "more")
                    } else sessionPage(listOf(requireNotNull(other)))
                    page.with("current_session" to session)
                }
                "keys" -> emptyBody.with("devices" to if (held) JsonArray(listOf(knownKey)) else noItems)
                else -> error("unexpected operation")
            }
            SyncResponse(body, 200, null)
        })
        suspend fun verify(now: Long = 500_000L) = route.verifyDeparture(saved.book(), job, headers, now)
        val confirmed = requireNotNull(verify())
        approval = true
        assertNull(verify()) // unused approval
        approval = false
        other = prior
        assertNull(verify()) // old session on the second page
        other = null
        held = true
        assertNull(verify()) // old device key
        held = false
        session = current.set("created_at", start)
        assertNull(verify()) // current login cannot establish a later sign-in
        session = current
        assertNull(verify(359_000)) // player redemption window
        val history = confirmed.value("removed")
        assertEquals(stamp(500_000), history.objects("accounts").single().str("server_signout_at"))
        assertFalse(history.objects("apps").single().objects("revocations").single().appPending())
        assertFalse(confirmed.toString().contains("replacement"))
        assertNull(route.verifyDeparture(saved.book(), job.set("removed_at", stamp(3_000)), headers))
    }

    @Test
    fun lostRecordAllowsLocalExitWithoutDroppingOutstandingServerWork() {
        val player = emptyBody.set("id", "player").set("account_id", "1").with("servers" to listOf("a").asStrings())
        val base = doc.replaceRow("apps", player).replaceRow("devices", tv("old", "a"))
        val pending = state.with("doc" to base).requestLeave(member, stamp(2_000))
            .replaceRow("device_removals", emptyBody.set("id", "old").set("join", "").set("at", stamp(2_000)))
        assertFailsWith<SyncExitPending> { pending.detached() }
        val detached = pending.set("unavailable", 1).restart().detached()
        assertFalse("record" in detached)
        assertTrue(detached.book().members().isEmpty())
        assertEquals(pending.job(), detached.job())
        assertTrue(detached.book().value("removed").objects("apps").single().objects("revocations").single().appPending())
        assertTrue(detached.pendingSignOuts().any { it.keys && it.players })
    }
}
