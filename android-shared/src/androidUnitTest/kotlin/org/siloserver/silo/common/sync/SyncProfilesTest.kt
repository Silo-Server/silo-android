package org.siloserver.silo.common.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import okio.Buffer

class SyncProfilesTest {
    private val target = SyncAccount("server", "1", "Home", "Sam")
    private val main = "67ff1ad0-eba8-477d-8610-b76612b2beb2"
    private val kid = "67ff1ad0-eba8-477d-8610-b76612b2beb3"
    private fun json(text: String) = text.encodeToByteArray().json()
    private val sam = json("""{"id":"3","is_primary":true,"name":"Sam","has_pin":false}""")
    private val alex = json("""{"id":"4","is_primary":false,"name":"Alex","has_pin":false}""")
    private val inactive = json("""{"version":0,"participating":false,"max_profiles":2,"local_only":[$sam,$alex],"items":[],"edits_token":""}""")
    private val shared = json("""{"sync_id":"$main","name":"Sam","picture":"","is_child":false,"pin":{"keep":true},
        "max_advisory_age":null,"require_advisory_age":false,"max_content_rating":"","requests_blocked":false,
        "settings":{"theme":"12345678901234567890","library":"4","reset":""}}""")
    private val child = shared.set("sync_id", kid).set("name", "Alex").with("is_child" to JsonPrimitive(true))
    private val both = json("""{"version":1,"participating":true,"max_profiles":2,"local_only":[],"edits_token":"",
        "items":[{"sync_id":"$main","id":"3","name":"Sam","has_pin":false},{"sync_id":"$kid","id":"4","name":"Alex","has_pin":false}]}""")
    private val enabled = json("""{"uses_profiles":true,"profile_matches":{"$main":"3","$kid":"4"},"profile_base_version":1}""")

    private fun state(choice: JsonObject = enabled, items: List<JsonObject> = listOf(shared, child), version: Long = 2): JsonObject {
        val doc = initialList("device", "test", stamp()).with(
            "servers" to json("""{"rows":[{"server_id":"server","name":"Home","addresses":[{"url":"https://home.test"}],
              "accounts":[${choice.set("account_id","1").set("name","Sam")},{"account_id":"2","uses_profiles":false}]}]}""").getValue("rows"),
            "profiles" to emptyBody.set("version", version).set("main", main).with("items" to JsonArray(items)),
        )
        return emptyBody.set("id", "device").with("doc" to doc)
    }

    private inner class Fake(var held: JsonObject) : RecordVault, SyncTransport {
        var saved = emptyBody
        val writes = mutableListOf<JsonObject>()
        var reads = 0
        var failPut = false
        var offline = false
        var capable = true
        val sync = SyncProfiles(this, SyncStore(this, this, "test", "https://store.test")) {
            require(it == target)
            if (offline) return@SyncProfiles null
            "https://home.test" to mapOf("Authorization" to "Bearer test")
        }

        override fun write(doc: JsonObject) { saved = doc }
        override fun lockAppKey(item: String) = error("unexpected")
        override fun newWrapKey() = error("unexpected")
        override fun wrapKey(info: JsonObject) = error("unexpected")

        override suspend fun execute(request: Request): SyncResponse {
            reads++
            val body = when (request.url.encodedPath.removePrefix("/api/v2")) {
                "/system/identity" -> json("""{"server_id":"server"}""")
                "/auth/keys/capability" -> json("""{"server_id":"server","profile_set_v2":$capable}""")
                "/settings/contract" -> json("""{"definitions":[{"key":"library","server_local":true}]}""")
                "/profiles/4/verify-pin" -> {
                    val code = Buffer().also { requireNotNull(request.body).writeTo(it) }.readByteArray().json().str("pin")
                    json("""{"valid":${code == "9876"},"profile_token":"verified"}""")
                }
                "/profiles" -> json("""{"items":[$sam,$alex]}""")
                "/profiles/set" -> if (request.method == "GET") {
                    held
                } else {
                    require(request.header("X-Profile-Id") == "3")
                    val change = Buffer().also { requireNotNull(request.body).writeTo(it) }.readByteArray().json()
                    writes.add(change)
                    if (failPut) throw IOException()
                    val set = change.value("set")
                    val members = set.objects("selected").mapIndexed { index, p ->
                        p.set("id", (3 + index).toString()).with("has_pin" to JsonPrimitive("set" in p.value("pin")))
                    }
                    val rows = JsonArray(members)
                    held = held.set("version", set.number("version")).set("edits_token", "").with("items" to rows,
                        "participating" to JsonPrimitive(members.isNotEmpty()), "local_only" to if (members.isEmpty()) inactive.getValue("local_only") else noItems)
                    emptyBody.set("version", set.number("version")).with("profiles" to rows)
                }
                else -> error("unexpected")
            }
            return SyncResponse(body, 200, null)
        }
    }

