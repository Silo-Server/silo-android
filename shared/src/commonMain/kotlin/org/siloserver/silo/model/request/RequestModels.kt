package org.siloserver.silo.model.request

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import org.siloserver.silo.network.apiv2.PageInfo

object RequestMediaType {
    const val Movie = "movie"
    const val Series = "series"
    const val Audiobook = "audiobook"
    const val Ebook = "ebook"
    const val All = "all"
}

object RequestStatus {
    const val Pending = "pending"
    const val Approved = "approved"
    const val Queued = "queued"
    const val Downloading = "downloading"
    const val Completed = "completed"
    const val Failed = "failed"
}

object RequestOutcome {
    const val Active = "active"
    const val Declined = "declined"
    const val Cancelled = "cancelled"
    const val Failed = "failed"
}

/**
 * Values of [RequestState.reason]: why a title cannot be requested. They are
 * codes for deciding what to offer, not text; show [requestReasonText] instead.
 */
object RequestReason {
    const val AlreadyRequested = "already_requested"
    const val AlreadyAvailable = "already_available"
    const val RequestsDisabled = "requests_disabled"
    const val Blocked = "blocked"
    const val QuotaExceeded = "quota_exceeded"
}

object RequestAvailability {
    const val Missing = "missing"
    const val Available = "available"
}

/**
 * Values of the server's `state`: the one state to show a user for a request,
 * derived from its status, outcome, servers and library presence. It says what
 * `status` and `outcome` cannot: a finished download the library has not
 * picked up yet is `processing`, not `available`. Older servers omit it, and a
 * value this client does not know falls back to `status` and `outcome`.
 */
object RequestUserState {
    const val Pending = "pending"
    const val Approved = "approved"
    const val Processing = "processing"
    /** Some of a season request's seasons are in the library, not all. */
    const val PartiallyAvailable = "partially_available"
    const val Available = "available"
    const val Declined = "declined"
    const val Cancelled = "cancelled"
    const val Failed = "failed"
}

@Serializable
data class RequestState(
    val status: String? = null,
    /** The active request's user-facing [RequestUserState]; absent on older servers. */
    val state: String? = null,
    val requestable: Boolean = false,
    val reason: String = "",
    @SerialName("request_id") val requestId: String? = null,
    /** The viewer hears when the title becomes available: they requested it or follow it. False on older servers. */
    val following: Boolean = false,
    /** The viewing profile made the active request, so there is nothing to follow. */
    @SerialName("requested_by_viewer") val requestedByViewer: Boolean = false,
)

@Serializable
data class RequestMediaResult(
    @SerialName("media_type") val mediaType: String,
    @SerialName("tmdb_id") val tmdbId: Int,
    val title: String,
    val year: Int? = null,
    val overview: String = "",
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val popularity: Double? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
    val availability: String = RequestAvailability.Missing,
    @SerialName("library_content_id") val libraryContentId: String? = null,
    val request: RequestState = RequestState(),
)

@Serializable
data class RequestMediaPage(
    val page: Int = 1,
    @SerialName("total_pages") val totalPages: Int = 1,
    @SerialName("total_results") val totalResults: Int = 0,
    val results: List<RequestMediaResult> = emptyList(),
)

@Serializable
data class RequestDiscoverySection(
    val key: String,
    val title: String,
    val page: Int = 1,
    @SerialName("total_pages") val totalPages: Int = 1,
    @SerialName("total_results") val totalResults: Int = 0,
    val results: List<RequestMediaResult> = emptyList(),
    /**
     * The page to ask for next when the server read several pages to fill
     * this one (page + 1 would repeat titles); past [totalPages] when that
     * read reached the end. Null when page + 1 applies.
     */
    @SerialName("next_page") val nextPage: Int? = null,
)

/** One row of the server's Discover layout, in page order. */
@Serializable
data class RequestDiscoverRowRef(
    val key: String,
    /**
     * tmdb_chart, tmdb_discover, tmdb_list or mdblist for a row of titles;
     * studios, networks or genres for a brand row. The server may add more.
     */
    val type: String = "",
    val title: String = "",
)

@Serializable
data class RequestsDiscoverResponse(
    @kotlinx.serialization.Required @SerialName("items") val sections: List<RequestDiscoverySection> = emptyList(),
    /** Every row the server's layout shows, in order; empty from a server without layouts. */
    @SerialName("row_order") val rowOrder: List<RequestDiscoverRowRef> = emptyList(),
)

@Serializable
data class RequestCastMember(
    val name: String,
    val character: String = "",
    @SerialName("profile_path") val profilePath: String? = null,
    val order: Int = 0,
)

