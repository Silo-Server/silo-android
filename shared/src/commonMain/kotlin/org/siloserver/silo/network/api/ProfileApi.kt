package org.siloserver.silo.network.api

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.http.*
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.profile.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.map
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.OwnerPolicy
import org.siloserver.silo.network.apiv2.PageInfo
import org.siloserver.silo.network.apiv2.identityChanged
import org.siloserver.silo.network.apiv2.ownedV2Call
import org.siloserver.silo.network.apiv2.MaxPlaybackQuality
import org.siloserver.silo.network.apiv2.Patch
import org.siloserver.silo.network.apiv2.ProfileUpdate
import org.siloserver.silo.network.apiv2.ProfileV2
import org.siloserver.silo.network.apiv2.QualityPreference
import org.siloserver.silo.network.apiv2.SubtitleMode
import org.siloserver.silo.network.apiv2.UserLibrariesV2
import org.siloserver.silo.network.apiv2.safeApiV2Call

class ProfileApi(
    private val client: HttpClient,
    private val apiV2Gate: ApiV2Gate,
    private val tokens: TokenManager? = null,
) {

    // Profile headers remain optional: the picker and first-profile bootstrap
    // run before selection. When present, retain the captured manager PIN proof.
    // [actingAs] replaces only this request's profile headers; the device's
    // selected profile is untouched.
    private suspend inline fun <reified T> exchange(
        path: String, method: HttpMethod, status: HttpStatusCode,
        nonRetryable: Boolean = false,
        actingAs: HouseholdManager? = null,
        withoutProfile: Boolean = false,
        noinline configure: HttpRequestBuilder.() -> Unit = {},
    ): ApiResult<T> = exchange<T, T>(path, method, status, nonRetryable, actingAs, withoutProfile, { it }, configure)

    private suspend inline fun <reified T, R> exchange(
        path: String, method: HttpMethod, status: HttpStatusCode,
        nonRetryable: Boolean,
        actingAs: HouseholdManager?,
        withoutProfile: Boolean,
        crossinline project: (T) -> R,
        noinline configure: HttpRequestBuilder.() -> Unit,
    ): ApiResult<R> {
        val scope = tokens?.snapshotCurrentScope()
        if (tokens != null && scope == null) return identityChanged()
        // A manager proof belongs to the account it was verified under; never
        // present it on another account's request.
        if (actingAs?.scope != null && !actingAs.scope.isSameAccountAs(scope)) return identityChanged()
        // The pinned path rewrites profile headers from the scope, so the acting
        // profile goes into the pinned scope rather than onto the request.
        val pinned = when {
            scope == null -> null
            actingAs != null -> scope.copy(profileId = actingAs.profileId, profileToken = actingAs.profileToken)
            withoutProfile -> scope.copy(profileId = null, profileToken = null)
            else -> scope
        }
        return ownedV2Call<T, R>(apiV2Gate, tokens, pinned, OwnerPolicy.IDENTITY, status, { owner ->
            client.request(path) {
                this.method = method
                owner?.let { authScope(it) }
                if (owner == null && actingAs != null) {
                    headers.remove(PROFILE_ID_HEADER)
                    headers.remove(PROFILE_TOKEN_HEADER)
                    header(PROFILE_ID_HEADER, actingAs.profileId)
                    actingAs.profileToken?.let { header(PROFILE_TOKEN_HEADER, it) }
                }
                requireSiloAuth()
                if (nonRetryable) singleAttempt()
                configure()
            }
        }) { project(it) }
    }

    private suspend inline fun <reified T> profileList(): ApiResult<T> =
        exchange<T>("/api/v2/profiles", HttpMethod.Get, HttpStatusCode.OK)

    suspend fun listProfiles(): ApiResult<ProfilesResponse> =
        profileList<ProfileCollectionV2>().map { it.toResponse() }

    suspend fun avatarCatalog(locale: String): ApiResult<List<AvatarCategory>> =
        exchange<AvatarCatalog>(
            "/api/v2/profiles/avatar-catalog", HttpMethod.Get, HttpStatusCode.OK,
            withoutProfile = true,
        ) { parameter("locale", locale) }.map { it.pickerCategories() }

    /** Diagnostics requires an explicit answer. The general profile model defaults a missing flag to false. */
    suspend fun profileChildStatus(profileId: String): ApiResult<Boolean?> =
        profileList<ProfileChildStatuses>().map { response ->
            response.items.singleOrNull { it.id == profileId }?.isChild
                ?.takeUnless { it.isString }?.booleanOrNull
        }

    /**
     * The profiles of the saved account [scope] names, which need not be the
     * active one: Change Account refreshes every account's cached list.
     */
    suspend fun listProfiles(scope: AuthScopeSnapshot): ApiResult<ProfilesResponse> =
        safeApiV2Call<ProfileCollectionV2>(apiV2Gate.forServer(scope.serverId)) {
            client.get("/api/v2/profiles") { authScope(scope) }
        }.map { it.toResponse() }

    suspend fun createProfile(
        request: CreateProfileRequest,
        actingAs: HouseholdManager? = null,
    ): ApiResult<Profile> =
        exchange<ProfileV2>("/api/v2/profiles", HttpMethod.Post, HttpStatusCode.Created, nonRetryable = true, actingAs = actingAs) {
            contentType(ContentType.Application.Json)
            // Create does not accept null; library identifiers are v2 strings.
            val fields = SiloJson.encodeToJsonElement(CreateProfileRequest.serializer(), request).jsonObject
                .filterValues { it != JsonNull }.toMutableMap()
            request.allowedLibraryIds?.let { ids ->
                fields["allowed_library_ids"] = JsonArray(ids.map { JsonPrimitive(it.toString()) })
            }
            setBody(JsonObject(fields))
        }.map { it.toProfile() }

    // PATCH v2 only; a failed mutation is never replayed.
    suspend fun updateProfile(
        id: String,
        request: UpdateProfileRequest,
        actingAs: HouseholdManager? = null,
    ): ApiResult<Profile> = updateProfile(id, request.toProfileUpdate(), actingAs)

    suspend fun updateProfile(
        id: String,
        update: ProfileUpdate,
        actingAs: HouseholdManager? = null,
    ): ApiResult<Profile> =
        exchange<ProfileV2>(
            "/api/v2/profiles/${id.encodeURLPathPart()}", HttpMethod.Patch, HttpStatusCode.OK,
            nonRetryable = true, actingAs = actingAs,
        ) {
            contentType(ContentType.Application.Json)
            setBody(update.toJsonObject())
        }.map { profile -> profile.toProfile() }

    /** Replaces a profile's picture. Set only when [ProfilesResponse.avatarUploadEnabled]; never replayed. */
    suspend fun uploadAvatar(id: String, jpeg: ByteArray, actingAs: HouseholdManager? = null): ApiResult<Profile> =
        exchange<ProfileV2>(
            "/api/v2/profiles/${id.encodeURLPathPart()}/avatar", HttpMethod.Put, HttpStatusCode.OK,
            nonRetryable = true, actingAs = actingAs,
        ) {
            setBody(MultiPartFormDataContent(formData {
                append("avatar", jpeg, Headers.build {
                    append(HttpHeaders.ContentType, ContentType.Image.JPEG.toString())
                    append(HttpHeaders.ContentDisposition, "filename=\"avatar.jpg\"")
                })
            }))
        }.map { it.toProfile() }

    suspend fun deleteProfile(id: String, actingAs: HouseholdManager? = null): ApiResult<Unit> =
        exchange(
            "/api/v2/profiles/${id.encodeURLPathPart()}", HttpMethod.Delete, HttpStatusCode.NoContent,
            nonRetryable = true, actingAs = actingAs,
        )

    /** Whether this account can allow limited profiles titles above their limits. */
    suspend fun titleAllowanceCapability(actingAs: HouseholdManager): ApiResult<TitleAllowanceCapability> =
        exchange<TitleAllowanceCapabilityV2>(
            "/api/v2/capabilities/title-allowances", HttpMethod.Get, HttpStatusCode.OK, actingAs = actingAs,
        ).map { TitleAllowanceCapability(it.state == "available", it.serverCollections) }

    suspend fun allowedTitles(
        profileId: String,
        cursor: String?,
        actingAs: HouseholdManager,
    ): ApiResult<AllowedTitlesPage> =
        exchange<AllowedTitlesV2>(
            allowancePath(profileId, AllowanceKind.Title), HttpMethod.Get, HttpStatusCode.OK, actingAs = actingAs,
        ) {
            parameter("limit", ALLOWED_TITLES_PAGE_SIZE)
            parameter("cursor", cursor)
        }.map { AllowedTitlesPage(it.items, it.page?.nextCursor?.takeIf { next -> it.page.hasMore && next != cursor }) }

    suspend fun allowedCollections(
        profileId: String,
        kind: AllowanceKind,
        actingAs: HouseholdManager,
    ): ApiResult<List<AllowedCollection>> =
        exchange<AllowedCollectionsV2>(
            allowancePath(profileId, kind), HttpMethod.Get, HttpStatusCode.OK, actingAs = actingAs,
        ).map { it.items }

    /** Allows or stops allowing [id]. Repeating either changes nothing on the server. */
    suspend fun setAllowance(
        profileId: String,
        kind: AllowanceKind,
        id: String,
        allow: Boolean,
        actingAs: HouseholdManager,
    ): ApiResult<Unit> =
        exchange(
            "${allowancePath(profileId, kind)}/${id.encodeURLPathPart()}",
            if (allow) HttpMethod.Put else HttpMethod.Delete, HttpStatusCode.NoContent,
            nonRetryable = true, actingAs = actingAs,
        )

    /** What lets the profile watch [titleId]. 404 when the manager can't see the title. */
    suspend fun titleStanding(profileId: String, titleId: String, actingAs: HouseholdManager): ApiResult<TitleStanding> =
        exchange<TitleStandingsV2>(
            "/api/v2/catalog/items/${titleId.encodeURLPathPart()}/title-allowances",
            HttpMethod.Get, HttpStatusCode.OK, actingAs = actingAs,
        ).map { standings ->
            when (standings.items.firstOrNull { it.profileId == profileId }?.state) {
                "allowed" -> TitleStanding.Allowed
                "allowed_by_collection" -> TitleStanding.AllowedByCollection
                else -> TitleStanding.NotAllowed
            }
        }

    /**
     * Movies and series named like [query] that the manager can see. Searched as
     * the manager, since the device's own profile may be limited itself, or none
     * may be selected.
     */
    suspend fun searchTitlesToAllow(query: String, actingAs: HouseholdManager): ApiResult<List<AllowedTitle>> =
        exchange<AllowedTitlesV2>("/api/v2/catalog", HttpMethod.Get, HttpStatusCode.OK, actingAs = actingAs) {
            parameter("source", "query")
            parameter("q", query)
            parameter("limit", 10)
        }.map { found -> found.items.filter { it.type == "movie" || it.type == "series" } }

    private fun allowancePath(profileId: String, kind: AllowanceKind) =
        "/api/v2/profiles/${profileId.encodeURLPathPart()}/${kind.path}"

    /**
     * The libraries a household profile can be given: the account's own, read
     * with no profile headers so neither the device's selected profile nor the
     * manager's own restrictions or hidden libraries narrow the list.
     */
    suspend fun listAssignableLibraries(): ApiResult<List<UserLibrary>> =
        exchange<UserLibrariesV2, List<UserLibrary>>(
            "/api/v2/user/libraries", HttpMethod.Get, HttpStatusCode.OK,
            nonRetryable = false, actingAs = null, withoutProfile = true,
            project = { it.project() }, configure = {},
        )

    /**
     * Sent with no profile headers, on the account only. Declaring the device's
     * selected profile would make the server check that profile's stored token
     * first, and a stale one (its PIN or the account's access policy changed
     * since) turns every correct PIN into 403 `profile_verification_required`.
     */
    suspend fun verifyPin(id: String, pin: String): ApiResult<VerifyPinResponse> =
        exchange(
            "/api/v2/profiles/${id.encodeURLPathPart()}/verify-pin", HttpMethod.Post, HttpStatusCode.OK,
            withoutProfile = true,
        ) {
            contentType(ContentType.Application.Json)
            setBody(VerifyPinRequest(pin))
        }

}