    @Test
    fun consentAndCapabilityGateAllAutomaticAccess() = runBlocking {
        val fake = Fake(inactive)
        for (choice in listOf(emptyBody, json("""{"uses_profiles":false}"""))) fake.sync.refresh(state(choice))
        assertEquals(0, fake.reads)
        fake.capable = false
        fake.sync.refresh(state())
        assertTrue(fake.writes.isEmpty())
    }

    @Test
    fun reviewPairsMainAndImportsOnlyExplicitLocalChoices() = runBlocking {
        val fake = Fake(inactive)
        val start = state(emptyBody, emptyList(), 0)
        val review = fake.sync.review(start, target)
        fake.held = inactive.set("max_profiles", 1)
        val choice = ProfileChoice(setOf("3"), emptyMap(), setOf("4"), pins = mapOf("4" to "0123"))
        assertFails { fake.sync.apply(start, review, choice) }
        assertTrue(fake.writes.isEmpty())
        fake.held = inactive
        fake.sync.apply(start, review, choice)
        val body = fake.writes.single()
        assertEquals("join", body.value("set").str("intent"))
        assertEquals("4", body.objects("pairs").single().str("local_id"))
        assertEquals("0123", body.value("set").objects("selected").last().value("pin").str("set"))
        assertFalse(SyncProfiles.pending(fake.saved.book()))
    }

    @Test
    fun capacityCountsRetainedProfilesAndSettingsKeepExactNumbers() {
        val choice = enabled.set("profile_base_version", 0)
        val body = profileBody(state(choice).book(), target, inactive, setOf("library"))
        val item = body.value("set").objects("selected").first()
        assertEquals("""{"theme":12345678901234567890}""", item.value("settings").toString())
        assertEquals("""["reset"]""", item["settings_reset"].toString())
        val unmatched = choice.with("profile_matches" to emptyBody.set(main, "3"))
        assertFails { profileBody(state(unmatched).book(), target, inactive, emptySet()) }
        val subset = unmatched.with("profile_selection" to JsonArray(listOf(JsonPrimitive(main))))
        val selected = profileBody(state(subset).book(), target, inactive.set("max_profiles", 1), emptySet()).value("set")
        assertEquals(1, selected.objects("selected").size)
        assertFalse("delete_ids" in selected || "items" in selected)
    }

    @Test
    fun detachAndDeselectNeverAuthorizeErasure() = runBlocking {
        val fake = Fake(both)
        val start = state(version = 1)
        val review = fake.sync.review(start, target)
        fake.sync.apply(start, review, ProfileChoice(setOf(main), emptyMap(), emptySet()))
        fake.sync.separate(fake.saved, target, null)
        assertEquals(listOf("update", "detach"), fake.writes.map { it.value("set").str("intent") })
        assertTrue(fake.writes.all { "delete_ids" !in it.value("set") })
        assertTrue(fake.writes.last().value("set").objects("selected").isEmpty())
        assertEquals(2, fake.saved.book().value("profiles").objects("items").size)
    }

