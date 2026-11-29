package org.siloserver.silo.model.catalog

/**
 * Not interested: a profile's mark that keeps a movie or series out of its
 * recommendation and discovery rows (`/api/v2/not-interested`).
 */
object NotInterested {
    /** Only movies and series take the mark; a series mark covers its episodes. */
    fun canMark(type: String?): Boolean = type == "movie" || type == "series"

    /**
     * Whether a card or page offers the action: a movie or series whose
     * server sends `user_state.not_interested`. An older server omits it.
     */
    fun offers(type: String?, userState: MediaItemUserState?): Boolean =
        canMark(type) && userState?.notInterested != null

    /**
     * The Home rows a marked title leaves: the recommendation rows and the
     * discovery rows the server filters (`sections.HidesNotInterested`, and
     * web's `NOT_INTERESTED_HIDING_SECTION_TYPES`). Rows of what is new, in
     * progress, saved or chosen keep it.
     */
    val hidingSectionTypes: Set<String> = setOf(
        "recommended_for_you", "because_you_watched", "similar_users_liked", "taste_match",
        "hidden_gems", "critically_acclaimed", "award_winners", "forgotten_favorites",
        "format_showcase", "editorial_spotlight", "seasonal_themed", "mood_collection",
        "trending_on_server", "most_watched", "trending_discover", "genre_roulette",
        "anniversaries", "short_watches",
    )
}