/**
 * The profile household management acts as: the account's primary profile,
 * plus the token `verify-pin` issued for it when it has a PIN. The server
 * lets only the primary profile create, edit, or delete household profiles.
 *
 * [scope] is the identity the proof was obtained under. A call made after the
 * account or server changed fails with `identity_changed` instead of carrying
 * this account's profile proof onto another account's request.
 */
class HouseholdManager(
    val profileId: String,
    val profileToken: String?,
    val scope: AuthScopeSnapshot?,
) {
    override fun toString(): String = "HouseholdManager(profileId=<redacted>, profileToken=<redacted>, scope=<redacted>)"
}

/**
 * Same signed-in account on the same server as [current], whichever profile
 * the device has selected. The picker clears the selection when the selected
 * profile is deleted, and that profile switch must not void the manager's
 * proof; a server switch, sign-in, sign-out, or remote-playback overlay does.
 */
internal fun AuthScopeSnapshot.isSameAccountAs(current: AuthScopeSnapshot?): Boolean {
    if (current == null || current.serverId != serverId) return false
    if (current.credentialGenerationId != credentialGenerationId) return false
    // Only a saved account's stamped epoch tells two sign-ins apart. Without
    // one (an overlay, or an unstamped scope), keep the full identity check.
    if (credentialGenerationId != null || credentialEpoch == 0L) return isSameIdentityAs(current)
    return current.credentialEpoch == credentialEpoch
}

