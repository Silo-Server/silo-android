package org.siloserver.silo.common.player

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Looper
import android.provider.Settings
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowBuild
import org.siloserver.silo.common.player.audio.AppPackedFallback
import org.siloserver.silo.common.player.audio.AppPackedPassthroughSwitch
import org.siloserver.silo.common.player.audio.AppPackedStreams
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.LAYOUT_AWARE_PASSTHROUGH_FEATURE
import org.siloserver.silo.model.playback.PlaybackOutputContext
import org.siloserver.silo.model.playback.playbackClientFeaturesV3
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 28])
class HdmiAudioSinkReportTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private fun pluggedIntent(
        channels: Int = 6,
        vararg encodings: Int = intArrayOf(AudioFormat.ENCODING_AC3),
    ) = Intent(AudioManager.ACTION_HDMI_AUDIO_PLUG)
        .putExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 1)
        .putExtra(AudioManager.EXTRA_ENCODINGS, encodings)
        .putExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT, channels)

    @Test
    fun reportRequiresPluggedHdmiWithExplicitEncodingsAndChannelCeiling() {
        assertEquals(HdmiAudioSinkReport(setOf(AudioFormat.ENCODING_AC3), 6), hdmiAudioSinkReport(pluggedIntent()))
        assertNull(hdmiAudioSinkReport(null))
        assertNull(hdmiAudioSinkReport(pluggedIntent().putExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0)))
        assertNull(hdmiAudioSinkReport(pluggedIntent().apply { removeExtra(AudioManager.EXTRA_ENCODINGS) }))
        assertNull(hdmiAudioSinkReport(pluggedIntent().apply { removeExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT) }))
        assertNull(hdmiAudioSinkReport(pluggedIntent(0)))
    }

    @Test
    fun forcedSurroundWithoutSinkEarnsNoEntriesAndKeepsMedia3Ceiling() {
        forceSurround()
        val manager = AudioCapabilityManager(context)
        assertTrue("ac3" in manager.capabilities.value.passthroughCodecs)
        assertEntriesAndFeature(manager, expected = false)
        assertEquals(
            AudioCapabilities.getCapabilities(context).maxChannelCount.coerceAtLeast(2),
            manager.capabilities.value.maxChannels,
        )
    }

    @Test
    fun hdmiChangesRefreshEvenWhenMedia3ForcedCapabilitiesAreUnchanged() {
        forceSurround()
        context.sendStickyBroadcast(pluggedIntent())
        val manager = AudioCapabilityManager(context)
        shadowOf(Looper.getMainLooper()).idle()
        val media3Before = AudioCapabilities.getCapabilities(context)
        assertEquals(6, manager.capabilities.value.maxChannels)
        val generationBefore = manager.outputRouteGeneration.value

        context.sendStickyBroadcast(pluggedIntent(2))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS))
        assertEquals(media3Before, AudioCapabilities.getCapabilities(context))
        assertEquals(2, manager.capabilities.value.maxChannels)
        assertTrue(manager.outputRouteGeneration.value > generationBefore)
    }

    @Test
    fun transientHdmiFlapWithinSettleWindowDoesNotBumpGeneration() {
        forceSurround()
        context.sendStickyBroadcast(pluggedIntent(6))
        val manager = AudioCapabilityManager(context)
        shadowOf(Looper.getMainLooper()).idle()
        val generationBefore = manager.outputRouteGeneration.value
        assertEquals(6, manager.capabilities.value.maxChannels)

        // Drop to 2ch, wait part of the settle window, then return to 6ch before settling.
        context.sendStickyBroadcast(pluggedIntent(2))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals(6, manager.capabilities.value.maxChannels)
        assertEquals(generationBefore, manager.outputRouteGeneration.value)

        context.sendStickyBroadcast(pluggedIntent(6))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS))
        assertEquals(6, manager.capabilities.value.maxChannels)
        assertEquals(generationBefore, manager.outputRouteGeneration.value)
    }

    @Test
    fun volatileOutputDeviceChangesWithoutPlanningRouteChangeDoNotBumpGeneration() {
        context.sendStickyBroadcast(pluggedIntent(6))
        val shadowAudio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        val hdmi = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()
        shadowAudio.setOutputDevices(listOf(hdmi))
        val manager = AudioCapabilityManager(context)
        shadowOf(Looper.getMainLooper()).idle()
        val generationBefore = manager.outputRouteGeneration.value
        val hashesBefore = manager.diagnosticsSnapshot().routeHashes

        // Adding a non-competing speaker output changes routeHashes without changing sinkType or capabilities.
        val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
        shadowAudio.addOutputDevice(speaker, true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS))

        assertEquals(generationBefore, manager.outputRouteGeneration.value)
        assertEquals("hdmi", manager.playbackRouteSnapshot().sinkType)
        assertNotEquals(hashesBefore, manager.diagnosticsSnapshot().routeHashes)
    }

    @Test
    fun spatializerUpdateDoesNotBumpGenerationOrLoseAudioCapabilities() {
        context.sendStickyBroadcast(pluggedIntent(6))
        val manager = AudioCapabilityManager(context)
        shadowOf(Looper.getMainLooper()).idle()
        val generationBefore = manager.outputRouteGeneration.value

        manager.publishSpatializerEnabled(true)

        assertTrue(manager.capabilities.value.spatializerEnabled)
        assertTrue(manager.playbackRouteSnapshot().capabilities.spatializerEnabled)
        assertEquals(6, manager.capabilities.value.maxChannels)
        assertEquals(generationBefore, manager.outputRouteGeneration.value)
    }

    @Test
    fun competingOutputsSuppressHdmiEntriesUntilRemoved() {
        val types = mutableListOf(
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_DOCK,
        )
        // Android 7 has no USB_HEADSET mapping in AudioDeviceInfo.getType().
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) types += AudioDeviceInfo.TYPE_USB_HEADSET
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) types += AudioDeviceInfo.TYPE_HEARING_AID
        for (type in types) {
            context.sendStickyBroadcast(pluggedIntent())
            val shadowAudio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            val hdmi = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()
            val competing = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
            shadowAudio.setOutputDevices(listOf(hdmi, competing))
            val manager = AudioCapabilityManager(context)
            shadowOf(Looper.getMainLooper()).idle()
            assertEntriesAndFeature(manager, expected = false)

            // No HDMI broadcast follows: the pre-Q device callback must refresh.
            shadowAudio.removeOutputDevice(competing, true)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS))
            assertEntriesAndFeature(manager, expected = true)
        }
    }

    @Test
    fun onlyAbsentOrAutoSurroundPolicyTrustsHdmiEvidence() {
        context.sendStickyBroadcast(pluggedIntent())
        val cases = mapOf(null to true, "0" to true, "1" to false, "2" to false, "3" to false, "invalid" to false)
        for ((value, expected) in cases) {
            // Production Settings stores strings; the check reads them to reject malformed data.
            Settings.Global.putString(context.contentResolver, "encoded_surround_output", value)
            assertEntriesAndFeature(AudioCapabilityManager(context), expected)
        }
    }

    @Test
    fun surroundPolicyChangesRefreshEntriesWithoutAnHdmiChange() {
        context.sendStickyBroadcast(pluggedIntent())
        val manager = AudioCapabilityManager(context)
        shadowOf(Looper.getMainLooper()).idle()
        assertEntriesAndFeature(manager, expected = true)
        Settings.Global.putString(context.contentResolver, "encoded_surround_output", "2")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS))
        assertEntriesAndFeature(manager, expected = false)
    }

    @Test
    fun amazonAndXiaomiExternalSurroundSettingDoesNotWithdrawHdmiEvidence() {
        context.sendStickyBroadcast(pluggedIntent())
        // A Fire TV Cube on Surround Sound "Best Available" reports 0.
        val cases = mapOf(null to true, "1" to true, "0" to true)
        for ((value, expected) in cases) {
            Settings.Global.putString(context.contentResolver, "external_surround_sound_enabled", value)
            for (manufacturer in listOf("Amazon", "Xiaomi")) {
                ShadowBuild.setManufacturer(manufacturer)
                assertEntriesAndFeature(AudioCapabilityManager(context), expected)
            }
        }
    }

    @Test
    fun amazonSurroundSettingCannotAddEntriesForFormatsMissingFromTheHdmiReport() {
        Settings.Global.putString(context.contentResolver, "external_surround_sound_enabled", "1")
        ShadowBuild.setManufacturer("Amazon")
        val caps = capabilitiesForSink(6, AudioFormat.ENCODING_DTS)
        assertEquals(setOf("dts"), caps.entries.map { it.codec }.toSet())
    }

    @Test
    fun onlyTrueHdAndDtsHdMayUseAnEightChannelReport() {
        val caps = capabilitiesForSink(
            8,
            AudioFormat.ENCODING_PCM_16BIT,
            AudioFormat.ENCODING_AC3,
            AudioFormat.ENCODING_E_AC3,
            AudioFormat.ENCODING_DTS,
            AudioFormat.ENCODING_DOLBY_TRUEHD,
        )
        // The aggregate ceiling still bounds decoded audio at the sink's PCM limit.
        assertEquals(8, caps.maxChannels)
        for (codec in listOf("ac3", "eac3", "dts")) {
            val entry = caps.entries.first { it.codec == codec }
            assertEquals(listOf(2, 6), entry.channelCounts)
            assertFalse("7.1" in entry.layouts)
        }
        if (Build.VERSION.SDK_INT >= 25) {
            val truehd = caps.entries.first { it.codec == "truehd" }
            assertEquals(listOf(2, 6, 8), truehd.channelCounts)
            assertTrue("7.1" in truehd.layouts)
        }
    }

    @Test
    fun dtsHdOnlyReportEarnsDtsFamilyCodecAndEntry() {
        val caps = capabilitiesForSink(8, AudioFormat.ENCODING_DTS_HD)
        assertEquals(setOf("dts", "dts_hd"), caps.passthroughCodecs.toSet())
        assertEquals(setOf("dts", "dts_hd"), caps.entries.map { it.codec }.toSet())
        caps.entries.forEach {
            assertEquals(listOf(2, 6, 8), it.channelCounts)
            assertTrue("7.1" in it.layouts)
        }
    }

    @Test
    fun untrustedDtsHdOnlyReportDoesNotEarnTheDtsFamilyCodec() {
        val shadowAudio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        shadowAudio.setOutputDevices(
            listOf(
                AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build(),
                AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_USB_DEVICE).build(),
            ),
        )
        val caps = capabilitiesForSink(8, AudioFormat.ENCODING_DTS_HD)
        assertFalse("dts" in caps.passthroughCodecs)
        assertTrue(caps.entries.isEmpty())
    }

    @Test
    @Config(sdk = [30], qualifiers = "television")
    fun hdmiBroadcastRefreshesPackingWhenThePlatformDoesNotReportADeviceChange() {
        val audio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        val hdmi = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()
        audio.setOutputDevices(listOf(hdmi))
        val switch = AppPackedPassthroughSwitch(initial = true)
        AudioCapabilityManager(context, appPackedPassthrough = switch)
        val main = shadowOf(Looper.getMainLooper())
        val settle = Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS)
        main.idleFor(settle)
        assertTrue(switch.allowsPacking(AppPackedStreams.Kind.TRUEHD))

        context.sendBroadcast(pluggedIntent().putExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0))
        main.idle()
        // The settled mapping decides; a drop alone may be a mode switch.
        assertTrue(switch.allowsPacking(AppPackedStreams.Kind.TRUEHD))
        main.idleFor(settle)
        assertFalse(switch.allowsPacking(AppPackedStreams.Kind.TRUEHD))
        context.sendBroadcast(pluggedIntent())
        main.idleFor(settle)
        assertTrue(switch.allowsPacking(AppPackedStreams.Kind.TRUEHD))
    }

    @Test
    fun aModeSwitchDropKeepsPackingThroughoutTheSettleWindow() {
        forceSurround()
        val audio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        val hdmi = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()
        audio.setOutputDevices(listOf(hdmi))
        val plugged = pluggedIntent(8, AudioFormat.ENCODING_AC3, AudioFormat.ENCODING_DTS)
        context.sendStickyBroadcast(plugged)
        val switch = AppPackedPassthroughSwitch(initial = true)
        val manager = AudioCapabilityManager(context, appPackedPassthrough = switch)
        val main = shadowOf(Looper.getMainLooper())
        val settle = Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS)
        main.idleFor(settle)
        val generation = manager.outputRouteGeneration.value
        fun assertPacks() {
            assertTrue(switch.allowsPacking(AppPackedStreams.Kind.TRUEHD))
            assertTrue(switch.allowsPacking(AppPackedStreams.Kind.DTS))
        }
        assertPacks()

        context.sendStickyBroadcast(Intent(plugged).putExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0))
        audio.removeOutputDevice(hdmi, true)
        main.idleFor(Duration.ofMillis(200))
        assertPacks()
        audio.addOutputDevice(hdmi, true)
        context.sendStickyBroadcast(plugged)
        main.idleFor(Duration.ofMillis(200))
        assertPacks()
        main.idleFor(settle)
        assertPacks()
        assertEquals(generation, manager.outputRouteGeneration.value)
    }

    @Test
    @Config(sdk = [30], qualifiers = "television")
    fun plugReportSuppliesDtsWhenThePortAndPlatformDoNot() {
        forceSurround()
        val audio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        audio.setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()))
        context.sendStickyBroadcast(pluggedIntent(8, AudioFormat.ENCODING_DTS_HD))
        assertFalse(AudioCapabilities.getCapabilities(context).supportsEncoding(AudioFormat.ENCODING_DTS_HD))
        val switch = AppPackedPassthroughSwitch(initial = true)
        val manager = AudioCapabilityManager(context, appPackedPassthrough = switch)
        val main = shadowOf(Looper.getMainLooper())
        val settle = Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS)
        main.idleFor(settle)
        assertTrue(switch.allowsPacking(AppPackedStreams.Kind.DTS))
        assertTrue("dts_hd" in manager.capabilities.value.passthroughCodecs)

        context.sendStickyBroadcast(pluggedIntent(8, AudioFormat.ENCODING_AC3))
        main.idleFor(settle)
        assertFalse(switch.allowsPacking(AppPackedStreams.Kind.DTS))
        assertFalse("dts_hd" in manager.capabilities.value.passthroughCodecs)
    }

    @Test
    @Config(sdk = [30], qualifiers = "television")
    fun aDolbyOnlyReportOverridesStalePlatformDtsSupport() {
        val audio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        audio.setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()))
        context.sendStickyBroadcast(pluggedIntent(8, AudioFormat.ENCODING_DTS_HD))
        val switch = AppPackedPassthroughSwitch(initial = true)
        val manager = AudioCapabilityManager(context, appPackedPassthrough = switch)
        val main = shadowOf(Looper.getMainLooper())
        val settle = Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS)
        main.idleFor(settle)
        assertTrue(switch.allowsPacking(AppPackedStreams.Kind.DTS_HD))

        // The broadcast changed before the platform probe caught up.
        context.sendBroadcast(pluggedIntent(6, AudioFormat.ENCODING_AC3, AudioFormat.ENCODING_E_AC3))
        main.idleFor(settle)
        assertTrue(AudioCapabilities.getCapabilities(context).supportsEncoding(AudioFormat.ENCODING_DTS_HD))
        assertFalse(switch.allowsPacking(AppPackedStreams.Kind.DTS))
        assertFalse(manager.capabilities.value.passthroughCodecs.any { it == "dts" || it == "dts_hd" })
    }

    @Test
    fun aCoreOnlyReceiverDoesNotEarnHdBursts() {
        context.sendStickyBroadcast(pluggedIntent(6, AudioFormat.ENCODING_DTS))
        val switch = AppPackedPassthroughSwitch(initial = true)
        val manager = AudioCapabilityManager(context, appPackedPassthrough = switch)
        val capabilities = manager.capabilities.value
        assertTrue(switch.allowsPacking(AppPackedStreams.Kind.DTS))
        assertFalse(switch.allowsPacking(AppPackedStreams.Kind.DTS_HD))
        assertTrue("dts" in capabilities.passthroughCodecs)
        assertFalse("dts_hd" in capabilities.passthroughCodecs)
        assertFalse(capabilities.entries.any { it.codec == "dts_hd" })
    }

    @Test
    fun fastHdmiReplacementRetriesTheCarrierWithoutChangingThePlanningSnapshot() {
        val audio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        val hdmi = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()
        audio.setOutputDevices(listOf(hdmi))
        context.sendStickyBroadcast(pluggedIntent(8, AudioFormat.ENCODING_DTS))
        val manager = AudioCapabilityManager(context, appPackedPassthrough = AppPackedPassthroughSwitch(initial = true))
        val main = shadowOf(Looper.getMainLooper())
        val settle = Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS)
        main.idleFor(settle)
        val before = manager.outputRouteGeneration.value
        val kind = AppPackedStreams.Kind.DTS
        try {
            AppPackedFallback.decodeInstead(kind)
            audio.removeOutputDevice(hdmi, true)
            audio.addOutputDevice(hdmi, true)
            main.idleFor(settle)
            assertFalse(AppPackedFallback.isDecodedInstead(kind))
            assertEquals(before, manager.outputRouteGeneration.value)
        } finally {
            AppPackedFallback.clear()
        }
    }

    @Test
    fun appPackingNeedsDtsEvidenceEvenOnForcedSurround() {
        Settings.Global.putString(context.contentResolver, "encoded_surround_output", "2")
        context.sendStickyBroadcast(pluggedIntent(8, AudioFormat.ENCODING_AC3, AudioFormat.ENCODING_DOLBY_TRUEHD))
        val switch = AppPackedPassthroughSwitch(initial = true)
        val manager = AudioCapabilityManager(context, appPackedPassthrough = switch)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(switch.allowsPacking(AppPackedStreams.Kind.TRUEHD))
        assertFalse(switch.allowsPacking(AppPackedStreams.Kind.DTS))
        assertFalse(manager.capabilities.value.passthroughCodecs.any { it == "dts" || it == "dts_hd" })
    }

    @Test
    fun appPackedPassthroughClaimsOnlyTrueHdAndDtsWhileOnAndOnlyOnHdmi() {
        // A Fire TV Cube on Surround Sound "Dolby Digital Plus" (#823).
        Settings.Global.putString(context.contentResolver, "encoded_surround_output", "2")
        context.sendStickyBroadcast(
            pluggedIntent(8, AudioFormat.ENCODING_AC3, AudioFormat.ENCODING_E_AC3, AudioFormat.ENCODING_DOLBY_TRUEHD, AudioFormat.ENCODING_DTS_HD),
        )
        val packed = setOf("truehd", "dts", "dts_hd")
        val switch = AppPackedPassthroughSwitch()
        val manager = AudioCapabilityManager(context, appPackedPassthrough = switch)
        shadowOf(Looper.getMainLooper()).idle()
        val off = manager.capabilities.value
        assertEntriesAndFeature(manager, expected = false)
        val generationOff = manager.outputRouteGeneration.value

        switch.set(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS))
        val on = manager.capabilities.value
        assertEquals(packed, on.entries.map { it.codec }.toSet())
        assertEquals(off.passthroughCodecs.filterNot { it in packed }, on.passthroughCodecs.filterNot { it in packed })
        assertTrue(on.passthroughCodecs.containsAll(packed))
        on.entries.forEach {
            assertTrue(8 in it.channelCounts && "7.1" in it.layouts && "5.1(side)" in it.layouts)
        }
        assertTrue(manager.outputRouteGeneration.value > generationOff)

        switch.set(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AudioCapabilityManager.DEFAULT_ROUTE_SETTLE_DELAY_MS))
        assertEquals(off, manager.capabilities.value)

        // A competing output may own the media route, so nothing is claimed.
        val shadowAudio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        shadowAudio.setOutputDevices(
            listOf(
                AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build(),
                AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build(),
            ),
        )
        val withBluetooth = AudioCapabilityManager(context, appPackedPassthrough = AppPackedPassthroughSwitch(initial = true))
        assertTrue(withBluetooth.capabilities.value.entries.none { it.codec in packed })
    }

    private fun capabilitiesForSink(channels: Int, vararg encodings: Int) =
        context.let {
            it.sendStickyBroadcast(pluggedIntent(channels, *encodings))
            AudioCapabilityManager(it).capabilities.value
        }

    private fun assertEntriesAndFeature(manager: AudioCapabilityManager, expected: Boolean) {
        val caps = manager.capabilities.value
        assertEquals(expected, caps.entries.isNotEmpty())
        val features = playbackClientFeaturesV3(
            ClientPlaybackContext(
                formFactor = "tv",
                appVersion = "test",
                output = PlaybackOutputContext(audioPassthrough = caps),
            ),
        )
        assertEquals(expected, LAYOUT_AWARE_PASSTHROUGH_FEATURE in features)
    }

    private fun forceSurround() {
        Settings.Global.putInt(context.contentResolver, "use_external_surround_sound_flag", 1)
        Settings.Global.putInt(context.contentResolver, "external_surround_sound_enabled", 1)
    }
}
