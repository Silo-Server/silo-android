package org.siloserver.silo.common.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class SyncPageTest {
    private fun json(text: String) = text.encodeToByteArray().json()
    private val page = "https://sync.example:8080"
    private val relay = "https://relay.example"
    private val person = SyncSigningKey.seed()
    private val public = SyncSigningKey.fromSeed(person).publicKey.b64()
    private val keys = List(2) { SyncSigningKey.fromSeed(SyncSigningKey.seed()).publicKey.b64() }
    private val player = PagePlayer("Example", keys)

    private fun doc(): JsonObject {
        fun account(id: String, role: String) = emptyBody.set("account_id", id).set("name", id).set("role", role)
            .set("person_key", person.b64()).set("person_public_key", public).set("private", "secret")
        val server = json("""{"server_id":"first","name":"Silo","sign_in":"key","private":"secret",
            "addresses":[{"url":"https://example.org/base","private":"secret"},{"url":"https://example.org/media"}]}""")
            .with("accounts" to JsonArray(listOf(account("1", "user"), account("2", "user"),
                account("3", "admin"), account("4", "unknown"))))
        val password = server.set("sign_in", "password").set("server_id", "password")
        return initialList("phone", "Phone", stamp()).with(
            "servers" to JsonArray(listOf(server, password)),
            "profiles" to json("""{"main":"p","items":[{"sync_id":"p","name":"Alex","pin":"secret","picture":"custom:secret"}]}"""),
        )
    }

    @Test
    fun viewAndChangesAreLimitedToBrowserFields() {
        assertEquals(40, syncPagePictures.size)
        val doc = doc()
        val view = doc.pageView("phone")
        assertEquals(listOf("1", "2", null), doc.pageTargets().map { it.accountId })
        val stale = setOf("first/1")
        assertEquals(listOf("2", null), doc.pageTargets(stale).map { it.accountId })
        val staleView = doc.pageView("phone", unverified = stale)
        assertEquals(JsonPrimitive(false), staleView.objects("servers").first().objects("accounts").first()["canGrant"])
        assertFalse(view.toString().contains("secret"))
        assertFalse(view.toString().contains(person.b64()))
        assertFalse(view.toString().contains(doc.str("wrap_secret")))
        assertEquals(JsonPrimitive(true), view.objects("devices").single()["current"])
        assertEquals(JsonPrimitive(false), view.objects("servers").first().objects("accounts")[2]["canGrant"])
        assertFails { doc.pageChange(json("""{"kind":"removeDevice","deviceId":"phone"}"""), "phone") }
        assertFails { doc.pageChange(json("""{"kind":"setProfilePin","syncId":"p"}"""), "phone") }
        val change = json("""{"kind":"setProfilePicture","syncId":"p","picture":"custom:data","name":"Fake"}""")
        assertFails { doc.pageChange(change, "phone") }
        assertEquals(listOf("Alex", "preset:farm-cat"),
            doc.pageChange(change.set("picture", "preset:farm-cat"), "phone").details)
        for (retired in listOf("preset:avatar-2", "preset:farm-unknown", "preset:farm-cat/..")) {
            assertFails { doc.pageChange(change.set("picture", retired), "phone") }
        }
    }

    @Test
    fun legacyAppWithoutServersCanBeReviewedAndRemoved() {
        val app = emptyBody.set("id", "old").set("name", "Viewer")
        val doc = doc().replaceRow("apps", app)
        val prompt = doc.pageChange(emptyBody.set("kind", "removeApp").set("appId", "old"), "phone")
        assertEquals(listOf("Viewer", "old"), prompt.details)
        val record = doc.withoutApp(app, stamp()).value("removed").member("apps", "old")
        assertTrue(requireNotNull(record).rows("revocations").isEmpty())
    }

    @Test
    fun interruptedGrantResendsOnlyTheApprovedReplyAfterRestart() = runTest {
        val original = doc()
        val targets = original.pageTargets()
        var saved = emptyBody.set("id", "phone").with("doc" to original)
        var writes = 0
        val lostWrite = IOException("lost write")
        suspend fun issue(now: Long, selected: List<PageTarget> = targets, destination: String = "relay"): JsonObject =
            saved.issueGrants(player, selected, destination, now, { saved = it }, { prepared, updated ->
                writes++
                assertEquals(saved, prepared)
                assertFalse(updated.toString().contains("grant_replies"))
                if (writes == 1) throw lostWrite
                saved = prepared.with("doc" to updated)
            })
        assertSame(lostWrite, assertFailsWith<IOException> { issue(123000) })
        val first = saved.objects("grant_replies").single().value("reply")
        saved = json(saved.toString())
        assertEquals(first, issue(124000))
        saved = json(saved.toString())
        assertEquals(first, issue(125000))
        assertEquals(2, writes)
        assertEquals(2, saved.book().objects("apps").size)
        val payload = first.objects("servers").first().value("grant").str("payload")
        assertFalse(saved.book().pageView("phone").toString().contains(payload))
        assertFalse(saved.book().toString().contains(payload))
        val approved = saved
        val server = requireNotNull(saved.book().server("first"))
        val rejoined = server.mapRows("accounts", { it.str("account_id") }) { it.set("added_at", stamp(125000)) }
        saved = approved.with("doc" to saved.book().replaceRow("servers", rejoined) { it.str("server_id") })
        assertFails { issue(126000) }
        saved = approved.with("accounts" to emptyBody.with("first/1" to emptyBody.set("unverified", stamp())))
        assertFails { issue(126000) }
        saved = approved
        assertFails { issue(126000, targets.reversed()) }
        assertFails { issue(126000, destination = "player://callback") }
        assertFails { issue(423000) }
        val app = saved.book().objects("apps").first()
        saved = saved.with("doc" to saved.book().withoutApp(app, stamp(127000)))
        assertFails { issue(128000) }
        assertEquals(2, writes)
    }

    @Test
    fun revocationWaitsForLateGrantAndChecksServerResult() = runTest {
        val issued = 1_700_000_000_000L
        val job = emptyBody.set("issued_at", stamp(issued)).set("id", "app")
        val key = json("""{"kid":"app","id":"915af828-cc33-44d7-88ee-8c32ab930451","kind":"app","enrolled_by":"grant","status":"active"}""")
        val late = settleApp(job, { emptyList() }, { error("No key to revoke") }, issued + 359_999)
        assertTrue(late.appPending())
        assertFalse(settleApp(job, { emptyList() }, { error("No key to revoke") }, issued + 360_000).appPending())
        assertTrue(settleApp(late, { listOf(key) }, {}, issued + 1_000).appPending())
        var live = listOf(key, key.set("kid", "other"))
        val confirmed = settleApp(late, { live }, { id ->
            assertEquals(key.str("id"), id.toString())
            live = live.drop(1)
        }, issued + 2_000)
        assertFalse(confirmed.appPending())
        assertEquals("other", live.single().str("kid"))
    }

    @Test
    fun removingMembershipKeepsPlayerRevocationVisibleWithoutPrivateState() {
        val initial = doc()
        val grants = initial.prepareGrants(player, initial.pageTargets().take(2), 123000)
        // A second phone's slower clock cannot shorten the grant settlement window.
        val removed = grants.doc.withoutAccount("first", "1", stamp(122000))
        val job = removed.value("removed").rows("apps").single().rows("revocations").single()
        assertEquals(stamp(123000), job.str("issued_at"))
        assertEquals("2", removed.objects("apps").single().str("account_id"))
        val departure = json("""{"server_id":"first","account_id":"1","auth":"secret"}""")
        val pending = removed.pageView("phone", listOf(departure)).objects("pending")
        assertEquals(setOf("app", "account"), pending.map { it.str("kind") }.toSet())
        assertTrue(pending.all { it.str("account") == "1" && it.str("server") == "Silo" })
        assertFalse(pending.toString().contains("secret"))
    }

    @Test
    fun sharedSignoutAndTvAcknowledgementRemainIndependentAcrossMerges() {
        val old = json("""{"id":"first/1","at":"${stamp(2000)}","tv_notices":[{"id":"notice","tv_id":"tv",
            "server_id":"first","account_id":"1","join_id":"${stamp(100)}","inbox_id":"private","issued_at":"${stamp(2000)}"}]}""")
        val sent = old.rows("tv_notices").single().set("settled_at", stamp(3000)).set("delivered_position", 10L)
        val first = old.with("tv_notices" to JsonArray(listOf(sent))).set("server_signout_at", stamp(4000))
        val second = old.with("tv_notices" to JsonArray(listOf(sent.set("delivered_position", 11L))))
        val merged = removal(first, second, "accounts")
        assertEquals(merged, removal(second, first, "accounts"))
        assertEquals(10L, merged.rows("tv_notices").single().number("delivered_position"))
        assertEquals(stamp(4000), merged.str("server_signout_at"))
        assertNull(removal(merged, old.set("at", stamp(5000)), "accounts")["server_signout_at"])
        val doc = doc().with("removed" to emptyBody.with("accounts" to JsonArray(listOf(merged))),
            "devices" to JsonArray(listOf(json("""{"id":"tv","name":"Den","inbox":{"id":"private"}}"""))))
        val pending = doc.pagePending(emptyList(), mapOf("private" to 9))
        assertEquals("ack", pending.single().jsonObject.str("kind"))
        assertFalse(pending.toString().contains("private"))
        assertTrue(doc.pagePending(emptyList(), mapOf("private" to 10)).isEmpty())
    }

    @Test
    fun distinctKeysFollowSelectedOrderAndSkipAddressOnlyTargets() {
        val doc = doc()
        val (first, second, address) = doc.pageTargets()
        val result = doc.prepareGrants(player, listOf(second, address, first), 123000L)
        val servers = result.reply.objects("servers")
        assertEquals(setOf("name", "serverId", "addresses"), servers[1].keys)
        for ((index, server) in listOf(servers.first(), servers.last()).withIndex()) {
            val payload = server.value("grant").str("payload").raw().json()
            val id = if (index == 0) "2" else "1"
            assertEquals(id, payload.str("account_id"))
            assertEquals(keys[index], payload.str("app_key"))
            assertEquals(300, payload.number("exp") - payload.number("iat"))
            assertEquals(JsonArray(listOf(JsonPrimitive("https://example.org"))), payload["origins"])
            assertTrue(server["addresses"].toString().contains("/base"))
            assertEquals(id, result.doc.member("apps", keys[index].raw(SIGNING_COMMITMENT_LENGTH).kid())?.str("account_id"))
        }
        assertFails { result.doc.prepareGrants(player, listOf(first), 123000) }
        assertFails { doc.prepareGrants(player, listOf(first, first), 123000) }
        assertFails { doc.prepareGrants(PagePlayer("Player", keys.take(1)), listOf(first, second), 123000) }
        assertFails { doc.prepareGrants(player, listOf(first.copy(addresses = listOf(page))), 123000) }
        assertFails { PagePlayer("Player", listOf(keys.first(), keys.first())) }
        assertFails { PagePlayer("Player", listOf(ByteArray(65).b64())) }
        assertFails { PagePlayer("Player", listOf(ByteArray(31).b64())) }
        val request = json("""{"accounts":[{"serverId":"password","accountId":"1","addressesOnly":true}]}""")
        assertFails { request.requestedTargets(doc.pageTargets()) }
    }

    @Test
    fun allowLinksUseConfiguredOriginsAndOneReturnRoute() {
        val request = emptyBody.set("key", keys.first()).set("name", "Player").set("return", "player://result")
        fun parse(body: JsonObject, base: String = page) =
            parsePageLink("$base/allow#v1." + body.toString().encodeToByteArray().b64(), page, relay)
        assertEquals("player://result", parse(request).callback)
        assertFails { parse(request, page.uppercase()) }
        assertFails { parse(request, "https://sync.example:8080.evil") }
        assertFails { parse(request.set("return", "javascript:example")) }
        assertFails { parse(request.set("return", "player://foo#bar")) }
        val code = PairCode()
        val route = emptyBody.set("session", code.id.b64()).set("key", code.key.b64()).set("url", relay)
        assertFails { parse(request.with("relay" to route)) }
        val base = JsonObject(request - "return")
        assertFails { parse(base.with("relay" to route.set("url", page))) }
        assertEquals(code.link, parse(base.with("relay" to route)).relay?.link)
        assertEquals("http://[::1]:8080", pageOrigin("http://[::1]:8080/base"))
        for (invalid in listOf("https://example.org:443", "https://example.org.", "https://name@example.org",
            "https://EXAMPLE.org", "https://example.org/%2E.", "https://example.org/%ab", "https://127.1",
            "https://example.org/path/", "https://example.org/path?x", "https://example.org/#x")) {
            assertNull(pageOrigin(invalid), invalid)
        }
    }
}
