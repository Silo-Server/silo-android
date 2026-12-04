package org.siloserver.silo.common.player.audio

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.test.utils.FakeClock
import androidx.test.core.app.ApplicationProvider
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioTrack
import org.siloserver.silo.common.player.MediaAuthSession
import org.siloserver.silo.common.player.PlaybackAnalyticsListener
import org.siloserver.silo.common.player.PlaybackThroughputMeter
import org.siloserver.silo.common.player.SiloPlayerFactory
import org.siloserver.silo.common.player.SubtitleManager
import org.siloserver.silo.common.player.subtitle.SubtitleOffsetHolder
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.network.TokenManagerImpl
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end verification through [SiloPlayerFactory.createPlayer] that direct passthrough audio
 * survives stale and retrograde `AudioTrack.getPlaybackHeadPosition()` values after an in-buffer
 * seek without wrapping by +2^32 frames or losing `hasPendingData()`.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "television", shadows = [ProgrammableAudioTrackShadow::class])
class SiloPlayerFactoryDirectPassthroughTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() {
        ProgrammableAudioTrackShadow.reset()
        shadowOf(context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager)
            .setCurrentModeType(Configuration.UI_MODE_TYPE_TELEVISION)
        ShadowAudioTrack.addAllowedNonPcmEncoding(AudioFormat.ENCODING_AC3)
        val movieAttributes = PlatformAudioAttributes.Builder()
            .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
            .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val defaultAttributes = AudioAttributes.DEFAULT.platformAudioAttributes
        // AudioCapabilities.Api29 probes CHANNEL_OUT_STEREO to discover supported encodings and
        // probes up to 5.1/7.1 to resolve max channel count.
        for (channelMask in intArrayOf(AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.CHANNEL_OUT_5POINT1)) {
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_AC3)
                .setSampleRate(48_000)
                .setChannelMask(channelMask)
                .build()
            ShadowAudioTrack.addDirectPlaybackSupport(format, defaultAttributes)
            ShadowAudioTrack.addDirectPlaybackSupport(format, movieAttributes)
        }
    }

    @After
    fun tearDown() {
        ProgrammableAudioTrackShadow.reset()
        ShadowAudioTrack.clearAllowedNonPcmEncodings()
        ShadowAudioTrack.clearDirectPlaybackSupportedFormats()
    }

    @Test
    fun playerAudioSinkSurvivesStaleAndRetrogradeDirectPassthroughHeadAndDrainsLive() {
        val (player, sink) = createProductionAudioSink()
        try {
            val fakeClock = FakeClock(/* initialTimeMs= */ 1_000L)
            ProgrammableAudioTrackShadow.nanoTimeSource = { fakeClock.nanoTime() }
            val nextPtsUs = configureAndPrimeAc3Passthrough(sink, fakeClock)

            // Simulate the reused DirectOutputThread glitch observed after an in-buffer seek:
            // stale counter (1,047,119 = 21.8s) -> HAL reset to 0 -> new epoch 105 -> 1,641.
            // Advance FakeClock by >= 35ms per step so AudioTrackPositionTracker's 30ms
            // maybeSampleSyncParams() cadence re-samples on every transition.
            ProgrammableAudioTrackShadow.nextHeadPosition = 1_047_119
            ProgrammableAudioTrackShadow.timestampAvailable = true
            ProgrammableAudioTrackShadow.nextTimestampFrames = 1_047_119L
            fakeClock.advanceTime(35L)
            val posAtStale = sink.getCurrentPositionUs(/* sourceEnded= */ false)
            assertTrue(ProgrammableAudioTrackShadow.headReadCount > 0, "AudioTrack head must be polled")
            assertTrue(posAtStale < 100_000L, "stale head must not jump position; got $posAtStale us")
            assertTrue(sink.hasPendingData(), "hasPendingData must stay true on stale head")

            ProgrammableAudioTrackShadow.nextHeadPosition = 0
            ProgrammableAudioTrackShadow.nextTimestampFrames = 0L
            fakeClock.advanceTime(35L)
            val posAtZero = sink.getCurrentPositionUs(/* sourceEnded= */ false)
            assertTrue(posAtZero < 100_000L, "retrograde reset to 0 must not wrap; got $posAtZero us")
            assertTrue(sink.hasPendingData(), "hasPendingData must stay true on retrograde drop")

            ProgrammableAudioTrackShadow.nextHeadPosition = 105
            ProgrammableAudioTrackShadow.nextTimestampFrames = 105L
            fakeClock.advanceTime(35L)
            assertTrue(sink.hasPendingData(), "hasPendingData must stay true when new epoch begins")

            ProgrammableAudioTrackShadow.nextHeadPosition = 1_641
            ProgrammableAudioTrackShadow.nextTimestampFrames = 1_641L
            fakeClock.advanceTime(35L)
            val posAfterReset = sink.getCurrentPositionUs(/* sourceEnded= */ false)
            assertTrue(posAfterReset > posAtZero, "clock must advance in new epoch ($posAfterReset vs $posAtZero)")
            assertTrue(posAfterReset < 200_000L, "clock must not wrap ($posAfterReset us)")
            assertTrue(sink.hasPendingData(), "hasPendingData must stay true while buffered frames remain")

            // Subsequent writes still succeed after the anomaly (total 11 syncframes = 16,896 frames).
            assertTrue(sink.handleBuffer(ac3SyncFrame(), nextPtsUs, /* encodedAccessUnitCount= */ 1))

            // Advance the live hardware head in realistic <= 150ms steps while playing (before
            // playToEndOfStream() switches tracker to post-stop simulation) until writtenFrames
            // are consumed, proving the filtered head stays live and clears hasPendingData().
            for (head in intArrayOf(8_841, 16_041, 17_000)) {
                ProgrammableAudioTrackShadow.nextHeadPosition = head
                ProgrammableAudioTrackShadow.nextTimestampFrames = head.toLong()
                fakeClock.advanceTime(150L)
                sink.getCurrentPositionUs(/* sourceEnded= */ false)
            }
            assertFalse(sink.hasPendingData(), "hasPendingData must clear once live hardware head drains written frames")
            sink.playToEndOfStream()
            assertTrue(sink.isEnded)
        } finally {
            sink.release()
            player.release()
        }
    }

    @Test
    fun playerAudioSinkSurvivesMidPlaybackRetrogradeResetWithoutFalseWrap() {
        val (player, sink) = createProductionAudioSink()
        try {
            val fakeClock = FakeClock(/* initialTimeMs= */ 1_000L)
            ProgrammableAudioTrackShadow.nanoTimeSource = { fakeClock.nanoTime() }
            configureAndPrimeAc3Passthrough(sink, fakeClock)

            // Head starts within writtenFrames (4,800) then drops to 105 on HAL reset:
            // unpatched Media3 1.11 reads 4,800 -> 105 as a +2^32 wrap and drops hasPendingData().
            ProgrammableAudioTrackShadow.nextHeadPosition = 4_800
            fakeClock.advanceTime(35L)
            assertTrue(sink.hasPendingData())

            ProgrammableAudioTrackShadow.nextHeadPosition = 105
            fakeClock.advanceTime(35L)
            assertTrue(
                sink.hasPendingData(),
                "retrograde drop 4,800 -> 105 must not wrap by +2^32 and drop hasPendingData()",
            )
            assertTrue(sink.getCurrentPositionUs(/* sourceEnded= */ false) < 200_000L)
        } finally {
            sink.release()
            player.release()
        }
    }

    @Test
    fun playerAudioSinkSurvivesRapidDoubleSeekStaleCounterExceeding250msBuffer() {
        val (player, sink) = createProductionAudioSink()
        try {
            val fakeClock = FakeClock(/* initialTimeMs= */ 1_000L)
            ProgrammableAudioTrackShadow.nanoTimeSource = { fakeClock.nanoTime() }
            // Write 7 AC-3 syncframes (10,752 frames = 224 ms, matching a ~250 ms passthrough buffer).
            configureAndPrimeAc3Passthrough(sink, fakeClock, syncFrameCount = 7)

            // Stale 300 ms counter (14,400 frames > 10,752 written frames) on a rapid double-seek.
            ProgrammableAudioTrackShadow.nextHeadPosition = 14_400
            fakeClock.advanceTime(35L)
            assertTrue(
                sink.hasPendingData(),
                "300 ms stale initial head must be absorbed instead of exceeding writtenFrames",
            )
        } finally {
            sink.release()
            player.release()
        }
    }

    @Test
    fun playerAudioSinkReportsOutputCapabilities() {
        // MediaCodecAudioRenderer picks the IAMF output layout from these; null forces stereo.
        val (player, sink) = createProductionAudioSink()
        try {
            // The renderer queries format support before it configures an IAMF decoder.
            sink.supportsFormat(
                Format.Builder()
                    .setSampleMimeType(MimeTypes.AUDIO_RAW)
                    .setPcmEncoding(C.ENCODING_PCM_16BIT)
                    .setChannelCount(2)
                    .setSampleRate(48_000)
                    .build(),
            )
            assertNotNull(sink.audioCapabilities)
        } finally {
            sink.release()
            player.release()
        }
    }

    /** Configures AC-3 5.1 passthrough and writes [syncFrameCount] syncframes (1,536 samples each). */
    private fun configureAndPrimeAc3Passthrough(
        sink: AudioSink,
        fakeClock: FakeClock,
        syncFrameCount: Int = 10,
    ): Long {
        sink.setClock(fakeClock)
        sink.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
        )
        val ac3Format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(6)
            .setSampleRate(48_000)
            .build()
        sink.configure(AudioSink.AudioSinkConfig.Builder(ac3Format).build())
        sink.play()
        var ptsUs = 0L
        repeat(syncFrameCount) {
            assertTrue(sink.handleBuffer(ac3SyncFrame(), ptsUs, /* encodedAccessUnitCount= */ 1))
            ptsUs += 32_000L
        }
        return ptsUs
    }

    private fun createProductionAudioSink(): Pair<androidx.media3.exoplayer.ExoPlayer, AudioSink> {
        val tokenManager = TokenManagerImpl()
        val factory = SiloPlayerFactory(
            context = context,
            tokenManager = tokenManager,
            subtitleManager = SubtitleManager(),
            httpDataSourceFactory = DefaultHttpDataSource.Factory(),
            mediaAuthSession = MediaAuthSession(tokenManager, OkHttpClient()),
            bandwidthMeter = DefaultBandwidthMeter.Builder(context).build(),
            delayProcessor = DelayAudioProcessor(),
            subtitleOffsetHolder = SubtitleOffsetHolder(),
            libassBridge = LibassBridge(false),
            playbackAnalytics = PlaybackAnalyticsListener(),
            throughputMeter = PlaybackThroughputMeter(),
        )
        val player = factory.createPlayer(preferFfmpegAudio = false)
        val audioRenderer = (0 until player.rendererCount)
            .map { player.getRenderer(it) }
            .filterIsInstance<MediaCodecAudioRenderer>()
            .single()
        val sinkField = MediaCodecAudioRenderer::class.java.getDeclaredField("audioSink")
        sinkField.isAccessible = true
        val sink = sinkField.get(audioRenderer) as AudioSink
        return player to sink
    }

    private fun ac3SyncFrame(): ByteBuffer {
        // Minimal AC-3 syncframe header (syncword 0x0B77, bsid=8 -> 1,536 audio samples).
        val bytes = ByteArray(128)
        bytes[0] = 0x0B
        bytes[1] = 0x77
        bytes[5] = 0x40 // bsid = 8 (standard AC-3)
        return ByteBuffer.allocateDirect(bytes.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(bytes)
            .apply { flip() }
    }
}

@Implements(AudioTrack::class)
class ProgrammableAudioTrackShadow : ShadowAudioTrack() {
    @Implementation
    override fun getPlaybackHeadPosition(): Int {
        headReadCount++
        return nextHeadPosition
    }

    @Implementation
    fun getTimestamp(timestamp: AudioTimestamp): Boolean {
        if (!timestampAvailable) return false
        timestamp.framePosition = nextTimestampFrames
        timestamp.nanoTime = nanoTimeSource()
        return true
    }

    companion object {
        @Volatile var headReadCount: Int = 0
        @Volatile var nextHeadPosition: Int = 0
        @Volatile var timestampAvailable: Boolean = false
        @Volatile var nextTimestampFrames: Long = 0L
        @Volatile var nanoTimeSource: () -> Long = System::nanoTime

        fun reset() {
            headReadCount = 0
            nextHeadPosition = 0
            timestampAvailable = false
            nextTimestampFrames = 0L
            nanoTimeSource = System::nanoTime
        }
    }
}
