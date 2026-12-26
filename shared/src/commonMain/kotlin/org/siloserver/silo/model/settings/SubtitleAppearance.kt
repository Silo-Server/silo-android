package org.siloserver.silo.model.settings

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * `wire` repeats what each `@SerialName` declares. It is spelled out as a
 * property so the granular, client-local `subtitle.*` slots can be parsed and
 * written without a JSON round-trip — see [SubtitleAppearanceProjection] — and
 * so a rename cannot change the enum's wire form on one path only.
 */
@Serializable
enum class SubtitleFontSizePreset(val wire: String) {
    @SerialName("small") Small("small"),
    @SerialName("medium") Medium("medium"),
    @SerialName("large") Large("large"),
    @SerialName("xlarge") XLarge("xlarge"),
    @SerialName("xxlarge") XXLarge("xxlarge"),
}

val SubtitleFontSizePreset.pointSize: Double
    get() = when (this) {
        SubtitleFontSizePreset.Small -> 36.0
        SubtitleFontSizePreset.Medium -> 44.0
        SubtitleFontSizePreset.Large -> 56.0
        SubtitleFontSizePreset.XLarge -> 68.0
        SubtitleFontSizePreset.XXLarge -> 82.0
    }

@Serializable
enum class SubtitleBackgroundStylePreset(val wire: String) {
    @SerialName("box") Box("box"),
    @SerialName("shadow") Shadow("shadow"),
    @SerialName("outline") Outline("outline"),
    @SerialName("none") None("none"),
}

@Serializable
enum class SubtitlePositionPreset(val wire: String) {
    @SerialName("bottom") Bottom("bottom"),
    @SerialName("lower-third") LowerThird("lower-third"),
    @SerialName("top") Top("top"),
}

val SubtitlePositionPreset.legacyPosition: Int
    get() = when (this) {
        SubtitlePositionPreset.Top -> 0
        SubtitlePositionPreset.LowerThird -> 70
        SubtitlePositionPreset.Bottom -> 100
    }