    @Test
    fun deletionIsFencedByNameScopeAndOriginalLocalIdAcrossFailures() = runBlocking {
        val fake = Fake(both)
        val start = state(version = 1)
        assertFails { fake.sync.deletion(start, main) }
        val review = fake.sync.deletion(start, kid)
        assertEquals(1, review.accounts.size)
        assertFails { fake.sync.delete(start, review, target, "alex", null) }
        val changed = both.with("items" to JsonArray(listOf(both.objects("items")[0], both.objects("items")[1].set("id", "9"))))
        fake.held = changed
        assertFails { fake.sync.delete(start, review, target, "Alex", null) }
        assertTrue(fake.writes.isEmpty())
        fake.held = both
        fake.failPut = true
        fake.sync.delete(start, review, target, "Alex", null)
        assertTrue(SyncProfiles.pending(fake.saved.book()))
        fake.held = changed
        fake.failPut = false
        fake.sync.refresh(fake.saved)
        assertEquals(1, fake.writes.size)
        fake.held = both
        fake.sync.refresh(fake.saved)
        assertEquals(2, fake.writes.size)
        assertEquals(fake.writes.first(), fake.writes.last())
        assertEquals("""["$kid"]""", fake.writes.last().value("set")["delete_ids"].toString())
        assertFalse(SyncProfiles.pending(fake.saved.book()))
    }

    @Test
    fun backgroundWakeTargetsOneServerAndRequiresVerifiedPinBeforeSharing() = runBlocking {
        val updated = both.objects("items").last().with("has_pin" to JsonPrimitive(true),
            "changed_here" to JsonArray(listOf(json("""{"field":"pin","by":"account"}"""))))
        val fake = Fake(both.with("items" to JsonArray(listOf(both.objects("items").first(), updated))).set("edits_token", "review"))
        val start = state(version = 1)
        fake.sync.refresh(start, wakeServer = "other")
        assertEquals(0, fake.reads)
        fake.sync.refresh(start, wakeServer = "server")
        assertTrue(fake.reads > 0)
        assertTrue(fake.writes.isEmpty())
        val review = fake.sync.review(start, target)
        assertEquals(setOf(target), fake.sync.needsReview)
        fun choice(pin: String) = ProfileChoice(setOf(main, kid), emptyMap(), emptySet(), pins = mapOf(kid to pin), acceptChanges = true)
        assertFails { fake.sync.apply(start, review, choice("1234")) }
        assertTrue(fake.writes.isEmpty())
        fake.sync.apply(start, review, choice("9876"))
        val body = fake.writes.single()
        assertEquals("review", body.str("edits_seen"))
        assertEquals("9876", body.value("set").objects("selected").last().value("pin").str("set"))
    }

    @Test
    fun accountRenameTravelsAndOwnerChangesStayLocal() = runBlocking {
        val changed = both.objects("items").last().set("name", "Sky").with(
            "changed_here" to json("""{"fields":[{"field":"name","by":"account"},{"field":"is_child","by":"owner"}]}""").getValue("fields"),
            "is_child" to JsonPrimitive(false))
        val fake = Fake(both.with("items" to JsonArray(listOf(both.objects("items").first(), changed))).set("edits_token", "edit"))
        val next = fake.sync.refresh(state(version = 1))
        val saved = next.book().value("profiles").objects("items").last()
        assertEquals("Sky", saved.str("name"))
        assertEquals(JsonPrimitive(true), saved["is_child"])
        assertEquals("edit", fake.writes.single().str("edits_seen"))
    }

    @Test
    fun pickerGroupsBySharedIdAndLeavesAnOptedOutAccountsGridAlone() {
        val doc = state().book()
        val faces = doc.profileFaces("server", "1")
        assertEquals(listOf(main, kid), faces.map { it.id })
        assertEquals(mapOf(target to "4"), faces.last().members)
        assertTrue(doc.profileFaces("server", "2").isEmpty())
        val server = requireNotNull(doc.server("server"))
        val second = enabled.set("account_id", "2").set("name", "Sam")
            .with("profile_matches" to emptyBody.set(main, "5").set(kid, "6"),
                "profile_selection" to JsonArray(listOf(JsonPrimitive(main))))
        val two = doc.with("servers" to JsonArray(listOf(server.replaceRow("accounts", second) { it.str("account_id") })))
        val grouped = two.profileFaces("server", "1")
        assertEquals(2, grouped.size)
        assertEquals(setOf("3", "5"), grouped.first().members.values.toSet())
        assertEquals(mapOf(target to "4"), grouped.last().members)
    }

    @Test
    fun pickerChecksTheDestinationMembershipAndItsOwnPin() = runBlocking {
        val member = both.objects("items").last().with("has_pin" to JsonPrimitive(true))
        val fake = Fake(both.with("items" to JsonArray(listOf(both.objects("items").first(), member))))
        val doc = state().book()
        assertEquals(null, fake.sync.access(doc, target, kid, "3", "9876"))
        assertEquals(null, fake.sync.access(doc, target, kid, "4", null))
        assertFails { fake.sync.access(doc, target, kid, "4", "1234") }
        assertEquals("verified", fake.sync.access(doc, target, kid, "4", "9876")?.token)
    }

