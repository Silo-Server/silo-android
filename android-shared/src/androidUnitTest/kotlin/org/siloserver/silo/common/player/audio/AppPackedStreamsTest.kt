package org.siloserver.silo.common.player.audio

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The sink counts written frames in the stream's samples and converts them
 * with the rate the output reports; a wrong rate stalls or races the audio
 * clock.
 */
@UnstableApi
class AppPackedStreamsTest {
    private fun format(mime: String, sampleRate: Int) =
        Format.Builder().setSampleMimeType(mime).setSampleRate(sampleRate).build()

    @Test
    fun onlyTrueHdAndDtsWithACoreArePacked() {
        assertEquals(AppPackedStreams.Kind.TRUEHD, AppPackedStreams.kindOf(format(MimeTypes.AUDIO_TRUEHD, 48_000)))
        assertEquals(AppPackedStreams.Kind.DTS, AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS, 48_000)))
        assertEquals(AppPackedStreams.Kind.DTS_HD, AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_HD, 48_000)))
        // Declared above the core rate: Media3 would time it at that rate and drift.
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_HD, 96_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_HD, 192_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_EXPRESS, 48_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_UHD_P2, 48_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_E_AC3, 48_000)))
        // The 44.1 kHz family has no validated carrier, so it is left to in-app decoding.
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_TRUEHD, 44_100)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS, 44_100)))
    }
}