private const val ALLOWED_TITLES_PAGE_SIZE = 50
private const val PROFILE_ID_HEADER = "X-Profile-Id"
private const val PROFILE_TOKEN_HEADER = "X-Profile-Token"

/**
 * v1 request semantics on the v2 PATCH: a null member is omitted (unchanged);
 * an empty string on a clearable member is the v1 clearing form and becomes a
 * literal `null`; everything else is sent as-is.
 */
internal fun UpdateProfileRequest.toProfileUpdate(): ProfileUpdate = ProfileUpdate(
    name = Patch.ofOptional(name),
    avatar = clearable(avatar),
    pin = clearable(pin),
    isChild = Patch.ofOptional(isChild),
    maxContentRating = clearable(maxContentRating),
    maxAdvisoryAge = when (maxAdvisoryAge) {
        null -> Patch.Omit
        0 -> Patch.Clear
        else -> Patch.Set(maxAdvisoryAge)
    },
    requireAdvisoryAge = Patch.ofOptional(requireAdvisoryAge),
    qualityPreference = Patch.ofOptional(qualityPreference?.let(::QualityPreference)),
    language = clearable(language),
    subtitleLanguage = clearable(subtitleLanguage),
    preferredMetadataLanguage = clearable(preferredMetadataLanguage),
    subtitleMode = Patch.ofOptional(subtitleMode?.let(::SubtitleMode)),
    showForcedSubtitles = Patch.ofOptional(showForcedSubtitles),
    autoSkipIntro = Patch.ofOptional(autoSkipIntro),
    autoSkipCredits = Patch.ofOptional(autoSkipCredits),
    libraryRestrictionsEnabled = Patch.ofOptional(libraryRestrictionsEnabled),
    allowedLibraryIds = Patch.ofOptional(allowedLibraryIds?.map { it.toString() }),
    maxPlaybackQuality = when (maxPlaybackQuality) {
        null -> Patch.Omit
        "" -> Patch.Clear
        else -> Patch.Set(MaxPlaybackQuality(maxPlaybackQuality))
    },
    requestsAllowed = Patch.ofOptional(requestsAllowed),
)

