package org.siloserver.silo.common.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun sessionPage(items: Collection<JsonObject>, next: String? = null): JsonObject {
    val page = emptyBody.with("has_more" to JsonPrimitive(next != null))
    return emptyBody.with("items" to JsonArray(items.toList()), "page" to if (next == null) page else page.set("next_cursor", next))
}

class SiloSyncRemovalTest {
    @Test
    fun retryBeforeReturningScansEveryPageAndEndsOnlyThisPairing() = runTest {
        val chosen = random().b64()
        val other = random().b64()
        val ended = mutableListOf<String>()
        var calls = 0
        val transport = SyncTransport { req ->
            val cursor = req.url.queryParameter("cursor")
            val path = req.url.encodedPath
            assertEquals("Bearer synthetic", req.header("Authorization"))
            if (path.endsWith("/preapprovals")) {
                SyncResponse(emptyBody.with("items" to noItems), 200, null)
            } else if (req.method == "DELETE") {
                ended.add(path.substringAfterLast("/"))
                SyncResponse(emptyBody, 204, null)
            } else {
                if (++calls == 1) throw IOException()
                val manual = emptyBody.set("id", "manual").set("device_id", "same-TV")
                val unrelated = manual.set("id", "other-user").set("binding", other)
                val item = manual.set("id", "owned-session").set("binding", chosen)
                val response = when (cursor) {
                    null -> sessionPage(listOf(unrelated, manual), "next page")
                    "next page" -> sessionPage(listOf(item).filter { ended.isEmpty() })
                    else -> error("unexpected page")
                }
                SyncResponse(response, 200, null)
            }
        }
        val route = SyncRoute("https://media.test", "s", true, null, transport)
        assertTrue(finishSessionWork { endVerifiedSessions(route, mapOf("Authorization" to "Bearer synthetic"), setOf(chosen)) })
        assertEquals(listOf("owned-session"), ended)
        assertEquals(5, calls)
    }

    @Test
    fun refusalOrOfflineSessionKeepsPendingUntilBindingSettled() = runTest {
        val binding = random().b64()
        val ref = emptyBody.set("server_id", "service").set("binding", binding)
        val device = emptyBody.set("id", "tv").with("tv_bindings" to JsonArray(listOf(ref)))
        fun doc(mark: JsonObject) = emptyBody.with("removed" to emptyBody.replaceRow("devices", device.with("settled" to mark)))
        var attempts = 0
        assertFalse(finishSessionWork { attempts++; throw SyncProblem(403, "permission_denied", null) })
        assertEquals(1, attempts)
        attempts = 0
        assertFalse(finishSessionWork { attempts++; throw IOException() })
        assertEquals(3, attempts)
        assertTrue(doc(emptyBody).pendingCleanup())
        assertTrue(doc(emptyBody.set("service/tv", stamp())).pendingCleanup())
        assertFalse(doc(emptyBody.set("service/binding/$binding", stamp())).pendingCleanup())
    }

    @Test
    fun removalRotatesExposedPersonKeysAndKeepsOtherAccounts() {
        val id = random(16).b64()
        val time = stamp()
        val person = SyncSigningKey.seed()
        val kid = SyncSigningKey.fromSeed(person).kid
        val edit = emptyBody.set("server_id", "s").set("account_id", "a").set("device_kid", random(16).b64())
            .set("tls_pin", random().b64()).set("address", "https://media.example.com").set("server_name", "Media")
            .set("at", time).set("person_key", person.b64())
        val doc = initialList(id, "Android", time).applyAccount(edit, id)
            .applyAccount(edit.set("account_id", "b").set("person_key", SyncSigningKey.seed().b64()), id)
        val old = doc.server("s")!!
        val tombstone = emptyBody.set("id", random(16).b64()).set("at", time)
            .with("person_key_ids" to listOf(kid).asStrings())
        val after = doc.replaceExposedKeys(tombstone)
        val updated = after.server("s")!!
        val account = updated.account("a")!!
        assertTrue(account.str("person_key") != person.b64())
        assertTrue(account.str("person_public_key") == SyncSigningKey.fromSeed(account.str("person_key").raw()).publicKey.b64())
        assertEquals(listOf(kid), account.stringList("retired_person_key_ids"))
        assertTrue(account.value("changed").str("person_key") > time)
        assertTrue(updated.account("b") == old.account("b"))
        assertTrue(after == after.replaceExposedKeys(tombstone))
    }

    @Test
    fun removedLoginIsDetachedOnlyForTheMatchingJoinAndNeverCopiesPersonKeysIntoExitWork() {
        val id = random(16).b64()
        val time = stamp()
        val person = SyncSigningKey.seed()
        val edit = emptyBody.set("server_id", "s").set("account_id", "a").set("device_kid", random(16).b64())
            .set("tls_pin", random().b64()).set("address", "https://media.example.com").set("server_name", "Media")
            .set("at", time).set("person_key", person.b64())
        val doc = initialList(id, "Android", time).applyAccount(edit, id)
        val member = emptyBody.set("server", "local").set("account", "saved").set("login", "one").set("alias", "private")
        val changed = emptyBody.set("id", id).with("doc" to doc.withoutAccount("s", "a", time))
        fun forJoin(join: String) = changed.with("accounts" to emptyBody.with("s/a" to member.set("join", join))).departures(doc)
        val state = forJoin(time)
        val job = state.objects("departures").single()
        assertFalse(job.toString().contains(person.b64()))
        assertFalse(job.value("saved").containsKey("alias"))
        assertEquals("one", job.value("saved").str("login"))
        assertTrue(state.value("accounts").isEmpty())
        assertTrue(forJoin("2040-01-01T00:00:00.000Z").rows("departures").isEmpty())
    }
}
