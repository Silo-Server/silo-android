package org.siloserver.silo.model.request

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.network.ApiResult

/**
 * Sorts a failed create or cancel into the two outcomes the UI
 * treats differently. All of them are `non_retryable`: the server keeps no
 * request identity, so a resend after an uncertain outcome can act twice.
 *
 * - **Definite:** the server answered with an error. Show it; the user may try again.
 * - **Uncertain:** the request may have reached the server but no usable answer
 *   came back. Never resend; hold the action until a fresh read shows what happened.
 */
object RequestMutationFailure {
    fun isUncertain(result: ApiResult<*>): Boolean = when (result) {
        is ApiResult.Success -> false
        // A received answer this client couldn't read: the server acted. A
        // gateway error without the server's own problem body came from a
        // proxy, which may have forwarded the call before giving up on it.
        is ApiResult.Error -> (result.code == 0 && result.error == "invalid_response") ||
            (result.code in GatewayErrors && result.error.isEmpty())
        // Refused before a byte left the device, or never connected: nothing happened.
        is ApiResult.NetworkError -> generateSequence(result.exception) { it.cause?.takeIf { cause -> cause !== it } }
            .none { it::class.simpleName in NeverConnected }
    }

    private val GatewayErrors = setOf(502, 503, 504)

    private val NeverConnected = setOf(
        "UnknownHostException",
        "ConnectException",
        "ConnectTimeoutException",
        "NoRouteToHostException",
        "UnresolvedAddressException",
    )
}

/**
 * What a request mutation tells the user, as a message near the action or a
 * one-time notice. Code compares these (a hold clears only its own message),
 * so each fixed message is its own value.
 */
sealed class RequestActionMessage(val text: UiText) {
    data object UnconfirmedSubmit : RequestActionMessage(UiText.Key(SharedString.RequestUnconfirmedSubmit))
    data object UnconfirmedCancel : RequestActionMessage(UiText.Key(SharedString.RequestUnconfirmedCancel))
    data object UnconfirmedRemove : RequestActionMessage(UiText.Key(SharedString.RequestUnconfirmedRemove))

    /** Removing a failed request (the web's copy). */
    data object Removed : RequestActionMessage(UiText.Key(SharedString.RequestRemoved))

    /** A 409 on removal: an admin retried the request, or the library completed it, since the list loaded. */
    data object RemoveConflict : RequestActionMessage(UiText.Key(SharedString.RequestRemoveConflict))

    /** Confirmations for following a title someone else requested (the web's toasts). */
    data object Followed : RequestActionMessage(UiText.Key(SharedString.RequestFollowed))
    data object Unfollowed : RequestActionMessage(UiText.Key(SharedString.RequestUnfollowed))

    /** A definite failure; see [failure]. */
    data class Failed(val reason: UiText) : RequestActionMessage(reason)

    companion object {
        /**
         * A definite failure. v2 folds "already requested", "already
         * available", and "invalid state" into one `conflict` problem, and the quota
         * message carries the counts, so the problem's detail is the most specific
         * copy there is.
         */
        fun failure(result: ApiResult<*>, fallback: SharedString): RequestActionMessage = Failed(
            when {
                result is ApiResult.Error && result.error == "validation_failed" -> RequestReasonKind.NotSubmitted.text
                result is ApiResult.Error && result.error in CapabilityOff -> RequestReasonKind.RequestsOff.text
                else -> result.errorText(fallback)
            },
        )

        /** The server refused because the feature is off: the caller should re-read its capability. */
        fun isCapabilityOff(result: ApiResult<*>): Boolean = result is ApiResult.Error && result.error in CapabilityOff

        private val CapabilityOff = setOf("capability_disabled", "capability_not_configured", "capability_unsupported")
    }
}

/**
 * A cancel sent without a usable answer. A timed-out
 * call can still be running on the server when the next read comes back, so an
 * unchanged request proves nothing: the hold lasts until the request changes or
 * leaves the list. It lapses after [Lifetime], read or not, so a call that never
 * arrived doesn't lock the row forever. Releasing it can't double an action: the
 * server applies each one only from the state it expects.
 */
class RequestActionHold(
    val requestId: String,
    val updatedAt: String,
    private val since: TimeMark,
    private val lifetime: Duration = Lifetime,
) {
    constructor(request: MediaRequest, timeSource: TimeSource = TimeSource.Monotonic, lifetime: Duration = Lifetime) :
        this(request.id, request.updatedAt, timeSource.markNow(), lifetime)

    /** Whether a complete read ([current] is the request's entry in it, or null when gone) shows what the held call did. */
    fun isSettled(current: MediaRequest?): Boolean {
        if (current == null || current.id != requestId) return true
        return current.updatedAt != updatedAt || since.elapsedNow() >= lifetime
    }

    companion object {
        val Lifetime: Duration = 60.seconds
    }
}

/**
 * A create, settings save or cancel that was sent without a usable answer. It
 * concerns one selection of a title; the title's other copies stay available.
 * Nothing here is ever sent again on its own.
 */
sealed interface UnconfirmedRequestAction {
    /** The same action can't be sent again yet. */
    val held: Boolean

    /** Whether a complete read of the user's requests ([records]) answers what happened. */
    fun isSettledBy(records: List<MediaRequest>): Boolean

