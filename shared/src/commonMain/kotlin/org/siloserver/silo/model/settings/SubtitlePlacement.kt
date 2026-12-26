package org.siloserver.silo.model.settings

/**
 * Where the viewer put the subtitles: the position part of a
 * [SubtitleAppearance]. Every change goes through here so the fields that
 * have to move together do.
 */
data class SubtitlePlacement(
    val position: SubtitlePositionPreset = SubtitlePositionPreset.Bottom,
    val x: Int? = null,
    val y: Int? = null,
    val positionBeforeMove: SubtitlePositionPreset? = null,
) {
    /** The usual place: nothing moved, and no older preset either. */
    val isDefault: Boolean
        get() = y == null && (x ?: 0) == 0 && position == SubtitlePositionPreset.Bottom

    /** [y], or about where [position] puts text while nothing is measured. */
    val shownHeight: Int
        get() = y ?: when (position) {
            SubtitlePositionPreset.Bottom -> 7
            SubtitlePositionPreset.LowerThird -> 20
            SubtitlePositionPreset.Top -> 99
        }

    /** At [height], keeping the nearest preset beside it for apps that only know those. */
    fun atHeight(height: Int): SubtitlePlacement {
        val next = height.coerceIn(Y_RANGE)
        return copy(
            position = presetFor(next),
            y = next,
            positionBeforeMove = if (y == null) position else positionBeforeMove,
        )
    }

    /** One press of a Height control in a menu: to the next multiple of 5 up or down. */
    fun heightStep(up: Boolean): SubtitlePlacement =
        atHeight(if (up) (shownHeight / 5 + 1) * 5 else (shownHeight + 4) / 5 * 5 - 5)

    fun shiftedTo(shift: Int): SubtitlePlacement = copy(x = shift.coerceIn(X_RANGE))

    /**
     * Moved by [right] and [up] steps. The first step up or down starts from
     * [currentHeight], where the text is now; a sideways one leaves the height
     * alone.
     */
    fun movedBy(right: Int, up: Int, currentHeight: Int = shownHeight): SubtitlePlacement {
        val shifted = if (right == 0) this else shiftedTo((x ?: 0) + right)
        return if (up == 0) shifted else shifted.atHeight((y ?: currentHeight) + up)
    }

    companion object {
        val X_RANGE = -20..20
        val Y_RANGE = 0..100

        /** The usual place, and what Reset writes. */
        val DEFAULT = SubtitlePlacement()

        /** A preset chosen in an app that only knows presets; it replaces a free position. */
        fun ofPreset(position: SubtitlePositionPreset) = SubtitlePlacement(position)

        fun presetFor(height: Int): SubtitlePositionPreset = when {
            height < 18 -> SubtitlePositionPreset.Bottom
            height < 50 -> SubtitlePositionPreset.LowerThird
            else -> SubtitlePositionPreset.Top
        }
    }
}
