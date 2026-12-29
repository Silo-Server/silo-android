package org.siloserver.silo.model.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/**
 * Where subtitles are drawn: at [position], the preset in the subtitle
 * appearance, unless the viewer moved them on this device. [x] and [y] are
 * that move, stored as `player.subtitle_place`.
 */
data class SubtitlePlacement(
    val position: SubtitlePositionPreset = SubtitlePositionPreset.Bottom,
    /** Sideways shift of the text's centre in percent of the frame's width, positive to the right. */
    val x: Int? = null,
    /** Height from 0, the bottom edge of the screen, to 100, the top edge. Null: [position] decides. */
    val y: Int? = null,
) {
    val isMoved: Boolean
        get() = y != null || (x ?: 0) != 0

    /**
     * [y], or where [position] puts text [stackHeight] tall, about one line
     * unless it was measured. Like [titleSafe], the part a TV's presets keep
     * free at each edge, it is a part of the picture's height.
     */
    fun shownHeight(titleSafe: Float = 0f, stackHeight: Float = LINE_HEIGHT): Int {
        fun above(edge: Float) = (edge / (1f - stackHeight) * 100f).roundToInt()
        return y ?: when (position) {
            SubtitlePositionPreset.Bottom -> above(0.06f)
            SubtitlePositionPreset.LowerThird -> above(0.18f)
            SubtitlePositionPreset.Top -> above(1f - stackHeight - titleSafe - 0.01f * (1f - 2f * titleSafe))
        }
    }

    fun unmoved(): SubtitlePlacement = SubtitlePlacement(position)

    fun atHeight(height: Int): SubtitlePlacement = copy(y = height.coerceIn(Y_RANGE))

    fun shiftedTo(shift: Int): SubtitlePlacement = copy(x = shift.coerceIn(X_RANGE).takeIf { it != 0 })

    /**
     * Moved by [right] and [up] steps. The first step up or down starts from
     * [measuredHeight], where the text is now. A preset can put tall text past
     * an edge, below 0 or above 100: then a step back goes to that edge, and
     * one further out does nothing. A sideways step leaves
     * the height alone.
     */
    fun movedBy(right: Int, up: Int, measuredHeight: Int = shownHeight()): SubtitlePlacement {
        val shifted = if (right == 0) this else shiftedTo((x ?: 0) + right)
        if (up == 0) return shifted
        val from = y ?: measuredHeight
        val nearest = from.coerceIn(Y_RANGE)
        return when {
            nearest == from -> (from + up).coerceIn(Y_RANGE).let { if (it == from) shifted else shifted.atHeight(it) }
            (nearest - from > 0) == (up > 0) -> shifted.atHeight(nearest)
            else -> shifted
        }
    }

    /** The move as `player.subtitle_place` stores it, or empty while there is none and the row has to go. */
    fun placeJson(): String {
        if (!isMoved) return ""
        return buildJsonObject {
            x?.takeIf { it != 0 }?.let { put(X_FIELD, it) }
            y?.let { put(Y_FIELD, it) }
        }.toString()
    }

    /** This preset with the move [json] holds. Anything that isn't a valid coordinate counts as not moved. */
    fun withPlace(json: String): SubtitlePlacement {
        val stored = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject ?: return unmoved()
        fun coordinate(field: String, range: IntRange): Int? =
            (stored[field] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in range }
        return SubtitlePlacement(position, coordinate(X_FIELD, X_RANGE)?.takeIf { it != 0 }, coordinate(Y_FIELD, Y_RANGE))
    }

    companion object {
        val X_RANGE = -20..20
        val Y_RANGE = 0..100

        /** About what one line takes of the picture's height. */
        private const val LINE_HEIGHT = 0.1f

        private const val X_FIELD = "positionX"
        private const val Y_FIELD = "positionY"
    }
}
