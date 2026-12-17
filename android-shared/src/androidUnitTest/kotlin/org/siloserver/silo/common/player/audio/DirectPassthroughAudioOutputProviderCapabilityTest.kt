package org.siloserver.silo.common.player.audio

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioManager
import org.robolectric.shadows.ShadowAudioTrack
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies [DirectPassthroughAudioOutputProvider]'s capability-change and error-recovery wiring
 * against Media3's [AudioTrackAudioOutputProvider] and [AudioCapabilitiesReceiver].
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "television", shadows = [OffloadAwareAudioManagerShadow::class])
class DirectPassthroughAudioOutputProviderCapabilityTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private val movieAudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    private val ac3Format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_AC3)
        .setChannelCount(6)
        .setSampleRate(48_000)
        .build()

    private val pcmFormat = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_16BIT)
        .setChannelCount(2)
        .setSampleRate(48_000)
        .build()

    @Before
    fun setUp() {
        shadowOf(context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager)
            .setCurrentModeType(Configuration.UI_MODE_TYPE_TELEVISION)
        ShadowAudioTrack.addAllowedNonPcmEncoding(AudioFormat.ENCODING_AC3)
        val platformMovie = PlatformAudioAttributes.Builder()
            .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
            .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val platformDefault = AudioAttributes.DEFAULT.platformAudioAttributes
        for (channelMask in intArrayOf(AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.CHANNEL_OUT_5POINT1)) {
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_AC3)
                .setSampleRate(48_000)
                .setChannelMask(channelMask)
                .build()
            ShadowAudioTrack.addDirectPlaybackSupport(format, platformDefault)
            ShadowAudioTrack.addDirectPlaybackSupport(format, platformMovie)
        }
    }

    @After
    fun tearDown() {
        OffloadAwareAudioManagerShadow.offloadSupported = false
        ShadowAudioTrack.clearAllowedNonPcmEncodings()
        ShadowAudioTrack.clearDirectPlaybackSupportedFormats()
    }

    @Test
    fun dtsHdStartsWithTheCarrierOfTheFirstFrameEvenWithoutAnAssignedSession() {
        ShadowAudioTrack.addAllowedNonPcmEncoding(AudioFormat.ENCODING_IEC61937)
        val provider = AppPackedAudioOutputProvider(
            DirectPassthroughAudioOutputProvider(context),
            allows = { true },
            generateSessionId = { 42 },
        )
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_DTS_HD).setSampleRate(48_000).build()
        val config = provider.getOutputConfig(AudioOutputProvider.FormatConfig.Builder(format).build())
        try {
            // The device cannot open the guessed HBR track. Only the core carrier works.
            AppPackedFallback.forceOpenFailure = true
            val output = provider.getAudioOutput(config)
            try {
                val session = output.audioSessionId
                assertTrue(session > 0)
                AppPackedFallback.forceOpenFailure = false
                val core = ByteBuffer.wrap(byteArrayOf(0x7f, -2, -128, 1, 0, 60, 0, -128, 52))
                assertTrue(output.write(core, 1, 0L))
                assertEquals(session, output.audioSessionId)
                assertFalse(AppPackedFallback.isDecodedInstead(AppPackedStreams.Kind.DTS))
            } finally {
                output.release()
            }
        } finally {
            AppPackedFallback.forceOpenFailure = false
            AppPackedFallback.clear()
            provider.release()
        }
    }

    @Test
    fun anOpenCarrierStopsAcceptingAudioWhenTheReceiverIsReplaced() {
        ShadowAudioTrack.addAllowedNonPcmEncoding(AudioFormat.ENCODING_IEC61937)
        val provider = AppPackedAudioOutputProvider(
            DirectPassthroughAudioOutputProvider(context),
            allows = { true },
            generateSessionId = { 42 },
        )
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_DTS).setSampleRate(48_000).build()
        val config = provider.getOutputConfig(AudioOutputProvider.FormatConfig.Builder(format).build())
        val output = provider.getAudioOutput(config)
        try {
            val frame = ByteBuffer.wrap(byteArrayOf(0x7f, -2, -128, 1, 0, 60, 0, -128, 52))
            assertTrue(output.write(frame, 1, 0L))
            AppPackedFallback.clear()
            frame.rewind()
            assertFalse(output.write(frame, 1, 10_667L))
            assertTrue(frame.hasRemaining())
            assertTrue(output.isStalled)
        } finally {
            output.release()
            provider.release()
        }
    }

    @Test
    fun routedDeviceChangeRecalculatesCapabilitiesIncludingFirstRoute() {
        val provider = DirectPassthroughAudioOutputProvider(context)
        try {
            var formatSupportNotifications = 0
            provider.addListener { formatSupportNotifications++ }

            val ac3Config = AudioOutputProvider.FormatConfig.Builder(ac3Format)
                .setAudioAttributes(movieAudioAttributes)
                .build()
            assertEquals(
                AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY,
                provider.getFormatSupport(ac3Config).supportLevel,
            )

            val outputConfig = provider.getOutputConfig(ac3Config)
            val audioOutput = provider.getAudioOutput(outputConfig) as AudioTrackAudioOutput
            val listener = extractCapabilityChangeListener(audioOutput)

            // Even on the very first routed-device callback, switching to Bluetooth A2DP must
            // forward the AudioDeviceInfo into AudioCapabilitiesReceiver so AC-3 drops to PCM.
            val bluetoothDevice = AudioDeviceInfoBuilder.newBuilder()
                .setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
                .build()
            listener.onRoutedDeviceChanged(bluetoothDevice)

            assertEquals(
                AudioOutputProvider.FORMAT_UNSUPPORTED,
                provider.getFormatSupport(ac3Config).supportLevel,
                "Routing to Bluetooth A2DP must disable HDMI AC-3 passthrough",
            )
            assertTrue(
                formatSupportNotifications > 0,
                "Capability change from HDMI to Bluetooth must notify listeners",
            )
            audioOutput.release()
        } finally {
            provider.release()
        }
    }

    @Test
    fun recoverableWriteErrorTemporarilyFallsBackToPcmAndRestoresOnUnchangedHdmiPlug() {
        val provider = DirectPassthroughAudioOutputProvider(context)
        try {
            var notifications = 0
            provider.addListener { notifications++ }

            val ac3Config = AudioOutputProvider.FormatConfig.Builder(ac3Format)
                .setAudioAttributes(movieAudioAttributes)
                .build()
            val pcmConfig = AudioOutputProvider.FormatConfig.Builder(pcmFormat)
                .setAudioAttributes(movieAudioAttributes)
                .build()

            assertEquals(
                AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY,
                provider.getFormatSupport(ac3Config).supportLevel,
            )

            val output = provider.getAudioOutput(provider.getOutputConfig(ac3Config)) as AudioTrackAudioOutput
            val listener = extractCapabilityChangeListener(output)

            // Simulate transient ERROR_DEAD_OBJECT write failure on the wrapped passthrough track.
            // Like stock Media3, entering the fallback doesn't notify: ExoPlayer's renderer-error
            // recovery reselects tracks on its own.
            val notificationsBeforeError = notifications
            listener.onRecoverableWriteError()

            assertEquals(notificationsBeforeError, notifications)
            assertEquals(
                AudioOutputProvider.FORMAT_UNSUPPORTED,
                provider.getFormatSupport(ac3Config).supportLevel,
                "Passthrough must temporarily fall back after a recoverable write error",
            )
            assertEquals(
                AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY,
                provider.getFormatSupport(pcmConfig).supportLevel,
                "PCM fallback must remain supported",
            )

            // HDMI receiver recovers and broadcasts the exact same pre-error HDMI capabilities
            // (which delegate's cached capabilities already equal). Recovery must still restore
            // AC-3 passthrough instead of stranding the player in PCM for the rest of the session.
            val notificationsBeforePlug = notifications
            context.sendBroadcast(
                Intent(AudioManager.ACTION_HDMI_AUDIO_PLUG).apply {
                    putExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 1)
                    putExtra(
                        AudioManager.EXTRA_ENCODINGS,
                        intArrayOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_AC3),
                    )
                    putExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT, 6)
                },
            )
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(
                notifications > notificationsBeforePlug,
                "Unchanged HDMI capability refresh after recovery must notify listeners",
            )
            assertEquals(
                AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY,
                provider.getFormatSupport(ac3Config).supportLevel,
                "AC-3 passthrough must be restored once HDMI capabilities refresh",
            )
            output.release()
        } finally {
            provider.release()
        }
    }

    @Test
    fun recoverableWriteErrorPreservesAudioOffloadSupportAndConfig() {
        OffloadAwareAudioManagerShadow.offloadSupported = true
        val provider = DirectPassthroughAudioOutputProvider(context)
        try {
            val ac3DirectConfig = AudioOutputProvider.FormatConfig.Builder(ac3Format)
                .setAudioAttributes(movieAudioAttributes)
                .setEnableOffload(false)
                .build()
            val ac3OffloadConfig = AudioOutputProvider.FormatConfig.Builder(ac3Format)
                .setAudioAttributes(movieAudioAttributes)
                .setEnableOffload(true)
                .build()

            val directOutput = provider.getAudioOutput(
                provider.getOutputConfig(ac3DirectConfig),
            ) as AudioTrackAudioOutput
            extractCapabilityChangeListener(directOutput).onRecoverableWriteError()

            // Direct passthrough must fall back, while platform audio offload flags and offload
            // output configuration remain intact (matching Media3's AudioTrackAudioOutputProvider).
            val supportDuringFallback = provider.getFormatSupport(ac3OffloadConfig)
            assertEquals(AudioOutputProvider.FORMAT_UNSUPPORTED, supportDuringFallback.supportLevel)
            assertTrue(
                supportDuringFallback.isFormatSupportedForOffload,
                "Recoverable direct write error must not clear independent offload support",
            )
            assertFailsWith<AudioOutputProvider.ConfigurationException> {
                provider.getOutputConfig(ac3DirectConfig)
            }
            val offloadOutputConfig = provider.getOutputConfig(ac3OffloadConfig)
            assertTrue(
                offloadOutputConfig.isOffload,
                "Offload output configuration must still succeed during direct passthrough fallback",
            )
            directOutput.release()
        } finally {
            provider.release()
        }
    }

    private fun extractCapabilityChangeListener(
        output: AudioTrackAudioOutput,
    ): AudioTrackAudioOutput.CapabilityChangeListener {
        val field = AudioTrackAudioOutput::class.java.getDeclaredField("capabilityChangeListener")
        field.isAccessible = true
        return field.get(output) as AudioTrackAudioOutput.CapabilityChangeListener
    }
}

@Implements(AudioManager::class)
class OffloadAwareAudioManagerShadow : ShadowAudioManager() {
    companion object {
        @Volatile var offloadSupported: Boolean = false

        @Implementation
        @JvmStatic
        fun isOffloadedPlaybackSupported(
            format: AudioFormat,
            attributes: PlatformAudioAttributes,
        ): Boolean = offloadSupported
    }
}
