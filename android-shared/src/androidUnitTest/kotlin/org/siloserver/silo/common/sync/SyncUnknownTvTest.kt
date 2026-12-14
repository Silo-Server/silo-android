package org.siloserver.silo.common.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SyncUnknownTvTest {
    private val current = emptyBody.set("id", "phone").with("current" to JsonPrimitive(true))
    private val other = emptyBody.set("id", "manual").with("current" to JsonPrimitive(false))
    private val clear = sessionPage(listOf(current)).with("current_session" to current)
    private val record = emptyBody.set("id", "tv").set("kind", "tv").set("at", stamp(2_000))
        .with("servers" to listOf("home").asStrings())
    private val accounts = JsonArray(listOf("1", "2").map {
        emptyBody.set("account_id", it).set("added_at", stamp(1_000))
    })
    private val doc = initialList("phone", "Phone", stamp(1_000)).with(
        "servers" to JsonArray(listOf(emptyBody.set("server_id", "home").with("accounts" to accounts))),
        "removed" to emptyBody.replaceRow("devices", record),
    )

    @Test
    fun reviewNeedsEachAccountsEmptyInvitationsAndSoleCurrentSessionAcrossAllPages() = runTest {
        var hasApproval = true
        var hasOther = false
        val requests = mutableListOf<String>()
        suspend fun scan(): JsonObject = record.settleTvSessions(doc, emptyBody) { account ->
            val route = SyncRoute("https://home.test", "home", true, null, SyncTransport { request ->
                assertEquals("GET", request.method)
                val path = request.url.encodedPath.substringAfterLast('/')
                val cursor = request.url.queryParameter("cursor")
                requests += account.accountId + "/" + path + "/" + cursor.orEmpty()
                val body = when (path) {
                    "preapprovals" -> if (account.accountId == "2" && hasApproval) {
                        emptyBody.replaceRow("items", emptyBody.set("id", "unrelated").set("binding", random().b64()))
                    } else emptyBody.with("items" to noItems)
                    "sessions" -> when {
                        account.accountId == "1" || !hasOther -> clear
                        cursor == null -> sessionPage(listOf(current), "next").with("current_session" to current)
                        else -> sessionPage(listOf(other)).with("current_session" to current)
                    }
                    else -> error(path)
                }
                SyncResponse(body, 200, null)
            })
            route to emptyMap()
        }
        assertTrue(scan().isEmpty())
        hasApproval = false
        hasOther = true
        assertTrue(scan().isEmpty())
        assertTrue("2/sessions/next" in requests)
        hasOther = false
        requests.clear()
        val marks = scan()
        assertEquals(setOf("home"), marks.keys)
        assertEquals(listOf("1/preapprovals/", "1/sessions/", "2/preapprovals/", "2/sessions/"), requests)
        val paid = record.with("settled" to marks).toString().encodeToByteArray().json()
        assertFalse(doc.with("removed" to emptyBody.replaceRow("devices", paid)).pendingCleanup())
        assertEquals(marks, paid.settleTvSessions(doc, marks) { error("already settled") })
    }

    @Test
    fun aPreviousJoinCannotAuthorizeDeletionButItsAbsenceCanBeConfirmed() = runTest {
        val binding = random().b64()
        val ref = emptyBody.set("server_id", "home").set("account_id", "1")
            .set("join_id", stamp(500)).set("binding", binding)
        val removed = record.with("tv_bindings" to JsonArray(listOf(ref)))
        var present = true
        suspend fun scan() = removed.settleTvSessions(doc, emptyBody) { account ->
            val route = SyncRoute("https://home.test", "home", true, null, SyncTransport { request ->
                assertEquals("GET", request.method)
                val body = when {
                    request.url.encodedPath.endsWith("/preapprovals") -> emptyBody.with("items" to noItems)
                    account.accountId == "1" && present -> sessionPage(listOf(current, other.set("binding", binding)))
                        .with("current_session" to current)
                    else -> clear
                }
                SyncResponse(body, 200, null)
            })
            route to emptyMap()
        }
        assertTrue(scan().isEmpty())
        present = false
        assertEquals(setOf("home", "home/binding/$binding"), scan().keys)
    }

    @Test
    fun missingOrContradictoryEvidenceNeverSettlesAnUnknownTv() = runTest {
        val none = emptyBody.with("items" to noItems)
        for ((approvals, sessions) in listOf(
            emptyBody to clear,
            none.with("page" to emptyBody.with("has_more" to JsonPrimitive(true))) to clear,
            none to sessionPage(listOf(current)),
            none to sessionPage(emptyList()).with("current_session" to current),
            none to sessionPage(listOf(other)).with("current_session" to current),
            none to clear.with("current_session" to current.set("id", "other")),
            none to clear.with("current_session" to other),
            none to clear.with("current_session" to current.set("binding", random().b64())),
            none to clear.with("page" to emptyBody.with("has_more" to JsonPrimitive(true))),
            none to sessionPage(listOf(current.with("current" to JsonPrimitive(false)))).with("current_session" to current),
        )) {
            val route = SyncRoute("https://home.test", "home", true, null, SyncTransport { request ->
                assertEquals("GET", request.method)
                SyncResponse(if (request.url.encodedPath.endsWith("/preapprovals")) approvals else sessions, 200, null)
            })
            assertTrue(record.settleTvSessions(doc, emptyBody) { route to emptyMap() }.isEmpty())
        }
    }
}
