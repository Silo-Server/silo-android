package org.siloserver.silo.common.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class SyncDeviceMatchTest {
    private val alex = MatchLogin("local", "a", "studio", "alex", "Alex", "https://studio.example", "first", false, false)
    private val sam = alex.copy(slot = "b", user = "sam", name = "Sam", login = "second")
    private val paired = alex.copy(slot = "c", user = "guest", name = "Guest", login = "third", shared = true)
    private val saved = listOf(alex, sam, paired)
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
    private val member = json("""{"account_id":"alex","name":"Alex","added_at":"joined","person_key":"present"}""")
    private fun state(vararg rows: JsonObject): JsonObject {
        val server = json("""{"server_id":"studio","name":"Studio","addresses":[{"url":"https://studio.example"}]}""")
            .with("accounts" to JsonArray(rows.toList()))
        val owners = json("""{"studio/alex":{"join":"joined","account":"a","server":"local","login":"first"}}""")
        return emptyBody.set("id", "phone").set("version", 12).set("record", "record")
            .with("doc" to emptyBody.with("servers" to JsonArray(listOf(server))), "accounts" to owners)
    }

    @Test
    fun restoreMissingBeforeRemovingAndNeverReplaceManualOrPairedLogins() {
        val restored = state(member, member.set("account_id", "sam"), member.set("account_id", "taylor"))
            .deviceMatch(saved, "a")
        assertEquals(listOf("alex"), restored.keep.keys.map { it.accountId })
        assertEquals(listOf(AccountAccess.SignIn, AccountAccess.Waiting), restored.add.values.toList())
        assertFalse(SyncDeviceMatch(restored).summary.canRemove)
        val missing = state(member.set("added_at", "rejoined")).deviceMatch(saved, "a")
        assertEquals(AccountAccess.SignIn, missing.add.values.single())
        assertFalse(SyncDeviceMatch(missing).summary.canRemove)
        assertTrue(state(member.set("account_id", "guest")).deviceMatch(saved, "a").blocked)
        assertTrue(state(member).deviceMatch(saved + alex.copy(slot = "alias"), "a").blocked)
        assertTrue(state(member).deviceMatch(saved + sam.copy(slot = "legacy", verified = null), "a").blocked)
        assertTrue(state(member).deviceMatch(saved + sam.copy(slot = "unknown", user = null), "a").blocked)
    }

    @Test
    fun confirmationRejectsEmptyOfflineChangedOrReplacedSessions() = runTest {
        val state = state(member)
        val plan = state.deviceMatch(saved, "a")
        val empty = state().deviceMatch(saved, "a")
        assertFalse(SyncDeviceMatch(empty).summary.canRemove)
        for (flag in listOf("unavailable", "pending_recovery", "pending_delete", "creating")) {
            assertFailsWith<SyncReviewChanged> { state.set(flag, 1).deviceMatch(saved, "a") }
        }
        val signOut: ReviewedSignOut = { _, _, _, recheck -> recheck(); error("removed a changed login") }
        assertFailsWith<IOException> { plan.removeExtras({ throw IOException() }, { _, _ -> error("switched") }, signOut) }
        for (changed in listOf(empty, plan.copy(version = 13), plan.copy(record = "other"),
            state.deviceMatch(listOf(alex, sam.copy(login = "later"), paired), "a"),
            state.deviceMatch(listOf(alex.copy(login = "later"), sam, paired), "a"),
            state.deviceMatch(saved, "b"), state.deviceMatch(saved + sam.copy(slot = "new"), "a"))) {
            var reads = 0
            assertFailsWith<SyncReviewChanged> {
                plan.removeExtras({ if (reads++ == 0) plan else changed }, { _, _ -> error("switched") }, signOut)
            }
        }
    }

    @Test
    fun retainViewerAndSharedPairingsAndSwitchOnlyWhenTheViewerIsLeaving() = runTest {
        for (active in listOf("a", "b", "c")) {
            val plan = state(member).deviceMatch(saved, active)
            assertTrue(SyncDeviceMatch(plan).summary.canRemove)
            var current = active
            val removed = mutableListOf<String>()
            plan.removeExtras({ state(member).deviceMatch(saved, current) }, { server, slot ->
                assertEquals("b", current)
                assertEquals("local", server)
                current = slot
            }) { _, slot, login, recheck ->
                recheck()
                assertEquals("second", login)
                removed.add(slot)
            }
            assertEquals(listOf("b"), removed)
            assertEquals(if (active == "b") "a" else active, current)
        }
    }

    @Test
    fun profileChoiceDistinguishesUnchosenFromExplicitSeparation() {
        val doc = state(member, member.set("account_id", "sam").with("uses_profiles" to kotlinx.serialization.json.JsonPrimitive(false)),
            member.set("account_id", "pat").with("uses_profiles" to kotlinx.serialization.json.JsonPrimitive(true))).book()
        assertEquals(mapOf("sam" to false, "pat" to true), doc.profileSharing(doc.members()).mapKeys { it.key.accountId })
    }
}
