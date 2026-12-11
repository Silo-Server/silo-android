package org.siloserver.silo.common.player.audio

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.junit.Test
import org.siloserver.silo.common.player.audio.iec61937.Iec61937Carrier
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The sink counts written frames in the stream's samples and converts them
 * with the rate the output reports; a wrong rate stalls or races the audio
 * clock. The carrier is what the AudioTrack is opened at.
 */
@UnstableApi
class AppPackedStreamsTest {
    private fun format(mime: String, sampleRate: Int) =
        Format.Builder().setSampleMimeType(mime).setSampleRate(sampleRate).build()

    @Test
    fun onlyTrueHdAndDtsWithACoreArePacked() {
        assertEquals(AppPackedStreams.Kind.TRUEHD, AppPackedStreams.kindOf(format(MimeTypes.AUDIO_TRUEHD, 48_000)))
        assertEquals(AppPackedStreams.Kind.DTS, AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS, 48_000)))
        assertEquals(AppPackedStreams.Kind.DTS, AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_HD, 48_000)))
        // Declared above the core rate: Media3 would time it at that rate and drift.
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_HD, 96_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_HD, 192_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_EXPRESS, 48_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_UHD_P2, 48_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_E_AC3, 48_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_TRUEHD, 22_050)))
    }

    @Test
    fun theFortyFourPointOneKilohertzFamilyIsLeftToInAppDecoding() {
        for (rate in listOf(44_100, 88_200, 176_400)) {
            assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_TRUEHD, rate)))
            assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS, rate)))
            assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_HD, rate)))
        }
    }

    @Test
    fun dtsIsTimedAtItsCoreRateAndTrueHdAtItsOwn() {
        assertEquals(48_000, AppPackedStreams.timingSampleRate(AppPackedStreams.Kind.DTS, 96_000))
        assertEquals(48_000, AppPackedStreams.timingSampleRate(AppPackedStreams.Kind.DTS, 192_000))
        assertEquals(48_000, AppPackedStreams.timingSampleRate(AppPackedStreams.Kind.DTS, 48_000))
        assertEquals(96_000, AppPackedStreams.timingSampleRate(AppPackedStreams.Kind.TRUEHD, 96_000))
    }

    @Test
    fun theOnlyEightChannelCarrierIs192Kilohertz() {
        val trueHd = AppPackedStreams.Kind.TRUEHD
        assertEquals(Iec61937Carrier(192_000, 8), AppPackedStreams.initialCarrier(trueHd, MimeTypes.AUDIO_TRUEHD, 48_000))
        assertEquals(Iec61937Carrier(192_000, 8), AppPackedStreams.initialCarrier(trueHd, MimeTypes.AUDIO_TRUEHD, 96_000))
        assertEquals(
            Iec61937Carrier(192_000, 8),
            AppPackedStreams.initialCarrier(AppPackedStreams.Kind.DTS, MimeTypes.AUDIO_DTS_HD, 48_000),
        )
        assertEquals(
            Iec61937Carrier(48_000, 2),
            AppPackedStreams.initialCarrier(AppPackedStreams.Kind.DTS, MimeTypes.AUDIO_DTS, 48_000),
        )
    }
}
