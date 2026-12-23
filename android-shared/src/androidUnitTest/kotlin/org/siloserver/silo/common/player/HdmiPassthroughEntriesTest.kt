package org.siloserver.silo.common.player

import android.media.AudioFormat
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.model.playback.AudioPassthroughEntry
import kotlin.test.Test
import kotlin.test.assertEquals

@UnstableApi
class HdmiPassthroughEntriesTest {
    private val dts = AudioCapabilityManager.EncodingSupport("dts", AudioFormat.ENCODING_DTS, maxChannels = 6)
    private val dtsHd = AudioCapabilityManager.EncodingSupport("dts_hd", AudioFormat.ENCODING_DTS_HD)
    private val truehd = AudioCapabilityManager.EncodingSupport("truehd", AudioFormat.ENCODING_DOLBY_TRUEHD)

    @Test
    fun qAndLaterUseOnlyPerEncodingDirectPlaybackResults() {
        for (sdkInt in listOf(29, 32, 33, 36)) {
            val probes = mutableListOf<Pair<String, Int>>()
            val entries = buildPassthroughEntries(
                sdkInt = sdkInt,
                encodings = listOf(dts, dtsHd, truehd),
                hdmiSinkReport = { error("Q+ must not consult the pre-Q HDMI fallback") },
                supportsLayout = { support, candidate ->
                    probes += support.codec to candidate.channelCount
                    support.codec in setOf("dts_hd", "truehd") && candidate.channelCount == 8
                },
            )
            val expectedProbes = listOf("dts", "dts_hd", "truehd")
                .flatMap { codec -> listOf(2, 6, 8).map { codec to it } }
            assertEquals(expectedProbes.size, probes.size)
            assertEquals(expectedProbes.toSet(), probes.toSet())
            assertEquals(
                listOf("dts_hd", "truehd").map { AudioPassthroughEntry(it, listOf(8), listOf("7.1")) },
                entries,
            )
        }
    }
}
