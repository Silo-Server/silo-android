@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.TrackOutput
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

class MatroskaAlacTrackOutputTest {
    @Test
    fun repeatedBlockTimesUseAudioFrameLengthUntilTheNextTimestampOrSeek() {
        val times = mutableListOf<Long>()
        val track = MatroskaAlacTrackOutput(object : TrackOutput by DiscardingTrackOutput() {
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                times += timeUs
            }
        })
        val config = ByteBuffer.allocate(36).putInt(36).putInt(0x616c6163).putInt(0)
            .putInt(4096).putInt(32, 48000).array()
        val format = Format.Builder().setContainerMimeType(MimeTypes.VIDEO_MATROSKA)
            .setSampleMimeType(MimeTypes.AUDIO_ALAC).setSampleRate(48000).setInitializationData(listOf(config)).build()
        fun emit(t: Long) = track.sampleMetadata(t, 0, 1, 0, null)
        track.format(format)
        repeat(4) { emit(0) }
        emit(341000)
        track.reset()
        emit(341000)
        assertEquals(listOf(0L, 85333L, 170666L, 256000L, 341000L, 341000L), times)

        for (other in listOf(
            format.buildUpon().setContainerMimeType(MimeTypes.VIDEO_MP4).build(),
            format.buildUpon().setSampleMimeType(MimeTypes.AUDIO_AAC).build(),
            format.buildUpon().setInitializationData(listOf(byteArrayOf())).build(),
        )) {
            times.clear()
            track.format(other)
            repeat(2) { emit(7) }
            assertEquals(listOf(7L, 7L), times)
        }
    }
}