@Serializable
data class RequestMediaDetail(
    @SerialName("media_type") val mediaType: String,
    @SerialName("tmdb_id") val tmdbId: Int,
    @SerialName("imdb_id") val imdbId: String = "",
    @SerialName("tvdb_id") val tvdbId: Int? = null,
    val title: String,
    @SerialName("original_title") val originalTitle: String = "",
    val tagline: String = "",
    val overview: String = "",
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val year: Int? = null,
    val runtime: Int? = null,
    val genres: List<String> = emptyList(),
    @SerialName("vote_average") val voteAverage: Double? = null,
    @SerialName("vote_count") val voteCount: Int? = null,
    val status: String = "",
    val homepage: String = "",
    @SerialName("content_rating") val contentRating: String = "",
    @SerialName("production_companies") val productionCompanies: List<String> = emptyList(),
    @SerialName("number_of_seasons") val numberOfSeasons: Int? = null,
    @SerialName("number_of_episodes") val numberOfEpisodes: Int? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("last_air_date") val lastAirDate: String? = null,
    val networks: List<String> = emptyList(),
    val cast: List<RequestCastMember> = emptyList(),
    val director: String = "",
    val creators: List<String> = emptyList(),
    val recommendations: List<RequestMediaResult> = emptyList(),
    val availability: String = RequestAvailability.Missing,
    @SerialName("library_content_id") val libraryContentId: String? = null,
    val request: RequestState = RequestState(),
)

@Serializable
data class CreateMediaRequest(
    @SerialName("media_type") val mediaType: String,
    @SerialName("tmdb_id") val tmdbId: Int,
    @SerialName("tvdb_id") val tvdbId: Int? = null,
    @SerialName("imdb_id") val imdbId: String = "",
    val title: String,
    val year: Int? = null,
    val overview: String = "",
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    /** Series only: the season numbers to request; null asks for every aired season not yet complete. */
    val seasons: List<Int>? = null,
    /** A season card's catalog ID lets the server reject a changed series match or episode order. */
    @SerialName("catalog_season_id") val catalogSeasonId: String? = null,
)

/**
 * What a season page offers for requesting that season
 * (`getCatalogItemRequestState`): the answer the series' request page gives
 * for it, with the exact [request] body that asks for it when it can be
 * requested now.
 */
data class SeasonRequestOffer(
    val seasonNumber: Int,
    val state: State,
    /** Set exactly when [state] is [State.Requestable]; it names only this season. */
    val request: CreateMediaRequest? = null,
    /** Someone else requested the season ([State.Requested]): the viewer can follow that request. */
    val follow: Follow? = null,
    /** Coverage alone does not confirm a submission by this viewer. */
    val requestedByViewer: Boolean? = null,
) {
    enum class State { Requestable, Requested, None }

    /** The series' request, followed by its [tmdbId]; [following] when the viewer already hears of it. */
    data class Follow(val tmdbId: Int, val following: Boolean)
}

/** A request for this title, as the request page sends it. */
fun RequestMediaDetail.toCreateMediaRequest(): CreateMediaRequest = CreateMediaRequest(
    mediaType = mediaType,
    tmdbId = tmdbId,
    tvdbId = tvdbId,
    imdbId = imdbId,
    title = title,
    year = year,
    overview = overview,
    posterPath = posterPath,
    backdropPath = backdropPath,
)

