package org.siloserver.silo.common.sync

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray

class SiloSyncApprovalTest {
    @Test
    fun approvalsRefetchPendingDeviceAndRefuseAnIdentityChange() = runTest {
        val target = SyncAccount("server", "account", "Server", "Account")
        val id = UUID.randomUUID().toString()
        val request = emptyBody.set("status", "pending").set("kind", "device").set("id", id)
            .set("kid", random(16).b64()).set("name", "Tablet").set("platform", "android").set("enrolled_at", stamp())
        val shown = request.pendingSignIn(target)
        val actions = mutableListOf<String>()
        var returned = request
        val route = SyncRoute("https://media.test", "server", true, null, SyncTransport { call ->
            assertEquals("Bearer synthetic", call.header("Authorization"))
            val path = call.url.encodedPath
            if (call.method == "POST") {
                actions.add(path)
                SyncResponse(emptyBody, 204, null)
            } else {
                assertEquals("/api/v2/auth/keys/pending", path)
                SyncResponse(emptyBody.with("items" to JsonArray(listOf(returned))), 200, null)
            }
        })
        val headers = mapOf("Authorization" to "Bearer synthetic")
        returned = request.set("kid", random(16).b64())
        assertFails { route.answerPending(shown, headers, true) }
        assertTrue(actions.isEmpty())
        returned = request
        route.answerPending(shown, headers, true)
        route.answerPending(shown, headers, false)
        assertEquals(listOf("/api/v2/auth/keys/pending/$id/approve", "/api/v2/auth/keys/pending/$id/deny"), actions)
    }

    @Test
    fun uncertainOfferRetainsExactAuthenticatedBytesUntilDispositionIsKnown() {
        val key = random()
        val id = random()
        val inbox = emptyBody.set("id", id.b64()).set("key", key.b64()).set("last_entry", 42)
        val message = emptyBody.set("type", "addServer").set("accountId", "one").set("serverName", "Média")
        val job = emptyBody.with("message" to message)
        val staged = job.sealedInvitation(inbox, 47, 1)
        assertEquals(48L, staged.number("counter"))
        assertEquals(staged, staged.sealedInvitation(inbox, 48, 1000))
        val plain = SyncFrames(key, id, "entry").open(staged.str("sealed").raw(2040), 48)
        assertEquals(1983, plain.size)
        assertEquals(message, plain.json())
        assertFails { job.sealedInvitation(inbox, 9_007_199_254_740_991L, 0) }
    }
}
