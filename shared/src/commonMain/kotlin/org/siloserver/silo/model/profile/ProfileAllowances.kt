package org.siloserver.silo.model.profile

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A movie or series a profile may watch above its rating or advisory-age limit, or that could be allowed. */
@Serializable
data class AllowedTitle(
    @SerialName("content_id") val id: String,
    val title: String,
    val type: String,
    val year: Int? = null,
)

/** A collection whose titles a profile may watch above its limit. */
@Serializable
data class AllowedCollection(
    @SerialName("collection_id") val id: String,
    val name: String,
    @SerialName("item_count") val itemCount: Int = 0,
    /**
     * False while the collection allows nothing: a server collection that is
     * hidden, or a personal one that is no longer a manual collection of the
     * primary profile.
     */
    val live: Boolean = true,
)

/** What is allowed, by the path segment the server keeps it under. */
enum class AllowanceKind(internal val path: String) {
    Title("allowed-titles"),
    PersonalCollection("allowed-collections"),
    ServerCollection("allowed-server-collections"),
}

/** What lets a profile watch one title above its limit. */
enum class TitleStanding {
    /** The title's own allowance, whether or not a collection allows it too. */
    Allowed,

    /** Only an allowed collection. */
    AllowedByCollection,

    /** Nothing, or the title is within the limit anyway. */
    NotAllowed,
}

/** One page of a profile's allowed titles, newest first. [nextCursor] is null on the last one. */
data class AllowedTitlesPage(val titles: List<AllowedTitle>, val nextCursor: String?)

data class TitleAllowanceCapability(val available: Boolean, val serverCollections: Boolean)

/**
 * The server takes allowances only for a profile with a limit to allow titles
 * above. The primary profile manages them and has none itself.
 */
val Profile.canHaveAllowances: Boolean
    get() = !isPrimary && (!maxContentRating.isNullOrEmpty() || maxAdvisoryAge != null)