private fun clearable(value: String?): Patch<String> = when (value) {
    null -> Patch.Omit
    "" -> Patch.Clear
    else -> Patch.Set(value)
}

/** Adapts the v2 profile to the v1-shaped [Profile] the repositories and screens consume. */
internal fun ProfileV2.toProfile(): Profile = Profile(
    id = id,
    name = name,
    avatar = avatar.ifEmpty { null },
    avatarUrl = avatarUrl,
    avatarSource = avatarSource.wire,
    isPrimary = isPrimary,
    hasPin = hasPin,
    isChild = isChild,
    maxContentRating = maxContentRating.ifEmpty { null },
    maxAdvisoryAge = maxAdvisoryAge,
    requireAdvisoryAge = requireAdvisoryAge,
    qualityPreference = qualityPreference.wire,
    language = language.ifEmpty { null },
    subtitleLanguage = subtitleLanguage.ifEmpty { null },
    preferredMetadataLanguage = preferredMetadataLanguage.ifEmpty { null },
    subtitleMode = subtitleMode.wire,
    showForcedSubtitles = showForcedSubtitles,
    autoSkipIntro = autoSkipIntro,
    autoSkipCredits = autoSkipCredits,
    libraryRestrictionsEnabled = libraryRestrictionsEnabled,
    allowedLibraryIds = allowedLibraryIds.mapNotNull { it.toIntOrNull() },
    maxPlaybackQuality = maxPlaybackQuality.wire,
    requestsAllowed = requestsAllowed,
    createdAt = createdAt,
    updatedAt = updatedAt,
    syncId = syncId,
)

