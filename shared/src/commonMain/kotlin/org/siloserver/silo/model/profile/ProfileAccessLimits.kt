package org.siloserver.silo.model.profile

import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorTextOrNull
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.network.ApiResult

/**
 * A PATCH can take effect even if its reply is lost. Re-read the profile before
 * computing another diff, or reverting a limit could omit it from the next PATCH.
 * A definite validation failure leaves the form editable.
 */
fun ApiResult<*>.needsProfileReload(): Boolean =
    this is ApiResult.NetworkError || (this is ApiResult.Error && (code !in 400..499 || code == 408))

/** The ceiling Child fills in when no rating was chosen, as on iOS and the web. */
const val DEFAULT_CHILD_CONTENT_RATING = "PG"

/**
 * The limits the profile forms set on any profile: its content-rating ceiling,
 * its advisory age, its playback quality and the libraries it may see. Follows
 * the web editor, where these don't depend on Child: Child only fills in
 * kid-safe defaults (PG, and libraries restricted so the manager picks at least
 * one) for the limits the user hasn't set yet in this form, and turning it off
 * clears them.
 *
 * That happens only the first time a form enters each mode. [otherMode], also
 * form state, holds the limits it left behind in the other one, so switching
 * Child back restores them, as on iOS: an accidental on and off must not loosen
 * a profile.
 *
 * [requestsAllowed] follows the web Kids preset: Child turns requests off,
 * since request discovery browses titles outside the library, where parental
 * controls reach only partly.
 *
 * [ratingTouched], [librariesTouched] and [requestsTouched] are form state,
 * never sent: they record a choice made in this form, which Child then leaves
 * alone.
 */
data class ProfileAccessLimits(
    val isChild: Boolean = false,
    val maxContentRating: String? = null,
    val maxAdvisoryAge: Int? = null,
    val requireAdvisoryAge: Boolean = false,
    val maxPlaybackQuality: String? = null,
    val libraryRestrictionsEnabled: Boolean = false,
    val allowedLibraryIds: Set<Int> = emptySet(),
    val ratingTouched: Boolean = false,
    val librariesTouched: Boolean = false,
    val requestsAllowed: Boolean = true,
    val requestsTouched: Boolean = false,
    val otherMode: ProfileAccessLimits? = null,
) {
    fun withChild(child: Boolean): ProfileAccessLimits {
        if (child == isChild) return this
        val left = copy(otherMode = null)
        return (otherMode ?: presetFor(child)).copy(otherMode = left)
    }

    /** Child's kid-safe defaults over these limits, or no limits when it goes off. */
    private fun presetFor(child: Boolean): ProfileAccessLimits {
        if (!child) return ProfileAccessLimits()
        val fillRating = !ratingTouched && maxContentRating == null
        val fillLibraries = !librariesTouched && !libraryRestrictionsEnabled
        return copy(
            isChild = true,
            maxContentRating = if (fillRating) DEFAULT_CHILD_CONTENT_RATING else maxContentRating,
            libraryRestrictionsEnabled = libraryRestrictionsEnabled || fillLibraries,
            allowedLibraryIds = if (fillLibraries) emptySet() else allowedLibraryIds,
            requestsAllowed = requestsAllowed && requestsTouched,
        )
    }

    fun withRequestsAllowed(allowed: Boolean): ProfileAccessLimits =
        copy(requestsAllowed = allowed, requestsTouched = true)

    /** A null [rating] is no ceiling. */
    fun withContentRating(rating: String?): ProfileAccessLimits =
        copy(maxContentRating = rating, ratingTouched = true)

    /**
     * A null [age] is no limit. The form keeps [requireAdvisoryAge] meanwhile, so
     * choosing an age again brings it back; saving without an age clears both.
     */
    fun withMaxAdvisoryAge(age: Int?): ProfileAccessLimits = copy(maxAdvisoryAge = age)

    fun withRequireAdvisoryAge(required: Boolean): ProfileAccessLimits = copy(requireAdvisoryAge = required)

    /** A null [quality] is no limit. */
    fun withMaxPlaybackQuality(quality: String?): ProfileAccessLimits = copy(maxPlaybackQuality = quality)

    fun withLibraryRestrictions(enabled: Boolean): ProfileAccessLimits =
        copy(libraryRestrictionsEnabled = enabled, librariesTouched = true)

    fun withLibrary(id: Int, allowed: Boolean): ProfileAccessLimits =
        copy(
            allowedLibraryIds = if (allowed) allowedLibraryIds + id else allowedLibraryIds - id,
            librariesTouched = true,
        )

    /**
     * Restricted to libraries with none chosen; the forms ask for one, as iOS
     * and the web do. Only [assignable] libraries count when that list is known,
     * since a save drops the rest (see [UpdateProfileRequest.withAccessLimits]).
     *
     * On an edit, pass the [loaded] limits: an allowlist the user didn't change
     * is left as stored, so it isn't checked.
     */
    fun needsLibrary(loaded: ProfileAccessLimits? = null, assignable: Set<Int>? = null): Boolean =
        libraryRestrictionsEnabled &&
            (loaded == null || allowlistChangedFrom(loaded)) &&
            allowedLibraryIds.none { assignable == null || it in assignable }

    internal fun allowlistChangedFrom(loaded: ProfileAccessLimits): Boolean =
        libraryRestrictionsEnabled != loaded.libraryRestrictionsEnabled ||
            (libraryRestrictionsEnabled && allowedLibraryIds != loaded.allowedLibraryIds)

    companion object {
        fun of(profile: Profile): ProfileAccessLimits = ProfileAccessLimits(
            isChild = profile.isChild,
            maxContentRating = profile.maxContentRating,
            maxAdvisoryAge = profile.maxAdvisoryAge,
            requireAdvisoryAge = profile.requireAdvisoryAge,
            maxPlaybackQuality = profile.maxPlaybackQuality?.ifEmpty { null },
            libraryRestrictionsEnabled = profile.libraryRestrictionsEnabled,
            allowedLibraryIds = profile.allowedLibraryIds.orEmpty().toSet(),
            requestsAllowed = profile.requestsAllowed,
        )
    }
}

