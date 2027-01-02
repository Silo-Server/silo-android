package org.siloserver.silo.model.catalog

import kotlin.jvm.JvmInline
import kotlin.math.ceil

/** Movies and series take the viewer's own rating; episodes, seasons and books don't. */
val ItemDetail.takesRating: Boolean get() = type.lowercase() == "movie" || type.lowercase() == "series"

/**
 * The viewer's own rating on the server's scale: 1 to 10, stars times two, so
 * 7 is three and a half stars. 0 is a draft with no stars, which saves as no
 * rating; the server never receives it.
 */
@JvmInline
value class RatingScore private constructor(val value: Int) {
    val isRated: Boolean get() = value > 0
    val isMax: Boolean get() = value == MAX

    /** What the server takes: null removes the rating. */
    val serverValue: Int? get() = value.takeIf { isRated }
    val stars: Double get() = value / 2.0

    /** Half a star more, at most five. */
    fun steppedUp(): RatingScore = of(value + 1)

    /** Half a star less, at least none. */
    fun steppedDown(): RatingScore = of(value - 1)

    /** How much of star [index] (0 is the leading star) is filled: 0, 0.5 or 1. */
    fun fillOfStar(index: Int): Float = (value - index * 2).coerceIn(0, 2) / 2f

    companion object {
        const val MAX = 10
        const val STAR_COUNT = 5
        val None = RatingScore(0)

        /** Where a TV draft starts when the title is unrated: three stars. */
        val UnratedDraft = RatingScore(6)

        /** A server rating; null is [None], and anything out of range is brought into it. */
        fun of(value: Int?): RatingScore = RatingScore((value ?: 0).coerceIn(0, MAX))

        /**
         * The score under a drag [position] stars from the first star's leading
         * edge: none before the first eighth of a star, otherwise the next half
         * star up.
         */
        fun dragged(position: Float): RatingScore =
            if (position < 0.125f) None else of(ceil(position * 2).toInt())

        /**
         * A tap fills the whole star under it. Tapping the star that already is
         * the exact rating steps it to its half, so half stars need no drag.
         */
        fun tapped(position: Float, current: RatingScore): RatingScore {
            val whole = of((position.toInt().coerceIn(0, STAR_COUNT - 1) + 1) * 2)
            return if (whole == current) whole.steppedDown() else whole
        }
    }
}
