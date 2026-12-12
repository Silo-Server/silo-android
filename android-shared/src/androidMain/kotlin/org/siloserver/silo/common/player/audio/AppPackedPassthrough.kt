package org.siloserver.silo.common.player.audio

import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.AudioPassthroughEntry
import java.util.concurrent.CopyOnWriteArrayList

/** Logcat tag for everything app-packed passthrough does: `adb logcat -s SiloIecPassthrough`. */
const val APP_PACKED_PASSTHROUGH_LOG_TAG = "SiloIecPassthrough"

/**
 * Whether Silo packs TrueHD, DTS and DTS-HD into IEC 61937 itself and writes
 * the bursts to an `ENCODING_IEC61937` AudioTrack (silo-android#823).
 *
 * Off by default. While it is off nothing in the app behaves differently: the
 * capability overlay below is never applied and the app-packed audio output
 * declines every format. One instance lives for the process, so the capability
 * manager and the player factory read the same value.
 *
 * Why an opt-in rather than a probe: on Fire OS 7 with Surround Sound set to
 * Dolby Digital Plus (`encoded_surround_output=2`), the platform both
 * over-claims (it lists AC-4 and MPEG-H the receiver may not decode) and
 * converts TrueHD to DD+ and DTS-HD to the DTS core inside the HAL. Nothing the
 * app can query says the receiver decodes these formats, so the user vouches
 * for it.
 */
class AppPackedPassthroughSwitch(initial: Boolean = false) {
    @Volatile
    var enabled: Boolean = initial
        private set

    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    /** Advances on every change; guarded by `this`. */
    private var generation = 0L

    fun set(value: Boolean) {
        val changed = synchronized(this) {
            if (enabled == value) return
            enabled = value
            generation++
            // A verdict from before a toggle may be stale (the route can
            // change while the switch is off, when nothing republishes it):
            // pack nothing until the capability manager maps the route again.
            routeIsHdmi = false
            routeDecodesDts = false
            true
        }
        // A device that refused the carrier gets a fresh try after a toggle.
        if (changed) AppPackedFallback.clear()
        if (changed) listeners.forEach { it(value) }
    }

    /** Called on the thread that changes the value, after the change. */
    fun addListener(listener: (Boolean) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (Boolean) -> Unit) {
        listeners -= listener
    }

    /**
     * The route verdict behind the capability claims, published by
     * [org.siloserver.silo.common.player.AudioCapabilityManager] each time it
     * maps the route while the switch is on. The audio output packs only what
     * was claimed: nothing off HDMI, and DTS only for a sink that decodes it.
     */
    @Volatile private var routeIsHdmi = false
    @Volatile private var routeDecodesDts = false

    /**
     * The generation to pass to [publishRoute] for a mapping that starts now,
     * or null while the switch is off and nothing is mapped.
     */
    internal fun generationIfEnabled(): Long? = synchronized(this) { if (enabled) generation else null }

    /**
     * Records the verdict of a mapping that began at [generation]. A mapping
     * that a toggle overtook is dropped: it read the route before the toggle,
     * and the toggle's own refresh maps it again.
     */
    internal fun publishRoute(generation: Long, hdmi: Boolean, decodesDts: Boolean) {
        synchronized(this) {
            if (generation != this.generation) return
            // A later HDMI connection may have a different receiver. Repeated
            // probes of the current route must keep a refused kind disabled.
            if (routeIsHdmi && !hdmi) AppPackedFallback.clear()
            routeIsHdmi = hdmi
            routeDecodesDts = decodesDts
        }
    }

    /** Whether the output may pack a stream now; [dts] for the DTS family. */
    fun allowsPacking(dts: Boolean): Boolean = enabled && routeIsHdmi && (!dts || routeDecodesDts)
}

/**
 * The capability claims app-packed passthrough can honour, and only those.
 *
 * The packers handle TrueHD (MAT), DTS core and DTS-HD (type IV), so the
 * overlay advertises exactly `truehd`, `dts` and `dts_hd` and leaves every
 * other codec, entry and the spatializer flag as the route probe reported
 * them. In particular it never adds AC-4 or MPEG-H, which Fire OS lists under a
 * forced surround policy whether or not the receiver decodes them.
 */
internal object AppPackedPassthroughCapabilities {
    const val TRUEHD = "truehd"
    const val DTS = "dts"
    const val DTS_HD = "dts_hd"

    /**
     * IEC 61937 carries the bitstream whatever its layout, so any FFmpeg
     * layout name of one to eight channels is deliverable. The server matches
     * an entry on codec, channel count and FFprobe layout name together.
     */
    val CHANNEL_COUNTS: List<Int> = (1..8).toList()
    val LAYOUTS: List<String> = listOf(
        "mono",
        "stereo",
        "2.1",
        "3.0",
        "3.0(back)",
        "4.0",
        "quad",
        "quad(side)",
        "3.1",
        "5.0",
        "5.0(side)",
        "4.1",
        "5.1",
        "5.1(side)",
        "6.0",
        "6.0(front)",
        "hexagonal",
        "6.1",
        "6.1(back)",
        "6.1(front)",
        "7.0",
        "7.0(front)",
        "7.1",
        "7.1(wide)",
        "7.1(wide-side)",
    )

    /** Codecs the overlay may add; DTS ones only when the sink decodes DTS. */
    fun codecs(includeDts: Boolean): List<String> =
        if (includeDts) listOf(TRUEHD, DTS, DTS_HD) else listOf(TRUEHD)

    /**
     * [base] plus the app-packed codecs. Existing entries for those codecs are
     * replaced: under a forced surround policy the platform's own answer for
     * them describes what the HAL converts to, not what reaches the receiver.
     * [AudioPassthroughCapabilities.maxChannels] is left alone: it also caps
     * decoded and transcoded audio of every other codec.
     */
    fun overlay(base: AudioPassthroughCapabilities, includeDts: Boolean): AudioPassthroughCapabilities {
        val packed = codecs(includeDts)
        val packedEntries = packed.map { codec ->
            AudioPassthroughEntry(codec = codec, channelCounts = CHANNEL_COUNTS, layouts = LAYOUTS)
        }
        return base.copy(
            passthroughCodecs = base.passthroughCodecs.filterNot { it in packed } + packed,
            entries = base.entries.filterNot { it.codec in packed } + packedEntries,
        )
    }
}
