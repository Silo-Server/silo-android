package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class EnrollmentProfileOutcome {
    Synced, Separate, Unsupported, AwaitingLibraries, ReviewRequired, RequiresPin, Unavailable,
}

internal class UnsupportedProfileSet : Exception()
internal class ProfilePinRequired : Exception()

internal fun JsonObject.requireProfileSummary() {
    val picture = optional("picture")
    val age = this["max_advisory_age"]
    if (picture == null || !(picture.isEmpty() || picture.startsWith("preset:") && picture.length > 7 ||
            picture.matches(Regex("sha256:[0-9a-f]{64}"))) ||
        optional("max_content_rating") == null || this["settings"] !is JsonObject ||
        age != JsonNull && (age !is JsonPrimitive || age.isString || age.longOrNull == null) ||
        listOf("has_pin", "is_child", "requests_blocked", "require_advisory_age").any {
            this[it] != JsonPrimitive(true) && this[it] != JsonPrimitive(false)
        }
    ) throw UnsupportedProfileSet()
}

/** Existing matches and imported locals already occupy their places on the server. */
internal fun ProfileReview.defaultChoice(pin: String?): ProfileChoice {
    require(!detaching && !pendingDeletion && sensitive.isEmpty() && shared.none { it.deleted || it.needsRecovery })
    val matches = shared.mapNotNull { profile -> profile.match?.let { profile.id to it } }.toMap()
    val bring = suggestedImports
    require(local.all { it.id in matches.values || it.id in bring })
    require(shared.size + bring.size <= 64)
    return ProfileChoice(shared.map { it.id }.toSet(), matches, bring, pin)
}
