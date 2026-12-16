package org.siloserver.silo.common.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Looper
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.google.common.collect.ImmutableList
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioSystem
import org.robolectric.shadows.ShadowDisplayManager
import org.siloserver.silo.common.player.audio.HdmiSinkDtsSupport
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioCapabilityManagerRouteStabilityTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun dolbyRoutingDistinguishesOffloadFromBitstreamAndFollowsTheLiveOutput() {
        val audio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val hdmi = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()
        audio.setAudioDevicesForAttributes(attrs, ImmutableList.of(hdmi))
        val eac3 = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_E_AC3)
            .setSampleRate(48_000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
            .build()

        ShadowAudioSystem.setDirectPlaybackSupport(eac3, attrs, AudioManager.DIRECT_PLAYBACK_OFFLOAD_SUPPORTED)
        assertFalse(HdmiSinkDtsSupport.keepPlatformDolby(context, MimeTypes.AUDIO_E_AC3))
        assertFalse(HdmiSinkDtsSupport.keepPlatformDolby(context, MimeTypes.AUDIO_E_AC3_JOC))

        ShadowAudioSystem.setDirectPlaybackSupport(eac3, attrs, AudioManager.DIRECT_PLAYBACK_BITSTREAM_SUPPORTED)
        assertTrue(HdmiSinkDtsSupport.keepPlatformDolby(context, MimeTypes.AUDIO_E_AC3))
        assertTrue(HdmiSinkDtsSupport.keepPlatformDolby(context, MimeTypes.AUDIO_E_AC3_JOC))
        assertFalse(HdmiSinkDtsSupport.keepPlatformDolby(context, MimeTypes.AUDIO_AC3))

        val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
        audio.setAudioDevicesForAttributes(attrs, ImmutableList.of(speaker))
        assertTrue(HdmiSinkDtsSupport.keepPlatformDolby(context, MimeTypes.AUDIO_AC3))
    }

    @Test
    fun displayOnlyRouteChangeRetainsLastCoherentAudioSinkType() {
        val shadowAudio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        val hdmi = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()
        shadowAudio.setAudioDevicesForAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                .build(),
            ImmutableList.of(hdmi),
        )
        val manager = AudioCapabilityManager(context)
        assertEquals("hdmi", manager.playbackRouteSnapshot().sinkType)
        val generationBefore = manager.outputRouteGeneration.value

        // Simulate a transient mid-flap sink change without a settled audio update,
        // then trigger a display binding change (display-only generation bump).
        val builtIn = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
        shadowAudio.setAudioDevicesForAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                .build(),
            ImmutableList.of(builtIn),
        )
        val secondaryDisplayId = ShadowDisplayManager.addDisplay("w1920dp-h1080dp")
        manager.playbackDisplayId = secondaryDisplayId

        assertTrue(manager.outputRouteGeneration.value > generationBefore)
        assertEquals(
            "hdmi",
            manager.playbackRouteSnapshot().sinkType,
            "display-only updates must retain the last coherent audio sink instead of sampling a mid-flap sink",
        )
    }

    @Test
    fun spatializerUpdatesRemainConsistentAcrossThreadsAndDoNotBumpGeneration() {
        val manager = AudioCapabilityManager(context)
        val generationBefore = manager.outputRouteGeneration.value
        assertFalse(manager.capabilities.value.spatializerEnabled)

        val worker = Thread {
            manager.publishSpatializerEnabled(true)
        }
        worker.start()
        worker.join()

        assertTrue(manager.capabilities.value.spatializerEnabled)
        assertTrue(manager.playbackRouteSnapshot().capabilities.spatializerEnabled)
        assertEquals(generationBefore, manager.outputRouteGeneration.value)

        // Switching back preserves generation monotonicity and updates snapshot atomically.
        manager.publishSpatializerEnabled(false)
        assertFalse(manager.capabilities.value.spatializerEnabled)
        assertFalse(manager.playbackRouteSnapshot().capabilities.spatializerEnabled)
        assertEquals(generationBefore, manager.outputRouteGeneration.value)
    }

    @Test
    fun spatializerBridgeUsesNonDirectExecutorInsteadOfBinderThread() {
        // Verify source invariant: SpatializerBridge must not pass a direct `{ it.run() }`
        // executor that runs callbacks synchronously on an Android Binder thread.
        val source = java.io.File(
            "src/androidMain/kotlin/org/siloserver/silo/common/player/AudioCapabilityManager.kt",
        ).readText()
        val bridgeSource = source.substringAfter("private class SpatializerBridge(")
        assertFalse(
            bridgeSource.contains("addOnSpatializerStateChangedListener({ it.run() }"),
            "SpatializerBridge must dispatch callbacks off the Binder thread via an injected Executor",
        )
        assertTrue(bridgeSource.contains("addOnSpatializerStateChangedListener(callbackExecutor, listener)"))
        // Confirm AudioCapabilityManager wires the main-looper handler executor into SpatializerBridge.
        assertTrue(source.contains("SpatializerBridge(audioManager, Executor(mainHandler::post))"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS))
        assertNotEquals(0L, AudioCapabilityManager(context).outputRouteGeneration.value)
    }
}
