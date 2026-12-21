package org.siloserver.silo.common.player.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioOutputProvider.FormatConfig
import androidx.media3.exoplayer.audio.AudioOutputProvider.FormatSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider.OutputConfig
import org.junit.After
import org.junit.Test
import org.siloserver.silo.common.player.audio.iec61937.BurstBuffer
import org.siloserver.silo.common.player.audio.iec61937.Iec61937Carrier
import org.siloserver.silo.common.player.audio.iec61937.Iec61937Packer
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A device that refuses the IEC 61937 track must end up decoding the stream
 * in the app, not stopping with an error, and must not be asked to open the
 * track again on every write while the player switches over.
 */
@UnstableApi
class AppPackedFallbackTest {
    @After
    fun tearDown() {
        AppPackedFallback.forceOpenFailure = false
        AppPackedFallback.clear()
    }

    private fun trueHd(sampleRate: Int = 48_000): FormatConfig = FormatConfig.Builder(
        Format.Builder().setSampleMimeType(MimeTypes.AUDIO_TRUEHD).setSampleRate(sampleRate).build(),
    ).build()

    private class PlatformProvider : AudioOutputProvider {
        val listeners = mutableListOf<AudioOutputProvider.Listener>()
        override fun getFormatSupport(formatConfig: FormatConfig): FormatSupport =
            FormatSupport.Builder()
                .setFormatSupportLevel(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY)
                .setIsFormatSupportedForOffload(true)
                .build()
        override fun getOutputConfig(formatConfig: FormatConfig): OutputConfig = OutputConfig.Builder().build()
        var opens = 0
        override fun getAudioOutput(config: OutputConfig): AudioOutput {
            opens++
            throw AudioOutputProvider.InitializationException()
        }
        override fun addListener(listener: AudioOutputProvider.Listener) {
            listeners += listener
        }
        override fun removeListener(listener: AudioOutputProvider.Listener) {
            listeners -= listener
        }
        override fun release() = Unit
    }

    @Test
    fun aRefusedKindIsReportedUnsupportedNotHandedToThePlatform() {
        val provider = AppPackedAudioOutputProvider(PlatformProvider(), allows = { true }, generateSessionId = { 42 })
        assertEquals(
            AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY,
            provider.getFormatSupport(trueHd()).supportLevel,
        )

        AppPackedFallback.decodeInstead(AppPackedStreams.Kind.TRUEHD)

        // The forced-surround platform would say "supported" and convert it.
        val support = provider.getFormatSupport(trueHd())
        assertEquals(AudioOutputProvider.FORMAT_UNSUPPORTED, support.supportLevel)
        // The platform's offload answer is its own, independent of passthrough.
        assertTrue(support.isFormatSupportedForOffload)
    }

