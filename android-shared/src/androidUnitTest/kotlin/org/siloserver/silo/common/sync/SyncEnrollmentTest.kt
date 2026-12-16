package org.siloserver.silo.common.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

class SyncEnrollmentTest {
    private val headers = mapOf("Authorization" to "Bearer synthetic", "X-Profile-Id" to "child", "X-Profile-Token" to "other-proof")
    private val paths = mutableListOf<String>()

    private fun server(manage: Boolean, renew: Boolean = false, verified: Boolean = false, protected: Boolean = false) =
        SyncRoute("https://example.test/silo", "server", true, null, SyncTransport { call ->
            assertEquals("Bearer synthetic", call.header("Authorization"))
            val path = call.url.encodedPath.removePrefix("/silo/api/v2/")
            paths.add(path)
            if (path != "auth/keys/session") {
                assertEquals(null, call.header("X-Profile-Id"))
                assertEquals(null, call.header("X-Profile-Token"))
            }
            val body = when (path) {
                "auth/keys/session" -> emptyBody.with("manage" to JsonPrimitive(manage), "sign_in_again" to JsonPrimitive(renew),
                    "approve" to JsonPrimitive(verified))
                "profiles" -> emptyBody.with("items" to JsonArray(listOf(
                    emptyBody.set("id", "main").with("is_primary" to JsonPrimitive(true), "has_pin" to JsonPrimitive(protected)),
                )))
                "profiles/main/verify-pin" -> emptyBody.with("valid" to JsonPrimitive(true)).set("profile_token", "main-proof")
                else -> error("Unexpected call to $path")
            }
            SyncResponse(body, 200, null)
        })

    @Test
    fun renewalAndRefusalStopBeforeProfilesOrKeyCreation() = runTest {
        for (renew in listOf(true, false)) {
            val error = assertFailsWith<EnrollmentRefused> { server(false, renew).enrollmentHeaders(headers, null, null) }
            assertEquals(renew, error.signInAgain)
        }
        assertEquals(listOf("auth/keys/session", "auth/keys/session"), paths)
    }

    @Test
    fun eligibleAccountWithoutPinUsesMainProfileAndDiscardsUnrelatedProof() = runTest {
        val owner = server(true).enrollmentHeaders(headers, null, null)
        assertEquals(mapOf("Authorization" to "Bearer synthetic", "X-Profile-Id" to "main"), owner)
        assertEquals(listOf("auth/keys/session", "profiles"), paths)
        val verified = owner + ("X-Profile-Token" to "current")
        assertEquals(verified, server(true, verified = true).enrollmentHeaders(verified, null, null))
        assertEquals(3, paths.size)
    }

    @Test
    fun protectedMainNeedsItsOwnProofEvenAfterAProfileChange() = runTest {
        val route = server(true, protected = true)
        val required = assertFailsWith<EnrollmentPinRequired> { route.enrollmentHeaders(headers, "other", "1234") }
        assertEquals("main", required.profile)
        assertEquals(listOf("auth/keys/session", "profiles"), paths)
        val owner = route.enrollmentHeaders(headers, required.profile, "1234")
        assertEquals("main-proof", owner["X-Profile-Token"])
        assertEquals("main", owner["X-Profile-Id"])
        assertEquals("profiles/main/verify-pin", paths.last())
    }

    @Test
    fun disabledKeysDoNotPromptForSignInOrPin() = runTest {
        for ((state, enroll) in listOf("disabled" to true, "available" to false)) {
            val client = SyncSignIn(SyncTransport { call ->
                assertEquals("/silo/api/v2/auth/keys/capability", call.url.encodedPath)
                SyncResponse(emptyBody.set("server_id", "server").set("state", state)
                    .with("enroll" to JsonPrimitive(enroll)), 200, null)
            }, "phone")
            val error = assertFailsWith<EnrollmentRefused> { client.enrollmentCapability("https://example.test/silo", "server") }
            assertTrue(error.disabled)
            assertFalse(error.signInAgain)
        }
    }

    @Test
    fun staleProofRetriesWithOnlyTheSavedLogin() = runTest {
        val delegate = server(true)
        var attempts = 0
        val route = SyncRoute(delegate.base, delegate.serverId, true, null, SyncTransport { call ->
            if (++attempts == 1) throw SyncProblem(403, "profile_verification_required", null)
            assertEquals(null, call.header("X-Profile-Token"))
            assertEquals(null, call.header("X-Profile-Id"))
            delegate.execute(call)
        })
        val owner = route.enrollmentHeaders(headers, null, null)
        assertEquals("main", owner["X-Profile-Id"])
        assertEquals(3, attempts)
    }

    @Test
    fun renewalRequiresNewLoginForTheSameSavedAccountAndServer() {
        fun login(id: String, server: String = "s", account: String = "a", user: String = "u", verified: String = "server") =
            EnrollmentLogin(server, account, user, verified, id, "Name", "Server")
        val old = login("old")
        assertTrue(old.matches(old))
        assertFalse(old.matches(old, renewed = true))
        assertTrue(old.matches(login("new"), renewed = true))
        assertFalse(old.matches(login("new")))
        assertFalse(old.matches(login("new", account = "b"), renewed = true))
        assertFalse(old.matches(login("new", server = "different"), renewed = true))
        assertFalse(old.matches(login("new", user = "other"), renewed = true))
        assertFalse(old.matches(login("new", verified = "changed"), renewed = true))
    }
}