    data class Create(
        val version: String?,
        val seasons: List<Int>?,
        /** The seasons its record will name, none for a movie; null when that isn't known, and then no record confirms it. */
        val expectedSeasons: Set<Int>?,
        val options: List<SavedRequestOption>,
        /** The user's requests before this one was sent; null when no complete read says. */
        val earlierIds: Set<String>?,
        val profileId: String?,
        override val held: Boolean = true,
    ) : UnconfirmedRequestAction {
        override fun isSettledBy(records: List<MediaRequest>): Boolean = earlierIds != null && expectedSeasons != null && records.any {
            it.id !in earlierIds && it.requestedByProfileId == profileId.orEmpty() &&
                it.requestedVersion == version && (version != null || it.resultLabels.isEmpty()) &&
                it.seasons.toSet() == expectedSeasons && it.options.containsAll(options)
        }

        /** Whether asking for [version] of [seasons] (null: the automatic choice) could order the same copy twice. */
        fun covers(version: String?, seasons: List<Int>?): Boolean {
            val sameVersion = this.version == version ||
                (this.version != null && version != null && (this.version == Both || version == Both))
            return sameVersion && (this.seasons == null || seasons == null || this.seasons.any { it in seasons })
        }
    }

    data class Edit(
        val id: String,
        val options: List<SavedRequestOption>,
        override val held: Boolean = true,
    ) : UnconfirmedRequestAction {
        /** Stored, or the request is gone or past the point where its settings can change. */
        override fun isSettledBy(records: List<MediaRequest>): Boolean {
            val record = records.find { it.id == id } ?: return true
            return !record.isActive || record.status != RequestStatus.Pending || record.options.containsAll(options)
        }
    }

    data class Cancel(val hold: RequestActionHold) : UnconfirmedRequestAction {
        override val held get() = true

        override fun isSettledBy(records: List<MediaRequest>): Boolean {
            val record = records.find { it.id == hold.requestId }
            // Without the record from before the cancel, only its end is proof.
            return if (hold.updatedAt.isEmpty()) record?.isActive != true else hold.isSettled(record)
        }
    }

    companion object {
        private const val Both = "both"
    }
}

/**
 * The compact card state implied by a full request record, so every visible
 * card flips its status after a create or cancel without a refetch. Active
 * requests block re-requesting; cancelled ones re-open the affordance.
 */
fun MediaRequest.toRequestState(): RequestState = when (outcome) {
    RequestOutcome.Cancelled -> RequestState(requestable = true)
    // Re-requesting is allowed after a decline or failure, but the state stays
    // visible so the card explains itself.
    RequestOutcome.Declined, RequestOutcome.Failed -> RequestState(
        status = status,
        state = state,
        requestable = true,
        requestId = id,
    )
    else -> RequestState(
        status = status,
        state = state,
        requestable = false,
        requestId = id,
    )
}

/**
 * What a card shows for a title whose requests changed while its state could
 * not be read again: no status, and no claim that it can be requested.
 */
val UnreadRequestState = RequestState(reason = RequestUnconfirmedToken)

val RequestState.isUnread: Boolean get() = reason == RequestUnconfirmedToken

/** Requestable with no request under way, so a new request alone decides what the title shows next. */
val RequestState.isOpenToFirstRequest: Boolean
    get() = requestable && RequestDisplayState.of(RequestAvailability.Missing, this).let { it == null || it is RequestDisplayState.NeedsAttention }

/**
 * A title's newest known request state. Only a read of the title can say what
 * remains after a cancel, an edit or another copy: the server leaves other
 * accounts' requests out of the answer to the change itself.
 */
data class RequestTitleEvent(val mediaType: String, val tmdbId: Int, val state: RequestState)

fun List<RequestMediaResult>.applyingTitleState(event: RequestTitleEvent): List<RequestMediaResult> =
    map { if (it.mediaType == event.mediaType && it.tmdbId == event.tmdbId) it.copy(request = event.state) else it }

/** This state once the server deleted [record]: requestable again, unless it shows a different request. */
fun RequestState.without(record: MediaRequest): RequestState =
    if (requestId == record.id) RequestState(requestable = true) else this

/** These results once the server deleted [record]. */
fun List<RequestMediaResult>.applyingRemoval(record: MediaRequest): List<RequestMediaResult> =
    map { if (record.mediaType == it.mediaType && record.tmdbId == it.tmdbId) it.copy(request = it.request.without(record)) else it }

/**
 * The viewer started or stopped following one title. [state] is the server's
 * answer to a follow; an unfollow answers with no body, so it is null and only
 * [following] changes.
 */
data class RequestFollowEvent(
    val mediaType: String,
    val tmdbId: Int,
    val following: Boolean,
    val state: RequestState?,
    val sequence: Long,
)

/**
 * This state after the viewer's follow or unfollow: the server's answer to a
 * follow when there is one, keeping the request id it may leave out, or just
 * the flag for an unfollow, which answers with no body.
 */
fun RequestState.applyingFollow(event: RequestFollowEvent): RequestState =
    event.state?.let { it.copy(requestId = it.requestId ?: requestId) } ?: copy(following = event.following)

fun List<RequestMediaResult>.applyingFollowUpdate(event: RequestFollowEvent): List<RequestMediaResult> =
    map { if (it.mediaType == event.mediaType && it.tmdbId == event.tmdbId) it.copy(request = it.request.applyingFollow(event)) else it }