    @Test
    fun aRateThatIsNotPackedIsDecodedInTheAppWhilePackingIsOn() {
        val on = AppPackedAudioOutputProvider(PlatformProvider(), allows = { true }, generateSessionId = { 42 })
        assertEquals(AudioOutputProvider.FORMAT_UNSUPPORTED, on.getFormatSupport(trueHd(44_100)).supportLevel)

        // With packing off the platform answers, as before the setting existed.
        val off = AppPackedAudioOutputProvider(PlatformProvider(), allows = { false }, generateSessionId = { 42 })
        assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, off.getFormatSupport(trueHd(44_100)).supportLevel)
    }

    @Test
    fun switchingTheSettingGivesARefusedKindAnotherTry() {
        AppPackedFallback.decodeInstead(AppPackedStreams.Kind.DTS)
        val switch = AppPackedPassthroughSwitch()
        switch.set(true)
        assertFalse(AppPackedFallback.isDecodedInstead(AppPackedStreams.Kind.DTS))
    }

    @Test
    fun routeLossKeepsPackedConfigsAndRetriesOutOfThePlatformProvider() {
        val platform = PlatformProvider()
        var hdmi = true
        val provider = AppPackedAudioOutputProvider(platform, allows = { hdmi }, generateSessionId = { 42 })
        var changes = 0
        provider.addListener { changes++ }
        val config = provider.getOutputConfig(trueHd())
        hdmi = false
        val assigned = config.buildUpon().setAudioSessionId(42).build()
        val retry = assigned.buildUpon().setBufferSize(config.bufferSize / 2).build()
        for (candidate in listOf(config, assigned, retry)) {
            assertFailsWith<AudioOutputProvider.InitializationException> { provider.getAudioOutput(candidate) }
        }
        assertEquals(0, platform.opens)
        assertTrue(changes > 0)
        assertFalse(AppPackedFallback.isDecodedInstead(AppPackedStreams.Kind.TRUEHD))

        // An independently configured platform track can have the same values.
        val delegated = config.buildUpon().setAudioAttributes(trueHd().audioAttributes).build()
        assertEquals(config, delegated)
        assertFailsWith<AudioOutputProvider.InitializationException> { provider.getAudioOutput(delegated) }
        assertEquals(1, platform.opens)
    }

    @Test
    fun removalDuringTheFirstInspectionRejectsTheOldReceiver() {
        val switch = AppPackedPassthroughSwitch(initial = true)
        val inspecting = checkNotNull(switch.generationIfEnabled())
        switch.invalidateHdmi(disconnected = true)
        assertFalse(switch.publishRoute(inspecting, hdmi = true, dts = DtsSupport.HD))
        assertFalse(switch.allowsPacking(AppPackedStreams.Kind.TRUEHD))
    }

    @Test
    fun aRefusalSurvivesRefreshButNotLeavingHdmi() {
        val switch = AppPackedPassthroughSwitch(initial = true)
        val generation = checkNotNull(switch.generationIfEnabled())
        switch.publishRoute(generation, hdmi = true, dts = DtsSupport.HD)
        AppPackedFallback.decodeInstead(AppPackedStreams.Kind.TRUEHD)
        switch.publishRoute(generation, hdmi = true, dts = DtsSupport.HD)
        assertTrue(AppPackedFallback.isDecodedInstead(AppPackedStreams.Kind.TRUEHD))
        switch.publishRoute(generation, hdmi = false, dts = DtsSupport.NONE)
        switch.publishRoute(generation, hdmi = true, dts = DtsSupport.HD)
        assertFalse(AppPackedFallback.isDecodedInstead(AppPackedStreams.Kind.TRUEHD))
    }

    @Test
    fun aHdmiDropKeepsTheVerdictUntilTheRouteSettles() {
        val switch = AppPackedPassthroughSwitch(initial = true)
        switch.publishRoute(checkNotNull(switch.generationIfEnabled()), hdmi = true, dts = DtsSupport.HD)
        val provider = AppPackedAudioOutputProvider(
            PlatformProvider(),
            switch::allowsPacking,
            generateSessionId = { 42 },
            passthroughSwitch = switch,
        )
        var changes = 0
        val listener = AudioOutputProvider.Listener { changes++ }
        provider.addListener(listener)
        val inspecting = checkNotNull(switch.generationIfEnabled())

        // A frame rate switch: HDMI drops and returns before the route settles.
        switch.invalidateHdmi(disconnected = true)
        assertTrue(AppPackedStreams.Kind.entries.all(switch::allowsPacking))
        assertEquals(C.ENCODING_DOLBY_TRUEHD, provider.getOutputConfig(trueHd()).encoding)
        assertFalse(switch.publishRoute(inspecting, hdmi = false, dts = DtsSupport.NONE))
        switch.invalidateHdmi(disconnected = false)
        assertTrue(switch.publishRoute(checkNotNull(switch.generationIfEnabled()), hdmi = true, dts = DtsSupport.HD))
        // Nothing changed, so the player must not rebuffer.
        assertEquals(0, changes)

        // HDMI stays gone.
        switch.invalidateHdmi(disconnected = true)
        switch.publishRoute(checkNotNull(switch.generationIfEnabled()), hdmi = false, dts = DtsSupport.NONE)
        assertFalse(AppPackedStreams.Kind.entries.any(switch::allowsPacking))
    }

    @Test
    fun aKindRefusedDuringAHdmiDropIsRetriedOnceTheRouteSettles() {
        val switch = AppPackedPassthroughSwitch(initial = true)
        fun settle() = switch.publishRoute(checkNotNull(switch.generationIfEnabled()), hdmi = true, dts = DtsSupport.HD)
        settle()
        val provider = AppPackedAudioOutputProvider(
            PlatformProvider(),
            switch::allowsPacking,
            generateSessionId = { 42 },
            passthroughSwitch = switch,
        )
        var changes = 0
        val listener = AudioOutputProvider.Listener { changes++ }
        provider.addListener(listener)

        switch.invalidateHdmi(disconnected = true)
        AppPackedFallback.decodeInstead(AppPackedStreams.Kind.TRUEHD)
        assertEquals(AudioOutputProvider.FORMAT_UNSUPPORTED, provider.getFormatSupport(trueHd()).supportLevel)
        settle()
        assertEquals(1, changes)
        assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, provider.getFormatSupport(trueHd()).supportLevel)

        // A refusal with HDMI up still stands, and a released player is not told.
        AppPackedFallback.decodeInstead(AppPackedStreams.Kind.TRUEHD)
        settle()
        assertTrue(AppPackedFallback.isDecodedInstead(AppPackedStreams.Kind.TRUEHD))
        provider.release()
        switch.invalidateHdmi(disconnected = true)
        settle()
        assertEquals(1, changes)
    }

    @Test
    fun anOlderRefusalIsForgottenAfterAHdmiDropWithoutInterruptingPlayback() {
        val switch = AppPackedPassthroughSwitch(initial = true)
        fun settle() = switch.publishRoute(checkNotNull(switch.generationIfEnabled()), hdmi = true, dts = DtsSupport.HD)
        settle()
        var retries = 0
        switch.addRetryListener { retries++ }
        AppPackedFallback.decodeInstead(AppPackedStreams.Kind.DTS)
        val openedOn = AppPackedFallback.generation

        switch.invalidateHdmi(disconnected = true)
        switch.invalidateHdmi(disconnected = true)
        settle()
        assertFalse(AppPackedFallback.isDecodedInstead(AppPackedStreams.Kind.DTS))
        assertEquals(0, retries)
        // A track of another kind that is already playing stays valid.
        assertEquals(openedOn, AppPackedFallback.generation)
    }

    @Test
    fun aDelayedOpenAfterHdmiLossCannotBlacklistTheNextReceiver() {
        val switch = AppPackedPassthroughSwitch(initial = true)
        val generation = checkNotNull(switch.generationIfEnabled())
        switch.publishRoute(generation, hdmi = true, dts = DtsSupport.HD)
        val provider = AppPackedAudioOutputProvider(PlatformProvider(), switch::allowsPacking, generateSessionId = { 42 })
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_DTS).setSampleRate(48_000).build()
        val config = provider.getOutputConfig(FormatConfig.Builder(format).setAudioSessionId(7).build())
        val output = provider.getAudioOutput(config)
        switch.publishRoute(generation, hdmi = false, dts = DtsSupport.NONE)
        // The route is eligible again, but this output belongs to the old receiver.
        switch.publishRoute(generation, hdmi = true, dts = DtsSupport.HD)
        AppPackedFallback.forceOpenFailure = true
        // A DTS core header declaring 512 samples at 48 kHz.
        val frame = ByteBuffer.wrap(byteArrayOf(0x7f, -2, -128, 1, 0, 60, 0, -128, 52))
        assertFalse(output.write(frame, 1, 0L))
        // DefaultAudioSink flushes and recreates a stalled output on this path.
        assertTrue(output.isStalled)
        assertTrue(output.write(frame, 1, C.TIME_END_OF_SOURCE))
        assertFalse(frame.hasRemaining())
        assertFalse(AppPackedFallback.isDecodedInstead(AppPackedStreams.Kind.DTS))
        output.release()
    }

    @Test
    fun aCoreOnlyRouteOverridesPlatformHdSupportAndKeepsCoreDirect() {
        val provider = AppPackedAudioOutputProvider(
            PlatformProvider(),
            allows = { it != AppPackedStreams.Kind.DTS_HD },
            generateSessionId = { 42 },
        )
        fun support(mime: String): Int {
            val format = Format.Builder().setSampleMimeType(mime).setSampleRate(48_000).build()
            return provider.getFormatSupport(FormatConfig.Builder(format).build()).supportLevel
        }
        assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, support(MimeTypes.AUDIO_DTS))
        assertEquals(AudioOutputProvider.FORMAT_UNSUPPORTED, support(MimeTypes.AUDIO_DTS_HD))
    }

    @Test
    fun corelessHdRequestsDecoderReselectionWithoutBlacklistingTheReceiver() {
        val provider = AppPackedAudioOutputProvider(PlatformProvider(), allows = { true }, generateSessionId = { 42 })
        var changes = 0
        provider.addListener { changes++ }
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_DTS_HD).setSampleRate(48_000).build()
        val hd = FormatConfig.Builder(format).setAudioSessionId(7).build()
        val output = provider.getAudioOutput(provider.getOutputConfig(hd))
        try {
            // Repeated extension substreams, with no DTS core to pack.
            val frame = ByteBuffer.wrap(byteArrayOf(0x64, 0x58, 0x20, 0x25, 0, 0, 0, 0, 0))
            repeat(40) {
                frame.rewind()
                output.write(frame, 1, it * 10_667L)
            }
            assertEquals(1, changes)
            assertEquals(AudioOutputProvider.FORMAT_UNSUPPORTED, provider.getFormatSupport(hd).supportLevel)
            assertFalse(AppPackedFallback.isDecodedInstead(AppPackedStreams.Kind.DTS_HD))
            val other = FormatConfig.Builder(format.buildUpon().setId("another track").build()).build()
            assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, provider.getFormatSupport(other).supportLevel)
        } finally {
            output.release()
        }
    }

    @Test
    fun aRefusedKindFailsFastWhenTheSinkRetries() {
        val provider = AppPackedAudioOutputProvider(PlatformProvider(), allows = { true }, generateSessionId = { 42 })
        val config = provider.getOutputConfig(trueHd())
        AppPackedFallback.decodeInstead(AppPackedStreams.Kind.TRUEHD)
        // No IEC track is built: the factory would fail the test if it were.
        assertFailsWith<AudioOutputProvider.InitializationException> { provider.getAudioOutput(config) }
    }

    /** One burst per sample, so every write has something to send. */
    private class OneBurstPacker : Iec61937Packer {
        override val carrier = Iec61937Carrier(192_000, 8)
        override fun pack(frame: ByteArray, offset: Int, length: Int, out: BurstBuffer) {
            out.writeZeros(64)
        }
        override fun reset() = Unit
    }

    @Test
    fun aRefusedOpenWaitsForTheDecoderInsteadOfFailing() {
        AppPackedFallback.forceOpenFailure = true
        var fallbacks = 0
        val config = OutputConfig.Builder()
            .setEncoding(C.ENCODING_DOLBY_TRUEHD)
            .setSampleRate(48_000)
            .setAudioSessionId(7)
            .build()
        val output = AppPackedAudioOutput(
            config = config,
            packer = OneBurstPacker(),
            initialCarrier = Iec61937Carrier(192_000, 8),
            clock = Clock.DEFAULT,
            audioTrackFactory = { _, _, _ -> error("must not open while forced to fail") },
            onOpenFailed = { fallbacks++ },
        )

        val sample = ByteBuffer.allocate(16)
        assertFalse(output.write(sample, 1, 0L))
        assertFalse(output.write(sample, 1, 0L))
        assertFalse(output.write(sample, 1, 0L))

        // Asked once to switch to decoding, and the data is still held.
        assertEquals(1, fallbacks)
        assertFalse(output.isStalled)
        assertTrue(sample.hasRemaining())
    }
}
