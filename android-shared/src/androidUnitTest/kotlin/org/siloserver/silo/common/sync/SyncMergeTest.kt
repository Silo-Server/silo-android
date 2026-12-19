package org.siloserver.silo.common.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SyncMergeTest {
    private val id = random(16).b64()
    private val pin = random().b64()
    private val initial = initialList(id, "Android", stamp(0))
    private fun edit(uid: String, at: Long) = emptyBody.set("server_id", "s").set("account_id", uid)
        .set("device_kid", random(16).b64()).set("tls_pin", pin).set("type", "account")
        .set("address", "https://example.org").set("server_name", "Test").set("at", stamp(at))

    private fun JsonObject.local() = emptyBody.set("id", id).with("doc" to this)

    @Test
    fun disconnectWithoutAnAddedTimeRevokesOnlyTheOriginalApp() {
        val app = emptyBody.set("id", "player").set("account_id", "a").with("servers" to listOf("s").asStrings())
        val edit = emptyBody.set("type", "disconnect").set("id", "player").set("at", stamp(3)).set("join", "")
        val removed = initial.replaceRow("apps", app).replay(listOf(edit), id)
        assertNull(removed.member("apps", "player"))
        assertEquals("s/a", removed.value("removed").member("apps", "player")?.objects("revocations")?.single()?.accountKey())
        val newer = initial.replaceRow("apps", app.set("added_at", stamp(4)))
        assertEquals(newer, newer.replay(listOf(edit), id))
    }

    @Test
    fun noticeIdentityMustBeUniqueAndMatchTheRemovedAccount() {
        val notice = emptyBody.set("server_id", "s").set("account_id", "a").set("join_id", stamp(1))
            .set("tv_id", "tv").set("inbox_id", "box").set("issued_at", stamp(2))
        val job = notice.set("id", """["tv","box","s","a","${stamp(1)}"]""")
        fun withJobs(vararg jobs: JsonObject): JsonObject {
            val row = emptyBody.set("id", "s/a").set("at", stamp(2)).with("tv_notices" to JsonArray(jobs.toList()))
            return initial.with("removed" to initial.value("removed").replaceRow("accounts", row))
        }
        withJobs(job).validateList()
        assertFails { withJobs(notice).validateList() }
        assertFails { withJobs(job, job).validateList() }
        assertFails { withJobs(job.set("inbox_id", "other")).validateList() }
        val other = notice.set("account_id", "b").set("id", """["tv","box","s","b","${stamp(1)}"]""")
        assertFails { withJobs(other).validateList() }
    }

    @Test
    fun conflictingPinsStillRefuseWhenRemovalFiltersTheLaterMembership() {
        val removal = emptyBody.set("id", "s/b").set("at", stamp(3))
        val a = initial.applyAccount(edit("a", 1), id)
            .with("removed" to initial.value("removed").replaceRow("accounts", removal))
        val b = initial.applyAccount(edit("b", 2).set("tls_pin", random().b64()), id)
        assertFailsWith<SyncPinMismatch> { mergeOffline(a, b) }
        assertFailsWith<SyncPinMismatch> { mergeOffline(b, a) }
    }

    @Test
    fun tvReplayKeepsTheRotatedInboxAndOwesClosingTheOldOne() {
        val tv = emptyBody.set("id", "tv").set("kind", "tv").set("added_at", stamp(1))
        fun inbox() = emptyBody.set("id", random().b64()).set("key", random().b64()).set("reader_token_hash", random().b64())
            .with("fingerprints" to noItems, "used_fingerprints" to noItems).set("last_note", 0).set("last_entry", 0)
        val old = inbox()
        val fresh = inbox()
        val rotated = initial.replaceRow("devices", tv.stamped("inbox", fresh, stamp(2)))
        for (row in listOf(tv, tv.with("inbox" to old), tv.stamped("inbox", old, stamp(1)))) {
            val op = emptyBody.set("type", "tv").with("device" to row)
            val result = requireNotNull(rotated.replay(listOf(op), id).member("devices", "tv"))
            assertEquals(fresh, result.value("inbox"))
            if ("inbox" in row) assertEquals(listOf(old.str("reader_token_hash")), result.stringList("past_reader_token_hashes"))
        }
    }

    @Test
    fun unstampedMainDoesNotInheritTheLosingSelectionTime() {
        val ids = listOf("p", "q", "r")
        val items = JsonArray(ids.map { emptyBody.set("sync_id", it).set("name", it) })
        val base = initial.value("profiles").with("items" to items)
        val first = initial.with("profiles" to base.set("main", "p"))
        val later = initial.with("profiles" to base.stamped("main", JsonPrimitive("q"), stamp(2_000)))
        val earlier = initial.with("profiles" to base.stamped("main", JsonPrimitive("r"), stamp(1_000))
            .stamped("order", ids.asStrings(), stamp(3_000)))
        val pair = mergeOffline(first, later)
        val left = mergeOffline(pair, earlier)
        val right = mergeOffline(first, mergeOffline(later, earlier))
        assertEquals(listOf("p", "p"), listOf(left, right).map { it.value("profiles").str("main") })
        assertNull(pair.value("profiles")["changed"])
        for (merged in listOf(left, right)) {
            assertEquals(emptyBody.set("order", stamp(3_000)), merged.value("profiles")["changed"])
        }
    }

    @Test
    fun threeIndependentJoinsConvergePreservingChoicesAndUnknownFields() {
        val a = initial.applyAccount(edit("a", 1).with("uses_profiles" to JsonPrimitive(false)), id)
        val b = initial.applyAccount(edit("b", 2), id).set("future", "retained")
        val c = initial.applyAccount(edit("c", 3), id)
        val result = mergeOffline(mergeOffline(a, b), c)
        for ((x, y, z) in listOf(Triple(c,b,a), Triple(b,c,a), Triple(a,c,b))) {
            assertEquals(result, mergeOffline(x, mergeOffline(y,z)))
        }
        val server = requireNotNull(result.server("s"))
        assertEquals("retained", result.str("future"))
        assertEquals(3, server.objects("accounts").size)
        assertEquals(JsonPrimitive(false), server.account("a")?.get("uses_profiles"))
        assertEquals(stamp(1), server.account("a")?.str("server_joined_at"))
        assertFailsWith<SyncPinMismatch> { mergeOffline(a, initial.applyAccount(edit("b", 2).set("tls_pin", random().b64()), id)) }
        assertFails { mergeOffline(a, b.set("format", 2)) }
    }

    @Test
    fun conflictReplayPreservesTheEarlierJoinAndItsProvenance() {
        val early = initial.fenceJoin(edit("early", 10))
        val late = initial.fenceJoin(edit("late", 20))
        val first = initial.replay(listOf(early), id).replay(listOf(late), id)
        val second = initial.replay(listOf(late), id).replay(listOf(early), id)
        assertEquals(first, second)
        assertEquals(stamp(10), first.server("s")?.account("early")?.str("server_joined_at"))
        assertEquals(stamp(20), first.server("s")?.str("added_at"))
    }

    @Test
    fun removalRejectsLaterOfflineEditsButARejoinCanBeEdited() {
        val old = initial.applyAccount(edit("a", 1).set("person_key", SyncSigningKey.seed().b64()), id)
        val gone = old.withoutAccount("s", "a", stamp(2))
        val stale = old.applyAccount(edit("a", 5).set("name", "late").set("join", stamp(1)), id)
        val merged = mergeOffline(gone, stale)
        assertNull(merged.server("s"))
        assertEquals(1, merged.value("removed").member("accounts", "s/a")?.stringList("person_key_ids")?.size)
        assertEquals(merged, merged.applyAccount(edit("a", 6), id))
        val again = merged.applyAccount(merged.fenceJoin(edit("a", 6)), id)
        val changed = again.applyAccount(edit("a", 7).set("join", stamp(6)).set("name", "current"), id)
        assertEquals("current", mergeOffline(changed, stale).server("s")?.account("a")?.str("name"))
    }

    @Test
    fun importCarriesOnlyChosenAccountsAndKeepsPrivateStateOutOfTheDocument() {
        val doc = initial.applyAccount(edit("a", 1).with("uses_profiles" to JsonPrimitive(true)), id)
            .applyAccount(edit("b", 2), id)
        val secret = emptyBody.set("alias", "private_alias").set("login", "private_login")
        val local = doc.local().with("accounts" to emptyBody.with("s/a" to secret, "s/b" to secret))
        val other = random(16).b64()
        val incoming = emptyBody.set("id", other).with("doc" to initialList(other, "Device", stamp(3)))
        assertFails { local.adopt(incoming, null) }
        val result = local.adopt(incoming, setOf(doc.members().first()))
        assertEquals(secret, result.value("accounts").value("s/a"))
        assertFalse("s/b" in result.value("accounts"))
        assertNull(result.book().server("s")?.account("b"))
        assertNull(result.book().server("s")?.account("a")?.get("uses_profiles"))
        assertFalse(result.book().canonical().contains("private_"))
        assertNull(result.book().member("devices", id))
        assertEquals("s/a", result.book().publicDevice(other).rows("keys").single().accountKey())
        assertTrue(result.detached(false).book().members().isEmpty())
        assertEquals(secret, result.detached(true).value("accounts").value("s/a"))
    }

    @Test
    fun replaceRequiresSeparateApprovalAndCannotFollowAnUnreviewedChange() = runBlocking {
        val doc = initial.applyAccount(edit("a", 1).with("uses_profiles" to JsonPrimitive(true)), id)
        val old = requireNotNull(doc.server("s")?.account("a"))
        val prompts = mutableListOf<Boolean>()
        assertTrue(old.replaceIdentity("s", "new", null) {
            prompts += it.replace
            if (it.replace) IdentityChoice.Continue else IdentityChoice.Different
        })
        assertEquals(listOf(false, true), prompts)
        val dated = old.set("account_created_at", "2026-10-25T01:00:00.000000Z")
        assertFalse(dated.replaceIdentity("s", "new", "2026-10-25T01:00:00Z") { error("unexpected prompt") })
        assertFailsWith<IdentityDeclined> {
            dated.replaceIdentity("s", "new", "2026-10-26T01:00:00Z") { IdentityChoice.Cancel }
        }
        val replacement = edit("a", 4).set("join", stamp(1)).set("reviewed", old.fingerprint())
            .with("replace" to JsonPrimitive(true))
        val updated = doc.applyAccount(replacement, id)
        val fresh = requireNotNull(updated.server("s")?.account("a"))
        assertNull(fresh["uses_profiles"])
        assertEquals(stamp(5), fresh.str("added_at"))
        val changed = doc.applyAccount(edit("a", 3).set("name", "changed"), id)
        assertEquals(changed, changed.applyAccount(replacement, id))
    }

    @Test
    fun stoppingUsesMainProfileAndChecksSessionBeforeAddingPassword() = runBlocking {
        val paths = mutableListOf<String>()
        val route = SyncRoute("https://example.org", "s", true, null, SyncTransport { request ->
            paths += request.url.encodedPath
            assertEquals("Bearer test", request.header("Authorization"))
            val body = when (request.url.encodedPath) {
                "/api/v2/profiles" -> """{"items":[{"is_primary":true,"id":"main","has_pin":true}]}""".encodeToByteArray().json()
                "/api/v2/profiles/main/verify-pin" -> emptyBody.set("profile_token", "main-token").with("valid" to JsonPrimitive(true))
                else -> {
                    assertEquals("main", request.header("X-Profile-Id"))
                    assertEquals("main-token", request.header("X-Profile-Token"))
                    emptyBody.with("add_password" to JsonPrimitive(true))
                }
            }
            SyncResponse(body, 200, null)
        })
        val headers = mapOf("Authorization" to "Bearer test", "X-Profile-Id" to "child", "X-Profile-Token" to "child-token")
        assertEquals(true to false, route.checkExit(headers, null, null))
        assertEquals(listOf("/api/v2/profiles"), paths)
        assertEquals(false to false, route.checkExit(headers, "1234", "test-password"))
        assertEquals(listOf("/api/v2/account/password/capability", "/api/v2/account/password/add"), paths.takeLast(2))
    }
}
