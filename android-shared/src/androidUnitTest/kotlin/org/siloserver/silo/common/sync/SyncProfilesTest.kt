package org.siloserver.silo.common.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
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
    private val metadata = """"picture":"sha256:${"b".repeat(64)}","is_child":false,"max_content_rating":"",
        "max_advisory_age":null,"require_advisory_age":false,"requests_blocked":false,"settings":{"theme":3}"""
    private val sam = json("""{"id":"3","is_primary":true,"name":"Sam","has_pin":false,$metadata}""")
    private val alex = json("""{"id":"4","is_primary":false,"name":"Alex","has_pin":false,$metadata}""")
    private val inactive = json("""{"version":0,"participating":false,"max_profiles":2,"local_only":[$sam,$alex],"items":[],"edits_token":""}""")
    private val shared = json("""{"sync_id":"$main","name":"Sam","picture":"","is_child":false,"pin":{"clear":true},
        "max_advisory_age":null,"require_advisory_age":false,"max_content_rating":"","requests_blocked":false,
        "settings":{"theme":"12345678901234567890","library":"4","reset":""}}""")
    private val child = shared.set("sync_id", kid).set("name", "Alex").with("is_child" to JsonPrimitive(true))
    private val both = json("""{"version":1,"participating":true,"max_profiles":2,"local_only":[],"edits_token":"",
        "items":[{"sync_id":"$main","id":"3","name":"Sam","has_pin":false},{"sync_id":"$kid","id":"4","name":"Alex","has_pin":false}]}""")
    private val enabled = json("""{"uses_profiles":true,"profile_matches":{"$main":"3","$kid":"4"},"profile_base_version":1}""")

    private fun state(choice: JsonObject = enabled, items: List<JsonObject> = listOf(shared, child), version: Long = 2): JsonObject {
        val doc = initialList("device", "test", stamp()).with(
            "servers" to json("""{"rows":[{"server_id":"server","name":"Home","addresses":[{"url":"https://home.test","seen_at":"2026-01-01T00:00:00.000Z"}],
              "accounts":[${choice.set("account_id","1").set("name","Sam")},{"account_id":"2","uses_profiles":false}]}]}""").getValue("rows"),
            "profiles" to emptyBody.set("version", version).set("main", main).with("items" to JsonArray(items)),
        )
        return emptyBody.set("id", "device").with("doc" to doc)
    }

    private inner class Fake(var held: JsonObject) : RecordVault, SyncTransport {
        var saved = emptyBody
        val writes = mutableListOf<JsonObject>()
        val patches = mutableListOf<JsonObject>()
        var second: Fake? = null
        var third: Fake? = null
        var staleDestination = false
        var staleList = false
        var reads = 0
        var profileTag: String? = null
        val profileConditions = mutableListOf<String?>()
        var failPut = false
        var offline = false
        var capable = true
        val sync = SyncProfiles(this, SyncStore(this, this, "test", "https://store.test")) {
            if (it.serverId == "second" && second != null) return@SyncProfiles "https://other.test" to mapOf("Authorization" to "Bearer other")
            if (it.serverId == "third" && third != null) return@SyncProfiles "https://third.test" to mapOf("Authorization" to "Bearer third")
            require(it == target)
            if (offline) return@SyncProfiles null
            "https://home.test" to mapOf("Authorization" to "Bearer test")
        }

        override fun write(doc: JsonObject) {
            if (staleList) throw SyncProblem(412, null, null)
            saved = doc
        }
        override fun lockAppKey(item: String) = error("unexpected")
        override fun newWrapKey() = error("unexpected")
        override fun wrapKey(info: JsonObject) = error("unexpected")

        override suspend fun execute(request: Request): SyncResponse {
            if (request.url.host == "other.test" && second != null) return requireNotNull(second).execute(request)
            if (request.url.host == "third.test" && third != null) return requireNotNull(third).execute(request)
            val serverId = when (request.url.host) {
                "other.test" -> "second"
                "third.test" -> "third"
                else -> "server"
            }
            reads++
            val body = when (request.url.encodedPath.removePrefix("/api/v2")) {
                "/system/identity" -> json("""{"server_id":"$serverId"}""")
                "/auth/keys/capability" -> json("""{"server_id":"$serverId","profile_set_v2":$capable}""")
                "/settings/contract" -> json("""{"definitions":[{"key":"library","server_local":true}]}""")
                "/user/libraries" -> json("""{"items":[{"id":"17","name":"Family"}]}""")
                "/profiles/4" -> {
                    require(request.method == "PATCH" && request.header("X-Profile-Id") == "3")
                    patches.add(Buffer().also { requireNotNull(request.body).writeTo(it) }.readByteArray().json())
                    emptyBody
                }
                "/profiles/3/verify-pin", "/profiles/4/verify-pin" -> {
                    val code = Buffer().also { requireNotNull(request.body).writeTo(it) }.readByteArray().json().str("pin")
                    json("""{"valid":${code == "9876"},"profile_token":"verified"}""")
                }
                "/profiles" -> json("""{"items":[$sam,$alex]}""")
                "/profiles/set" -> if (request.method == "GET") {
                    profileConditions += request.header("If-None-Match")
                    return SyncResponse(held, 200, profileTag)
                } else {
                    require(request.header("X-Profile-Id") == "3")
                    if (held.objects("items").firstOrNull()?.get("has_pin") == JsonPrimitive(true)) {
                        require(request.header("X-Profile-Token") == "verified")
                    }
                    val change = Buffer().also { requireNotNull(request.body).writeTo(it) }.readByteArray().json()
                    writes.add(change)
                    if (failPut) throw IOException()
                    if (staleDestination) throw SyncProblem(412, null, null)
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

    private suspend fun Fake.enroll(state: JsonObject, retry: Boolean = false, pin: String? = null) =
        sync.enroll(state, target, syncProfiles = true, retry = retry, pin = pin) {}

    @Test
    fun enrollmentSeedsPrimaryAndImportsEachLocalOnceAtCapacity() = runBlocking {
        val restricted = alex.with("is_child" to JsonPrimitive(true), "requests_blocked" to JsonPrimitive(true),
            "settings" to json("""{"theme":3,"library":4}"""))
        val service = Fake(inactive.with("local_only" to JsonArray(listOf(sam, restricted))))
        val start = state(emptyBody, emptyList(), 0)
        assertEquals(EnrollmentProfileOutcome.Synced, service.enroll(start))
        val selected = service.writes.single().value("set").objects("selected")
        assertEquals(listOf("Sam", "Alex"), selected.map { it.str("name") })
        assertEquals(JsonPrimitive(true), selected.last()["is_child"])
        assertEquals(JsonPrimitive(true), selected.last()["requests_blocked"])
        assertEquals(json("""{"theme":3}"""), selected.last().value("settings"))
        assertTrue(start.book().value("profiles").objects("items").isEmpty())
        assertFalse(SyncProfiles.pending(service.saved.book()))
    }

    @Test
    fun enrollmentMatchesExactNamesAndAsksAboutCollisionsOrCapacity() = runBlocking {
        val start = state(emptyBody, listOf(shared, child.with("is_child" to JsonPrimitive(false))))
        val exact = Fake(inactive)
        assertEquals(EnrollmentProfileOutcome.Synced, exact.enroll(start))
        assertEquals("4", exact.writes.single().objects("pairs").single().str("local_id"))
        for (held in listOf(
            inactive.with("local_only" to JsonArray(listOf(sam, alex.set("name", "ALEX")))),
            inactive.set("max_profiles", 1).with("local_only" to JsonArray(listOf(sam))),
        )) {
            val service = Fake(held)
            assertEquals(EnrollmentProfileOutcome.ReviewRequired, service.enroll(start))
            assertTrue(service.saved.isEmpty() && service.writes.isEmpty())
        }
    }

    @Test
    fun enrollmentRejectsIncompleteSummariesDeletionAndSensitiveEdits() = runBlocking {
        val start = state(emptyBody, emptyList(), 0)
        val old = Fake(inactive.with("local_only" to JsonArray(listOf(sam, JsonObject(alex - "max_advisory_age")))))
        assertEquals(EnrollmentProfileOutcome.Unsupported, old.enroll(start))
        val incapable = Fake(inactive).apply { capable = false }
        assertEquals(EnrollmentProfileOutcome.Unsupported, incapable.enroll(start))
        val deletion = inactive.with("deleted_here" to JsonArray(listOf(json("""{"by":"account","sync_id":"$kid"}"""))))
        val changed = sam.set("sync_id", main).with("changed_here" to JsonArray(listOf(json("""{"by":"account","field":"is_child"}"""))))
        for (held in listOf(deletion, both.with("items" to JsonArray(listOf(changed))))) {
            val service = Fake(held)
            assertEquals(EnrollmentProfileOutcome.ReviewRequired, service.enroll(start))
            assertTrue(service.saved.isEmpty() && service.writes.isEmpty())
        }
    }

    @Test
    fun enrollmentChecksEveryRestrictionAgainstDestinationAndPriorSharedValue() = runBlocking {
        for ((field, value) in json("""{"is_child":true,"requests_blocked":true,"require_advisory_age":true,
            "max_advisory_age":10,"max_content_rating":"PG"}""")) {
            val local = Fake(inactive.with("local_only" to JsonArray(listOf(sam.with(field to value)))))
            assertEquals(EnrollmentProfileOutcome.ReviewRequired, local.enroll(state(emptyBody, listOf(shared))), field)
            val recovered = Fake(both.set("version", 3).with("items" to JsonArray(listOf(sam.set("sync_id", main)))))
            assertEquals(EnrollmentProfileOutcome.ReviewRequired,
                recovered.enroll(state(emptyBody, listOf(shared.with(field to value)))), field)
            assertTrue(local.saved.isEmpty() && recovered.saved.isEmpty())
        }
    }

    @Test
    fun enrollmentRequiresReviewAndVerificationForProtectedPrimary() = runBlocking {
        val protectedMain = sam.with("has_pin" to JsonPrimitive(true))
        val service = Fake(inactive.with("local_only" to JsonArray(listOf(protectedMain))))
        val start = state(emptyBody, emptyList(), 0)
        assertEquals(EnrollmentProfileOutcome.ReviewRequired, service.enroll(start, pin = "9876"))
        assertEquals(EnrollmentProfileOutcome.ReviewRequired, service.enroll(state(emptyBody, listOf(shared))))
        val draft = service.sync.enrollmentReview(start, target) {}
        fun choice(pin: String) = ProfileChoice(setOf("3"), emptyMap(), emptySet(), pin)
        assertEquals(EnrollmentProfileOutcome.RequiresPin, service.sync.applyEnrollment(start, draft, choice("0000")) {})
        assertTrue(service.saved.isEmpty())
        assertEquals(EnrollmentProfileOutcome.Synced, service.sync.applyEnrollment(start, draft, choice("9876")) {})
        assertEquals("9876", service.writes.single().value("set").objects("selected").single().value("pin").str("set"))
    }

    @Test
    fun enrollmentReviewAppliesChosenLimitsOnlyToTheSelectedSecondaryProfile() = runBlocking {
        val service = Fake(inactive)
        val start = state(emptyBody)
        val draft = service.sync.enrollmentReview(start, target) {}
        val edit = ProfileRestrictionEdit(child = true, requestsBlocked = true, maximumRating = "PG")
        val choice = ProfileChoice(setOf(main, kid), mapOf(kid to "4"), emptySet(), restrictions = mapOf(kid to edit))
        assertEquals(EnrollmentProfileOutcome.Synced, service.sync.applyEnrollment(start, draft, choice) {})
        val selected = service.writes.single().value("set").objects("selected")
        assertEquals(JsonPrimitive(false), selected.first()["requests_blocked"])
        assertEquals(JsonPrimitive(true), selected.last()["requests_blocked"])
        assertEquals(JsonPrimitive(true), selected.last()["is_child"])
        assertEquals("PG", selected.last().str("max_content_rating"))
    }

    @Test
    fun enrollmentPreservesConsentAndRejectsChangedReviewOrLogin() = runBlocking {
        val service = Fake(inactive)
        val start = state(emptyBody, emptyList(), 0)
        assertEquals(EnrollmentProfileOutcome.Separate, service.sync.enroll(start, target, false, false, null) {})
        assertEquals(EnrollmentProfileOutcome.Separate, service.enroll(service.saved, retry = true))
        assertEquals(EnrollmentProfileOutcome.Synced, service.enroll(state()))
        assertEquals(0, service.reads)
        val draft = service.sync.enrollmentReview(start, target) {}
        val replaced = state(emptyBody.set("added_at", stamp()), emptyList(), 0)
        val choice = ProfileChoice(setOf("3"), emptyMap(), emptySet())
        assertEquals(EnrollmentProfileOutcome.ReviewRequired, service.sync.applyEnrollment(replaced, draft, choice) {})
        val previous = service.saved
        assertFailsWith<SyncReviewChanged> {
            service.sync.enroll(start, target, true, false, null) {
                if (service.profileConditions.size > 1) throw SyncReviewChanged()
            }
        }
        assertEquals(previous, service.saved)
        assertTrue(service.writes.isEmpty())
    }

    @Test
    fun enrollmentRetriesOnlyCommittedDestinationAndReportsOutstandingLibraries() = runBlocking {
        val service = Fake(both).apply { second = Fake(both); failPut = true }
        val start = twoAccounts(state())
        assertEquals(EnrollmentProfileOutcome.Unavailable, service.enroll(start, retry = true))
        service.failPut = false
        assertEquals(EnrollmentProfileOutcome.Synced, service.enroll(start, retry = true))
        assertEquals(service.writes.first(), service.writes.last())
        assertEquals(0, requireNotNull(service.second).reads)
        val profiles = service.held.objects("items")
        service.held = service.held.with("items" to JsonArray(listOf(profiles.first(),
            profiles.last().with("awaiting_libraries" to JsonPrimitive(true)))))
        assertEquals(EnrollmentProfileOutcome.AwaitingLibraries, service.enroll(service.saved, retry = true))
        assertEquals(2, service.writes.size)
    }

    @Test
    fun enrollmentRetriesFailedFirstDeliveryWithoutRepeatingConsent() = runBlocking {
        val service = Fake(inactive).apply { failPut = true }
        assertEquals(EnrollmentProfileOutcome.Unavailable, service.enroll(state(emptyBody, emptyList(), 0)))
        val pending = service.saved
        assertTrue(SyncProfiles.pending(pending.book()))
        service.failPut = false
        assertEquals(EnrollmentProfileOutcome.Synced, service.enroll(pending, retry = true))
        assertEquals(service.writes.first(), service.writes.last())
        assertFalse(SyncProfiles.pending(service.saved.book()))
    }

    @Test
    fun retryingDepartureEvictsOnlyThePriorJoinsProfileCache() = runBlocking {
        val service = Fake(both)
        val before = state(enabled.set("added_at", stamp(1_000)))
        val after = state(enabled.set("added_at", stamp(3_000)))
        service.profileTag = "original"
        service.sync.review(before, target)
        service.profileTag = "replacement"
        service.sync.review(after, target)
        service.sync.forgetSession(target.serverId, target.accountId, stamp(1_000))
        service.sync.review(after, target)
        service.sync.review(before, target)
        assertEquals(listOf(null, null, "replacement", null), service.profileConditions)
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
        val imported = body.value("set").objects("selected").first()
        assertEquals("sha256:" + "b".repeat(64), imported.str("picture"))
        assertEquals(JsonPrimitive(3), imported.value("settings")["theme"])
        assertEquals(JsonPrimitive(true), imported.value("pin")["clear"])
        assertEquals("4", body.objects("pairs").single().str("local_id"))
        assertEquals("0123", body.value("set").objects("selected").last().value("pin").str("set"))
        assertFalse(SyncProfiles.pending(fake.saved.book()))
    }

    @Test
    fun incompleteLocalSummaryCannotResetAnExistingPictureOrRestrictions() = runBlocking {
        val fake = Fake(inactive.with("local_only" to JsonArray(listOf(JsonObject(sam - "picture"), alex))))
        val initial = state(emptyBody, emptyList(), 0)
        val review = fake.sync.review(initial, target)
        assertFails { fake.sync.apply(initial, review, ProfileChoice(setOf("3"), emptyMap(), emptySet())) }
        assertTrue(fake.saved.isEmpty() && fake.writes.isEmpty())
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
    fun decliningAWebPinRestoresTheSharedPinEvenWithDigitsStillInTheForm() = runBlocking {
        val updated = both.objects("items").last().with("has_pin" to JsonPrimitive(true),
            "changed_here" to JsonArray(listOf(json("""{"field":"pin","by":"account"}"""))))
        val fake = Fake(both.with("items" to JsonArray(listOf(both.objects("items").first(), updated))).set("edits_token", "review"))
        val saved = child.with("pin" to json("""{"set":"3456"}"""))
        val initial = state(items = listOf(shared, saved), version = 1)
        val choice = ProfileChoice(setOf(main, kid), emptyMap(), emptySet(), pins = mapOf(kid to "9876"), acceptChanges = false)
        fake.sync.apply(initial, fake.sync.review(initial, target), choice)
        assertEquals("3456", fake.writes.single().value("set").objects("selected").last().value("pin").str("set"))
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

    @Test
    fun legacyUnknownPinAndExistingLocalPinRequireDeliberateResolution() = runBlocking {
        val initial = state(emptyBody)
        val old = child.with("pin" to json("""{"keep":true}"""))
        val next = state(enabled.set("profile_base_version", 0), listOf(shared, old)).book()
        assertFails { profileBody(next, target, inactive, emptySet()) }
        val protected = alex.with("has_pin" to JsonPrimitive(true))
        val fake = Fake(inactive.with("local_only" to JsonArray(listOf(sam, protected))))
        val review = fake.sync.review(initial, target)
        val selected = setOf(main, kid)
        val matches = mapOf(kid to "4")
        assertFails { fake.sync.apply(initial, review, ProfileChoice(selected, matches, emptySet())) }
        assertTrue(fake.writes.isEmpty())
        fake.sync.apply(initial, review, ProfileChoice(selected, matches, emptySet(), clearPins = setOf(kid)))
        val sent = fake.writes.single().value("set").objects("selected").last()
        assertEquals(JsonPrimitive(true), sent.value("pin")["clear"])
    }

    @Test
    fun newerRecoverySourceWinsDespiteArtificialVersionBumps() = runBlocking {
        val first = child.set("recovered_version", 3)
        val initial = state(emptyBody, listOf(shared, first), 15)
        val current = both.objects("items").last().set("name", "June").set("max_content_rating", "PG")
            .with("has_pin" to JsonPrimitive(true))
        val fake = Fake(both.set("version", 9).with("items" to JsonArray(listOf(both.objects("items").first(), current))))
        val review = fake.sync.review(initial, target)
        assertEquals("June", review.shared.last().name)
        fake.sync.apply(initial, review, ProfileChoice(setOf(main, kid), emptyMap(), emptySet()))
        val saved = fake.saved.book().value("profiles").objects("items").last()
        assertEquals("PG", saved.str("max_content_rating"))
        assertEquals(9L, saved.number("recovered_version"))
        assertEquals(JsonPrimitive(true), saved.value("pin")["keep"])
        assertEquals(JsonPrimitive(true), saved["pin_recovery_required"])
    }

    @Test
    fun aThirdRecoverySourcePreservesIndependentRatingAndSettingEdits() = runBlocking {
        val baseline = "2026-01-01T00:00:00.000Z"
        val edited = "2026-01-01T00:00:03.000Z"
        val key = random()
        val record = random(16)
        var recovered = child.stamped("recovered_version", JsonPrimitive(3), baseline)
            .stamped("max_content_rating", JsonPrimitive("PG"), edited)
            .stamped("pin", json("""{"set":"4321"}"""), edited)
        recovered = recovered.with(
            "settings" to emptyBody.set("theme", ""),
            "changed" to recovered.value("changed").set("settings.theme", edited),
        )
        for (version in listOf(9L, 12L)) {
            val member = both.objects("items").last().set("name", "Alex $version").set("max_content_rating", "R")
                .with("settings" to json("""{"theme":4,"quality":$version}"""), "has_pin" to JsonPrimitive(true))
            val fake = Fake(both.set("version", version).with("items" to JsonArray(listOf(both.objects("items").first(), member))))
            val initial = state(emptyBody, listOf(shared, recovered), 15)
            val review = fake.sync.review(initial, target)
            fake.sync.apply(initial, review, ProfileChoice(setOf(main, kid), emptyMap(), emptySet()))
            val sent = fake.writes.single().value("set").objects("selected").last()
            assertEquals("PG", sent.str("max_content_rating"))
            assertEquals("4321", sent.value("pin").str("set"))
            assertEquals("Alex $version", sent.str("name"))
            assertEquals("""["theme"]""", sent["settings_reset"].toString())
            assertFalse("theme" in sent.value("settings"))
            assertEquals(JsonPrimitive(version), sent.value("settings")["quality"])
            val sealed = SyncRecord.seal(fake.saved.book(), key, record, 1)
            val reopened = SyncRecord.open(sealed, key, record, 1)
            recovered = reopened.value("profiles").objects("items").single { it.str("sync_id") == kid }
            assertEquals(edited, recovered.change("settings.theme"))
            assertEquals(edited, recovered.change("max_content_rating"))
            assertEquals(baseline, recovered.change("recovered.max_content_rating"))
        }
    }

    @Test
    fun aDeliberateClearNeedsNewApprovalWhenRecoveringAnotherProtectedMember() = runBlocking {
        val protected = both.objects("items").last().with("has_pin" to JsonPrimitive(true))
        val fake = Fake(both.set("version", 9).with("items" to JsonArray(listOf(both.objects("items").first(), protected))))
        val previous = child.stamped("recovered_version", JsonPrimitive(3), "2026-01-01T00:00:00.000Z")
            .stamped("pin", json("""{"clear":true}"""), "2026-01-01T00:00:03.000Z")
        val initial = state(emptyBody, listOf(shared, previous), 4)
        val review = fake.sync.review(initial, target)
        assertTrue(review.shared.last().needsClear)
        val selected = setOf(main, kid)
        assertFails { fake.sync.apply(initial, review, ProfileChoice(selected, emptyMap(), emptySet())) }
        assertTrue(fake.writes.isEmpty())
        fake.sync.apply(initial, review, ProfileChoice(selected, emptyMap(), emptySet(), clearPins = setOf(kid)))
        assertEquals(JsonPrimitive(true), fake.writes.single().value("set").objects("selected").last().value("pin")["clear"])
    }

    @Test
    fun onlyExplicitPortableOwnerChangesAreAdopted() = runBlocking {
        val held = both.with("overrides" to JsonArray(listOf(
            json("""{"sync_id":"$kid","field":"settings.subtitles","value":true}"""),
            json("""{"sync_id":"$kid","field":"settings.library","value":7}"""),
            json("""{"sync_id":"$kid","field":"max_content_rating","value":"PG"}"""),
        )))
        val fake = Fake(held)
        val initial = state(version = 1)
        val review = fake.sync.review(initial, target)
        assertEquals(listOf("settings.subtitles", "max_content_rating"), review.shared.last().overrides.map { it.field })
        val choice = ProfileChoice(setOf(main, kid), emptyMap(), emptySet(), adopt = mapOf(kid to setOf("settings.subtitles")))
        fake.sync.apply(initial, review, choice)
        val saved = fake.saved.book().value("profiles").objects("items").last()
        assertEquals("true", saved.value("settings").str("subtitles"))
        assertEquals("", saved.optional("max_content_rating"))
    }

    private fun twoAccounts(state: JsonObject = state(version = 1)): JsonObject {
        val doc = state.book()
        val server = requireNotNull(doc.server("server"))
        val second = server.set("server_id", "second").set("name", "Other")
            .with("addresses" to JsonArray(listOf(emptyBody.set("url", "https://other.test"))))
        return state.with("doc" to doc.with("servers" to JsonArray(listOf(server, second))))
    }

    @Test
    fun staleDestinationAllowsOtherDeliveriesButStaleListStopsThem() = runBlocking {
        val start = twoAccounts(state())
        val other = Fake(both)
        val fake = Fake(both).also {
            it.second = other
            it.staleDestination = true
        }
        val next = fake.sync.refresh(start)
        assertEquals(1, other.writes.size)
        assertEquals(listOf(target), SyncProfiles.pendingProfiles(next.book()))

        val blocked = Fake(both).also {
            it.second = Fake(both)
            it.staleList = true
        }
        assertTrue(assertFails { blocked.sync.refresh(start) } is SyncProblem)
        assertTrue(requireNotNull(blocked.second).writes.isEmpty())
    }

    @Test
    fun offlineUndeliveredProfileIsOutsideDeletionScope() = runBlocking {
        val fake = Fake(both).also { it.offline = true }
        val initial = state(enabled.with("profile_matches" to emptyBody.set(main, "3")))
        assertTrue(fake.sync.deletion(initial, kid).accounts.isEmpty())
        assertTrue(fake.sync.deletion(state(), kid).accounts.single().offline)
    }

    @Test
    fun restoredFaceRequiresProofFromEachRemainingProtectedMember() = runBlocking {
        val restored = child.with("pin" to json("""{"keep":true}"""), "pin_recovery_required" to JsonPrimitive(true))
        val doc = twoAccounts(state(items = listOf(shared, restored))).book()
        val face = doc.profileFaces("server", "1").last()
        assertTrue(face.hasPin)
        val member = both.objects("items").last().with("has_pin" to JsonPrimitive(true))
        val other = Fake(both.with("items" to JsonArray(listOf(both.objects("items").first(), member))))
        val fake = Fake(both).also { it.second = other }
        assertFails { fake.sync.proofs(doc, face, null, null) }
        assertTrue(fake.sync.proofs(doc, face, "1111", null).isEmpty())
        assertEquals("second", fake.sync.proofs(doc, face, "9876", null).single().account.serverId)

        fake.held = other.held
        val proofs = fake.sync.proofs(doc, face, "9876", null)
        val second = target.copy(serverId = "second", server = "Other")
        assertEquals(setOf(target, second), proofs.map { it.account }.toSet())
        assertTrue(proofs.single { it.account == target }.matchesSession("test"))
        assertTrue(proofs.single { it.account == second }.matchesSession("other"))

        val current = doc.with("servers" to JsonArray(listOf(requireNotNull(doc.server("second")))))
        val proof = fake.sync.proofs(current, face, "9876", null).single()
        assertEquals("verified", proof.token)
        assertTrue(proof.matchesSession("other"))
        assertFalse(proof.matchesSession("test"))
    }

    @Test
    fun recoveryTriesAnotherProtectedOriginWhenTheFirstIsOffline() = runBlocking {
        val restored = child.with("pin" to json("""{"keep":true}"""))
        val initial = twoAccounts(state(items = listOf(shared, restored)))
        val doc = initial.book()
        val home = requireNotNull(doc.server("server"))
        val third = home.set("server_id", "third").with(
            "addresses" to JsonArray(listOf(emptyBody.set("url", "https://third.test"))),
            "accounts" to JsonArray(listOf(emptyBody.set("account_id", "1").set("name", "Sam"))))
        val start = initial.with("doc" to doc.with("servers" to JsonArray(doc.objects("servers") + third)))
        val member = both.objects("items").last().with("has_pin" to JsonPrimitive(true))
        val destination = Fake(inactive)
        val fake = Fake(both).also {
            it.offline = true
            it.second = Fake(both.with("items" to JsonArray(listOf(both.objects("items").first(), member))))
            it.third = destination
        }
        val review = fake.sync.review(start, target.copy(serverId = "third"))
        fun choice(pin: String) = ProfileChoice(setOf(main, kid), mapOf(kid to "4"), emptySet(), pins = mapOf(kid to pin))
        assertFails { fake.sync.apply(start, review, choice("1111")) }
        assertTrue(destination.writes.isEmpty())
        fake.sync.apply(start, review, choice("9876"))
        assertEquals("9876", destination.writes.single().value("set").objects("selected").last().value("pin").str("set"))
    }

    @Test
    fun automaticAvatarCopiesStayOnTheVerifiedHttpsOrigin() {
        val base = "https://home.test/api/v2"
        assertEquals("https://home.test/avatar", profileAvatarUrl(base, "/avatar").toString())
        assertEquals("https://home.test/avatar?v=2", profileAvatarUrl(base, "https://home.test:443/avatar?v=2").toString())
        for (path in listOf("https://other.test/avatar", "//other.test/avatar", "https://home.test:8443/avatar",
                "http://home.test/avatar", "https://user@home.test/avatar")) {
            assertEquals(null, profileAvatarUrl(base, path))
        }
    }

    @Test
    fun silentWakeDeliversOrdinaryEditsToASecondServer() = runBlocking {
        val renamed = both.objects("items").last().set("name", "June").with(
            "changed_here" to JsonArray(listOf(json("""{"field":"name","by":"account"}"""))))
        val fake = Fake(both.with("items" to JsonArray(listOf(both.objects("items").first(), renamed))).set("edits_token", "rename"))
        val other = Fake(both)
        fake.second = other
        fake.sync.refresh(twoAccounts(), wakeServer = "server")
        assertEquals("June", other.writes.single().value("set").objects("selected").last().str("name"))
    }

    @Test
    fun pendingDeletionCanUseTheOtherAccountsMainPin() = runBlocking {
        val fake = Fake(both)
        val parent = both.objects("items").first().with("has_pin" to JsonPrimitive(true))
        val other = Fake(both.with("items" to JsonArray(listOf(parent, both.objects("items").last()))))
        fake.second = other
        val initial = twoAccounts()
        fake.sync.delete(initial, fake.sync.deletion(initial, kid), target, "Alex", null)
        val waiting = fake.saved
        assertTrue(other.writes.isEmpty())
        val account = SyncProfiles.pendingProfiles(waiting.book()).single()
        val review = fake.sync.review(waiting, account)
        assertTrue(review.pendingDeletion)
        assertFails { fake.sync.retryDeletion(waiting, review, "1111") }
        assertTrue(other.writes.isEmpty())
        fake.sync.retryDeletion(waiting, review, "9876")
        assertEquals("""["$kid"]""", other.writes.single().value("set")["delete_ids"].toString())
        assertFalse(SyncProfiles.pending(fake.saved.book()))
    }

    @Test
    fun childLibraryChoiceStaysOnTheReviewedServer() = runBlocking {
        val member = both.objects("items").last().with("is_child" to JsonPrimitive(true), "awaiting_libraries" to JsonPrimitive(true))
        val fake = Fake(both.with("items" to JsonArray(listOf(both.objects("items").first(), member))))
        val initial = state(version = 1)
        val review = fake.sync.review(initial, target)
        assertTrue(review.shared.last().awaitingLibraries)
        assertEquals(mapOf("17" to "Family"), fake.sync.libraries(initial, review, kid))
        assertFails { fake.sync.assignLibraries(initial, review, kid, setOf("42"), null) }
        fake.sync.assignLibraries(initial, review, kid, setOf("17"), null)
        assertEquals("""["17"]""", fake.patches.single()["allowed_library_ids"].toString())
        assertTrue(fake.writes.isEmpty())
    }
}