/** Form error shown while [ProfileAccessLimits.needsLibrary] holds. */
val CHOOSE_A_LIBRARY_TEXT: UiText = UiText.Key(SharedString.ProfileChooseLibrary)

/**
 * A new profile's access members. Create omits what it doesn't set.
 * `requests_allowed` goes only to a server that reports
 * [ProfilesResponse.requestsAllowedSupported], and the advisory-age members only
 * as [advisoryAgeSupport] allows; older servers reject them.
 */
fun CreateProfileRequest.withAccessLimits(
    limits: ProfileAccessLimits,
    requestsAllowedSupported: Boolean = false,
    advisoryAgeSupport: AdvisoryAgeSupport = AdvisoryAgeSupport.None,
): CreateProfileRequest {
    val restricted = limits.libraryRestrictionsEnabled
    val advisoryAge = limits.maxAdvisoryAge.takeIf { advisoryAgeSupport != AdvisoryAgeSupport.None }
    val requiresAge = advisoryAge != null && limits.requireAdvisoryAge &&
        advisoryAgeSupport == AdvisoryAgeSupport.LimitAndRequire
    return copy(
        isChild = true.takeIf { limits.isChild },
        maxContentRating = limits.maxContentRating,
        maxAdvisoryAge = advisoryAge,
        requireAdvisoryAge = true.takeIf { requiresAge },
        maxPlaybackQuality = limits.maxPlaybackQuality,
        libraryRestrictionsEnabled = true.takeIf { restricted },
        allowedLibraryIds = limits.allowedLibraryIds.sorted().takeIf { restricted },
        requestsAllowed = limits.requestsAllowed.takeIf { requestsAllowedSupported },
    )
}

