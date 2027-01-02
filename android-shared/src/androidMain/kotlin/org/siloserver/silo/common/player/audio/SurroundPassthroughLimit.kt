package org.siloserver.silo.common.player.audio

import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.settings.SurroundPassthroughMode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The viewer's Surround Passthrough choice. One instance lives for the
 * process, so what the capability manager reports and what the player sends
 * can't disagree. Only the TV app sets it.
 */
class SurroundPassthroughLimit {
    @Volatile
    var mode: SurroundPassthroughMode = SurroundPassthroughMode.Automatic
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun set(value: SurroundPassthroughMode) {
        if (mode == value) return
        mode = value
        listeners.forEach { it() }
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }
}

/**
 * What is left to report under [mode]. The channel ceiling stays: it also
 * bounds decoded and transcoded audio.
 */
internal fun AudioPassthroughCapabilities.limitedTo(mode: SurroundPassthroughMode): AudioPassthroughCapabilities =
    when (mode) {
        SurroundPassthroughMode.Automatic -> this
        SurroundPassthroughMode.DtsCore -> without("dts_hd")
        SurroundPassthroughMode.DolbyOnly -> without("dts", "dts_hd")
        SurroundPassthroughMode.Off -> copy(passthroughCodecs = emptyList(), entries = emptyList())
    }

private fun AudioPassthroughCapabilities.without(vararg codecs: String): AudioPassthroughCapabilities = copy(
    passthroughCodecs = passthroughCodecs.filterNot { it in codecs },
    entries = entries.filterNot { it.codec in codecs },
)
