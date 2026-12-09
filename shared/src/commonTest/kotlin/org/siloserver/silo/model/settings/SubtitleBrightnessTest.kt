package org.siloserver.silo.model.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubtitleBrightnessTest {

    @Test
    fun encodesEveryRangeUnderItsContractName() {
        assertEquals(
            """{"sdr":100,"hdr":70,"dolbyVision":40}""",
            SubtitleBrightness(sdr = 100, hdr = 70, dolbyVision = 40).toJsonString(),
        )
        assertEquals("""{"sdr":100,"hdr":100,"dolbyVision":100}""", SubtitleBrightness.DEFAULT.toJsonString())
    }

    @Test
    fun aSparseObjectKeepsTheOtherRangesAtFullBrightness() {
        assertEquals(SubtitleBrightness(sdr = 100, hdr = 70, dolbyVision = 100), SubtitleBrightness.decode("""{"hdr":70}"""))
        assertEquals(SubtitleBrightness.DEFAULT, SubtitleBrightness.decode("{}"))
    }

    @Test
    fun unknownFieldsAreIgnored() {
        assertEquals(
            SubtitleBrightness(sdr = 90, hdr = 100, dolbyVision = 100),
            SubtitleBrightness.decode("""{"sdr":90,"hlg":20}"""),
        )
    }

    @Test
    fun valuesAreClampedToTheContractRange() {
        assertEquals(
            SubtitleBrightness(sdr = 10, hdr = 100, dolbyVision = 10),
            SubtitleBrightness.decode("""{"sdr":0,"hdr":250,"dolbyVision":-5}"""),
        )
        assertEquals(10, SubtitleBrightness(hdr = 3).forRange(SubtitleDynamicRange.Hdr))
        assertEquals(100, SubtitleBrightness.DEFAULT.withRange(SubtitleDynamicRange.Sdr, 400).sdr)
        assertEquals("""{"sdr":10,"hdr":100,"dolbyVision":100}""", SubtitleBrightness(sdr = 1).toJsonString())
    }

    @Test
    fun unreadableInputIsTheDefault() {
        listOf(null, "", "   ", "not json", "[]", "70", """{"hdr":"dim"}""").forEach { input ->
            assertEquals(SubtitleBrightness.DEFAULT, SubtitleBrightness.decode(input), input.toString())
        }
    }

    @Test
    fun eachRangeReadsItsOwnValue() {
        val brightness = SubtitleBrightness(sdr = 90, hdr = 60, dolbyVision = 30)
        assertEquals(90, brightness.forRange(SubtitleDynamicRange.Sdr))
        assertEquals(60, brightness.forRange(SubtitleDynamicRange.Hdr))
        assertEquals(30, brightness.forRange(SubtitleDynamicRange.DolbyVision))
    }

    @Test
    fun revisionGateNeedsRevision32() {
        assertEquals(null, DeviceSettingRevisions.minimumRevision(SettingKeys.PLAYBACK_SUBTITLE_APPEARANCE))
        assertEquals(32, DeviceSettingRevisions.minimumRevision(SettingKeys.PLAYBACK_SUBTITLE_BRIGHTNESS))
        assertEquals(false, SubtitleBrightness.isSupported(31))
        assertEquals(true, SubtitleBrightness.isSupported(32))
        assertEquals(true, SubtitleBrightness.isSupported(null))
    }

    @Test
    fun brightnessIsADeviceSettingWithAProfileLayer() {
        assertTrue(PlaybackSettingsKeys.SubtitleBrightness in PlaybackSettingsKeys.DeviceSettings)
        assertTrue(PlaybackSettingsKeys.SubtitleBrightness in PlaybackSettingsKeys.ProfileLayeredDeviceSettings)
        assertEquals(SettingKeys.PLAYBACK_SUBTITLE_BRIGHTNESS, PlaybackSettingsKeys.SubtitleBrightness)
    }
}
