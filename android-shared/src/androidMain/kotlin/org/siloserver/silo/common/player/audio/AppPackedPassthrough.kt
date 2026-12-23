package org.siloserver.silo.common.player.audio

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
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
@OptIn(UnstableApi::class)
class AppPackedPassthroughSwitch(initial: Boolean = false) {
    @Volatile
    var enabled: Boolean = initial
        private set

    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val retryListeners = CopyOnWriteArrayList<() -> Unit>()

    /**
     * What was already refused when HDMI dropped, or null with no drop since
     * the last verdict. Guarded by `this`.
     */
    private var refusedBeforeDrop: Set<AppPackedStreams.Kind>? = null

    /** Advances on a toggle or a change in HDMI evidence, guarded by `this`. */
    private var generation = 0L

    fun set(value: Boolean) {
        synchronized(this) {
            if (enabled == value) return
            enabled = value
            generation++
            // A verdict from before a toggle may be stale (the route can
            // change while the switch is off, when nothing republishes it):
            // pack nothing until the capability manager maps the route again.
            routeIsHdmi = false
            routeDts = DtsSupport.NONE
            refusedBeforeDrop = null
            AppPackedFallback.clear()
        }
        listeners.forEach { it(value) }
    }

    /** Called on the thread that changes the value, after the change. */
    fun addListener(listener: (Boolean) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (Boolean) -> Unit) {
        listeners -= listener
    }

    /** Called when a kind that was refused may be packed again on the settled route. */
    internal fun addRetryListener(listener: () -> Unit) {
        retryListeners += listener
    }

    internal fun removeRetryListener(listener: () -> Unit) {
        retryListeners -= listener
    }

    /**
     * The route verdict behind the capability claims, published by
     * [org.siloserver.silo.common.player.AudioCapabilityManager] each time it
     * maps the route while the switch is on. The audio output packs only what
     * was claimed: nothing off HDMI, and DTS only for a sink that decodes it.
     */
    private var routeIsHdmi = false
    private var routeDts = DtsSupport.NONE

    /**
     * The generation to pass to [publishRoute] for a mapping that starts now,
     * or null while the switch is off and nothing is mapped.
     */
    internal fun generationIfEnabled(): Long? = synchronized(this) { if (enabled) generation else null }

    /**
     * New HDMI evidence arrived: any mapping already under way is out of date.
     *
     * The last verdict stays until the settled mapping replaces it. A frame
     * rate switch drops HDMI for a moment at every start, and Media3 selects
     * tracks again inside that gap. Withdrawing the verdict there hands the
     * stream to the platform, which converts it, or fails playback.
     */
    @Synchronized
    internal fun invalidateHdmi(disconnected: Boolean) {
        if (!enabled) return
        generation++
        if (disconnected && refusedBeforeDrop == null) refusedBeforeDrop = AppPackedFallback.refusals()
    }

    /** False means the caller must discard the matching capability overlay too. */
    internal fun publishRoute(generation: Long, hdmi: Boolean, dts: DtsSupport): Boolean {
        val retry = synchronized(this) {
            if (generation != this.generation) return false
            // A track refused while HDMI was down says nothing about the
            // receiver, so the player chooses again now. An older refusal only
            // gets its new try at the next open: a device that always refuses
            // must not have playback interrupted after every mode switch.
            val refusedInDrop = refusedBeforeDrop?.let(AppPackedFallback::retryAfterDrop) == true
            refusedBeforeDrop = null
            if (routeIsHdmi && !hdmi) AppPackedFallback.clear()
            routeIsHdmi = hdmi
            routeDts = dts
            refusedInDrop && hdmi
        }
        // Outside the lock: the player reads this verdict while it selects.
        if (retry) retryListeners.forEach { it() }
        return true
    }

    @UnstableApi
    @Synchronized
    internal fun allowsPacking(kind: AppPackedStreams.Kind): Boolean = enabled && routeIsHdmi && when (kind) {
        AppPackedStreams.Kind.TRUEHD -> true
        AppPackedStreams.Kind.DTS -> routeDts != DtsSupport.NONE
        AppPackedStreams.Kind.DTS_HD -> routeDts == DtsSupport.HD
    }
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
    fun codecs(dts: DtsSupport): List<String> = when (dts) {
        DtsSupport.NONE -> listOf(TRUEHD)
        DtsSupport.CORE -> listOf(TRUEHD, DTS)
        DtsSupport.HD -> listOf(TRUEHD, DTS, DTS_HD)
    }

    private val managedCodecs = codecs(DtsSupport.HD)

    /**
     * [base] plus the app-packed codecs. Existing entries for those codecs are
     * replaced: under a forced surround policy the platform's own answer for
     * them describes what the HAL converts to, not what reaches the receiver.
     * [AudioPassthroughCapabilities.maxChannels] is left alone: it also caps
     * decoded and transcoded audio of every other codec.
     */
    fun overlay(base: AudioPassthroughCapabilities, dts: DtsSupport): AudioPassthroughCapabilities {
        val packed = codecs(dts)
        val packedEntries = packed.map { codec ->
            AudioPassthroughEntry(codec = codec, channelCounts = CHANNEL_COUNTS, layouts = LAYOUTS)
        }
        return base.copy(
            passthroughCodecs = base.passthroughCodecs.filterNot { it in managedCodecs } + packed,
            entries = base.entries.filterNot { it.codec in managedCodecs } + packedEntries,
        )
    }
}