/**
 * An edited profile's access members. `is_child` is always sent. The rating
 * ceiling, the playback quality and the library allowlist are sent only when
 * they differ from [loaded], so a value this form can't show (a rating from
 * another client's list, a library since deleted) stays as stored.
 *
 * A changed allowlist keeps only [assignable] libraries when that list is
 * known, so a library deleted since the profile was saved doesn't fail the save.
 * `requests_allowed` is sent only when it differs from [loaded], so a save
 * from a form opened before someone else blocked the profile doesn't lift
 * the block, and never to a server that doesn't report
 * [ProfilesResponse.requestsAllowedSupported]. The advisory-age members follow
 * the same rule with [advisoryAgeSupport]. Removing the limit also turns off
 * `require_advisory_age`, so it doesn't come back with the next limit.
 */
fun UpdateProfileRequest.withAccessLimits(
    limits: ProfileAccessLimits,
    loaded: ProfileAccessLimits,
    assignable: Set<Int>? = null,
    requestsAllowedSupported: Boolean = false,
    advisoryAgeSupport: AdvisoryAgeSupport = AdvisoryAgeSupport.None,
): UpdateProfileRequest {
    val ratingChanged = limits.maxContentRating != loaded.maxContentRating
    val qualityChanged = limits.maxPlaybackQuality != loaded.maxPlaybackQuality
    val ageChanged = advisoryAgeSupport != AdvisoryAgeSupport.None && limits.maxAdvisoryAge != loaded.maxAdvisoryAge
    val requireAgeChanged = when {
        advisoryAgeSupport != AdvisoryAgeSupport.LimitAndRequire -> false
        limits.maxAdvisoryAge == null -> ageChanged
        else -> limits.requireAdvisoryAge != loaded.requireAdvisoryAge
    }
    val restrictionsChanged = limits.libraryRestrictionsEnabled != loaded.libraryRestrictionsEnabled
    val allowlistChanged = limits.allowlistChangedFrom(loaded)
    val allowlist = if (limits.libraryRestrictionsEnabled) {
        limits.allowedLibraryIds.filter { assignable == null || it in assignable }.sorted()
    } else {
        emptyList()
    }
    return copy(
        isChild = limits.isChild,
        // "" is the clearing form: the PATCH sends null.
        maxContentRating = if (ratingChanged) limits.maxContentRating ?: "" else null,
        // 0 is the clearing form for the age.
        maxAdvisoryAge = if (ageChanged) limits.maxAdvisoryAge ?: 0 else null,
        requireAdvisoryAge = (limits.maxAdvisoryAge != null && limits.requireAdvisoryAge).takeIf { requireAgeChanged },
        maxPlaybackQuality = if (qualityChanged) limits.maxPlaybackQuality ?: "" else null,
        libraryRestrictionsEnabled = limits.libraryRestrictionsEnabled.takeIf { restrictionsChanged },
        allowedLibraryIds = allowlist.takeIf { allowlistChanged },
        requestsAllowed = limits.requestsAllowed.takeIf {
            requestsAllowedSupported && it != loaded.requestsAllowed
        },
    )
}

/** A choice for one of a profile's limits. [value] is what the server stores; null is no limit. */
data class ProfileLimitOption(val value: String?, val label: UiText)

/**
 * The limits offered, as on iOS and the web: the US tiers with the national age
 * steps between them. A label names everything its tier admits, because the
 * server lets a US limit through as a whole tier: R also admits TV-MA and NC-17.
 */
