package org.siloserver.silo.common.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SyncPasskeyRetirementTest {
    private val origin = "https://retained.example.org"
    private val joined = stamp(1000)
    private val saved = emptyBody.set("server", "server-slot").set("account", "account-slot").set("login", "original")
    private val main = mapOf("Authorization" to "Bearer retained", "X-Profile-Id" to "main", "X-Profile-Token" to "proof")
    private val secondary = mapOf("Authorization" to "Bearer live", "X-Profile-Id" to "child", "X-Profile-Token" to "other")

    private fun queued(): JsonObject {
        val account = emptyBody.set("account_id", "admin").set("added_at", joined)
            .set("role", "admin").set("person_public_key", random().b64())
        val server = emptyBody.set("server_id", "server").set("added_at", joined)
            .with("accounts" to JsonArray(listOf(account)))
        val previous = initialList("phone", "Phone", joined).replaceRow("servers", server) { it.str("server_id") }
        val departure = emptyBody.set("id", "job").set("server_id", "server").set("account_id", "admin")
            .set("join_id", joined).set("address", origin).set("auth", "Bearer old").set("refresh", "old-refresh")
            .with("saved" to saved)
        return emptyBody.set("id", "phone").with("doc" to previous.with("servers" to noItems))
            .replaceRow("departures", departure).queueRetirementsForPasskeys(listOf(random().b64()), previous)
    }

    private fun JsonObject.captured() = set("address", origin).set("auth", main.getValue("Authorization"))
        .set("profile_id", main.getValue("X-Profile-Id")).set("profile_token", main.getValue("X-Profile-Token"))

    @Test
    fun departureBearerStillCapturesProfileProofBeforeDetach() = runTest {
        val state = queued()
        val captured = state.withPasskeyRetirementAuthority(capture = { job ->
            assertEquals(saved, job.value("saved"))
            assertFalse("auth" in job || "refresh" in job)
            job.captured()
        })
        val restored = captured.toString().encodeToByteArray().json()
        val task = restored.rows("passkey_retirements").single()
        assertEquals("Bearer retained", task.str("auth"))
        assertEquals("main", task.str("profile_id"))
        assertEquals("proof", task.str("profile_token"))
        assertFalse("refresh" in task)
        assertFalse("profile_token" in restored.book().toString())
        restored.withPasskeyRetirementAuthority(capture = { error("Do not replace a complete session") })
        Unit
    }

    @Test
    fun incompleteOrUnrelatedCaptureNeverReplacesTheDepartureSession() = runTest {
        val state = queued()
        assertEquals(state, state.withPasskeyRetirementAuthority(capture = { it.set("address", origin).set("auth", "Bearer other") }))
        assertEquals(state, state.withPasskeyRetirementAuthority(capture = { it.captured().set("address", "https://other.example.org") }))
        assertFailsWith<IllegalArgumentException> {
            state.withPasskeyRetirementAuthority(capture = { it.captured().with("saved" to saved.set("login", "different")) })
        }
    }

    private fun route(
        origin: String, expected: Map<String, String>, account: String = "admin",
        write: () -> Unit,
    ) = RetirementRoute(SyncRoute(origin, "server", true, null, SyncTransport { request ->
        val path = request.url.encodedPath
        if (!path.endsWith("/capability")) assertEquals(expected["Authorization"], request.header("Authorization"))
        when {
            path.endsWith("/capability") -> SyncResponse(emptyBody.set("server_id", "server")
                .with("signature_suites" to listOf(SYNC_PASSKEY_APPROVAL_SUITE).asStrings()), 200, null)
            path.endsWith("/account/me") -> SyncResponse(emptyBody.set("id", account).set("role", "admin"), 200, null)
            path.endsWith("/profiles") -> {
                assertEquals(null, request.header("X-Profile-Token"))
                val profile = emptyBody.set("id", "main").with("is_primary" to JsonPrimitive(true), "has_pin" to JsonPrimitive(true))
                SyncResponse(emptyBody.with("items" to JsonArray(listOf(profile))), 200, null)
            }
            path.endsWith("/keys/session") || path.endsWith("/keys/passkey-approval") -> {
                assertEquals("main", request.header("X-Profile-Id"))
                assertEquals("proof", request.header("X-Profile-Token"))
                if (path.endsWith("/session")) {
                    SyncResponse(emptyBody.with("manage" to JsonPrimitive(true), "approve" to JsonPrimitive(true)), 200, null)
                } else {
                    assertEquals("PUT", request.method)
                    write()
                    SyncResponse(emptyBody, 204, null)
                }
            }
            else -> error("Unexpected request")
        }
    }), expected)

    @Test
    fun secondaryProfileFallsBackToAnIndependentlyVerifiedMainSession() = runTest {
        val state = queued()
        val task = state.rows("passkey_retirements").single().captured()
        var writes = 0
        var fallbacks = 0
        val live = route("https://live.example.org", secondary) { error("Cannot manage main") }
        val settled = settleRetirementWithAuthority(task, live, { state }, {
            fallbacks++
            route(origin, main) { writes++ }.copy(captured = true)
        }, { error("Unexpected refresh") }, { _, _, _ -> })
        assertTrue(settled)
        assertEquals(1, fallbacks)
        assertEquals(1, writes)
    }

    @Test
    fun fallbackRejectsAnotherOriginAccountOrMixedHeaders() = runTest {
        val state = queued()
        val task = state.rows("passkey_retirements").single().captured()
        val live = route("https://live.example.org", secondary) { error("Unexpected write") }
        val retained = route(origin, main) { error("Unexpected write") }
        for (invalid in listOf(
            route("https://other.example.org", main) { error("Wrong origin") },
            route(origin, main, account = "other") { error("Wrong account") },
            retained.copy(headers = main + ("Authorization" to "Bearer live")),
        )) {
            assertFailsWith<IllegalArgumentException> {
                settleRetirementWithAuthority(task, live, { state }, { invalid.copy(captured = true) },
                    { error("Unexpected refresh") }, { _, _, _ -> })
            }
        }
    }

    @Test
    fun sameReadDemotionAndPasskeyRemovalStillQueueTheOriginalAdmin() {
        val id = random().b64()
        val account = emptyBody.set("account_id", "admin").set("added_at", joined)
            .set("role", "admin").set("person_public_key", random().b64())
        val server = emptyBody.set("server_id", "server").set("added_at", joined)
            .with("accounts" to JsonArray(listOf(account)))
        val before = initialList("phone", "Phone", joined).replaceRow("servers", server) { it.str("server_id") }
        val demoted = before.replaceRow("servers", server.with("accounts" to JsonArray(listOf(account.set("role", "user"))))) {
            it.str("server_id")
        }
        val after = demoted.with("removed" to before.value("removed").replaceRow("openers",
            emptyBody.set("id", "passkey/$id").set("at", stamp(2000))))
        val state = emptyBody.set("id", "phone").with("doc" to after)
        val pending = state.queuePasskeyRetirements(before)
        val task = pending.rows("passkey_retirements").single()
        assertEquals(id, task.str("credential"))
        assertEquals(account.str("person_public_key"), task.str("person_public_key"))
        assertEquals(pending, pending.queuePasskeyRetirements(before))
        assertTrue(state.queuePasskeyRetirements(demoted).rows("passkey_retirements").isEmpty())
    }

    @Test
    fun demotionNeedsACompleteKeyListAndNeverSendsAnAdminWrite() = runTest {
        val state = queued()
        val task = state.rows("passkey_retirements").single()
        val listed = emptyBody.with("devices" to noItems)
        val same = listed.with("person_key" to emptyBody.set("kid", task.str("person_key_id")))
        val replaced = listed.with("person_key" to emptyBody.set("kid", random(16).b64()))
        suspend fun checkListing(keys: JsonObject, status: Int = 200): Boolean {
            val route = SyncRoute(origin, "server", true, null, SyncTransport { request ->
                assertEquals("GET", request.method)
                when {
                    request.url.encodedPath.endsWith("/capability") -> SyncResponse(emptyBody.set("server_id", "server")
                        .with("signature_suites" to listOf(SYNC_PASSKEY_APPROVAL_SUITE).asStrings()), 200, null)
                    request.url.encodedPath.endsWith("/account/me") -> SyncResponse(
                        emptyBody.set("id", "admin").set("role", "user"), 200, null)
                    request.url.encodedPath.endsWith("/auth/keys") -> SyncResponse(keys, status, null)
                    else -> error("Unexpected admin operation")
                }
            })
            return settlePasskeyRetirementTask(state, task, route, { it(main) }, { error("No write") })
        }
        assertFalse(checkListing(same))
        assertFalse(checkListing(emptyBody))
        assertFalse(checkListing(listed, 206))
        assertFalse(checkListing(listed.with("person_key" to JsonNull)))
        assertFalse(checkListing(listed.with("person_key" to emptyBody.set("kid", "bad"))))
        assertFalse(checkListing(JsonObject(replaced - "devices")))
        assertTrue(checkListing(listed))
        assertTrue(checkListing(replaced))
    }

    @Test
    fun lostRetirementResponseDoesNotTriggerAnotherWrite() = runTest {
        val state = queued()
        val task = state.rows("passkey_retirements").single().captured()
        val live = route("https://live.example.org", main + ("Authorization" to "Bearer live")) { throw IOException() }
        assertFailsWith<IOException> {
            settleRetirementWithAuthority(task, live, { state }, { error("Never repeat an uncertain PUT") },
                { error("Unexpected refresh") }, { _, _, _ -> })
        }
    }
}
