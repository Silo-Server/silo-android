package org.siloserver.silo.model.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The three dynamic ranges `playback.subtitle_brightness` keeps a value for.
 * HDR covers HDR10, HDR10+ and HLG; Dolby Vision is separate because its
 * mastering and the panel's tone mapping usually put subtitles at a different
 * apparent brightness than HDR10 on the same screen.
 */
enum class SubtitleDynamicRange { Sdr, Hdr, DolbyVision }

/**
 * `playback.subtitle_brightness` (contract revision 32): how bright subtitles
 * draw, in percent of their normal brightness, for each dynamic range.
 *
 * Brightness scales colour, not opacity: a dimmed subtitle keeps its
 * background box and outline as opaque as before, it is just darker. Kept
 * apart from [SubtitleAppearance] so an older client that rewrites the
 * appearance object cannot drop it, and so a device can keep its own HDR and
 * Dolby Vision values while the profile's font and size still apply.
 */
@Serializable
data class SubtitleBrightness(
    val sdr: Int = MAX,
    val hdr: Int = MAX,
    val dolbyVision: Int = MAX,
) {
    /** Each range clamped to the contract's [MIN]..[MAX]. */
    fun sanitized(): SubtitleBrightness {
        val safe = SubtitleBrightness(
            sdr = sdr.coerceIn(MIN, MAX),
            hdr = hdr.coerceIn(MIN, MAX),
            dolbyVision = dolbyVision.coerceIn(MIN, MAX),
        )
        return if (safe == this) this else safe
    }

    fun forRange(range: SubtitleDynamicRange): Int = when (range) {
        SubtitleDynamicRange.Sdr -> sdr
        SubtitleDynamicRange.Hdr -> hdr
        SubtitleDynamicRange.DolbyVision -> dolbyVision
    }.coerceIn(MIN, MAX)

    fun withRange(range: SubtitleDynamicRange, value: Int): SubtitleBrightness {
        val clamped = value.coerceIn(MIN, MAX)
        return when (range) {
            SubtitleDynamicRange.Sdr -> copy(sdr = clamped)
            SubtitleDynamicRange.Hdr -> copy(hdr = clamped)
            SubtitleDynamicRange.DolbyVision -> copy(dolbyVision = clamped)
        }
    }

    fun toJsonString(): String = JSON.encodeToString(serializer(), sanitized())

    companion object {
        const val MIN: Int = 10
        const val MAX: Int = 100

        /** Steps the pickers offer, brightest first. */
        val STEPS: List<Int> = (MAX downTo MIN step 10).toList()

        val DEFAULT: SubtitleBrightness = SubtitleBrightness()

        /** The settings manifest revision that introduced the setting. */
        const val MIN_MANIFEST_REVISION: Int = 32

        fun isSupported(manifestRevision: Int?): Boolean =
            manifestRevision == null || manifestRevision >= MIN_MANIFEST_REVISION

        val JSON: Json = Json {
            encodeDefaults = true
            explicitNulls = false
            ignoreUnknownKeys = true
        }

        /**
         * Decodes a stored or served value. A missing field takes its default,
         * so a sparse `{"hdr":70}` keeps SDR and Dolby Vision at 100; anything
         * unreadable is the default.
         */
        fun decode(json: String?): SubtitleBrightness {
            if (json.isNullOrBlank()) return DEFAULT
            return try {
                JSON.decodeFromString(serializer(), json).sanitized()
            } catch (_: Throwable) {
                DEFAULT
            }
        }
    }
}