private val CONTENT_RATING_OPTIONS = listOf(
    ProfileLimitOption(null, UiText.Key(SharedString.ProfileAnyRating)),
    ProfileLimitOption("G", UiText.Key(SharedString.ProfileRatingG)),
    ProfileLimitOption("6", UiText.Raw("6 / FSK 6")),
    ProfileLimitOption("PG", UiText.Key(SharedString.ProfileRatingPg)),
    ProfileLimitOption("12", UiText.Raw("12 / 12A / FSK 12")),
    ProfileLimitOption("PG-13", UiText.Key(SharedString.ProfileRatingPg13)),
    ProfileLimitOption("15", UiText.Raw("15 / MA 15+")),
    ProfileLimitOption("16", UiText.Raw("16")),
    ProfileLimitOption("R", UiText.Key(SharedString.ProfileRatingR)),
)

/** The advisory-age limits the server takes; null is no limit. */
val ADVISORY_AGE_OPTIONS: List<Int?> = listOf(null) + (1..21)

fun advisoryAgeLabel(age: Int?): UiText =
    if (age == null) UiText.Key(SharedString.ProfileNoLimit) else UiText.Number(age)

/** The playback quality limits the server takes. */
private val PLAYBACK_QUALITY_OPTIONS = listOf(
    ProfileLimitOption(null, UiText.Key(SharedString.ProfileNoLimit)),
    ProfileLimitOption("1080p", UiText.Raw("1080p")),
    ProfileLimitOption("2160p", UiText.Raw("4K (2160p)")),
)

fun contentRatingOptions(current: String?): List<ProfileLimitOption> =
    CONTENT_RATING_OPTIONS.including(current)

fun playbackQualityOptions(current: String?): List<ProfileLimitOption> =
    PLAYBACK_QUALITY_OPTIONS.including(current)

/**
 * These options, with an unrecognized [current] one last, so the picker shows
 * the stored value instead of saving over it.
 */
private fun List<ProfileLimitOption>.including(current: String?): List<ProfileLimitOption> =
    if (current == null || any { it.value == current }) this else this + ProfileLimitOption(current, UiText.Raw(current))

fun contentRatingLabel(rating: String?): UiText =
    contentRatingOptions(rating).labelOf(rating)

/** The label of the option for [value], which these options include. */
fun List<ProfileLimitOption>.labelOf(value: String?): UiText = first { it.value == value }.label

/** The line under the rating that says what the ceiling allows. */
fun ratingCeilingCaption(ceiling: String?): UiText =
    if (ceiling == null) {
        UiText.Key(SharedString.ProfileCeilingAny)
    } else {
        UiText.Key(SharedString.ProfileCeiling, listOf(contentRatingLabel(ceiling)))
    }

/** The libraries a profile form can assign, as the form shows them. */
sealed interface AssignableLibraries {
    data object Loading : AssignableLibraries

    /** Sorted by the server's library order. */
    data class Loaded(val libraries: List<UserLibrary>) : AssignableLibraries

    /**
     * A failed read, kept apart from an empty list so the form never says there
     * is nothing to assign when it couldn't ask. [retrying] keeps the failure
     * (and its focused Try Again) on screen while a retry runs. [reason] is
     * the server's message or the network error; null when there is none.
     */
    data class Failed(val reason: UiText?, val retrying: Boolean = false) : AssignableLibraries {
        val text: UiText
            get() = reason?.let { UiText.Key(SharedString.ProfileLibrariesFailedReason, listOf(it)) }
                ?: UiText.Key(SharedString.ProfileLibrariesFailed)
    }

    /** The state to show while a (re)load runs. */
    fun loading(): AssignableLibraries = if (this is Failed) copy(retrying = true) else Loading

    /** Ids of the loaded libraries, or null while they aren't known. */
    val ids: Set<Int>? get() = (this as? Loaded)?.libraries?.mapTo(HashSet()) { it.id }

    companion object {
        fun from(result: ApiResult<List<UserLibrary>>): AssignableLibraries = when (result) {
            is ApiResult.Success -> Loaded(result.data.sortedBy { it.sortOrder })
            // The server's reason ends the sentence, so trailing whitespace goes, as before.
            else -> Failed(result.errorTextOrNull()?.let { if (it is UiText.Raw) UiText.Raw(it.text.trimEnd()) else it })
        }
    }
}