@Serializable
private data class TitleAllowanceCapabilityV2(
    val state: String,
    @SerialName("server_collections") val serverCollections: Boolean = false,
)

@Serializable
private data class AllowedTitlesV2(val items: List<AllowedTitle>, val page: PageInfo? = null)

/** How a title stands for each other profile on the account. */
@Serializable
private data class TitleStandingsV2(val items: List<TitleStandingV2>)

@Serializable
private data class TitleStandingV2(@SerialName("profile_id") val profileId: String, val state: String)

@Serializable
private data class AllowedCollectionsV2(val items: List<AllowedCollection>)

@Serializable
private data class ProfileChildStatuses(val items: List<ProfileChildStatus>)

@Serializable
private data class ProfileChildStatus(
    val id: String,
    @SerialName("is_child") val isChild: JsonPrimitive? = null,
)

@Serializable
private data class ProfileCollectionV2(
    val items: List<ProfileV2>,
    /** How many profiles the account may have; absent when the server did not say. */
    @SerialName("max_profiles") val maxProfiles: Int? = null,
    @SerialName("farm_avatars_supported") val farmAvatarsSupported: Boolean = false,
    @SerialName("avatar_upload_enabled") val avatarUploadEnabled: Boolean = false,
    @SerialName("requests_allowed_supported") val requestsAllowedSupported: Boolean = false,
    @SerialName("max_advisory_age_supported") val maxAdvisoryAgeSupported: Boolean = false,
    @SerialName("require_advisory_age_supported") val requireAdvisoryAgeSupported: Boolean = false,
) {
    fun toResponse() = ProfilesResponse(
        profiles = items.map { it.toProfile() },
        maxProfiles = maxProfiles,
        farmAvatarsSupported = farmAvatarsSupported,
        avatarUploadEnabled = avatarUploadEnabled,
        requestsAllowedSupported = requestsAllowedSupported,
        advisoryAgeSupport = when {
            !maxAdvisoryAgeSupported -> AdvisoryAgeSupport.None
            !requireAdvisoryAgeSupported -> AdvisoryAgeSupport.LimitOnly
            else -> AdvisoryAgeSupport.LimitAndRequire
        },
    )
}