@Serializable
data class RequestTarget(
    val id: String,
    @SerialName("request_id") val requestId: String,
    @SerialName("integration_id") val integrationId: String = "",
    @SerialName("integration_kind") val integrationKind: String = "",
    @SerialName("instance_name") val instanceName: String = "",
    val quality: String = "",
    @SerialName("is_anime") val isAnime: Boolean = false,
    @SerialName("external_id") val externalId: String = "",
    @SerialName("external_status") val externalStatus: String = "",
    val status: String = RequestStatus.Pending,
    @SerialName("last_error") val lastError: String = "",
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class MediaRequest(
    val id: String,
    val provider: String = "",
    @SerialName("media_type") val mediaType: String,
    @SerialName("tmdb_id") val tmdbId: Int,
    @SerialName("tvdb_id") val tvdbId: Int? = null,
    @SerialName("imdb_id") val imdbId: String = "",
    val title: String,
    val year: Int? = null,
    val overview: String = "",
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    val status: String,
    val outcome: String,
    /** What to show the user ([RequestUserState]); absent on older servers. */
    val state: String? = null,
    @SerialName("requested_by_user_id") val requestedByUserId: String? = null,
    @SerialName("requested_by_profile_id") val requestedByProfileId: String = "",
    @SerialName("integration_kind") val integrationKind: String = "",
    @SerialName("is_anime") val isAnime: Boolean = false,
    val targets: List<RequestTarget> = emptyList(),
    @SerialName("external_id") val externalId: String = "",
    @SerialName("external_status") val externalStatus: String = "",
    @SerialName("library_content_id") val libraryContentId: String? = null,
    /** Admins only: why the last submission to a download server failed. */
    @SerialName("last_error") val lastError: String = "",
    /** Why the request was declined or withdrawn, when a reason was given. */
    @SerialName("outcome_reason") val outcomeReason: String = "",
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("approved_at") val approvedAt: String? = null,
    @SerialName("completed_at") val completedAt: String? = null,
) {
    val isActive: Boolean get() = outcome == RequestOutcome.Active

    /**
     * The server's rule for `removeFailedRequest`: it failed and delivered
     * nothing. One that delivered a quality before failing stays as the record of that copy.
     */
    val isRemovableFailure: Boolean
        get() = outcome == RequestOutcome.Failed && targets.none { it.status == RequestStatus.Completed }
}

@Serializable
data class RequestsListResponse(
    @kotlinx.serialization.Required @SerialName("items") val requests: List<MediaRequest> = emptyList(),
    @kotlinx.serialization.Required val page: org.siloserver.silo.network.apiv2.PageInfo = org.siloserver.silo.network.apiv2.PageInfo(hasMore = false),
)

/**
 * `GET /api/v2/requests/status`. The contract requires `allowed` and `state`;
 * they decode as optional so a response without them fails closed.
 */
@Serializable
data class RequestsFeatureStatus(
    @SerialName("requests_enabled") val requestsEnabled: Boolean,
    val allowed: Boolean? = null,
    val state: String? = null,
    /** The server takes `PUT`/`DELETE /api/v2/requests/follows/{media_type}/{tmdb_id}`; absent (false) on older servers. */
    @SerialName("follow_supported") val followSupported: Boolean = false,
    /** The server takes `DELETE /api/v2/requests/{id}` for a failed request; absent (false) on older servers. */
    @SerialName("remove_failed_supported") val removeFailedSupported: Boolean = false,
    /** A series already in the library can be requested for the seasons it is missing; absent (false) on older servers. */
    @SerialName("missing_seasons_requestable") val missingSeasonsRequestable: Boolean = false,
) {
    /** The feature is on and this profile may use it; a blocked account sees `allowed: false`. */
    val isAvailable: Boolean
        get() = requestsEnabled && allowed == true && state == "available"
}

/**
 * `GET /api/v2/capabilities/person-missing-titles`. A server without the read
 * answers 404, which callers treat the same as a state other than `available`.
 */
@Serializable
data class PersonMissingTitlesCapability(
    val state: String,
    val allowed: Boolean? = null,
)

/**
 * One page of `GET /api/v2/catalog/people/{id}/missing-titles`: the person's
 * movies and series the library does not have, newest first and undated
 * titles last. [page] carries the cursor for the next page.
 * Without a TMDB ID ([tmdbLinked] false) there is no list to read. The
 * whole envelope is required, as the contract documents: a reply without
 * [items] or [page] fails to decode and the page offers its retry, rather
 * than showing an empty or silently ended list.
 */
@Serializable
data class PersonMissingTitles(
    @SerialName("tmdb_linked") val tmdbLinked: Boolean,
    val items: List<PersonMissingTitle>,
    val page: PageInfo,
)

/**
 * One title of [PersonMissingTitles]: a request card ([result]) plus the
 * person's credits on it. On the wire the roles sit beside the card's own
 * fields, so the card decodes from the same object.
 */
@Serializable(with = PersonMissingTitleSerializer::class)
data class PersonMissingTitle(
    val result: RequestMediaResult,
    val roles: List<String> = emptyList(),
) {
    /** The roles on one line, as written: "Rachel, Executive Producer". */
    val rolesLine: String get() = roles.filter { it.isNotBlank() }.joinToString(", ")
}

internal object PersonMissingTitleSerializer : KSerializer<PersonMissingTitle> {
    private val roles = ListSerializer(String.serializer())

    override val descriptor = buildClassSerialDescriptor("PersonMissingTitle")

    override fun deserialize(decoder: Decoder): PersonMissingTitle {
        val input = decoder as JsonDecoder
        val element = input.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("A missing title must be a JSON object")
        return PersonMissingTitle(
            result = input.json.decodeFromJsonElement(RequestMediaResult.serializer(), element),
            // A null list reads as none, as SiloJson's coerceInputValues does for other fields.
            roles = element["roles"]?.takeUnless { it is JsonNull }?.let { input.json.decodeFromJsonElement(roles, it) }.orEmpty(),
        )
    }

    override fun serialize(encoder: Encoder, value: PersonMissingTitle) {
        val output = encoder as JsonEncoder
        val card = output.json.encodeToJsonElement(RequestMediaResult.serializer(), value.result) as JsonObject
        output.encodeJsonElement(JsonObject(card + ("roles" to output.json.encodeToJsonElement(roles, value.roles))))
    }
}
