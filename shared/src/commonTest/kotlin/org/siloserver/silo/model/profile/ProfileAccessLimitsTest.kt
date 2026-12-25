package org.siloserver.silo.model.profile

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.siloserver.silo.network.api.toProfileUpdate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileAccessLimitsTest {
    private val restrictedChild = ProfileAccessLimits(
        isChild = true,
        maxContentRating = "PG",
        libraryRestrictionsEnabled = true,
        allowedLibraryIds = setOf(3, 1),
    )

    /** The PATCH body the edit forms send. */
    private fun patch(limits: ProfileAccessLimits, loaded: ProfileAccessLimits, assignable: Set<Int>? = null): JsonObject =
        UpdateProfileRequest(name = "Kid").withAccessLimits(limits, loaded, assignable).toProfileUpdate().toJsonObject()

    @Test fun createSendsTheLimitsSetAndOmitsTheRest() {
        val child = CreateProfileRequest("Kid").withAccessLimits(ProfileAccessLimits().withChild(true).withLibrary(3, true).withLibrary(1, true))
        assertEquals(true, child.isChild)
        assertEquals(DEFAULT_CHILD_CONTENT_RATING, child.maxContentRating)
        assertEquals(true, child.libraryRestrictionsEnabled)
        assertEquals(listOf(1, 3), child.allowedLibraryIds)

        // Not tied to Child, as on the web.
        val adult = CreateProfileRequest("Teen").withAccessLimits(
            ProfileAccessLimits().withContentRating("R").withLibraryRestrictions(true).withLibrary(2, true),
        )
        assertNull(adult.isChild)
        assertEquals("R", adult.maxContentRating)
        assertEquals(true, adult.libraryRestrictionsEnabled)
        assertEquals(listOf(2), adult.allowedLibraryIds)

        val unrestricted = CreateProfileRequest("Kid").withAccessLimits(restrictedChild.withLibraryRestrictions(false))
        assertNull(unrestricted.libraryRestrictionsEnabled)
        assertNull(unrestricted.allowedLibraryIds)

        assertEquals(CreateProfileRequest("Adult"), CreateProfileRequest("Adult").withAccessLimits(ProfileAccessLimits()))
    }

    @Test fun editLeavesUnchangedLimitsAsStored() {
        // A rating from another client's list and a library this form can't
        // list (deleted, or Reading on TV) survive a name-only edit.
        val stored = restrictedChild.copy(maxContentRating = "12", allowedLibraryIds = setOf(1, 99))
        val body = patch(stored, stored, assignable = setOf(1))
        assertEquals(JsonPrimitive(true), body["is_child"])
        assertFalse("max_content_rating" in body)
        assertFalse("library_restrictions_enabled" in body)
        assertFalse("allowed_library_ids" in body)
    }

    @Test fun editSendsChangedLimitsWithoutUnassignableLibraries() {
        val body = patch(restrictedChild.copy(maxContentRating = "R").withLibrary(2, true), restrictedChild.copy(allowedLibraryIds = setOf(1, 3, 99)), assignable = setOf(1, 2, 3))
        assertEquals(JsonPrimitive("R"), body["max_content_rating"])
        assertFalse("library_restrictions_enabled" in body)
        assertEquals(JsonArray(listOf("1", "2", "3").map(::JsonPrimitive)), body["allowed_library_ids"])
    }

    @Test fun thePlaybackQualityIsSentOnlyWhenItChanges() {
        val capped = ProfileAccessLimits.of(Profile(id = "2", name = "Kid", maxPlaybackQuality = "1080p"))
        val open = ProfileAccessLimits.of(Profile(id = "2", name = "Kid", maxPlaybackQuality = ""))
        assertEquals(JsonPrimitive("2160p"), patch(open.withMaxPlaybackQuality("2160p"), open)["max_playback_quality"])
        assertEquals(JsonNull, patch(capped.withMaxPlaybackQuality(null), capped)["max_playback_quality"])
        assertFalse("max_playback_quality" in patch(capped, capped))
        assertFalse("max_playback_quality" in patch(open, open))
        assertEquals("1080p", CreateProfileRequest("Kid").withAccessLimits(capped).maxPlaybackQuality)
        // Switching Child on and off again is no change to the limit.
        assertFalse("max_playback_quality" in patch(capped.withChild(true).withChild(false), capped))
    }

    @Test fun theAdvisoryAgeIsSentOnlyWhenItChangesAndTheServerTakesIt() {
        fun agePatch(
            limits: ProfileAccessLimits,
            loaded: ProfileAccessLimits,
            support: AdvisoryAgeSupport = AdvisoryAgeSupport.LimitAndRequire,
        ) = UpdateProfileRequest(name = "Kid").withAccessLimits(limits, loaded, advisoryAgeSupport = support)
            .toProfileUpdate().toJsonObject().filterKeys { "advisory" in it }

        val open = ProfileAccessLimits()
        val limited = ProfileAccessLimits(maxAdvisoryAge = 12, requireAdvisoryAge = true)
        assertEquals(
            mapOf("max_advisory_age" to JsonPrimitive(12), "require_advisory_age" to JsonPrimitive(true)),
            agePatch(limited, open),
        )
        // Removing the limit turns the switch off too, or it would come back with the next limit.
        assertEquals(
            mapOf("max_advisory_age" to JsonNull, "require_advisory_age" to JsonPrimitive(false)),
            agePatch(limited.withMaxAdvisoryAge(null), limited),
        )
        // Switching Child on and off again is no change to the limit.
        assertEquals(emptyMap(), agePatch(limited.withChild(true).withChild(false), limited))

        assertEquals(mapOf("max_advisory_age" to JsonPrimitive(12)), agePatch(limited, open, AdvisoryAgeSupport.LimitOnly))
        assertEquals(emptyMap(), agePatch(limited, open, AdvisoryAgeSupport.None))

        val created = CreateProfileRequest("Kid").withAccessLimits(limited, advisoryAgeSupport = AdvisoryAgeSupport.LimitOnly)
        assertEquals(12 to null, created.maxAdvisoryAge to created.requireAdvisoryAge)
    }

    @Test fun turningChildOffClearsTheLimits() {
        val body = patch(restrictedChild.withChild(false), restrictedChild)
        assertEquals(JsonPrimitive(false), body["is_child"])
        assertEquals(JsonNull, body["max_content_rating"])
        assertEquals(JsonPrimitive(false), body["library_restrictions_enabled"])
        assertEquals(JsonArray(emptyList()), body["allowed_library_ids"])
    }

    @Test fun aChangedAllowlistNeedsALibraryTheSaveKeeps() {
        val stored = restrictedChild.copy(allowedLibraryIds = setOf(1, 99))
        // Unchecking the only library the account still has leaves a deleted
        // one, which the save would drop: the form must still ask.
        assertTrue(stored.withLibrary(1, false).needsLibrary(stored, assignable = setOf(1)))
        // Left as stored, the same allowlist isn't sent, so it isn't checked.
        assertFalse(stored.copy(allowedLibraryIds = setOf(99)).needsLibrary(stored.copy(allowedLibraryIds = setOf(99)), setOf(1)))
    }

    @Test fun requestsAllowedGoesOnlyToServersThatTakeIt() {
        val child = ProfileAccessLimits().withChild(true)
        assertNull(CreateProfileRequest("Kid").withAccessLimits(child).requestsAllowed)
        assertEquals(false, CreateProfileRequest("Kid").withAccessLimits(child, requestsAllowedSupported = true).requestsAllowed)

        val loaded = ProfileAccessLimits(requestsAllowed = true)
        val blocked = loaded.withRequestsAllowed(false)
        assertFalse(patch(blocked, loaded).containsKey("requests_allowed"))
        fun supportedPatch(limits: ProfileAccessLimits) = UpdateProfileRequest(name = "Kid")
            .withAccessLimits(limits, loaded, requestsAllowedSupported = true).toProfileUpdate().toJsonObject()
        assertEquals(JsonPrimitive(false), supportedPatch(blocked)["requests_allowed"])
        // Unchanged: left out, so a stale form can't undo a block made elsewhere since it opened.
        assertFalse(supportedPatch(loaded).containsKey("requests_allowed"))
    }
}