@Serializable
data class SubtitleAppearance(
    val fontSize: SubtitleFontSizePreset = SubtitleFontSizePreset.Large,
    val fontFamily: String = SANS_SERIF,
    val fontColor: String = "#ffffff",
    val textOpacity: Int = 100,
    val backgroundColor: String = "#000000",
    val backgroundStyle: SubtitleBackgroundStylePreset = SubtitleBackgroundStylePreset.Box,
    val backgroundOpacity: Int = 75,
    val textOutline: Boolean = false,
    val textOutlineColor: String = "#000000",
    /**
     * Where subtitles sat before they could be moved freely. Still what
     * decides while [positionY] is absent; with it, only the nearest preset
     * for apps that don't know the two fields below.
     */
    val position: SubtitlePositionPreset = SubtitlePositionPreset.Bottom,
    /** Sideways shift of the text's centre in percent of the player's width, positive to the right. Absent is 0. */
    val positionX: Int? = null,
    /** Height from 0 (lowest) to 100 (highest). Absent: [position] decides. */
    val positionY: Int? = null,
    /**
     * The preset in effect before [positionY] took over, as far as this device
     * knows. Kept on the device only: picture subtitles can't be moved freely
     * and stay where that preset put them ([fixedPosition]).
     */
    @Transient val positionBeforeMove: SubtitlePositionPreset? = null,
) {
    /** The preset for everything the free position doesn't move. */
    val fixedPosition: SubtitlePositionPreset
        get() = if (positionY == null) position else positionBeforeMove ?: SubtitlePositionPreset.Bottom

    val placement: SubtitlePlacement
        get() = SubtitlePlacement(position, positionX, positionY, positionBeforeMove)

    fun withPlacement(placement: SubtitlePlacement): SubtitleAppearance = copy(
        position = placement.position,
        positionX = placement.x,
        positionY = placement.y,
        positionBeforeMove = placement.positionBeforeMove,
    )

    fun sanitized(): SubtitleAppearance {
        val safeFontColor = if (isValidHex(fontColor)) fontColor else DEFAULT.fontColor
        val safeBackgroundColor = if (isValidHex(backgroundColor)) backgroundColor else DEFAULT.backgroundColor
        val safeOutlineColor = if (isValidHex(textOutlineColor)) textOutlineColor else DEFAULT.textOutlineColor
        val clampedOpacity = backgroundOpacity.coerceIn(0, 100)
        val clampedTextOpacity = textOpacity.coerceIn(1, 100)
        val clampedX = positionX?.coerceIn(SubtitlePlacement.X_RANGE)
        val clampedY = positionY?.coerceIn(SubtitlePlacement.Y_RANGE)
        return if (
            safeFontColor == fontColor &&
            safeBackgroundColor == backgroundColor &&
            safeOutlineColor == textOutlineColor &&
            clampedOpacity == backgroundOpacity &&
            clampedTextOpacity == textOpacity &&
            clampedX == positionX &&
            clampedY == positionY
        ) {
            this
        } else {
            copy(
                fontColor = safeFontColor,
                backgroundColor = safeBackgroundColor,
                textOutlineColor = safeOutlineColor,
                backgroundOpacity = clampedOpacity,
                textOpacity = clampedTextOpacity,
                positionX = clampedX,
                positionY = clampedY,
            )
        }
    }

    fun toJsonString(): String = JSON.encodeToString(serializer(), sanitized())

    companion object {
        const val SANS_SERIF: String = "sans-serif"
        const val SERIF: String = "serif"
        const val MONOSPACE: String = "monospace"

        val DEFAULT: SubtitleAppearance = SubtitleAppearance()

        /** Wire name of [textOpacity] inside the `playback.subtitle_appearance` object. */
        const val TEXT_OPACITY_FIELD: String = "textOpacity"

        /**
         * First settings manifest revision whose `playback.subtitle_appearance`
         * schema knows [textOpacity]. The schema sets additionalProperties to
         * false, so an older server rejects the whole object when it carries
         * the field.
         */
        const val TEXT_OPACITY_MIN_MANIFEST_REVISION: Int = 14

        fun supportsTextOpacity(manifestRevision: Int): Boolean =
            manifestRevision >= TEXT_OPACITY_MIN_MANIFEST_REVISION

        /** Wire names of [positionX] and [positionY]. */
        val FREE_POSITION_FIELDS: Set<String> = setOf("positionX", "positionY")

        /** First settings manifest revision whose schema knows [FREE_POSITION_FIELDS]. */
        const val FREE_POSITION_MIN_MANIFEST_REVISION: Int = 40

        fun supportsFreePosition(manifestRevision: Int): Boolean =
            manifestRevision >= FREE_POSITION_MIN_MANIFEST_REVISION

        /** Whether a server's manifest revision decides which fields of [wire] it accepts. */
        fun dependsOnRevision(wire: JsonObject): Boolean =
            TEXT_OPACITY_FIELD in wire || FREE_POSITION_FIELDS.any(wire::containsKey)

        /** [wire] as a server at [manifestRevision] accepts it, without the fields a later revision added. */
        fun wireObjectForRevision(wire: JsonObject, manifestRevision: Int): JsonObject {
            val unknown = buildSet {
                if (!supportsTextOpacity(manifestRevision)) add(TEXT_OPACITY_FIELD)
                if (!supportsFreePosition(manifestRevision)) addAll(FREE_POSITION_FIELDS)
            }
            return if (unknown.none(wire::containsKey)) wire else JsonObject(wire - unknown)
        }

        private val JSON = Json {
            encodeDefaults = true
            // The schema has no null: an unset position is left out.
            explicitNulls = false
            ignoreUnknownKeys = true
        }

        fun decode(json: String?): SubtitleAppearance {
            if (json.isNullOrBlank()) return DEFAULT.sanitized()
            return try {
                JSON.decodeFromString(serializer(), json).sanitized()
            } catch (_: SerializationException) {
                DEFAULT.sanitized()
            } catch (_: Throwable) {
                DEFAULT.sanitized()
            }
        }

        private fun isValidHex(value: String): Boolean {
            val trimmed = if (value.startsWith("#")) value.drop(1) else value
            if (trimmed.length != 6) return false
            return trimmed.all { c ->
                (c in '0'..'9') || (c in 'a'..'f') || (c in 'A'..'F')
            }
        }
    }
}