    @Test
    fun interruptedApprovalRetriesOnlyTheReviewedSnapshot() = runBlocking {
        val changed = both.objects("items").last().with("max_advisory_age" to JsonPrimitive(12),
            "changed_here" to JsonArray(listOf(json("""{"field":"max_advisory_age","by":"account"}"""))))
        val initial = both.with("items" to JsonArray(listOf(both.objects("items").first(), changed))).set("edits_token", "first")
        val fake = Fake(initial)
        val start = state(version = 1)
        val review = fake.sync.review(start, target)
        fake.failPut = true
        val choice = ProfileChoice(setOf(main, kid), emptyMap(), emptySet(), acceptChanges = true)
        assertFails { fake.sync.apply(start, review, choice) }
        val pending = fake.saved
        assertEquals(listOf(target), SyncProfiles.pendingProfiles(pending.book()))
        fake.failPut = false
        fake.held = initial.set("edits_token", "other")
        fake.sync.refresh(pending)
        assertEquals(1, fake.writes.size)
        fake.held = initial
        fake.sync.refresh(pending)
        assertEquals(2, fake.writes.size)
        assertEquals(fake.writes.first(), fake.writes.last())
        assertFalse(SyncProfiles.pending(fake.saved.book()))
    }

    @Test
    fun websiteDeletionRequiresScopeReviewAndAcknowledgesWithoutDeletingTwice() = runBlocking {
        val held = both.with("items" to JsonArray(both.objects("items").take(1)),
            "deleted_here" to JsonArray(listOf(json("""{"sync_id":"$kid","by":"account"}""")))).set("edits_token", "deleted")
        val fake = Fake(held)
        val start = state(version = 1)
        fake.sync.refresh(start)
        assertTrue(fake.writes.isEmpty())
        val review = fake.sync.deletion(start, kid)
        assertTrue(review.accounts.single().deleted)
        fake.sync.delete(start, review, target, "Alex", null)
        val ack = fake.writes.single()
        assertEquals("deleted", ack.str("edits_seen"))
        assertFalse("delete_ids" in ack.value("set"))
        assertFalse(SyncProfiles.pending(fake.saved.book()))
    }

    @Test
    fun offlineDetachDoesNotAuthorizeDisconnectingANewerMembership() = runBlocking {
        val fake = Fake(both)
        val start = state(version = 1)
        fake.offline = true
        assertTrue(fake.sync.review(start, target).offline)
        fake.sync.separate(start, target, null)
        assertTrue(SyncProfiles.pending(fake.saved.book()))
        fake.offline = false
        fake.held = both.set("version", 2)
        fake.sync.refresh(fake.saved)
        assertTrue(fake.writes.isEmpty())
        fake.held = both
        fake.sync.refresh(fake.saved)
        assertEquals("detach", fake.writes.single().value("set").str("intent"))
        assertFalse(SyncProfiles.pending(fake.saved.book()))
    }

    @Test
    fun aRecoveredProtectedProfileNeedsVerifiedDigitsBeforeGoingToANewServer() = runBlocking<Unit> {
        val member = both.objects("items").last().with("has_pin" to JsonPrimitive(true))
        val fake = Fake(both.with("items" to JsonArray(listOf(both.objects("items").first(), member))))
        val start = state(emptyBody, emptyList(), 0)
        val review = fake.sync.review(start, target)
        fun choice(pin: String?) = ProfileChoice(setOf(main, kid), emptyMap(), emptySet(),
            pins = if (pin != null) mapOf(kid to pin) else emptyMap())
        assertFails { fake.sync.apply(start, review, choice("0001")) }
        fake.sync.apply(start, review, choice(null))
        val recovered = fake.saved.book().value("profiles").objects("items").last()
        assertEquals(JsonPrimitive(true), recovered["pin_recovery_required"])
        val newHome = state(enabled.set("profile_base_version", 0), listOf(shared, recovered)).book()
        assertFails { profileBody(newHome, target, inactive, emptySet()) }
    }
}
