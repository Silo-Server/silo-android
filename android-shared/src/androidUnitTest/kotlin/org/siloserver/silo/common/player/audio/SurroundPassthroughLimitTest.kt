package org.siloserver.silo.common.player.audio

import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.AudioPassthroughEntry
import org.siloserver.silo.model.settings.SurroundPassthroughMode
import kotlin.test.Test
import kotlin.test.assertEquals

class SurroundPassthroughLimitTest {
    private val reported = AudioPassthroughCapabilities(
        passthroughCodecs = listOf("ac3", "dts", "dts_hd", "truehd"),
        maxChannels = 8,
        entries = listOf("ac3", "dts", "dts_hd", "truehd").map {
            AudioPassthroughEntry(codec = it, channelCounts = listOf(2, 6), layouts = listOf("stereo", "5.1"))
        },
    )

    @Test
    fun eachChoiceReportsOnlyWhatThePlayerWillSend() {
        fun codecs(mode: SurroundPassthroughMode) = reported.limitedTo(mode).let { limited ->
            assertEquals(limited.passthroughCodecs, limited.entries.map { it.codec })
            assertEquals(8, limited.maxChannels)
            limited.passthroughCodecs
        }
        assertEquals(listOf("ac3", "dts", "dts_hd", "truehd"), codecs(SurroundPassthroughMode.Automatic))
        assertEquals(listOf("ac3", "dts", "truehd"), codecs(SurroundPassthroughMode.DtsCore))
        assertEquals(listOf("ac3", "truehd"), codecs(SurroundPassthroughMode.DolbyOnly))
        assertEquals(emptyList(), codecs(SurroundPassthroughMode.Off))
    }
}
